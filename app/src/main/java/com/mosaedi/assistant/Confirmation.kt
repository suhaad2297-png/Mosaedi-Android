package com.mosaedi.assistant

/** يفهم جواب «نعم / لا» بعد أن يطلب المساعد تأكيد إجراء (اتصال أو رسالة). */
object Confirmation {
    enum class Answer { YES, NO, OTHER }

    // عبارات كاملة (تُطابق الجملة كلها فقط)
    private val yesPhrases = setOf(
        "نعم", "ايوه", "ايوا", "اي", "ايه", "اجل", "تمام", "اكد", "اكده", "اؤكد", "ارسل", "ارسله", "ارسلها",
        "نفذ", "نفذه", "نفذها", "موافق", "اوكي", "اوك", "ok", "okay", "yes", "صح", "طيب", "يلا", "ابشر", "اتصل"
    ).map { LocalCommands.normalize(it) }.toSet()

    private val noPhrases = setOf(
        "لا", "كلا", "الغاء", "الغي", "الغيه", "الغيها", "لا ترسل", "لا تتصل", "وقف", "توقف", "ايقاف", "اوقف",
        "no", "stop", "cancel", "ما ابي", "ما ابغى", "لا شكرا", "خلاص"
    ).map { LocalCommands.normalize(it) }.toSet()

    // كلمات أولى آمنة (لا تبدأ بها أوامر جديدة)
    private val yesFirst = setOf("نعم", "ايوه", "ايوا", "تمام", "موافق", "اكد", "اوكي", "ok", "yes")
        .map { LocalCommands.normalize(it) }.toSet()
    private val noFirst = setOf("لا", "كلا", "no")
        .map { LocalCommands.normalize(it) }.toSet()

    fun parse(input: String): Answer {
        val n = LocalCommands.normalize(input)
        if (n.isEmpty()) return Answer.OTHER
        if (n in noPhrases) return Answer.NO
        if (n in yesPhrases) return Answer.YES
        val words = n.split(" ")
        if (words.size <= 3) {
            if (words.first() in noFirst) return Answer.NO
            if (words.first() in yesFirst) return Answer.YES
        }
        return Answer.OTHER
    }
}
