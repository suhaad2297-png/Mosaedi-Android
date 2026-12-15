package com.mosaedi.assistant

import java.text.Normalizer
import java.util.Locale

/**
 * الأوامر المحلية البسيطة (الوقت، التاريخ، البطارية، التحية، فتح إعدادات
 * خدمة الوصول) — تعمل بدون إنترنت. الأوامر الأغنى (اتصال/رسالة/فتح تطبيق/
 * إشعارات) في [CommandParser.parseIntent]. أي كلام آخر يذهب إلى الذكاء الاصطناعي.
 */
object LocalCommands {
    enum class Kind { TIME, DATE, BATTERY, GREETING, ACCESSIBILITY, AUTOSTART_ON, AUTOSTART_OFF }

    private const val MAX_WORDS = 7

    /**
     * تطبيع للمطابقة فقط (لا يُعرض على المستخدم): حروف عربية موحّدة،
     * تشكيل/تطويل محذوف، أرقام عربية-هندية إلى لاتينية، علامات لاتينية
     * (é→e)، وترقيم إلى مسافات. يبقي «+» لأرقام الهاتف الدولية.
     */
    fun normalize(input: String): String {
        val decomposed = Normalizer.normalize(input.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        val sb = StringBuilder()
        for (ch in decomposed) {
            when {
                ch in '\u064B'..'\u065F' || ch == '\u0670' || ch == '\u0640' -> Unit // تشكيل وتطويل
                ch in '\u0300'..'\u036F' -> Unit // علامات لاتينية مركّبة
                ch == 'أ' || ch == 'إ' || ch == 'آ' || ch == 'ٱ' -> sb.append('ا')
                ch == 'ى' -> sb.append('ي')
                ch == 'ة' -> sb.append('ه')
                ch == 'ؤ' -> sb.append('و')
                ch == 'ئ' -> sb.append('ي')
                ch == 'ء' -> Unit
                ch in '\u0660'..'\u0669' -> sb.append('0' + (ch - '\u0660'))
                ch in '\u06F0'..'\u06F9' -> sb.append('0' + (ch - '\u06F0'))
                ch in "؟،?!.,؛;:«»\"'()[]{}<>|/\\-–—_@#*~`" -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    // عبارات وقت صريحة (سوداني/سعودي/مصري/فصيح) — لا نخطف جملة فيها «الساعة» عرضًا
    // مثل «رسل رسالة الساعة خمسة».
    private val timePhrases = setOf(
        "هسي الساعة كم", "الساعة كم هسي", "هسه الساعة كم", "الساعة كم هسه",
        "كم الساعة", "كم الساعة الان", "كم الساعة الحين", "كم الساعة دلوقتي",
        "الساعة كم", "الساعة كام", "دلوقتي الساعة كام", "الساعة كام دلوقتي",
        "وش الساعة", "ايش الساعة", "ما الوقت", "كم الوقت", "الوقت كم",
        "الساعة الان كم", "هسي كم الساعة", "الحين الساعة كم", "الساعة كم الحين",
        "قول لي الساعة كم", "قل لي الساعة كم", "وريني الساعة كم", "عرفني الساعة كم"
    ).map { normalize(it) }.toSet()

    private val datePhrases = setOf(
        "ما هو التاريخ", "كم التاريخ", "التاريخ كم", "شنو التاريخ", "وش التاريخ",
        "اي يوم اليوم", "اليوم اي يوم", "ما اليوم", "ما هو اليوم", "اليوم",
        "انهارده ايه", "النهارده ايه", "اليوم شنو", "اليوم وشو"
    ).map { normalize(it) }.toSet()

    fun match(input: String): Kind? {
        val n = normalize(input)
        if (n.isEmpty()) return null
        val words = n.split(" ")
        if (words.size > MAX_WORDS) return null

        fun has(vararg keys: String) = keys.any { n.contains(normalize(it)) }
        fun isExactly(vararg keys: String) = keys.any { n == normalize(it) }

        return when {
            has("التشغيل التلقائي", "عند فتح الشاشة", "عند فتح القفل") ->
                if (has("اوقف", "عطل", "الغ", "ايقاف", "عدم", "وقف")) Kind.AUTOSTART_OFF else Kind.AUTOSTART_ON
            has("خدمة الوصول", "امكانية الوصول", "إمكانية الوصول", "الارسال التلقائي", "الإرسال التلقائي") ->
                Kind.ACCESSIBILITY
            // «كم نسبة البطارية» / «البطارية كم» فقط، لا أي جملة تذكر البطارية
            has("بطارية") && words.size <= 5 &&
                (has("كم", "نسبة", "شحن") || isExactly("البطارية")) -> Kind.BATTERY
            n in timePhrases || isLooseTimeQuestion(n, words) -> Kind.TIME
            n in datePhrases || isExactly("ما تاريخ اليوم", "تاريخ اليوم") -> Kind.DATE
            // تحية في بداية الكلام القصير فقط، حتى لا تُخطف رسالة تبدأ بـ«السلام» لنُرسلها
            (words.size <= 4 && (n.startsWith(normalize("مرحبا")) || n.startsWith(normalize("أهلا")) ||
                n.startsWith(normalize("صباح الخير")) || n.startsWith(normalize("مساء الخير")))) ||
                (words.size <= 6 && n.startsWith(normalize("السلام عليكم"))) -> Kind.GREETING
            else -> null
        }
    }

    /** هل الكلام سؤال عن الساعة بصيغة سودانية/سعودية/مصرية؟ (للمحلّل والحوار) */
    fun isTimeQuestion(input: String): Boolean {
        val n = normalize(input)
        return n in timePhrases || isLooseTimeQuestion(n, n.split(" "))
    }

    /**
     * سؤال وقت بصياغة حرة قصيرة: «كم الساعة الحين يا مساعدي»، «الساعة
     * كم عندك»، «وش الوقت الحين»... سابقًا ما لم يطابق القائمة حرفيًا ذهب
     * للذكاء الاصطناعي فاختلق وقتًا غلطًا. لا نخطف أوامر فيها وقت مستقبلي
     * («رسل الساعة خمسة»، «ذكرني الساعة...») ولا جملًا طويلة.
     */
    internal fun isLooseTimeQuestion(n: String, words: List<String>): Boolean {
        if (words.size > 7) return false
        val hasTimeWord = words.any { it in setOf("الساعه", "ساعه", "الوقت", "وقت") }
        if (!hasTimeWord) return false
        val asks = words.any {
            it in setOf("كم", "كام", "وش", "ايش", "شنو", "ايه", "ما", "قديش", "اديش")
        }
        if (!asks) return false
        val actionWords = setOf(
            "رسل", "ارسل", "ابعت", "اتصل", "دق", "كلم", "ذكرني", "نبهني",
            "صحيني", "موعد", "اجتماع", "بعد", "قبل"
        )
        if (words.any { it in actionWords }) return false
        // رقم ساعة صريح («الساعة خمسة كم...» نادر) لا نعتبره سؤال وقت الآن
        val hourWords = setOf("واحده", "اتنين", "تلاته", "اربعه", "خمسه", "سته", "سبعه", "تمانيه", "تسعه", "عشره")
        if (words.any { it in hourWords || it.all { c -> c.isDigit() } }) return false
        return true
    }
}
