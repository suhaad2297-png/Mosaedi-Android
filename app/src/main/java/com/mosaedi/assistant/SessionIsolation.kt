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
            "روح", "وديني", "ادخل", "اديني", "داير", "دايرني", "عايز", "عايزني"
        )
        return toks.size >= 2 && toks.first() in starters

    }

    private val shortReplyWords = setOf(
        "ايوه", "ايوا", "نعم", "ايه", "اي", "لا", "كلا", "تمام", "طيب", "موافق",
        "زين", "حاضر", "ابشر", "ارسل", "اتصل", "نفذ", "اكد", "الغي", "الغاء",
        "وقف", "بس", "خلاص", "شكرا", "تسلم", "ok", "yes", "no", "stop"
    )

    /**
     * هل النص الملتقط صدى لصوت المساعد الأخير؟
     * لا يعتبر الردود القصيرة مثل «أيوه» أو «لا» صدى حتى لو وردت في سؤال التأكيد.
     */
    fun isEchoOfLastSpoken(transcript: String, lastSpoken: String): Boolean {
        val t = LocalCommands.normalize(transcript)
        val s = LocalCommands.normalize(lastSpoken)
        if (t.isEmpty() || s.isEmpty()) return false
        val tWords = t.split(" ").filter { it.isNotEmpty() }
        if (tWords.size <= 2 && tWords.all { it in shortReplyWords }) return false
        if (tWords.size >= 3 && s.contains(t)) return true
        if (t.length >= 12 && s.contains(t)) return true
        if (tWords.size < 3) return false
        val sSet = s.split(" ").filter { it.length >= 2 }.toSet()
        val meaningful = tWords.filter { it.length >= 2 }
        if (meaningful.size < 3) return false
        val overlap = meaningful.count { tw ->
            tw in sSet || (tw.length >= 4 && sSet.any { sw -> sw.length >= 4 && editClose(tw, sw) })
        }
        return overlap.toDouble() / meaningful.size >= 0.6
    }

    private fun editClose(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0; var j = 0; var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++ } else {
                if (++edits > 1) return false
                if (a.length > b.length) i++ else if (b.length > a.length) j++ else { i++; j++ }
            }
        }
        if (i < a.length || j < b.length) edits++
        return edits <= 1
    }

    private val aiCommandOrQuestionCues = listOf(
        "اتصل", "دق", "كلم", "رسل", "ارسل", "ابعت", "ودي", "افتح", "شغل", "اشغل",
        "ابحث", "دور", "اقرا", "قول", "قل", "اكتب", "اضغط", "مرر", "اديني", "وديني",
        "كم", "كام", "وش", "ايش", "شنو", "متى", "متين", "كيف", "ما", "منو", "من",
        "ليه", "ليش", "وين", "اين", "هل", "اشرح", "عرفني", "اخبرني", "علمني", "ذكرني"
    ).map { LocalCommands.normalize(it) }.toSet()

    private val explicitDismissNothingPhrases = listOf(
        "خلاص ما ابغى شي", "خلاص ما ابغى شيء", "ما ابغى شي", "ما ابغى شيء", "ما ابغي شي",
        "خلاص ما ابي شي", "خلاص ما ابي شيء", "ما ابي شي", "ما ابي شيء",
        "خلاص ما ابا شي", "ما ابا شي", "ما ابا شيء",
        "خلاص ما عايز شي", "ما عايز شي", "ما عايز حاجه", "مش عايز حاجه", "مش عايز شي",
        "خلاص ما داير شي", "ما داير شي", "ما داير حاجه", "ما داير اشي",
        "خلاص بدون شي", "بدون شي", "لا شكرا ما ابغى شي", "لا شكرا ما ابي شي",
        "لا شكرا ما عايز حاجه", "لا شكرا ما داير حاجه", "لا شكرا خلاص",
        "خلاص شكرا ما ابغى", "خلاص شكرا ما ابي", "ما ابغى", "ما ابي", "ما ابا",
        "ما في داعي", "مافي داعي", "ما يحتاج شي", "ما يحتاج", "مايحتاج",
        "مو لازم شي", "مو لازم", "مش لازم", "خلاص ما في شي", "ما في شي", "مافي شي",
        "انصرف", "كفايه", "بس خلاص", "خلاص بس", "لا شكرا", "لا شكرا لك",
        "خلاص شكرا", "شكرا خلاص"
    ).map { LocalCommands.normalize(it) }.toSet()

    private val courtesyOnlyPhrases = listOf(
        "شكرا", "شكرا لك", "شكرا جزيلا", "الف شكر", "مشكور", "مشكوره",
        "تسلم", "تسلمي", "الله يسلمك", "يعطيك العافيه", "الله يعافيك",
        "تمام", "تمام شكرا", "زين شكرا", "طيب شكرا", "اوكي شكرا", "جزاك الله خير"
    ).map { LocalCommands.normalize(it) }.toSet()

    private val repeatPhrases = listOf(
        "كرر", "كرري", "عيد", "عيدي", "عيد الكلام", "عيدي الكلام",
        "عيد اللي قلته", "عيد اللي قلتيه", "كرر اللي قلته", "كرري اللي قلتيه",
        "شنو قلت", "شنو قلتي", "ايش قلت", "ايش قلتي", "وش قلت", "وش قلتي",
        "ما سمعت عيد", "مرة ثانية", "مره ثانيه", "تاني"
    ).map { LocalCommands.normalize(it) }.toSet()

    private val healthCheckPhrases = listOf(
        "هل كل شي يعمل", "هل كل شيء يعمل", "كل شي شغال", "كل شيء شغال",
        "تشخيص", "حالتك", "وش حالتك", "ايش حالتك", "شنو حالتك", "فحص المساعد"
    ).map { LocalCommands.normalize(it) }.toSet()

    /** يميز «خلاص ما أبغى شي» وأخواتها في اللهجات السعودية/السودانية/المصرية/البيضاء. */
    fun isExplicitDismissNothing(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        if (n.isEmpty()) return false
        if (n in explicitDismissNothingPhrases) return true
        // تغطية تراكيب طبيعية مثل «خلاص ما عايز حاجة الحين» بعد تجريد الاسم
        val trimmed = n
            .removeSuffix(" الحين").removeSuffix(" هسي").removeSuffix(" دلوقتي")
            .trim()
        if (trimmed in explicitDismissNothingPhrases) return true
        val withoutKhalas = trimmed.removePrefix("خلاص ").trim()
        return withoutKhalas != trimmed && withoutKhalas in explicitDismissNothingPhrases
    }

    /** يميز عبارات المجاملة القصيرة («شكرًا» / «تمام») التي لا تلغي حوارًا قائمًا وحدها. */
    fun isCourtesyOnly(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        return n.isNotEmpty() && n in courtesyOnlyPhrases
    }

    /** طلب ترحيب/إعادة آخر رد منطوق. */
    fun isRepeatRequest(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        return n.isNotEmpty() && n in repeatPhrases
    }

    /** سؤال فحص الحالة الصوتي للمستخدم الكفيف. */
    fun isHealthCheckQuestion(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        return n.isNotEmpty() && n in healthCheckPhrases
    }

    /**
     * يمنع إرسال الكلام الخلفي الطويل غير المفهوم (> 12 كلمة بلا فعل أمر أو سؤال)
     * إلى الذكاء الاصطناعي حتى لا يرد «عذرًا لا أستطيع المساعدة».
     */
    fun shouldSkipAi(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        if (n.isEmpty() || n.replace(" ", "").length < 2) return true
        val words = n.split(" ").filter { it.isNotEmpty() }
        if (words.size > 12 && words.none { it in aiCommandOrQuestionCues }) return true
        return false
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
