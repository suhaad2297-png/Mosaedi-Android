package com.mosaedi.assistant

/**
 * عزل جلسات الأوامر: كل مناداة مؤكدة أو لمس صريح جلسة مستقلة بمعرّف
 * متزايد. أي رد متأخر أو مهمة مجدولة من جلسة قديمة باطلة، وكل تنفيذ
 * يُطالب به مرة واحدة فقط داخل جلسته فلا يتكرر أمر سابق ولا يُنفَّذ مرتين.
 */
class SessionGate {
    data class Session(val id: Long, val reason: String, val startedAtMs: Long)

    private var nextId = 0L
    private var current: Session? = null
    private val claimedExecutions = HashSet<String>()

    @Synchronized
    fun begin(reason: String, nowMs: Long = System.currentTimeMillis()): Session {
        val s = Session(++nextId, reason, nowMs)
        current = s
        claimedExecutions.clear()
        return s
    }

    @Synchronized
    fun currentId(): Long = current?.id ?: 0L

    @Synchronized
    fun isCurrent(id: Long): Boolean = id != 0L && current?.id == id

    /** إنهاء الجلسة يبطل كل ردودها المتأخرة ويمسح مطالبات تنفيذها. */
    @Synchronized
    fun finish(id: Long = currentId()) {
        if (current?.id == id) current = null
        claimedExecutions.clear()
    }

    /** true مرة واحدة فقط لكل مفتاح تنفيذ داخل الجلسة الحالية. */
    @Synchronized
    fun claimExecution(id: Long, key: String): Boolean {
        if (!isCurrent(id) || key.isBlank()) return false
        return claimedExecutions.add(key)
    }
}

object CommandIsolation {
    /**
     * هل النص أمر جديد صريح يقطع حوارًا/تأكيدًا سابقًا بدل أن يُبتلع جوابًا
     * له؟ لا يكفي ذكر فعل في وسط كلام خلفي؛ يلزم نية محلية مفهومة أو أمر
     * جهاز أو تغيير اسم أو سؤال وقت، وكلها تبدأ بصيغة أمر معروفة.
     */
    fun isFreshCommand(text: String): Boolean {
        val t = text.trim()
        if (t.isBlank()) return false
        if (LocalCommands.isTimeQuestion(t)) return true
        if (LocalCommands.match(t) != null) return true
        val intent = CommandParser.parseIntent(t)
        if (intent != null && intent !is LocalIntent.Call && intent !is LocalIntent.SendMessage) return true
        if (intent is LocalIntent.Call && (intent.contact != null || intent.app != null)) return true
        if (intent is LocalIntent.SendMessage &&
            (intent.contact != null || intent.app != null || intent.text != null)) return true
        if (CommandParser.parseDevice(t) != null) return true
        if (CommandParser.parseRename(t) != null) return true
        if (CommandParser.isBarePlayRequest(t)) return true
        // صياغات أمر حرة لا يلتقطها المحلل المحلي كانت تُبتلع جوابًا
        // لتأكيد/حوار سابق فتتداخل الأوامر. فعل أمر في أول الكلام يكفي
        // لقطع السياق؛ نص الرسالة محمي أصلًا باشتراط ذكر الاسم.
        val toks = LocalCommands.normalize(t).split(" ").filter { it.isNotEmpty() }
        val starters = setOf(
            "افتح", "شغل", "اشغل", "اتصل", "دق", "رسل", "ابعث", "ابحث", "دور",
            "اقرا", "شوف", "كم", "شنو", "ايش", "وش", "متى", "كيف", "عرفني",
            "وريني", "سمعني", "كلم", "رن", "اطلب", "ذكرني", "نبهني",
            "روح", "وديني", "ادخل"
        )
        return toks.size >= 2 && toks.first() in starters

    }

    /** مفتاح منع تنفيذ مكرر داخل الجلسة الواحدة. */
    fun executionKey(action: ActionRequest, contactName: String?, contactNumber: String?): String =
        listOf(
            action.type, action.app,
            contactName.orEmpty().lowercase(),
            contactNumber.orEmpty().filter { it.isDigit() },
            action.contact.lowercase(), action.text.trim()
        ).joinToString("|")
}
