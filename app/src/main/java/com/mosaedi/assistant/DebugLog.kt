package com.mosaedi.assistant

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * سجل تشخيص محلي صغير (آخر 150 سطرًا) يُحفظ في الجهاز فقط ولا يُرسل لأي جهة.
 * يظهر في الإعدادات وبه زرا «نسخ» و«مسح» موصولان فعلًا.
 *
 * التنقيح مركزي هنا: مهما كتب المستدعون، تُحجب الرموز وأرقام الهواتف ورموز
 * التحقق ومعاملات الاستعلام في الروابط قبل الحفظ، ويُقصّ النص الطويل.
 * مع ذلك لا تسجّل نص كلام المستخدم أو أسماء جهات الاتصال أو محتوى الشاشة:
 * سجّل النوع والطول والنتيجة فقط.
 */
object DebugLog {
    private const val FILE = "mosaedi_debug.log"
    private const val MAX_LINES = 150
    private const val MAX_MSG_CHARS = 220
    private val lock = Any()

    private val bearer = Regex("(?i)Bearer\\s+\\S+")
    private val keyValueSecret = Regex("(?i)(token|api[_-]?key|secret|password|authorization)\\s*[=:]\\s*\\S+")
    private val urlQuery = Regex("(https?://[^\\s?]+)\\?\\S+")
    private val longDigits = Regex("\\+?\\d[\\d\\s\\-]{6,}\\d")
    private val otpNearWord = Regex("(?i)(رمز|كود|otp|code|تحقق)(\\D{0,12})\\d{4,8}")

    /** ينقّح رسالة قبل حفظها. دالة نقية قابلة للاختبار. */
    fun redact(msg: String): String {
        var out = msg.replace('\n', ' ').replace('\r', ' ')
        out = bearer.replace(out, "Bearer ***")
        out = keyValueSecret.replace(out) { "${it.groupValues[1]}=***" }
        out = urlQuery.replace(out) { "${it.groupValues[1]}?***" }
        out = otpNearWord.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}***" }
        out = longDigits.replace(out, "***رقم***")
        return out.take(MAX_MSG_CHARS)
    }

    private val RELEASE_ERROR_TAGS = setOf("error", "crash", "خطأ", "security", "a11y")

    fun add(context: Context, tag: String, msg: String) {
        if (!BuildConfig.DEBUG && tag.lowercase(Locale.ROOT) !in RELEASE_ERROR_TAGS) return
        try {
            synchronized(lock) {
                val f = File(context.applicationContext.filesDir, FILE)
                val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
                val line = "$stamp [${tag.take(24)}] " + redact(msg)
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

    /** يمسح السجل فعلًا ويتحقق من الحذف. يعيد true إن لم يعد الملف موجودًا. */
    fun clear(context: Context): Boolean = try {
        synchronized(lock) {
            val f = File(context.applicationContext.filesDir, FILE)
            if (f.exists()) f.delete()
            // تحقق: إن بقي الملف (نادر) فرّغه على الأقل
            if (f.exists()) f.writeText("")
            !f.exists() || f.length() == 0L
        }
    } catch (e: Exception) {
        false
    }
}
