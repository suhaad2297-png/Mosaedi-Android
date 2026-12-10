package com.mosaedi.assistant

/**
 * يفهم محليًا (بدون الذكاء الاصطناعي) أوامر شائعة وقصيرة، فتعمل بسرعة وبشكل مضمون:
 *  - «اتصل بأحمد» / «اتصل على أمي» / «كلم خالد»  → اتصال هاتفي
 *  - «اتصل بأحمد عبر واتساب»                     → مكالمة واتساب
 *  - «غيّر اسمك إلى سعد» / «سمّ نفسك سعد»         → تغيير اسم المساعد
 * الرسائل (التي تحتاج نصًا) تُترك للذكاء الاصطناعي.
 */
object CommandParser {

    private fun norm(vararg words: String): Set<String> = words.map { LocalCommands.normalize(it) }.toSet()

    // كل القوائم تُطبَّع بنفس دالة تطبيع النص (مثلًا «على» تصير «علي» و«إلى» تصير «الي»)، وإلا لا تتطابق
    private val callTriggers = norm("اتصل", "كلم", "اتصلي")
    private val whatsappWords = norm("واتساب", "واتس", "الواتساب", "بالواتساب", "بالواتس", "الواتس", "whatsapp")
    private val leadingPreps = norm("ب", "على", "ع", "الى", "ل", "مع")
    private val trailingPreps = norm("عبر", "على", "في", "من", "ب", "ع")

    fun parseCall(input: String): ActionRequest? {
        val words = LocalCommands.normalize(input).split(" ").filter { it.isNotEmpty() }
        if (words.size < 2 || words.size > 8) return null
        val idx = words.indexOfFirst { it in callTriggers }
        if (idx < 0 || idx > 2) return null

        var rest = words.drop(idx + 1)
        val wa = rest.any { it in whatsappWords }
        rest = rest.filter { it !in whatsappWords }
        while (rest.isNotEmpty() && rest.first() in leadingPreps) rest = rest.drop(1)
        while (rest.isNotEmpty() && rest.last() in trailingPreps) rest = rest.dropLast(1)
        if (rest.isEmpty()) return null

        val name = rest.joinToString(" ")
        return ActionRequest(
            type = if (wa) ActionExecutor.TYPE_WA_CALL else ActionExecutor.TYPE_CALL,
            contact = name, text = "", app = ""
        )
    }

    private val playTriggers = norm("شغل", "شغلي", "شغلني", "شغله", "شغلها", "ابحث", "دور")
    private val playNoise = norm(
        "لي", "لنا", "اغنيه", "الاغنيه", "اغنية", "فيديو", "مقطع", "اغاني", "اغنيتي", "موسيقى", "الموسيقى",
        "من", "في", "على", "عن", "ب", "يوتيوب", "اليوتيوب", "youtube", "قناه", "ال"
    )

    /** «شغل لي أغنية X» / «ابحث في يوتيوب عن X» → تشغيل/بحث في يوتيوب. */
    fun parsePlay(input: String): ActionRequest? {
        val words = LocalCommands.normalize(input).split(" ").filter { it.isNotEmpty() }
        if (words.size < 2 || words.size > 12) return null
        val idx = words.indexOfFirst { it in playTriggers }
        if (idx < 0 || idx > 1) return null
        val mentionsYoutube = words.any { it == "يوتيوب" || it == "اليوتيوب" || it == "youtube" }
        // «ابحث/دور» لا تعني تشغيلًا إلا مع يوتيوب (وإلا فهي بحث عام أو عن جهة اتصال)
        if (words[idx] == "ابحث" || words[idx] == "دور") { if (!mentionsYoutube) return null }
        val rest = words.drop(idx + 1).filter { it !in playNoise }
        val query = rest.joinToString(" ").trim()
        if (query.length < 2) return null
        return ActionRequest(type = ActionExecutor.TYPE_PLAY_MEDIA, contact = "", text = query, app = "")
    }

    private val renamePrefixes = listOf(
        "غير اسمك الى", "غير اسمك ل", "غير اسمك", "غير اسمك لي",
        "اسمك الجديد", "اسمك من الان", "اسمك صار", "سمي نفسك", "خل اسمك", "ناديك"
    ).map { LocalCommands.normalize(it) }.sortedByDescending { it.split(" ").size }

    /** يعيد الاسم الجديد للمساعد إن كان الكلام طلب تغيير اسم، وإلا null. */
    fun parseRename(input: String): String? {
        val originalWords = input.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val normWords = LocalCommands.normalize(input).split(" ").filter { it.isNotEmpty() }
        if (originalWords.size != normWords.size || normWords.size < 2 || normWords.size > 10) return null
        for (prefix in renamePrefixes) {
            val pw = prefix.split(" ")
            if (normWords.size > pw.size && normWords.take(pw.size) == pw) {
                val name = originalWords.drop(pw.size)
                    .joinToString(" ")
                    .filter { it.isLetterOrDigit() || it == ' ' }
                    .trim()
                    .take(Prefs.MAX_NAME_LENGTH)
                return name.ifEmpty { null }
            }
        }
        return null
    }
}
