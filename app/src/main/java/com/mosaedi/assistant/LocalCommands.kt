package com.mosaedi.assistant

import java.util.Locale

/**
 * الأوامر المحلية الموجودة في النسخة الأولى (الوقت، التاريخ، البطارية، التحية، فتح إعدادات خدمة الوصول) — تعمل بدون إنترنت.
 * أي كلام آخر (أو أي جملة طويلة) يذهب إلى الذكاء الاصطناعي.
 */
object LocalCommands {
    enum class Kind { TIME, DATE, BATTERY, GREETING, ACCESSIBILITY, AUTOSTART_ON, AUTOSTART_OFF }

    private const val MAX_WORDS = 6

    fun normalize(input: String): String {
        val sb = StringBuilder()
        for (ch in input.lowercase(Locale.ROOT)) {
            when {
                ch in '\u064B'..'\u065F' || ch == '\u0670' || ch == '\u0640' -> Unit // تشكيل وتطويل
                ch == 'أ' || ch == 'إ' || ch == 'آ' -> sb.append('ا')
                ch == 'ى' -> sb.append('ي')
                ch == 'ة' -> sb.append('ه')
                ch == '؟' || ch == '،' || ch == '?' || ch == ',' || ch == '.' || ch == '!' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    fun match(input: String): Kind? {
        val n = normalize(input)
        if (n.isEmpty()) return null
        if (n.split(" ").size > MAX_WORDS) return null

        fun has(vararg keys: String) = keys.any { n.contains(normalize(it)) }
        fun isExactly(vararg keys: String) = keys.any { n == normalize(it) }

        return when {
            has("التشغيل التلقائي", "عند فتح الشاشة", "عند فتح القفل") ->
                if (has("اوقف", "عطل", "الغ", "ايقاف", "عدم")) Kind.AUTOSTART_OFF else Kind.AUTOSTART_ON
            has("خدمة الوصول", "امكانية الوصول", "إمكانية الوصول", "الارسال التلقائي", "الإرسال التلقائي") -> Kind.ACCESSIBILITY
            has("البطارية") -> Kind.BATTERY
            has("الوقت", "الساعة") -> Kind.TIME
            has("التاريخ", "أي يوم") || isExactly("اليوم", "ما اليوم", "ما هو اليوم") -> Kind.DATE
            has("مرحبا", "السلام", "أهلا") -> Kind.GREETING
            else -> null
        }
    }
}
