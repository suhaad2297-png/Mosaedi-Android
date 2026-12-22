package com.mosaedi.assistant

/**
 * فهم جواب التأكيد، وحالة حوار نقية قابلة للاختبار لاستكمال الناقص
 * (الشخص/التطبيق/نص الرسالة/الرقم) ثم تأكيد كامل قبل أي تنفيذ.
 *
 * قاعدة «خلاص»: لا إلغاء أعمى ولا تنفيذ أعمى. في خطوة التأكيد تُسأل
 * توضيحًا («خلاص يعني أيوه أنفّذ ولا ألغي؟»)؛ وفي خطوات الاستكمال تُسأل
 * («خلاص يعني ألغي الموضوع؟»)، وإن قالها ثانيةً بعد سؤال الإلغاء الصريح
 * عُدّت قبولًا للإلغاء لأن السياق صار واضحًا. «خلاص أرسل» قبول صريح،
 * و«خلاص لا» رفض صريح.
 */
object Confirmation {
    enum class Answer { YES, NO, OTHER }

    enum class ConfirmAnswer { YES, NO, CANCEL, AMBIGUOUS_KHALAS, UNKNOWN }

    private fun normSet(vararg phrases: String): Set<String> =
        phrases.map { LocalCommands.normalize(it) }.toSet()

    private val yesPhrases = normSet(
        "نعم", "ايوه", "ايوا", "اي", "ايه", "اجل", "تمام", "اكد", "اكده", "اؤكد", "ارسل", "ارسله", "ارسلها",
        "نفذ", "نفذه", "نفذها", "موافق", "اوكي", "اوك", "ok", "okay", "yes", "صح", "طيب", "يلا", "ابشر",
        "اتصل", "زين", "حاضر", "دق", "دق ليهو", "دق ليها", "كلمو", "كلمها", "خلاص ارسل", "خلاص نفذ",
        "خلاص تمام", "خلاص ايوه", "ايوه ارسل", "ايوه نفذ", "تمام ارسل", "تمام نفذ", "نعم ارسل"
    )
    private val cancelPhrases = normSet(
        "الغاء", "الغي", "الغيه", "الغيها", "الغي الموضوع", "انسى الموضوع", "انسى", "سيبك",
        "بلاش", "وقف", "توقف", "ايقاف", "اوقف", "ما داير", "ما عايز", "cancel", "stop"
    )
    private val noPhrases = normSet(
        "لا", "كلا", "لا ترسل", "لا تتصل", "لا تدق", "ما ترسل", "ما تدق", "ما تتصل",
        "no", "ما ابي", "ما ابغى", "لا شكرا", "ابدا", "خلاص لا", "لا لا"
    ) + cancelPhrases

    private val yesFirst = normSet("نعم", "ايوه", "ايوا", "تمام", "موافق", "اكد", "اوكي", "ok", "yes", "زين")
    private val noFirst = normSet("لا", "كلا", "no")

    fun parseDetailed(input: String): ConfirmAnswer {
        val n = LocalCommands.normalize(input)
        if (n.isEmpty()) return ConfirmAnswer.UNKNOWN
        if (n == LocalCommands.normalize("خلاص")) return ConfirmAnswer.AMBIGUOUS_KHALAS
        if (n in cancelPhrases) return ConfirmAnswer.CANCEL
        if (n in noPhrases) return ConfirmAnswer.NO
        if (n in yesPhrases) return ConfirmAnswer.YES
        val words = n.split(" ")
        if (words.size <= 3) {
            if (words.first() in noFirst) return ConfirmAnswer.NO
            if (words.first() in yesFirst) return ConfirmAnswer.YES
            if (words.first() == LocalCommands.normalize("خلاص")) {
                // «خلاص» مع كلمة تنفيذ/رفض واضحة بعدها
                val rest = words.drop(1).joinToString(" ")
                if (rest in yesPhrases || rest in normSet("ارسل", "نفذ", "دق", "تمام", "ايوه")) return ConfirmAnswer.YES
                if (rest in noPhrases || rest in normSet("لا", "الغي", "وقف")) return ConfirmAnswer.NO
            }
        }
        return ConfirmAnswer.UNKNOWN
    }

    /** توافق قديم: «خلاص» وحدها صارت OTHER (غامضة) لا NO. */
    fun parse(input: String): Answer = when (parseDetailed(input)) {
        ConfirmAnswer.YES -> Answer.YES
        ConfirmAnswer.NO, ConfirmAnswer.CANCEL -> Answer.NO
        ConfirmAnswer.AMBIGUOUS_KHALAS, ConfirmAnswer.UNKNOWN -> Answer.OTHER
    }

    private fun isDirectPhoneNumber(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        val hasLetters = s.any { it.isLetter() }
        val digits = s.count { it.isDigit() }
        return !hasLetters && digits >= 7
    }

    /**
     * نص تأكيد مختصر يقرأ الاسم والتطبيق (ونص الرسالة فقط).
     * لا يُنطق رقم الهاتف إطلاقًا إلا إذا طلب المستخدم رقمًا مباشرًا بلا جهة اتصال،
     * وعندها يُنطق رقمًا رقمًا حتى لا يقرأه محرك النطق كأرقام بمليارات.
     */
    fun promptFor(
        intent: LocalIntent,
        contactDisplay: String?,
        phone: PhoneOption? = null,
        e164: String? = null
    ): String {
        val rawWho = contactDisplay?.takeIf { it.isNotBlank() }
        val who = when {
            rawWho == null -> "الشخص ده"
            isDirectPhoneNumber(rawWho) -> "الرقم ${spokenDigits(rawWho)}"
            else -> rawWho
        }
        return when (intent) {
            is LocalIntent.Call -> {
                val app = intent.app ?: TargetApp.PHONE
                val mode = if (intent.video) "فيديو " else ""
                if (app == TargetApp.PHONE) "أتصل بـ $who؟ قل أيوه أو لا."
                else "أتصل بـ $who ${mode}عبر ${app.spokenAr}؟ قل أيوه أو لا."
            }
            is LocalIntent.SendMessage -> {
                val app = intent.app ?: TargetApp.WHATSAPP
                val where = if (app == TargetApp.SMS) "رسالة نصية" else "عبر ${app.spokenAr}"
                "أرسل لـ $who $where: «${intent.text.orEmpty()}»؟ قل أيوه أو لا."
            }
            is LocalIntent.OpenChat -> {
                val app = intent.app ?: TargetApp.WHATSAPP
                "أفتح محادثة $who عبر ${app.spokenAr}؟ قل أيوه أو لا."
            }
            else -> "أنفّذ؟ قل أيوه أو لا."
        }
    }

    /** أرقام منطوقة رقمًا رقمًا حتى تُسمع بوضوح. */
    fun spokenDigits(s: String): String {
        val names = listOf("صفر", "واحد", "اتنين", "تلاتة", "أربعة", "خمسة", "ستة", "سبعة", "تمانية", "تسعة")
        return s.map { ch ->
            when {
                ch.isDigit() -> names[ch - '0']
                ch == '+' -> "زائد"
                else -> ch.toString()
            }
        }.joinToString(" ")
    }
}

// ───────────────────────── حالة الحوار النقية ─────────────────────────

data class DialogueConfig(
    /** تطبيق اتصال افتراضي أكّده المستخدم/الإعداد؛ null = اسأل كل مرة. */
    val defaultCallApp: TargetApp? = null,
    val timeoutMillis: Long = 45_000L,
    val requireConfirmation: Boolean = true
)

enum class DialogueStep {
    NEED_CONTACT, RESOLVING_CONTACT, CHOOSE_CANDIDATE, CONFIRM_MAYBE,
    CHOOSE_NUMBER, NEED_COUNTRY, NEED_APP, NEED_TEXT, CONFIRM, FINISHED
}

enum class CancelReason { USER, LOCKED }

enum class KhalasContext { NONE, CONFIRM_OR_CANCEL, CANCEL_ONLY, TEXT_OR_CANCEL }

/** إجراء مكتمل جاهز للتنفيذ بعد التأكيد. [e164] إن حُسم الرقم دوليًا. */
data class ResolvedAction(
    val intent: LocalIntent,
    val contact: ContactChoice?,
    val phone: PhoneOption?,
    val e164: String?
)

sealed class DialogueEffect {
    /** انطق [prompt] واستمع للجواب. */
    data class Ask(val prompt: String) : DialogueEffect()
    /** على المنسق حلّ الاسم (جهات الاتصال/الأسماء المستعارة) ثم مناداة onContactResolution. */
    data class ResolveContact(val spokenName: String) : DialogueEffect()
    /** نفّذ الآن (بعد تأكيد صريح، أو نية لا تحتاج تأكيدًا كفتح تطبيق). */
    data class Execute(val action: ResolvedAction) : DialogueEffect()
    data class Cancelled(val reason: CancelReason, val prompt: String) : DialogueEffect()
    data class Expired(val prompt: String) : DialogueEffect()
}

data class DialogueState(
    val step: DialogueStep,
    val isMessage: Boolean,
    val contactName: String?,
    val app: TargetApp?,
    val text: String?,
    val contact: ContactChoice? = null,
    val phone: PhoneOption? = null,
    val e164: String? = null,
    val candidates: List<ContactResolver.ScoredContact> = emptyList(),
    val maybeCandidate: ContactResolver.ScoredContact? = null,
    val pendingRawNumber: String? = null,
    val khalasContext: KhalasContext = KhalasContext.NONE,
    val attempts: Int = 0,
    val expiresAtMillis: Long,
    val config: DialogueConfig = DialogueConfig()
) {
    fun intent(): LocalIntent =
        if (isMessage) LocalIntent.SendMessage(contact?.displayName ?: contactName, app, text)
        else LocalIntent.Call(contact?.displayName ?: contactName, app)
}

data class DialogueTransition(val state: DialogueState?, val effect: DialogueEffect) {
    val prompt: String? get() = when (val e = effect) {
        is DialogueEffect.Ask -> e.prompt
        is DialogueEffect.Cancelled -> e.prompt
        is DialogueEffect.Expired -> e.prompt
        else -> null
    }
}

/**
 * آلة حوار نقية: لا Android ولا ساعة نظام؛ المنسق يمرّر [nowMillis]،
 * ينطق الأسئلة، يحلّ جهة الاتصال عند [DialogueEffect.ResolveContact]،
 * وينفّذ عند [DialogueEffect.Execute] فقط. القفل يلغي عبر [onLock]،
 * والانتهاء بعد 45 ثانية من آخر سؤال/جواب عبر [onInput]/[tick].
 */
object ConversationDialogue {

    fun start(intent: LocalIntent, nowMillis: Long, config: DialogueConfig = DialogueConfig()): DialogueTransition {
        return when (intent) {
            is LocalIntent.Call -> advance(
                DialogueState(
                    step = DialogueStep.NEED_CONTACT, isMessage = false,
                    contactName = intent.contact,
                    app = intent.app ?: config.defaultCallApp,
                    text = null, expiresAtMillis = nowMillis + config.timeoutMillis, config = config
                ), nowMillis
            )
            is LocalIntent.SendMessage -> advance(
                DialogueState(
                    step = DialogueStep.NEED_CONTACT, isMessage = true,
                    contactName = intent.contact, app = intent.app, text = intent.text,
                    expiresAtMillis = nowMillis + config.timeoutMillis, config = config
                ), nowMillis
            )
            // فتح تطبيق/تشغيل/وقت/إشعارات: لا تأكيد ولا استكمال
            else -> DialogueTransition(
                null,
                DialogueEffect.Execute(ResolvedAction(intent, null, null, null))
            )
        }
    }

    fun onLock(state: DialogueState?): DialogueTransition =
        if (state == null || state.step == DialogueStep.FINISHED) {
            DialogueTransition(null, DialogueEffect.Cancelled(CancelReason.LOCKED, ""))
        } else {
            DialogueTransition(
                null,
                DialogueEffect.Cancelled(CancelReason.LOCKED, "لغيت الموضوع عشان الشاشة قفلت.")
            )
        }

    fun tick(state: DialogueState, nowMillis: Long): DialogueTransition =
        if (nowMillis > state.expiresAtMillis) expired() else DialogueTransition(state, DialogueEffect.Ask(promptForStep(state)))

    fun isExpired(state: DialogueState, nowMillis: Long): Boolean = nowMillis > state.expiresAtMillis

    fun onContactResolution(
        state: DialogueState,
        resolution: ContactResolver.Resolution,
        nowMillis: Long
    ): DialogueTransition {
        if (isExpired(state, nowMillis)) return expired()
        val fresh = state.copy(expiresAtMillis = nowMillis + state.config.timeoutMillis, attempts = 0)
        return when (resolution) {
            is ContactResolver.Resolution.Unique -> advance(
                fresh.copy(contact = resolution.contact, phone = resolution.contact.numbers.firstOrNull()),
                nowMillis
            )
            is ContactResolver.Resolution.MultipleNumbers -> {
                val s = fresh.copy(
                    step = DialogueStep.CHOOSE_NUMBER, contact = resolution.contact,
                    candidates = emptyList()
                )
                DialogueTransition(s, DialogueEffect.Ask(numberQuestion(resolution.contact)))
            }
            is ContactResolver.Resolution.Ambiguous -> {
                val s = fresh.copy(step = DialogueStep.CHOOSE_CANDIDATE, candidates = resolution.candidates)
                DialogueTransition(s, DialogueEffect.Ask(candidateQuestion(resolution.candidates)))
            }
            is ContactResolver.Resolution.Maybe -> {
                val s = fresh.copy(step = DialogueStep.CONFIRM_MAYBE, maybeCandidate = resolution.candidate)
                DialogueTransition(
                    s,
                    DialogueEffect.Ask("هل تقصد ${resolution.candidate.contact.displayName}؟ قول أيوه أو لا.")
                )
            }
            ContactResolver.Resolution.NotFound -> {
                val s = fresh.copy(step = DialogueStep.NEED_CONTACT, contactName = null, contact = null)
                DialogueTransition(
                    s,
                    DialogueEffect.Ask("ما لقيت الاسم ده. قول الاسم تاني، أو هجّيهو حرف حرف، أو قول الرقم.")
                )
            }
        }
    }

    fun onInput(state: DialogueState, input: String, nowMillis: Long): DialogueTransition {
        if (isExpired(state, nowMillis)) return expired()
        val raw = input.trim()
        if (raw.isEmpty()) {
            return if (state.attempts >= 1) cancelledByUser()
            else reprompt(state, nowMillis, "ما سمعتك كويس. ")
        }
        val fresh = state.copy(expiresAtMillis = nowMillis + state.config.timeoutMillis)
        val answer = Confirmation.parseDetailed(raw)

        // توضيح «خلاص» السابق
        if (state.khalasContext != KhalasContext.NONE) {
            return handleKhalasClarification(fresh, raw, answer, nowMillis)
        }
        if (answer == Confirmation.ConfirmAnswer.AMBIGUOUS_KHALAS) {
            val (ctx, q) = when (state.step) {
                DialogueStep.CONFIRM -> KhalasContext.CONFIRM_OR_CANCEL to "خلاص يعني أيوه أنفّذ، ولا ألغي؟"
                DialogueStep.NEED_TEXT -> KhalasContext.TEXT_OR_CANCEL to
                    "خلاص يعني ألغي الرسالة، ولا دي هي الرسالة الداير ترسلها؟"
                else -> KhalasContext.CANCEL_ONLY to "خلاص يعني ألغي الموضوع؟ قول أيوه للإلغاء، أو لا عشان نكمّل."
            }
            val s = fresh.copy(khalasContext = ctx)
            return DialogueTransition(s, DialogueEffect.Ask(q))
        }
        // إلغاء صريح (في خطوة النص: «وقف» وحدها قد تكون نص الرسالة، فلا تلغي)
        val explicitCancel = answer == Confirmation.ConfirmAnswer.CANCEL &&
            !(state.step == DialogueStep.NEED_TEXT &&
                LocalCommands.normalize(raw) in setOf("وقف", "توقف", "اوقف", "stop"))
        if (explicitCancel) return cancelledByUser()

        return when (state.step) {
            DialogueStep.NEED_CONTACT -> {
                val name = extractContactAnswer(raw)
                if (name.isNullOrBlank()) reprompt(fresh, nowMillis, "ما فهمت الاسم. ")
                else advance(fresh.copy(contactName = name, contact = null, phone = null, e164 = null), nowMillis)
            }
            DialogueStep.RESOLVING_CONTACT ->
                // المنسق لم يرد بعد؛ أي كلام جديد يعيد طلب الحلّ بدل التنفيذ
                DialogueTransition(fresh, DialogueEffect.ResolveContact(state.contactName.orEmpty()))
            DialogueStep.CHOOSE_CANDIDATE -> chooseCandidate(fresh, raw, nowMillis)
            DialogueStep.CONFIRM_MAYBE -> when (answer) {
                Confirmation.ConfirmAnswer.YES -> {
                    val c = state.maybeCandidate?.contact
                    if (c == null) reprompt(fresh, nowMillis, "")
                    else if (c.numbers.size > 1) {
                        val s = fresh.copy(step = DialogueStep.CHOOSE_NUMBER, contact = c, maybeCandidate = null)
                        DialogueTransition(s, DialogueEffect.Ask(numberQuestion(c)))
                    } else advance(
                        fresh.copy(contact = c, phone = c.numbers.firstOrNull(), maybeCandidate = null),
                        nowMillis
                    )
                }
                Confirmation.ConfirmAnswer.NO, Confirmation.ConfirmAnswer.CANCEL -> {
                    val s = fresh.copy(step = DialogueStep.NEED_CONTACT, contactName = null, maybeCandidate = null)
                    DialogueTransition(s, DialogueEffect.Ask("تمام. قول الاسم الصح، أو هجّيهو حرف حرف."))
                }
                else -> reprompt(fresh, nowMillis, "قول أيوه أو لا. ")
            }
            DialogueStep.CHOOSE_NUMBER -> chooseNumber(fresh, raw, nowMillis)
            DialogueStep.NEED_COUNTRY -> answerCountry(fresh, raw, nowMillis)
            DialogueStep.NEED_APP -> {
                val app = CommandParser.appFromAnswer(raw)
                val allowed = if (state.isMessage) {
                    setOf(TargetApp.WHATSAPP, TargetApp.BOTIM, TargetApp.IMO, TargetApp.SMS)
                } else {
                    setOf(TargetApp.WHATSAPP, TargetApp.BOTIM, TargetApp.IMO, TargetApp.PHONE)
                }
                if (app == null || app !in allowed) {
                    reprompt(fresh, nowMillis, "ما فهمت التطبيق. ")
                } else advance(fresh.copy(app = app), nowMillis)
            }
            DialogueStep.NEED_TEXT -> {
                if (raw.length < 1) reprompt(fresh, nowMillis, "")
                else advance(fresh.copy(text = raw), nowMillis)
            }
            DialogueStep.CONFIRM -> when (answer) {
                Confirmation.ConfirmAnswer.YES -> DialogueTransition(
                    null,
                    DialogueEffect.Execute(
                        ResolvedAction(state.intent(), state.contact, state.phone, state.e164)
                    )
                )
                Confirmation.ConfirmAnswer.NO, Confirmation.ConfirmAnswer.CANCEL -> cancelledByUser()
                else -> {
                    // جواب غير مفهوم: إعادة سؤال التأكيد كاملًا، لا تنفيذ ولا إلغاء
                    val s = fresh.copy(attempts = state.attempts + 1)
                    DialogueTransition(
                        s,
                        DialogueEffect.Ask("ما فهمت جوابك. " + confirmPrompt(state))
                    )
                }
            }
            DialogueStep.FINISHED -> DialogueTransition(null, DialogueEffect.Cancelled(CancelReason.USER, ""))
        }
    }

    // ───────────────────────── داخلي ─────────────────────────

    private fun handleKhalasClarification(
        state: DialogueState,
        raw: String,
        answer: Confirmation.ConfirmAnswer,
        nowMillis: Long
    ): DialogueTransition {
        val cleared = state.copy(khalasContext = KhalasContext.NONE)
        return when (state.khalasContext) {
            KhalasContext.CONFIRM_OR_CANCEL -> when (answer) {
                Confirmation.ConfirmAnswer.YES -> DialogueTransition(
                    null,
                    DialogueEffect.Execute(ResolvedAction(state.intent(), state.contact, state.phone, state.e164))
                )
                Confirmation.ConfirmAnswer.NO, Confirmation.ConfirmAnswer.CANCEL -> cancelledByUser()
                // «خلاص» ثانية هنا ما زالت غامضة: نعيد التوضيح ولا ننفّذ
                else -> DialogueTransition(
                    state.copy(expiresAtMillis = nowMillis + state.config.timeoutMillis),
                    DialogueEffect.Ask("خلاص يعني أيوه أنفّذ، ولا ألغي؟ قول أيوه أو لا.")
                )
            }
            KhalasContext.CANCEL_ONLY -> when (answer) {
                // بعد سؤال «ألغي الموضوع؟» صار السياق واضحًا: أيوه/خلاص = إلغاء
                Confirmation.ConfirmAnswer.YES, Confirmation.ConfirmAnswer.AMBIGUOUS_KHALAS,
                Confirmation.ConfirmAnswer.CANCEL -> cancelledByUser()
                Confirmation.ConfirmAnswer.NO ->
                    DialogueTransition(cleared, DialogueEffect.Ask(promptForStep(cleared)))
                else -> DialogueTransition(
                    state, DialogueEffect.Ask("ألغي الموضوع؟ قول أيوه للإلغاء، أو لا عشان نكمّل.")
                )
            }
            KhalasContext.TEXT_OR_CANCEL -> {
                val n = LocalCommands.normalize(raw)
                when {
                    n.contains(LocalCommands.normalize("دي هي الرسالة")) ||
                        n.contains(LocalCommands.normalize("هي الرسالة")) ||
                        n == LocalCommands.normalize("الرسالة") ->
                        advance(cleared.copy(text = "خلاص"), nowMillis)
                    answer == Confirmation.ConfirmAnswer.YES ||
                        answer == Confirmation.ConfirmAnswer.CANCEL -> cancelledByUser()
                    answer == Confirmation.ConfirmAnswer.NO ->
                        DialogueTransition(cleared, DialogueEffect.Ask(promptForStep(cleared)))
                    else -> DialogueTransition(
                        state,
                        DialogueEffect.Ask("ألغي الرسالة، ولا «خلاص» دي هي الرسالة؟")
                    )
                }
            }
            KhalasContext.NONE -> reprompt(state, nowMillis, "")
        }
    }

    /** الخطوة التالية بحسب الناقص: شخص ← حلّ الاسم/الرقم ← تطبيق ← نص ← تأكيد. */
    private fun advance(state: DialogueState, nowMillis: Long): DialogueTransition {
        val s = state.copy(expiresAtMillis = nowMillis + state.config.timeoutMillis, khalasContext = KhalasContext.NONE)
        if (s.contactName.isNullOrBlank() && s.contact == null) {
            val q = if (s.isMessage) "أرسل لي منو؟" else "أدق لي منو؟"
            return DialogueTransition(s.copy(step = DialogueStep.NEED_CONTACT), DialogueEffect.Ask(q))
        }
        if (s.contact == null && s.e164 == null && s.phone == null) {
            val name = s.contactName.orEmpty()
            val asNumber = ContactResolver.parseSpokenPhoneNumber(name)
            if (asNumber != null) {
                return when (val cls = ContactResolver.classifyNumber(asNumber)) {
                    is ContactResolver.PhoneClassification.E164 -> advance(
                        s.copy(e164 = cls.number, phone = PhoneOption(cls.number)), nowMillis
                    )
                    is ContactResolver.PhoneClassification.NeedsCountry -> {
                        val st = s.copy(step = DialogueStep.NEED_COUNTRY, pendingRawNumber = cls.rawDigits)
                        DialogueTransition(st, DialogueEffect.Ask(countryQuestion(cls)))
                    }
                    is ContactResolver.PhoneClassification.Invalid -> {
                        val st = s.copy(step = DialogueStep.NEED_CONTACT, contactName = null)
                        DialogueTransition(st, DialogueEffect.Ask("الرقم ده ما واضح. قول الرقم كامل بمفتاح الدولة، أو قول الاسم."))
                    }
                }
            }
            return DialogueTransition(
                s.copy(step = DialogueStep.RESOLVING_CONTACT),
                DialogueEffect.ResolveContact(name)
            )
        }
        if (s.app == null) {
            val q = if (s.isMessage) {
                "أرسلها واتس ولا بوتيم ولا إيمو ولا رسالة نصية؟"
            } else {
                "أدق ليهو واتس ولا بوتيم ولا إيمو ولا مكالمة عادية؟"
            }
            return DialogueTransition(s.copy(step = DialogueStep.NEED_APP), DialogueEffect.Ask(q))
        }
        // تطبيقات المراسلة تحتاج رقمًا دوليًا: رقم محلي بلا مفتاح = سؤال دولة، لا افتراض
        if (s.app in setOf(TargetApp.WHATSAPP, TargetApp.BOTIM, TargetApp.IMO) &&
            s.e164 == null && s.phone != null
        ) {
            when (val cls = ContactResolver.classifyNumber(s.phone.number)) {
                is ContactResolver.PhoneClassification.E164 ->
                    return advance(s.copy(e164 = cls.number), nowMillis)
                is ContactResolver.PhoneClassification.NeedsCountry -> {
                    val st = s.copy(step = DialogueStep.NEED_COUNTRY, pendingRawNumber = cls.rawDigits)
                    return DialogueTransition(st, DialogueEffect.Ask(countryQuestion(cls)))
                }
                is ContactResolver.PhoneClassification.Invalid -> Unit
            }
        }
        if (s.isMessage && s.text.isNullOrBlank()) {
            return DialogueTransition(
                s.copy(step = DialogueStep.NEED_TEXT),
                DialogueEffect.Ask("شنو الرسالة الداير ترسلها؟")
            )
        }
        if (!s.config.requireConfirmation) {
            return DialogueTransition(
                null,
                DialogueEffect.Execute(ResolvedAction(s.intent(), s.contact, s.phone, s.e164))
            )
        }
        val confirmState = s.copy(step = DialogueStep.CONFIRM)
        return DialogueTransition(confirmState, DialogueEffect.Ask(confirmPrompt(confirmState)))
    }

    private fun confirmPrompt(state: DialogueState): String = Confirmation.promptFor(
        intent = state.intent(),
        contactDisplay = state.contact?.displayName ?: state.contactName,
        phone = state.phone,
        e164 = state.e164
    )

    private fun promptForStep(state: DialogueState): String = when (state.step) {
        DialogueStep.NEED_CONTACT -> if (state.isMessage) "أرسل لي منو؟" else "أدق لي منو؟"
        DialogueStep.NEED_APP ->
            if (state.isMessage) "أرسلها واتس ولا بوتيم ولا إيمو ولا رسالة نصية؟"
            else "أدق ليهو واتس ولا بوتيم ولا إيمو ولا مكالمة عادية؟"
        DialogueStep.NEED_TEXT -> "شنو الرسالة الداير ترسلها؟"
        DialogueStep.CHOOSE_CANDIDATE -> candidateQuestion(state.candidates)
        DialogueStep.CHOOSE_NUMBER -> state.contact?.let { numberQuestion(it) } ?: "ياتو رقم؟"
        DialogueStep.CONFIRM_MAYBE ->
            "هل تقصد ${state.maybeCandidate?.contact?.displayName.orEmpty()}؟ قول أيوه أو لا."
        DialogueStep.NEED_COUNTRY ->
            "الرقم ده من ياتو دولة؟ قول السودان أو السعودية أو مصر، أو قول الرقم كامل بالمفتاح."
        DialogueStep.CONFIRM -> confirmPrompt(state)
        DialogueStep.RESOLVING_CONTACT -> "لحظة، بدوّر على الاسم."
        DialogueStep.FINISHED -> ""
    }

    private fun reprompt(state: DialogueState, nowMillis: Long, prefix: String): DialogueTransition {
        val s = state.copy(
            attempts = state.attempts + 1,
            expiresAtMillis = nowMillis + state.config.timeoutMillis
        )
        return DialogueTransition(s, DialogueEffect.Ask(prefix + promptForStep(s)))
    }

    private fun cancelledByUser(): DialogueTransition =
        DialogueTransition(null, DialogueEffect.Cancelled(CancelReason.USER, "تمام، لغيت الموضوع."))

    private fun expired(): DialogueTransition =
        DialogueTransition(null, DialogueEffect.Expired("انتهى الوقت، لغيت الموضوع. قول الأمر من جديد."))

    private fun extractContactAnswer(raw: String): String? {
        // التهجئة تبقى كما نُطقت؛ حسم صيغة واحدة مبكرًا كان يضيّع Jennifer
        if (ContactResolver.parseSpelledNameVariants(raw).isNotEmpty()) return raw.trim()
        ContactResolver.parseSpokenPhoneNumber(raw)?.let { return it }
        return when (val intent = CommandParser.parseIntent(raw)) {
            is LocalIntent.Call -> intent.contact
            is LocalIntent.SendMessage -> intent.contact
            is LocalIntent.OpenChat -> intent.contact
            else -> {
                val cleaned = raw.trim().trim('؟', '?', '،', ',')
                val words = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() && !ContactResolver.isAssistantWord(it) }
                // جملة طويلة ليست اسمًا (كلام خلفية أو أمر آخر)
                if (words.isEmpty() || words.size > 5) null else words.joinToString(" ")
            }
        }
    }

    private val ordinals = mapOf(
        "الاول" to 0, "الأول" to 0, "واحد" to 0, "1" to 0,
        "الثاني" to 1, "التاني" to 1, "اتنين" to 1, "اثنين" to 1, "2" to 1,
        "الثالث" to 2, "التالت" to 2, "تلاته" to 2, "ثلاثه" to 2, "3" to 2,
        "الرابع" to 3, "اربعه" to 3, "4" to 3
    ).mapKeys { LocalCommands.normalize(it.key) }

    private fun ordinalOf(raw: String): Int? {
        val words = LocalCommands.normalize(raw).split(" ")
        return words.firstNotNullOfOrNull { ordinals[it] }
    }

    private fun candidateQuestion(candidates: List<ContactResolver.ScoredContact>): String {
        val names = listOf("الأول", "الثاني", "الثالث", "الرابع")
        val list = candidates.mapIndexed { i, c -> "${names.getOrElse(i) { "" }} ${c.contact.displayName}" }
            .joinToString("، ")
        return "لقيت أكتر من واحد: $list. داير ياتو واحد؟"
    }

    private fun chooseCandidate(state: DialogueState, raw: String, nowMillis: Long): DialogueTransition {
        val idx = ordinalOf(raw)
        val chosen = when {
            idx != null -> state.candidates.getOrNull(idx)
            else -> {
                val scored = state.candidates
                    .map { it to ContactResolver.matchScore(it.contact.displayName, raw) }
                    .sortedByDescending { it.second }
                if (scored.isNotEmpty() && scored.first().second >= 70 &&
                    (scored.size == 1 || scored.first().second - scored[1].second > 10)
                ) scored.first().first else null
            }
        } ?: return reprompt(state, nowMillis, "ما عرفت ياتو واحد. ")
        val c = chosen.contact
        return if (c.numbers.size > 1) {
            val s = state.copy(step = DialogueStep.CHOOSE_NUMBER, contact = c, candidates = emptyList())
            DialogueTransition(s, DialogueEffect.Ask(numberQuestion(c)))
        } else {
            advance(state.copy(contact = c, phone = c.numbers.firstOrNull(), candidates = emptyList()), nowMillis)
        }
    }

    private fun numberQuestion(contact: ContactChoice): String {
        val names = listOf("الأول", "الثاني", "الثالث", "الرابع")
        val list = contact.numbers.mapIndexed { i, p ->
            val label = if (p.label.isNotBlank()) " ${p.label}" else ""
            "${names.getOrElse(i) { "" }}$label آخرو ${Confirmation.spokenDigits(p.lastDigits)}"
        }.joinToString("، ")
        return "${contact.displayName} عندو أكتر من رقم: $list. أدق على ياتو رقم؟"
    }

    private fun chooseNumber(state: DialogueState, raw: String, nowMillis: Long): DialogueTransition {
        val contact = state.contact ?: return reprompt(state, nowMillis, "")
        val idx = ordinalOf(raw)
        val digits = raw.filter { it.isDigit() }
        val chosen = when {
            idx != null -> contact.numbers.getOrNull(idx)
            digits.length >= 3 -> contact.numbers.firstOrNull { it.lastDigits.endsWith(digits.takeLast(4)) }
            else -> contact.numbers.firstOrNull {
                it.label.isNotBlank() && LocalCommands.normalize(raw).contains(LocalCommands.normalize(it.label))
            }
        } ?: return reprompt(state, nowMillis, "ما عرفت ياتو رقم. ")
        // رقم محفوظ بلا مفتاح دولة لتطبيق يحتاج دوليًا: اسأل عن الدولة ولا تفترض
        val needsIntl = state.app in setOf(TargetApp.WHATSAPP, TargetApp.BOTIM, TargetApp.IMO)
        if (needsIntl) {
            when (val cls = ContactResolver.classifyNumber(chosen.number)) {
                is ContactResolver.PhoneClassification.E164 ->
                    return advance(state.copy(phone = chosen, e164 = cls.number), nowMillis)
                is ContactResolver.PhoneClassification.NeedsCountry -> {
                    val s = state.copy(
                        step = DialogueStep.NEED_COUNTRY, phone = chosen, pendingRawNumber = cls.rawDigits
                    )
                    return DialogueTransition(s, DialogueEffect.Ask(countryQuestion(cls)))
                }
                is ContactResolver.PhoneClassification.Invalid -> Unit
            }
        }
        return advance(state.copy(phone = chosen), nowMillis)
    }

    private fun countryQuestion(cls: ContactResolver.PhoneClassification.NeedsCountry): String {
        val adjective = mapOf("SD" to "سوداني", "SA" to "سعودي", "EG" to "مصري")
        val hint = cls.hintIso?.let { iso -> adjective[iso]?.let { " الرقم شكلو $it؟" } } ?: ""
        return "الرقم ده ناقص مفتاح الدولة.$hint قول الدولة: السودان ولا السعودية ولا مصر؟ أو قول الرقم كامل بالمفتاح."
    }

    private fun answerCountry(state: DialogueState, raw: String, nowMillis: Long): DialogueTransition {
        // رقم كامل جديد بدل اسم الدولة
        ContactResolver.parseSpokenPhoneNumber(raw)?.let { num ->
            val cls = ContactResolver.classifyNumber(num)
            if (cls is ContactResolver.PhoneClassification.E164) {
                return advance(
                    state.copy(e164 = cls.number, phone = PhoneOption(cls.number), pendingRawNumber = null),
                    nowMillis
                )
            }
        }
        val iso = ContactResolver.parseCountryAnswer(raw)
            ?: return reprompt(state, nowMillis, "ما عرفت الدولة. ")
        val rawDigits = state.pendingRawNumber ?: state.phone?.number?.filter { it.isDigit() }
            ?: return reprompt(state, nowMillis, "")
        val applied = ContactResolver.applyCountry(rawDigits, iso)
            ?: return reprompt(state, nowMillis, "الرقم ما ركب مع الدولة دي. ")
        return advance(
            state.copy(e164 = applied.number, pendingRawNumber = null),
            nowMillis
        )
    }
}
