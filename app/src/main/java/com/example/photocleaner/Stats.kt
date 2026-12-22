package com.example.photocleaner

import android.content.Context

// ตัวเลข "ลบแล้ว/ล้มเหลว" ถูกอัปเดตจากหลายเธรด จึงรวมไว้ที่เดียวและล็อกกันเขียนทับกัน
object Stats {
    @Synchronized fun add(c: Context, deleted: Long, failed: Long) {
        val p = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        p.edit().putLong("totDel", p.getLong("totDel", 0) + deleted)
            .putLong("totFail", p.getLong("totFail", 0) + failed).apply()
    }
}
