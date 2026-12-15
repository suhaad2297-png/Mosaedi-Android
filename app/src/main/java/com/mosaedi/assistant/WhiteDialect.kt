package com.mosaedi.assistant

/**
 * لهجة بيضاء مفهومة لكل ردود التطبيق المنطوقة: جمل قصيرة طبيعية يفهمها
 * السوداني والسعودي والمصري، لا فصحى جامدة ولا لهجة محلية ضيقة.
 * فهم المستخدم يبقى واسعًا (سوداني/سعودي/مصري) في CommandParser؛
 * هذا الملف لصياغة الرد فقط، ويُطبَّق على أي نص قبل النطق.
 */
object WhiteDialect {

    /** عبارات جاهزة قصيرة. */
    const val WAKE_REPLY = "نعم، تفضّل"
    const val LISTENING = "أسمعك، قول طلبك"
    const val DIDNT_HEAR = "ما سمعتك زين، عيدها"
    const val DIDNT_UNDERSTAND = "ما فهمت عليك. قول طلبك بكلمات بسيطة"
    const val WORKING = "لحظة، شغّال على طلبك"
    const val SERVER_SLOW = "الرد متأخر شوية. انتظر عليّ لحظة"
    const val STUCK_RECOVERED = "علّق عندي شيء ورجعت جاهز. ناديني من جديد"
    const val CANCELLED = "تمام، لغيت الطلب"
    const val CONFIRM_SUFFIX = "أكّد لي: أيوه ولا لا؟"

    private val replacements: List<Pair<Regex, String>> = listOf(
        // فصحى جامدة → بيضاء
        Regex("لم أتمكن من") to "ما قدرت",
        Regex("تعذّر|تعذر") to "ما قدرت",
        Regex("جارٍ|جاري") to "قاعد",
        Regex("من فضلك") to "لو سمحت",
        Regex("حاول مجددًا|حاول مجددا|أعد المحاولة|اعد المحاولة") to "جرّب مرة تانية",
        Regex("حدث خطأ") to "صار عندي خطأ",
        Regex("غير متاح حاليًا|غير متاح حاليا") to "مو متاح الحين",
        Regex("حاليًا|حاليا") to "الحين",
        Regex("مجددًا|مجددا") to "مرة تانية",
        Regex("أهلًا بك|اهلا بك|مرحبًا بك|مرحبا بك") to "أهلًا فيك",
        Regex("كيف أساعدك") to "كيف أقدر أساعدك",
        Regex("تم الإلغاء") to "تمام، لغيت الطلب",
        Regex("تم بنجاح") to "تم",
        Regex("يرجى") to "لو سمحت",
        Regex("يجب أن") to "لازم",
        Regex("لا يوجد") to "ما في",
        Regex("ليس لديك|ليس لدي") to "ما عندك",
        Regex("انتظر قليلًا|انتظر قليلا") to "انتظر شوية",
        Regex("قليلًا|قليلا") to "شوية",
        Regex("أيضًا|ايضا") to "كمان",
        Regex("لذلك") to "عشان كذا",
        Regex("لأن") to "لأن",
        Regex("عبر واتساب") to "على واتساب",
        Regex("عبر البوتيم") to "على البوتيم",
        Regex("عبر الإيمو|عبر ايمو") to "على الإيمو",
        Regex("قل نعم أو لا|قل: نعم أو لا") to CONFIRM_SUFFIX,
        Regex("قول أيوه للتأكيد، أو لا للإلغاء") to CONFIRM_SUFFIX,
        Regex("هل أتصل بـ") to "أتصل بـ",
        Regex("هل أرسلها") to "أرسلها",
        Regex("ماذا تريد") to "شنو تبي",
        Regex("ما الذي تريد") to "شنو تبي",
        Regex("من تريد") to "مين تبي",
        // علامات ترقيم تربك محرك النطق
        Regex("[«»\"“”]") to "",
        Regex("…|\\.\\.\\.") to "،",
        Regex("\\s+") to " "
    )

    /** يحوّل أي رد إلى صياغة بيضاء قصيرة قبل النطق، دون تغيير الأسماء والأرقام. */
    fun polish(text: String): String {
        var out = text.trim()
        if (out.isEmpty()) return out
        for ((pattern, replacement) in replacements) {
            out = pattern.replace(out, replacement)
        }
        out = out.trim().trim('،', ',', ' ')
        // جملة واحدة قصيرة قدر الإمكان: لا نطق طويل متصل يضيع فيه السامع
        return out
    }

    /** هل النص بصياغة بيضاء مقبولة؟ (للاختبارات: لا علامات فصحى جامدة شائعة) */
    fun isWhite(text: String): Boolean {
        val bad = listOf("لم أتمكن", "تعذر", "جارٍ", "مجددًا", "حاليًا", "يرجى", "من فضلك", "أهلًا بك")
        return bad.none { text.contains(it) }
    }
}
