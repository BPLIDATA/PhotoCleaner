package com.example.photocleaner

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.IBinder
import android.os.Process
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

// ลบโฟลเดอร์ในพื้นหลัง: โฟลเดอร์ถูกเปลี่ยนชื่อเป็นชื่อซ่อนทันที แล้วค่อยๆ ลบไฟล์ข้างใน
// รายการที่ค้างอยู่ถูกจำไว้ ถ้าแอปถูกปิดกลางคัน จะลบต่อให้ตอนเปิดแอปครั้งถัดไป
class TrashService : Service() {
    @Volatile private var running = false

    companion object {
        private const val KEY = "pendingDel"
        private const val DELETE_THREADS = 4

        private val lock = Any()
        private val exts = setOf("jpg", "jpeg", "png", "bmp", "webp")

        fun add(ctx: Context, path: String) = synchronized(lock) {
            val p = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
            val set = HashSet(p.getStringSet(KEY, emptySet()) ?: emptySet())
            set.add(path)
            p.edit().putStringSet(KEY, set).apply()
        }

        private fun remove(ctx: Context, path: String) = synchronized(lock) {
            val p = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
            val set = HashSet(p.getStringSet(KEY, emptySet()) ?: emptySet())
            set.remove(path)
            p.edit().putStringSet(KEY, set).apply()
        }

        fun hasPending(ctx: Context): Boolean =
            !ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).getStringSet(KEY, emptySet()).isNullOrEmpty()

        fun start(ctx: Context) {
            val i = Intent(ctx, TrashService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private fun notif(text: String, ongoing: Boolean): Notification {
        val nb = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("trash", "ลบโฟลเดอร์", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, "trash")
        } else Notification.Builder(this)
        return nb.setContentTitle("Photo Cleaner").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_menu_delete)
            .setOngoing(ongoing).setAutoCancel(!ongoing).build()
    }

    private fun post(text: String, ongoing: Boolean) =
        getSystemService(NotificationManager::class.java).notify(3, notif(text, ongoing))

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(3, notif("กำลังลบโฟลเดอร์ในพื้นหลัง...", true))
        if (!running) {
            running = true
            runWorker()
        }
        return START_NOT_STICKY
    }

    private fun runWorker() {
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)  // ให้โปรแกรมสแกนใช้เครื่องก่อน
            val lockCpu = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoCleaner:trash")
            lockCpu.acquire(60L * 60 * 1000)
            val summary = try { work() } catch (e: Exception) { "ลบไม่สำเร็จ: ${e.message}" }
            if (lockCpu.isHeld) lockCpu.release()
            // ตัดสินใจปิดบน main thread (เธรดเดียวกับ onStartCommand) กันงานที่เพิ่งเพิ่มเข้ามาตกค้าง
            Handler(Looper.getMainLooper()).post {
                if (hasPending(this) && !summary.startsWith("ลบไม่สำเร็จ")) runWorker()
                else {
                    running = false
                    post(summary, false)
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_DETACH) else stopForeground(false)
                    stopSelf()
                }
            }
        }.start()
    }

    private fun work(): String {
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val t0 = System.currentTimeMillis()
        var okAll = 0L; var failAll = 0L; var imgAll = 0L
        var leftover = ""
        while (true) {
            val set = p.getStringSet(KEY, emptySet()) ?: emptySet()
            val path = set.firstOrNull() ?: break
            val dir = File(path)
            var ok = 0L; var fail = 0L; var img = 0L
            var lastNote = 0L
            if (dir.exists()) {
                val okC = AtomicLong(); val failC = AtomicLong(); val imgC = AtomicLong()
                val dirs = ArrayList<File>()
                val pool = Executors.newFixedThreadPool(DELETE_THREADS)
                fun progress() {
                    val now = System.currentTimeMillis()
                    if (now - lastNote > 2000) {
                        lastNote = now
                        post("กำลังลบ: ลบแล้ว ${okAll + okC.get()} ไฟล์ | ล้มเหลว ${failAll + failC.get()} | ใช้เวลา ${(now - t0) / 1000} วินาที", true)
                    }
                }
                for (f in dir.walkBottomUp()) {
                    if (f.isDirectory) { dirs.add(f); continue }
                    pool.execute {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                        if (!f.delete()) failC.incrementAndGet()
                        else { okC.incrementAndGet(); if (f.extension.lowercase() in exts) imgC.incrementAndGet() }
                    }
                    progress()
                }
                pool.shutdown()
                while (!pool.awaitTermination(1, TimeUnit.SECONDS)) progress()
                dirs.forEach { it.delete() }   // ลำดับจากล่างขึ้นบน โฟลเดอร์ย่อยถูกลบก่อน
                ok = okC.get(); fail = failC.get(); img = imgC.get()
            }
            if (dir.exists()) leftover = path
            okAll += ok; failAll += fail; imgAll += img
            Stats.add(this, img, fail)   // ตัวนับ "รูป" นับเฉพาะรูป
            remove(this, path)   // เอาออกเสมอ กันวนลบซ้ำไม่จบ
        }
        val secs = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)
        var msg = "ลบเสร็จ: ${okAll} ไฟล์ (รูป $imgAll) ใช้ $secs วินาที"
        if (failAll > 0) msg += "\nล้มเหลว $failAll ไฟล์" + (if (leftover.isNotEmpty()) " (ยังเหลือที่ $leftover)" else "")
        return msg
    }

    override fun onBind(i: Intent?): IBinder? = null
}
