package com.mosaedi.assistant

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * سجل تشخيص محلي صغير (آخر 150 سطرًا) يُحفظ في الجهاز فقط ولا يُرسل لأي جهة.
 * يظهر في الإعدادات وبه زر «نسخ» ليلصقه المستخدم للمطوّر عند وجود مشكلة.
 */
object DebugLog {
    private const val FILE = "mosaedi_debug.log"
    private const val MAX_LINES = 150
    private val lock = Any()

    fun add(context: Context, tag: String, msg: String) {
        try {
            synchronized(lock) {
                val f = File(context.applicationContext.filesDir, FILE)
                val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
                val line = "$stamp [$tag] " + msg.replace('\n', ' ').take(300)
                val old = if (f.exists()) f.readLines() else emptyList()
                f.writeText((old + line).takeLast(MAX_LINES).joinToString("\n") + "\n")
            }
        } catch (e: Exception) {
            // السجل لا يجوز أن يكسر التطبيق
        }
    }

    fun read(context: Context, last: Int = 60): String = try {
        synchronized(lock) {
            val f = File(context.applicationContext.filesDir, FILE)
            if (f.exists()) f.readLines().takeLast(last).joinToString("\n") else ""
        }
    } catch (e: Exception) {
        ""
    }

    fun clear(context: Context) {
        try {
            synchronized(lock) { File(context.applicationContext.filesDir, FILE).delete() }
        } catch (e: Exception) { /* تجاهل */ }
    }
}
