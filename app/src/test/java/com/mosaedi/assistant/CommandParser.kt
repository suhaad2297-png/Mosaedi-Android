package com.mosaedi.assistant

/**
 * محلّل محلي دون إنترنت لعبارات المستخدم السودانية وبدائل سعودية/مصرية معقولة:
 *  - «دق لي على فلان» / «دق ليهو» / «اضرب لي» / «كلّم فلان»        → اتصال
 *  - «هسي الساعة كم؟»                                              → الوقت
 *  - «افتح لي البوتيم/الواتس/الإيمو/يوتيوب»                        → فتح تطبيق
 *  - «رسل/ودّي رسالة لفلان واتس/بوتيم/إيمو»                        → رسالة
 *  - «شغّل سورة الكهف/أغنية…»                                      → يوتيوب
 *  - «منو رسل لي؟ / شنو الجديد؟»                                   → الإشعارات
 *
 * النية صريحة التطبيق ([LocalIntent]): ذكرُ BOTIM مثلًا لا يتحول أبدًا إلى
 * WhatsApp. الحقول الناقصة تبقى null ليستكملها الحوار بسؤال واحد.
 */
object CommandParser {

    private fun norm(vararg words: String): Set<String> = words.map { LocalCommands.normalize(it) }.toSet()
    private fun n1(word: String): String = LocalCommands.normalize(word)

    private data class Tok(val original: String, val norm: String)

    private fun tokenize(input: String): List<Tok> =
        input.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .map { Tok(it, LocalCommands.normalize(it).replace(" ", "")) }
            .filter { it.norm.isNotEmpty() }

    // ───────────── اسم المساعد داخل الكلام ─────────────

    /** هل هذه الكلمة (مطبّعة) هي اسم المساعد أو صيغة قريبة («مساعد»، «المساعد»)؟ */
    private fun isNameTok(normTok: String, assistantName: String): Boolean {
        if (normTok.isEmpty()) return false
        val nameN = n1(assistantName).replace(" ", "")
        if (nameN.isEmpty()) return false
        val t = if (normTok.length > 3 && normTok.startsWith("ال")) normTok.substring(2) else normTok
        if (t == nameN) return true
        // «مساعدي» ↔ «مساعد»: حذف ياء/هاء/تاء النسبة الأخيرة
        val core = if (nameN.length > 3 && (nameN.last() == 'ي' || nameN.last() == 'ه' || nameN.last() == 'ة')) nameN.dropLast(1) else nameN
        if (t == core || t == core + "ي" || t == core + "ه") return true
        return WakeVerify.matchesName(normTok, assistantName).accepted
    }

    /** هل يبدأ الكلام باسم المساعد (مع «يا» اختيارية)؟ */
    fun startsWithAssistantName(text: String, assistantName: String): Boolean =
        stripAssistantName(text, assistantName) != text.trim()

    /**
     * يحذف نداء المساعد من أول الكلام أو آخره («يا مساعدي كم الساعة»،
     * «اتصل برؤى يا مساعد»). لولا ذلك دخلت كلمة «مساعد» في اسم جهة الاتصال
     * أو نص البحث فيُبحث عن شخص اسمه «مساعد».
     */
    fun stripAssistantName(text: String, assistantName: String): String {
        var toks = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (toks.isEmpty()) return ""
        fun nrm(t: String) = LocalCommands.normalize(t).replace(" ", "")
        // أول الكلام: ["يا"] + الاسم
        var changed = true
        while (changed && toks.isNotEmpty()) {
            changed = false
            val a = nrm(toks[0])
            if (a == "يا" && toks.size >= 2 && isNameTok(nrm(toks[1]), assistantName)) {
                toks = toks.drop(2); changed = true
            } else if (a.startsWith("يا") && a.length > 4 && isNameTok(a.substring(2), assistantName)) {
                toks = toks.drop(1); changed = true
            } else if (isNameTok(a, assistantName)) {
                toks = toks.drop(1); changed = true
            }
        }
        // آخر الكلام
        if (toks.size >= 2) {
            val last = nrm(toks.last())
            val prev = nrm(toks[toks.size - 2])
            if (isNameTok(last, assistantName)) {
                toks = if (prev == "يا" && toks.size >= 3) toks.dropLast(2) else toks.dropLast(1)
            }
        }
        return toks.joinToString(" ")
    }

    // ───────────── أوامر متتالية في جملة واحدة ─────────────

    private val SEQ_CONNECTORS: List<List<String>> = listOf(
        listOf("و", "بعد", "ذلك"), listOf("و", "بعد", "كده"), listOf("و", "بعد", "كدا"),
        listOf("و", "بعدها"), listOf("و", "بعدين"), listOf("و", "بعد", "هيك"),
        listOf("وبعد", "ذلك"), listOf("وبعد", "كده"), listOf("وبعد", "كدا"), listOf("وبعد", "هيك"),
        listOf("بعد", "ذلك"), listOf("بعد", "كده"), listOf("بعد", "كدا"), listOf("بعد", "هيك"),
        listOf("وبعدها"), listOf("بعدها"), listOf("وبعدين"), listOf("بعدين"), listOf("ثم"), listOf("وثم")
    ).map { c -> c.map { n1(it).replace(" ", "") } }

    /**
     * يقسم «اتصل على رؤى بالواتس وبعدها كم الساعة» إلى أمرين يُنفَّذان بالترتيب.
     * لا يقسم إلا عند رابط تسلسل صريح (وبعدها/بعدين/ثم…) وبعده أمر مفهوم
     * فعلًا، حتى لا يُقطع نص رسالة أو اسم أغنية عشوائيًا.
     */
    fun splitCompound(text: String): List<String> {
        val toks = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (toks.size < 3) return listOf(text.trim())
        val norms = toks.map { LocalCommands.normalize(it).replace(" ", "") }
        val parts = ArrayList<String>()
        var start = 0
        var i = 1
        while (i < toks.size) {
            val conn = SEQ_CONNECTORS.firstOrNull { c ->
                i + c.size <= toks.size && c.indices.all { norms[i + it] == c[it] }
            }
            if (conn != null && i > start) {
                val rest = toks.drop(i + conn.size).joinToString(" ")
                if (rest.isNotBlank() && CommandIsolation.isFreshCommand(rest)) {
                    parts.add(toks.subList(start, i).joinToString(" "))
                    start = i + conn.size
                    i = start + 1
                    continue
                }
            }
            i++
        }
        parts.add(toks.subList(start, toks.size).joinToString(" "))
        return parts.filter { it.isNotBlank() }.ifEmpty { listOf(text.trim()) }
    }

    /**
     * تصحيح أخطاء تعرف صوتي متوقعة في طلب تشغيل، وحذف ذيل تعليمة
     * «تخطي الإعلان» من نص البحث (هي تعليمة لنا لا جزء من اسم الأغنية).
     * أمثلة من اختبار حقيقي: «برج الحوت العمر دياب وسويت خطي للإعلان»
     * تصبح «برج الحوت عمرو دياب».
     */
    fun correctMediaQuery(raw: String): String {
        val words = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableList()
        if (words.isEmpty()) return ""
        fun n(w: String) = LocalCommands.normalize(w)
        // حذف ذيل تخطي الإعلان أينما ظهر (تعليمة لنا لا اسم أغنية)
        val skipHeads = norm("تخطي", "خطي", "سكيب")
        val skipSeconds = norm("الإعلان", "الاعلان", "للإعلان", "للاعلان", "إعلان", "اعلان")
        var i = 0
        while (i < words.size) {
            if (n(words[i]) in skipHeads && i + 1 < words.size && n(words[i + 1]) in skipSeconds) {
                var from = i
                // احذف «وسوي/وسويت» السابقة إن وجدت
                if (from > 0 && n(words[from - 1]) in norm("وسوي", "وسويت", "وسوّي", "سوّي", "سوي")) from--
                repeat(words.size - from) { words.removeAt(from) }
                break
            }
            i++
        }
        // أسماء يخطئها التعرف: «العمر/عمر دياب» ← «عمرو دياب»
        for (j in 0 until words.size - 1) {
            if (n(words[j]) in norm("العمر", "عمر") && n(words[j + 1]) == n1("دياب")) {
                words[j] = "عمرو"
            }
            if (n(words[j]) == n1("عمرو") && n(words[j + 1]) == n1("ذياب")) {
                words[j + 1] = "دياب"
            }
        }
        return words.joinToString(" ").trim()
    }

    /** «شغل الأغنية» وحده دون اسم: إشارة لطلب سابق أو سؤال قصير، لا بحث فارغ. */
    fun isBarePlayRequest(input: String): Boolean {
        val toks = dropLeadingFillers(tokenize(input))
        if (toks.isEmpty() || toks.size > 4) return false
        if (toks.first().norm !in playTriggers) return false
        val rest = toks.drop(1).filter { it.norm !in meWords && it.norm !in preps }
        if (rest.isEmpty()) return true
        return rest.all {
            it.norm in norm("أغنية", "الأغنية", "اغنية", "الاغنية", "المقطع", "مقطع", "الفيديو", "فيديو", "السورة", "سورة")
        }
    }

    // ───────────────────────── معجم التطبيقات ─────────────────────────

    private val appWords: Map<String, TargetApp> = buildMap {
        fun add(app: TargetApp, vararg words: String) = words.forEach { put(n1(it), app) }
        add(TargetApp.WHATSAPP, "واتساب", "واتس", "الواتساب", "الواتس", "بالواتساب", "بالواتس",
            "للواتس", "للواتساب", "whatsapp", "واتسابا")
        add(TargetApp.BOTIM, "بوتيم", "البوتيم", "بوتم", "بالبوتيم", "للبوتيم", "botim")
        add(TargetApp.IMO, "ايمو", "الإيمو", "الايمو", "آيمو", "بالايمو", "للايمو", "imo")
        add(TargetApp.YOUTUBE, "يوتيوب", "اليوتيوب", "باليوتيوب", "youtube")
        add(TargetApp.PHONE, "تلفون", "التلفون", "هاتف", "الهاتف", "جوال", "الجوال",
            "موبايل", "الموبايل", "بالتلفون", "بالجوال")
        add(TargetApp.SMS, "نصية", "نصيه", "sms")
    }

    /** يجد التطبيق المذكور في منطقة الرموز؛ أكثر من تطبيق مختلف = null (يسأل الحوار). */
    private fun findApp(toks: List<Tok>): Pair<TargetApp?, Set<Int>> {
        val found = LinkedHashMap<TargetApp, MutableSet<Int>>()
        toks.forEachIndexed { i, t ->
            appWords[t.norm]?.let { found.getOrPut(it) { mutableSetOf() }.add(i) }
            // «رسالة نصية» / «مكالمة عادية» عبارتان
            if (i + 1 < toks.size) {
                val pair = t.norm + " " + toks[i + 1].norm
                when (pair) {
                    n1("رسالة") + " " + n1("نصية") -> found.getOrPut(TargetApp.SMS) { mutableSetOf() }.addAll(listOf(i, i + 1))
                    n1("مكالمة") + " " + n1("عادية") -> found.getOrPut(TargetApp.PHONE) { mutableSetOf() }.addAll(listOf(i, i + 1))
                }
            }
        }
        if (found.isEmpty()) return null to emptySet()
        if (found.size > 1) return null to found.values.flatten().toSet()
        val e = found.entries.first()
        return e.key to e.value
    }

    fun appFromAnswer(input: String): TargetApp? {
        val toks = tokenize(input)
        val (app, _) = findApp(toks)
        if (app != null) return app
        val n = LocalCommands.normalize(input)
        return when {
            n.contains(n1("واتس")) -> TargetApp.WHATSAPP
            n.contains(n1("بوتيم")) || n.contains("botim") -> TargetApp.BOTIM
            n.contains(n1("ايمو")) || n.contains("imo") -> TargetApp.IMO
            n.contains(n1("عادية")) || n.contains(n1("تلفون")) || n.contains(n1("جوال")) -> TargetApp.PHONE
            n.contains(n1("نصية")) -> TargetApp.SMS
            else -> null
        }
    }

    // ───────────────────────── مفردات الأوامر ─────────────────────────

    private val fillers = norm("يا", "ممكن", "لو", "سمحت", "من", "فضلك", "عايز", "عاوز",
        "داير", "دايره", "ابي", "ابغى", "ابغي", "اريد", "بسرعة", "هسي", "دلوقتي", "الحين", "الان")
    private val pronouns = norm("ليهو", "ليها", "ليه", "لها", "له", "ليهم", "ليهن", "هو", "هي")
    private val meWords = norm("لي", "ليا", "لينا", "لنا")
    private val preps = norm("على", "علي", "ع", "الى", "الي", "ل", "ب", "مع", "عبر", "في", "من", "خلال", "عن")

    private val callTriggers = norm(
        "دق", "ادق", "اضرب", "اتصل", "اتصلي", "كلم", "اكلم", "كلّم", "رن", "اتكلم", "خابر", "خابري"
    )
    private val messageTriggers = norm(
        "رسل", "ارسل", "أرسل", "ودي", "ودّي", "ابعت", "ابعث", "ابعتلي", "رسلي", "ارسلي"
    )
    private val openTriggers = norm("افتح", "فتح", "وديني", "ادخل", "روح", "شغل", "اشغل")
    // «شغف/اشغف» خطأ تعرف صوتي شائع عن «شغّل» ظهر في اختبار حقيقي
    private val playTriggers = norm("شغل", "اشغل", "شغلي", "شغلني", "شغله", "شغلها", "شغف", "اشغف", "شغفي", "اسمع", "سمعني", "ابحث", "دور")
    private val negations = norm("ما", "لا", "مش", "مو", "مب")

    /** أسماء تبدأ بـ«ل/ب» أصلًا فلا نحذف أول حرف منها («كلم بلال» لا تصير «لال»). */
    private val protectedNames = norm(
        "بابا", "ماما", "ليلى", "ليلي", "لينا", "لؤي", "باسم", "بدر", "بلال", "بشير",
        "لطفي", "لمياء", "لارا", "لينا", "باسل", "بثينة", "لبنى", "لجين", "بدرية", "ليان"
    )

    private fun stripAttachedPrep(tok: Tok, allowBa: Boolean): String {
        val w = tok.norm
        if (w in protectedNames || w.length < 4) return tok.original.trim('؟', '?', '،', ',', '.', ':', '：')
        val first = w.first()
        if ((first == 'ل' || (allowBa && first == 'ب')) && w.length - 1 >= 3) {
            // نحذف من الأصل إن تطابق أول حرف، وإلا من المطبّع
            val orig = tok.original.trim('؟', '?', '،', ',', '.', ':', '：')
            return if (orig.isNotEmpty() && LocalCommands.normalize(orig.first().toString()) == first.toString()) {
                orig.drop(1)
            } else w.drop(1)
        }
        return tok.original.trim('؟', '?', '،', ',', '.', ':', '：')
    }

    private fun contactFrom(toks: List<Tok>, allowBa: Boolean): String? {
        var rest = toks.filter { it.norm !in meWords && it.norm !in preps }
        if (rest.isEmpty()) return null
        if (rest.all { it.norm in pronouns }) return null
        rest = rest.filter { it.norm !in pronouns }
        if (rest.isEmpty()) return null
        val parts = rest.mapIndexed { i, t ->
            if (i == 0) stripAttachedPrep(t, allowBa) else t.original.trim('؟', '?', '،', ',', '.', ':', '：')
        }.filter { it.isNotBlank() }
        return parts.joinToString(" ").ifBlank { null }
    }

    private fun dropLeadingFillers(toks: List<Tok>): List<Tok> {
        var rest = toks
        while (rest.isNotEmpty() && rest.first().norm in fillers) rest = rest.drop(1)
        return rest
    }

    private fun isNegated(toks: List<Tok>, triggerIdx: Int): Boolean =
        toks.take(triggerIdx + 1).any { it.norm in negations } &&
            toks.getOrNull(triggerIdx - 1)?.norm != n1("قول")

    // ───────────────────────── النية الرئيسية ─────────────────────────

    fun parseIntent(input: String): LocalIntent? {
        val raw = input.trim()
        if (raw.isEmpty()) return null
        if (LocalCommands.isTimeQuestion(raw)) return LocalIntent.AskTime

        // نص رسالة بعد نقطتين: «رسل لأحمد واتس: أنا وصلت»
        val colonIdx = raw.indexOfFirst { it == ':' || it == '：' }
        if (colonIdx > 0) {
            val head = raw.substring(0, colonIdx)
            val tail = raw.substring(colonIdx + 1).trim()
            val headIntent = parseIntent(head)
            if (headIntent is LocalIntent.SendMessage && tail.isNotEmpty()) {
                return headIntent.copy(text = tail)
            }
        }

        val toks = dropLeadingFillers(tokenize(raw))
        if (toks.isEmpty()) return null
        val norms = toks.map { it.norm }
        val whole = norms.joinToString(" ")

        parseNotifications(toks, whole)?.let { return it }
        parseOpenChat(toks, raw)?.let { return it }
        parseOpen(toks)?.let { return it }
        parsePlayIntent(toks, whole)?.let { return it }
        parseMessageIntent(toks)?.let { return it }
        parseCallIntent(toks)?.let { return it }
        return null
    }

    private val notificationPhrases = listOf(
        "منو رسل لي", "منو الرسل لي", "منو رسل", "من رسل لي", "مين بعت لي", "مين ارسل لي",
        "منو بعت لي", "شنو الجديد", "في شنو جديد", "شنو في جديد", "وش الجديد", "ايش الجديد",
        "ما الجديد", "اقرا الاشعارات", "اقرأ الاشعارات", "اقرا لي الاشعارات", "شنو الاشعارات",
        "وش الاشعارات", "منو كلمني", "منو اتصل بي", "مين كلمني", "في رسائل جديدة",
        "في رسايل جديده", "عندي رسائل", "شنو وصلني", "وصلني شنو"
    ).map { LocalCommands.normalize(it) }

    private fun parseNotifications(toks: List<Tok>, whole: String): LocalIntent? {
        // العبارة في أول الكلام فقط، حتى لا تُخطف رسالة نصها «شنو الجديد»
        // («في الواتس منو رسل لي» تُقبل بعد حذف مقدّمة التطبيق)
        var effective = whole
        if (toks.size >= 3 && toks[0].norm in preps && appWords[toks[1].norm] != null) {
            effective = toks.drop(2).joinToString(" ") { it.norm }
        }
        val hit = notificationPhrases.any { effective == it || effective.startsWith("$it ") }
        if (!hit) return null
        val (app, _) = findApp(toks)
        return LocalIntent.ReadNotifications(app)
    }


    /**
     * «ابحث عن Jennifer بالواتس» / «افتح محادثة جي إي إن… واتس» /
     * «دور على جينيفر في الواتساب»: بحث وفتح محادثة فقط، لا اتصال ولا رسالة.
     * التهجئة تبقى كما نُطقت حتى يولّد ContactResolver كل صيغها الغامضة.
     */
    private fun parseOpenChat(toks: List<Tok>, raw: String): LocalIntent.OpenChat? {
        if (toks.size < 2 || toks.size > 24) return null
        val triggers = norm("ابحث", "دور", "افتح", "روح", "وديني", "ادخل", "search", "find", "open")
        val idx = toks.indexOfFirst { it.norm in triggers }
        if (idx < 0 || idx > 3 || isNegated(toks, idx)) return null
        val (app, appIdx) = findApp(toks)
        val chatWords = norm("محادثة", "محادثه", "شات", "chat", "محادثته", "محادثتها")
        val hasChatWord = toks.any { it.norm in chatWords }
        val messenger = app in setOf(TargetApp.WHATSAPP, TargetApp.BOTIM, TargetApp.IMO)
        if (!hasChatWord && !messenger) return null
        if (app == TargetApp.YOUTUBE) return null
        val noise = norm(
            "عن", "على", "علي", "في", "من", "اسم", "الاسم", "بالانجليزي", "بالانجليزية",
            "انجليزي", "english", "لي", "ليا", "محادثة", "محادثه", "شات", "chat",
            "محادثته", "محادثتها", "شخص", "جهة", "اتصال"
        )
        val contactToks = toks.filterIndexed { i, t ->
            i != idx && i !in appIdx && t.norm !in noise && t.norm !in meWords && t.norm !in preps
        }
        if (contactToks.isEmpty()) return null
        // لا نخطف «افتح الواتس» وحده؛ هذا فتح تطبيق في parseOpen
        val contact = contactToks.joinToString(" ") { it.original.trim('؟', '?', '،', ',') }.trim()
        if (contact.length < 2) return null
        return LocalIntent.OpenChat(contact, app)
    }

    private fun parseOpen(toks: List<Tok>): LocalIntent? {
        if (toks.size > 6) return null
        val idx = toks.indexOfFirst { it.norm in openTriggers }
        if (idx < 0 || idx > 2 || isNegated(toks, idx)) return null
        val rest = toks.drop(idx + 1).filter { it.norm !in meWords && it.norm !in preps && it.norm !in fillers }
        if (rest.isEmpty()) return null
        val (app, appIdx) = findApp(rest)
        if (app == null) return null
        // فتح تطبيق فقط إن لم يبقَ محتوى آخر («افتح الواتس» لا «شغل سورة في يوتيوب»)
        val leftover = rest.filterIndexed { i, _ -> i !in appIdx }
        if (leftover.isNotEmpty()) return null
        return LocalIntent.OpenApp(app)
    }

    private fun parsePlayIntent(toks: List<Tok>, whole: String): LocalIntent? {
        if (toks.size < 2 || toks.size > 14) return null
        if (whole.contains(n1("التشغيل")) || whole.contains(n1("عند فتح"))) return null
        val idx = toks.indexOfFirst { it.norm in playTriggers }
        if (idx < 0 || idx > 2 || isNegated(toks, idx)) return null
        val trigger = toks[idx].norm
        val mentionsYoutube = toks.any { appWords[it.norm] == TargetApp.YOUTUBE }
        if ((trigger == n1("ابحث") || trigger == n1("دور")) && !mentionsYoutube) return null

        var rest = toks.drop(idx + 1).filter {
            it.norm !in meWords && appWords[it.norm] != TargetApp.YOUTUBE &&
                it.norm !in norm("في", "على", "عن", "من", "لي")
        }
        if (rest.isEmpty()) return null
        // «شغل الواتس» فتح تطبيق لا تشغيل محتوى (يُعالج في parseOpen قبلنا أصلًا)
        if (rest.size == 1 && appWords[rest.first().norm] != null) return null

        val kind = when {
            rest.any { it.norm == n1("سورة") || it.norm == n1("سوره") } -> MediaKind.SURAH
            rest.any { it.norm in norm("قرآن", "قران", "القرآن", "القران", "تلاوة", "تلاوه") } -> MediaKind.QURAN
            rest.any { it.norm in norm("أغنية", "اغنية", "اغنيه", "الأغنية", "اغاني", "أغاني", "موسيقى", "الموسيقى") } -> MediaKind.SONG
            else -> MediaKind.GENERAL
        }
        // كلمات نوع المحتوى لا تدخل نص البحث إلا «سورة» (جزء من اسمها)
        if (kind == MediaKind.SONG) {
            rest = rest.filter { it.norm !in norm("أغنية", "اغنية", "اغنيه", "الأغنية", "الاغنيه", "فيديو", "مقطع") }
        }
        val rawQuery = rest.joinToString(" ") { it.original.trim('؟', '?', '،', ',') }.trim()
        val query = correctMediaQuery(rawQuery)
        if (query.length < 2) return null
        return LocalIntent.PlayMedia(query, kind)
    }

    private val textMarkers = listOf(
        listOf("قول", "ليهو"), listOf("قول", "ليها"), listOf("قول", "له"), listOf("قول", "لها"),
        listOf("قل", "له"), listOf("قل", "لها"), listOf("اكتب", "ليهو"), listOf("اكتب", "له"),
        listOf("نصها"), listOf("نص", "الرسالة"), listOf("مكتوب", "فيها"), listOf("قوله"), listOf("قوليه")
    ).map { phrase -> phrase.map { n1(it) } }

    private val textStarters = norm(
        "انا", "أنا", "اني", "إني", "سلام", "السلام", "مرحبا", "كيفك", "كيف", "وينك", "وين",
        "متين", "بكرة", "بكره", "اليوم", "وصلت", "جاي", "تعال", "اسمع", "بالله", "عليك",
        "لو", "محتاج", "داير", "عايز", "شكرا", "معليش", "آسف", "اسف", "صباح", "مساء",
        "اخبارك", "اخباركم", "اخبارها", "شلونك", "شلونكم", "عامل", "عاملة", "وحشتني",
        "اشتقت", "اشتقنا", "شنو", "وش", "ايش", "هل", "الحمدلله", "عساك", "كل"
    )
    /** ضمائر الغائب بعد «رسل»: لا تُعدّ اسم جهة اتصال ولا تُبتلع مع النص. */

    private fun parseMessageIntent(toks: List<Tok>): LocalIntent? {
        if (toks.size > 30) return null
        var idx = toks.indexOfFirst { it.norm in messageTriggers }
        var sayTrigger = false
        if (idx < 0) {
            // «قول لفلان أنا جاي» رسالة ضمنية (التطبيق يُسأل عنه)
            idx = toks.indexOfFirst { it.norm == n1("قول") || it.norm == n1("قل") }
            if (idx < 0) return null
            sayTrigger = true
        }
        if (idx > 3 || isNegated(toks, idx)) return null
        var rest = toks.drop(idx + 1)
        if (rest.isEmpty()) return LocalIntent.SendMessage(null, null, null)

        // علامة بداية النص
        var markerAt = -1
        var markerLen = 0
        outer@ for (i in rest.indices) {
            for (m in textMarkers) {
                if (i + m.size <= rest.size && rest.subList(i, i + m.size).map { it.norm } == m) {
                    markerAt = i; markerLen = m.size; break@outer
                }
            }
        }
        var text: String? = null
        var head = rest
        if (markerAt >= 0) {
            head = rest.take(markerAt)
            text = rest.drop(markerAt + markerLen).joinToString(" ") { it.original }.trim().ifBlank { null }
        }

        val (app, appIdx) = findApp(head)
        var contactToks = head.filterIndexed { i, _ -> i !in appIdx }
        // ما بعد اسم التطبيق في الرأس هو نص الرسالة («رسل لأحمد واتس أنا وصلت»)
        if (text == null && appIdx.isNotEmpty()) {
            val afterApp = head.drop((appIdx.maxOrNull() ?: -1) + 1)
                .filter { it.norm !in meWords }
            val beforeApp = head.take(appIdx.minOrNull() ?: 0)
            if (afterApp.isNotEmpty() && beforeApp.isNotEmpty()) {
                text = afterApp.joinToString(" ") { it.original }.trim().ifBlank { null }
                contactToks = beforeApp.filterIndexed { i, _ -> i !in appIdx }
            }
        }

        contactToks = contactToks.filter { it.norm !in norm("رسالة", "رساله", "مسج", "ميسج", "message") }
        // «أرسل لها أخبارك شنو»: «لها» ضمير لا اسم؛ يُسأل عن الشخص ويبقى النص كاملًا
        val hadPronoun = contactToks.any { it.norm in pronouns }
        contactToks = contactToks.filter { it.norm !in pronouns }
        // بلا تطبيق/علامة: افصل النص عند بداية جملة معروفة («ابعت لأحمد أنا وصلت»)
        if (text == null && !sayTrigger) {
            val splitAt = contactToks.indices.firstOrNull { i ->
                i in (if (hadPronoun) 0 else 1)..3 && contactToks[i].norm in textStarters
            }
            if (splitAt != null) {
                text = contactToks.drop(splitAt).joinToString(" ") { it.original }.trim().ifBlank { null }
                contactToks = contactToks.take(splitAt)
            }
        }
        if (sayTrigger && text == null) {
            // «قول لفلان أنا جاي»: الاسم أول رمز بعد حرف الجر، والباقي نص
            val cleaned = contactToks.filter { it.norm !in meWords && it.norm !in preps }
            if (cleaned.size >= 2) {
                text = cleaned.drop(1).joinToString(" ") { it.original }.trim().ifBlank { null }
                contactToks = listOf(cleaned.first())
            } else if (cleaned.size == 1) {
                contactToks = cleaned
            } else return null
        }
        val contact = contactFrom(contactToks, allowBa = false)
        if (contact == null && app == null && text == null && !sayTrigger) {
            // «رسل» وحدها: نية رسالة ناقصة يسأل عنها الحوار
            return LocalIntent.SendMessage(null, null, null)
        }
        return LocalIntent.SendMessage(contact, app, text?.let { dedupeRepeat(it) })
    }

    /** «أخبارك شنو؟ أخبارك شنو؟» (نفس الجملة مكررة مرتين) ← مرة واحدة. */
    fun dedupeRepeat(raw: String): String {
        val t = tokenize(raw)
        if (t.size >= 4 && t.size % 2 == 0 &&
            t.take(t.size / 2).map { it.norm } == t.drop(t.size / 2).map { it.norm }
        ) return t.take(t.size / 2).joinToString(" ") { it.original }.trim()
        return raw.trim()
    }

    /**
     * نص رسالة أُملي بعد سؤال «شنو الرسالة؟»: يحذف بادئة الأمر إن كرّرها المستخدم
     * («داير أرسل لها أخبارك شنو» ← «أخبارك شنو») ويحذف التكرار.
     */
    fun cleanDictatedText(raw: String): String {
        var t = tokenize(dedupeRepeat(raw))
        if (t.isEmpty()) return raw.trim()
        val tIdx = t.indexOfFirst { it.norm in messageTriggers }
        if (tIdx in 0..2 && t.take(tIdx).all { it.norm in fillers }) {
            var cut = tIdx + 1
            while (cut < t.size && (t[cut].norm in pronouns || t[cut].norm in meWords || t[cut].norm in preps)) cut++
            if (cut < t.size) t = t.drop(cut)
        }
        val out = t.joinToString(" ") { it.original }.trim().trimStart('،', ',', ' ')
        return dedupeRepeat(out).ifBlank { raw.trim() }
    }

    private fun parseCallIntent(toks: List<Tok>): LocalIntent? {
        if (toks.size > 10 &&
            ContactResolver.parseSpelledNameVariants(toks.joinToString(" ") { it.original }).isEmpty()
        ) return null
        val idx = toks.indexOfFirst { it.norm in callTriggers }
        if (idx < 0 || idx > 3 || isNegated(toks, idx)) return null
        val rest = toks.drop(idx + 1)
        val (app, appIdx) = findApp(rest)
        val contactToks = rest.filterIndexed { i, _ -> i !in appIdx }
            .filter { it.norm !in norm("مكالمة", "مكالمه") }
        val contact = contactFrom(contactToks, allowBa = true)
        return LocalIntent.Call(contact, app)
    }

    // ───────────────────────── واجهات توافقية قديمة ─────────────────────────

    /**
     * توافق مع MainActivity الحالي. ملحوظة للمنسق: عند غياب التطبيق يعود
     * «call» كما كان؛ المسار الجديد يجب أن يستخدم [parseIntent] + الحوار
     * ليسأل «واتس ولا بوتيم ولا مكالمة عادية؟». تطبيق مذكور لا يُحوَّل لغيره:
     * BOTIM/imo يعودان بنوعيهما الصريحين حتى يدعمهما المنفّذ.
     */
    fun parseCall(input: String): ActionRequest? {
        val intent = parseIntent(input) as? LocalIntent.Call ?: return null
        val contact = intent.contact ?: return null
        val type = when (intent.app) {
            TargetApp.WHATSAPP -> ActionExecutor.TYPE_WA_CALL
            TargetApp.BOTIM -> "botim_call"
            TargetApp.IMO -> "imo_call"
            else -> ActionExecutor.TYPE_CALL
        }
        return ActionRequest(type = type, contact = contact, text = "", app = intent.app?.id ?: "")
    }

    fun parseMessage(input: String): ActionRequest? {
        val intent = parseIntent(input) as? LocalIntent.SendMessage ?: return null
        return toActionRequest(intent)
    }

    fun parseOpenApp(input: String): ActionRequest? {
        val intent = parseIntent(input) as? LocalIntent.OpenApp ?: return null
        return toActionRequest(intent)
    }

    /** تحويل نية مكتملة/ناقصة إلى ActionRequest بأنواع صريحة لكل تطبيق. */
    fun toActionRequest(intent: LocalIntent): ActionRequest? = when (intent) {
        is LocalIntent.Call -> intent.contact?.let { contact ->
            ActionRequest(
                type = when (intent.app) {
                    TargetApp.WHATSAPP -> ActionExecutor.TYPE_WA_CALL
                    TargetApp.BOTIM -> "botim_call"
                    TargetApp.IMO -> "imo_call"
                    else -> ActionExecutor.TYPE_CALL
                },
                contact = contact, text = "", app = intent.app?.id ?: ""
            )
        }
        is LocalIntent.SendMessage -> ActionRequest(
            type = when (intent.app) {
                TargetApp.WHATSAPP -> ActionExecutor.TYPE_WA_MESSAGE
                TargetApp.BOTIM -> "botim_message"
                TargetApp.IMO -> "imo_message"
                TargetApp.SMS -> ActionExecutor.TYPE_SMS
                else -> "message"
            },
            contact = intent.contact ?: "", text = intent.text ?: "", app = intent.app?.id ?: ""
        )
        is LocalIntent.OpenApp -> ActionRequest(
            type = ActionExecutor.TYPE_OPEN_APP, contact = "", text = "", app = intent.app.id
        )
        is LocalIntent.PlayMedia -> ActionRequest(
            type = ActionExecutor.TYPE_PLAY_MEDIA, contact = "", text = intent.query, app = TargetApp.YOUTUBE.id
        )
        is LocalIntent.OpenChat -> intent.contact?.let { contact ->
            ActionRequest(
                type = when (intent.app) {
                    TargetApp.BOTIM -> "botim_open_chat"
                    TargetApp.IMO -> "imo_open_chat"
                    else -> ActionExecutor.TYPE_WA_OPEN_CHAT
                },
                contact = contact, text = "", app = intent.app?.id ?: ""
            )
        }
        LocalIntent.AskTime, is LocalIntent.ReadNotifications -> null
    }

    /** «شغل لي أغنية X» / «ابحث في يوتيوب عن X» → تشغيل/بحث في يوتيوب. */
    fun parsePlay(input: String): ActionRequest? {
        if (LocalCommands.match(input) != null) return null
        val intent = parseIntent(input) as? LocalIntent.PlayMedia ?: return null
        return ActionRequest(
            type = ActionExecutor.TYPE_PLAY_MEDIA, contact = "",
            text = intent.query, app = TargetApp.YOUTUBE.id
        )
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

    // ───────────── التحكم بالجهاز ─────────────

    enum class Device { BACK, HOME, RECENTS, NOTIFICATIONS, LOCK, READ, SCROLL_DOWN, SCROLL_UP, CLICK, TYPE }

    data class DeviceCommand(val kind: Device, val arg: String = "")

    private val devicePhrases: List<Pair<Device, Set<String>>> = listOf(
        Device.BACK to norm("ارجع", "رجوع", "الرجوع", "للخلف", "ارجع للخلف", "ارجع خطوة", "ارجع للوراء",
            "خطوة للخلف", "ارجع الى الخلف", "ارجع ورا", "رجعني ورا"),
        Device.HOME to norm("الشاشة الرئيسية", "الرئيسية", "اذهب للرئيسية", "روح للرئيسية", "ارجع للرئيسية",
            "افتح الرئيسية", "اذهب الى الشاشة الرئيسية", "وديني الرئيسية"),
        Device.RECENTS to norm("التطبيقات الاخيرة", "اخر التطبيقات", "التطبيقات المفتوحة", "افتح التطبيقات الاخيرة"),
        Device.NOTIFICATIONS to norm("الاشعارات", "افتح الاشعارات", "اعرض الاشعارات", "وش الاشعارات",
            "ما هي الاشعارات", "نزل الاشعارات"),
        Device.LOCK to norm("اقفل الشاشة", "قفل الشاشة", "اطفئ الشاشة", "اقفل الجهاز"),
        Device.READ to norm(
            "اقرا الشاشة", "اقرا لي الشاشة", "ماذا على الشاشة", "وش على الشاشة", "ايش على الشاشة",
            "ماذا في الشاشة", "اقرا ما على الشاشة", "اقرا لي ما على الشاشة", "ماذا يوجد على الشاشة",
            "اين انا", "شنو في الشاشة", "في شنو في الشاشة", "اقرا لي الفي الشاشة"
        ),
        Device.SCROLL_DOWN to norm("مرر للاسفل", "مرر لاسفل", "انزل", "انزل للاسفل", "نزل", "مرر الى الاسفل", "مرر"),
        Device.SCROLL_UP to norm("مرر للاعلى", "مرر لاعلى", "اطلع", "اصعد", "مرر الى الاعلى", "اطلع للاعلى")
    )

    private val clickTriggers = norm("اضغط", "انقر", "كبس", "اكبس", "دوس")
    private val clickNoise = norm("على", "زر", "الزر", "علي")
    private val typePrefixes = listOf("اكتب هنا", "اكتب في الحقل", "اكتب النص", "ادخل النص", "املا الحقل", "اكتب بالحقل")
        .map { LocalCommands.normalize(it) }.sortedByDescending { it.split(" ").size }

    /** أوامر التحكم بالجهاز: «ارجع»، «اقرأ الشاشة»، «اضغط على موافق»، «اكتب هنا مرحبا»... */
    fun parseDevice(input: String): DeviceCommand? {
        val n = LocalCommands.normalize(input)
        if (n.isEmpty()) return null
        val words = n.split(" ").filter { it.isNotEmpty() }
        if (words.size > 14) return null

        val originalWords = input.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (originalWords.size == words.size) {
            for (prefix in typePrefixes) {
                val pw = prefix.split(" ")
                if (words.size > pw.size && words.take(pw.size) == pw) {
                    val text = originalWords.drop(pw.size).joinToString(" ").trim()
                    if (text.isNotEmpty()) return DeviceCommand(Device.TYPE, text)
                }
            }
        }

        if (words.size >= 2 && words.first() in clickTriggers) {
            val label = words.drop(1).dropWhile { it in clickNoise }.joinToString(" ")
            if (label.isNotEmpty()) return DeviceCommand(Device.CLICK, label)
        }

        if (words.size <= 8) {
            for ((kind, phrases) in devicePhrases) if (n in phrases) return DeviceCommand(kind)
        }
        return null
    }
}
