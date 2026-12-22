package com.mosaedi.assistant

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import java.util.Locale

/**
 * حلّ أسماء جهات الاتصال كما ينطقها المستخدم (عربي/إنجليزي/تهجئة حرفًا حرفًا)،
 * وتصنيف أرقام الهاتف دون افتراض دولة.
 *
 * الدوال النقية ([matchScore]، [rankContacts]، [parseSpelledName]،
 * [classifyNumber]…) قابلة للاختبار دون Android؛ [find]/[findDetailed]
 * تقرآن جهات الاتصال من الجهاز (يتطلبان إذن READ_CONTACTS).
 */
object ContactResolver {

    data class Contact(val id: Long, val name: String, val number: String)

    /** النتيجة القديمة (توافق مع ActionExecutor الحالي). */
    sealed class Result {
        data class Found(val contact: Contact) : Result()
        data class Ambiguous(val names: List<String>) : Result()
        /** تطابق ضعيف: نسأل المستخدم «هل تقصد …؟» بدل أن نرفض. */
        data class Maybe(val contact: Contact) : Result()
        object NotFound : Result()
    }

    /** النتيجة المفصّلة الجديدة: مرشحون وأرقام متعددة تُعاد للسؤال، لا اختيار صامت. */
    sealed class Resolution {
        data class Unique(val contact: ContactChoice, val score: Int, val matchedVia: String) : Resolution()
        /** اسم واحد بأكثر من رقم مختلف: يجب أن يسأل الحوار أيّ رقم. */
        data class MultipleNumbers(val contact: ContactChoice, val score: Int, val matchedVia: String) : Resolution()
        /** أسماء متشابهة/متقاربة الدرجة: يجب أن يسأل الحوار أيّ شخص. */
        data class Ambiguous(val candidates: List<ScoredContact>) : Resolution()
        data class Maybe(val candidate: ScoredContact) : Resolution()
        object NotFound : Resolution()
    }

    data class ScoredContact(val contact: ContactChoice, val score: Int, val matchedVia: String)

    const val WHATSAPP_CALL_MIME = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"

    // ───────────────────────── أرقام الهاتف ─────────────────────────

    /** يحوّل الأرقام العربية-الهندية إلى لاتينية ويحذف المسافات والرموز. يعيد null إن لم يكن رقمًا. */
    fun spokenNumber(input: String): String? {
        val sb = StringBuilder()
        for (ch in input) {
            when {
                ch in '0'..'9' -> sb.append(ch)
                ch in '\u0660'..'\u0669' -> sb.append('0' + (ch - '\u0660'))
                ch in '\u06F0'..'\u06F9' -> sb.append('0' + (ch - '\u06F0'))
                ch == '+' && sb.isEmpty() -> sb.append(ch)
                ch == ' ' || ch == '-' || ch == '(' || ch == ')' -> Unit
                else -> return null
            }
        }
        val digits = sb.count { it.isDigit() }
        return if (digits >= 5) sb.toString() else null
    }

    private val digitWords = mapOf(
        "صفر" to '0', "زيرو" to '0', "zero" to '0',
        "واحد" to '1', "واحده" to '1', "one" to '1',
        "اتنين" to '2', "اثنين" to '2', "اثنان" to '2', "تنين" to '2', "two" to '2',
        "تلاته" to '3', "ثلاثه" to '3', "تلات" to '3', "three" to '3',
        "اربعه" to '4', "اربع" to '4', "four" to '4',
        "خمسه" to '5', "خمس" to '5', "five" to '5',
        "سته" to '6', "ست" to '6', "six" to '6',
        "سبعه" to '7', "سبع" to '7', "seven" to '7',
        "تمانيه" to '8', "ثمانيه" to '8', "تمان" to '8', "eight" to '8',
        "تسعه" to '9', "تسع" to '9', "nine" to '9'
    ).mapKeys { LocalCommands.normalize(it.key) }

    /** «صفر تسعة واحد اتنين…» أو «+249…» منطوقة كلماتٍ/أرقامًا → سلسلة أرقام، وإلا null. */
    fun parseSpokenPhoneNumber(input: String): String? {
        spokenNumber(input)?.let { return it }
        val words = LocalCommands.normalize(input).split(" ").filter { it.isNotEmpty() }
        if (words.size < 5) return null
        val sb = StringBuilder()
        for (w in words) {
            when {
                w == "زايد" || w == "زائد" || w == "plus" -> if (sb.isEmpty()) sb.append('+') else return null
                digitWords.containsKey(w) -> sb.append(digitWords[w])
                w.all { it.isDigit() } -> sb.append(w)
                else -> return null
            }
        }
        return if (sb.count { it.isDigit() } >= 5) sb.toString() else null
    }

    /** تصنيف رقم: دولي جاهز، أو يحتاج دولة/رقمًا كاملًا (لا نفترض السعودية ولا غيرها). */
    sealed class PhoneClassification {
        /** رقم بصيغة E.164 مثل ‎+2499xxxxxxxx‎. */
        data class E164(val number: String, val countryIso: String?) : PhoneClassification()
        /** رقم محلي غامض: اسأل عن الدولة أو الرقم الكامل بمفتاح الدولة. */
        data class NeedsCountry(val rawDigits: String, val hintIso: String?) : PhoneClassification()
        data class Invalid(val raw: String) : PhoneClassification()
    }

    /** مفاتيح دول مدعومة صراحةً (السودان أولًا). المفتاح ISO، القيمة مفتاح الاتصال. */
    val COUNTRY_CALLING_CODES: Map<String, String> = linkedMapOf(
        "SD" to "249", "SA" to "966", "EG" to "20", "AE" to "971", "QA" to "974",
        "KW" to "965", "OM" to "968", "BH" to "973", "JO" to "962", "LB" to "961",
        "SY" to "963", "IQ" to "964", "YE" to "967", "LY" to "218", "TN" to "216",
        "DZ" to "213", "MA" to "212", "PS" to "970", "GB" to "44", "US" to "1"
    )

    private val countryNames: Map<String, String> = listOf(
        "السودان" to "SD", "سودان" to "SD", "sudan" to "SD",
        "السعودية" to "SA", "سعودية" to "SA", "المملكة" to "SA", "saudi" to "SA",
        "مصر" to "EG", "egypt" to "EG",
        "الامارات" to "AE", "الإمارات" to "AE", "uae" to "AE",
        "قطر" to "QA", "qatar" to "QA", "الكويت" to "KW", "kuwait" to "KW",
        "عمان" to "OM", "oman" to "OM", "البحرين" to "BH", "bahrain" to "BH",
        "الاردن" to "JO", "الأردن" to "JO", "jordan" to "JO",
        "لبنان" to "LB", "سوريا" to "SY", "العراق" to "IQ", "اليمن" to "YE",
        "ليبيا" to "LY", "تونس" to "TN", "الجزائر" to "DZ", "المغرب" to "MA",
        "فلسطين" to "PS", "بريطانيا" to "GB", "امريكا" to "US", "أمريكا" to "US"
    ).associate { LocalCommands.normalize(it.first) to it.second }

    /** جواب سؤال الدولة («السودان» / «+249» / «249») → ISO، وإلا null. */
    fun parseCountryAnswer(input: String): String? {
        val n = LocalCommands.normalize(input).trim()
        countryNames[n]?.let { return it }
        for ((name, iso) in countryNames) if (n.split(" ").contains(name)) return iso
        val digits = n.filter { it.isDigit() }
        if (digits.isNotEmpty() && n.all { it.isDigit() || it == '+' || it == ' ' }) {
            return COUNTRY_CALLING_CODES.entries.firstOrNull { it.value == digits }?.key
        }
        return null
    }

    fun countrySpokenAr(iso: String): String = when (iso.uppercase(Locale.ROOT)) {
        "SD" -> "السودان"; "SA" -> "السعودية"; "EG" -> "مصر"; "AE" -> "الإمارات"
        "QA" -> "قطر"; "KW" -> "الكويت"; "OM" -> "عُمان"; "BH" -> "البحرين"
        "JO" -> "الأردن"; "LB" -> "لبنان"; "SY" -> "سوريا"; "IQ" -> "العراق"
        "YE" -> "اليمن"; "LY" -> "ليبيا"; "TN" -> "تونس"; "DZ" -> "الجزائر"
        "MA" -> "المغرب"; "PS" -> "فلسطين"; "GB" -> "بريطانيا"; "US" -> "أمريكا"
        else -> iso
    }

    /**
     * يصنّف رقمًا منطوقًا/محفوظًا. الرقم الدولي (+ أو 00) جاهز؛ الرقم المحلي
     * الذي يبدأ بصفر أو بلا مفتاح دولة يُعاد [PhoneClassification.NeedsCountry]
     * حتى لو بدا سودانيًا (09…) أو سعوديًا (05…) — نسأل ولا نفترض.
     * [knownCountryIso] تُمرَّر فقط إن أكّدها المستخدم/الإعداد صراحةً.
     */
    fun classifyNumber(raw: String, knownCountryIso: String? = null): PhoneClassification {
        val parsed = parseSpokenPhoneNumber(raw) ?: spokenNumber(raw)
            ?: return PhoneClassification.Invalid(raw)
        val digits = parsed.filter { it.isDigit() }
        if (parsed.startsWith("+")) {
            if (digits.length !in 8..15) return PhoneClassification.Invalid(raw)
            val iso = COUNTRY_CALLING_CODES.entries
                .sortedByDescending { it.value.length }
                .firstOrNull { digits.startsWith(it.value) }?.key
            return PhoneClassification.E164("+$digits", iso)
        }
        if (digits.startsWith("00") && digits.length >= 10) {
            val intl = digits.drop(2)
            val iso = COUNTRY_CALLING_CODES.entries
                .sortedByDescending { it.value.length }
                .firstOrNull { intl.startsWith(it.value) }?.key
            return PhoneClassification.E164("+$intl", iso)
        }
        if (knownCountryIso != null) {
            applyCountry(digits, knownCountryIso)?.let { return it }
        }
        // تلميح فقط للسؤال («رقم سوداني؟») لا قرار: 09 سوداني/مصري… و05 سعودي/غيره
        val hint = when {
            digits.length == 10 && (digits.startsWith("09") || digits.startsWith("01")) -> "SD"
            digits.length == 10 && digits.startsWith("05") -> "SA"
            digits.length == 11 && digits.startsWith("01") -> "EG"
            else -> null
        }
        return PhoneClassification.NeedsCountry(digits, hint)
    }

    /** دولة الجهاز (شريحة/شبكة)؛ يضبطها ActionExecutor عند إنشائه. */
    @Volatile var deviceCountryIso: String? = null

    /**
     * رقم **محفوظ في جهات الاتصال**: إن دلّ شكله على دولة واحدة بوضوح نركّب المفتاح
     * ولا نسأل المستخدم (الكفيف لا يريد حوارًا لكل اتصال). الغامض فقط يُسأل عنه:
     * 09/01 بعشرة أرقام ← السودان، 01 بأحد عشر رقمًا ← مصر، 05 (أو 5 بلا صفر) ←
     * السعودية/الإمارات حسب شريحة الجهاز. غير ذلك يبقى NeedsCountry.
     */
    fun classifySaved(raw: String): PhoneClassification {
        val base = classifyNumber(raw)
        if (base !is PhoneClassification.NeedsCountry) return base
        val iso = inferSavedCountry(base.rawDigits) ?: return base
        return applyCountry(base.rawDigits, iso) ?: base
    }

    fun inferSavedCountry(rawDigits: String): String? {
        val d = rawDigits.filter { it.isDigit() }
        val gulf = deviceCountryIso?.uppercase(Locale.ROOT)?.takeIf { it == "SA" || it == "AE" }
            ?: if (deviceCountryIso == null) "SA" else null
        return when {
            d.length == 10 && (d.startsWith("09") || d.startsWith("01")) -> "SD"
            d.length == 11 && d.startsWith("01") -> "EG"
            d.length == 10 && d.startsWith("05") -> gulf
            d.length == 9 && d.startsWith("5") -> gulf
            d.length == 9 && d.startsWith("9") -> "SD"
            else -> null
        }
    }

    /** يركّب رقمًا محليًا مع دولة أكّدها المستخدم: يحذف صفر البداية ويضيف المفتاح. */
    fun applyCountry(rawDigits: String, countryIso: String): PhoneClassification.E164? {
        val code = COUNTRY_CALLING_CODES[countryIso.uppercase(Locale.ROOT)] ?: return null
        var d = rawDigits.filter { it.isDigit() }
        if (d.startsWith(code) && d.length > code.length + 6) return PhoneClassification.E164("+$d", countryIso.uppercase(Locale.ROOT))
        if (d.startsWith("0")) d = d.drop(1)
        if (d.length !in 7..12) return null
        return PhoneClassification.E164("+$code$d", countryIso.uppercase(Locale.ROOT))
    }

    // ───────────────────────── البحث في الجهاز ─────────────────────────

    fun find(context: Context, spokenName: String): Result =
        when (val r = findDetailed(context, spokenName, null)) {
            is Resolution.Unique -> {
                val num = r.contact.numbers.firstOrNull()
                if (num == null) Result.NotFound
                else Result.Found(Contact(r.contact.id, r.contact.displayName, num.number))
            }
            // أرقام متعددة: لا اختيار صامت؛ نعيدها غموضًا حتى يربط المنسق الحوار
            is Resolution.MultipleNumbers -> Result.Ambiguous(
                r.contact.numbers.map { "${r.contact.displayName} – آخره ${it.lastDigits}" }
            )
            is Resolution.Ambiguous -> Result.Ambiguous(r.candidates.map { it.contact.displayName })
            is Resolution.Maybe -> {
                val num = r.candidate.contact.numbers.firstOrNull()
                if (num == null) Result.NotFound
                else Result.Maybe(Contact(r.candidate.contact.id, r.candidate.contact.displayName, num.number))
            }
            Resolution.NotFound -> Result.NotFound
        }

    fun findDetailed(context: Context, spokenName: String, aliasStore: ContactAliasStore?): Resolution {
        val contacts = readAllContacts(context) ?: return Resolution.NotFound
        val aliases = aliasStore?.allAliases().orEmpty()
        val withAliases = contacts.map { c ->
            if (aliases[c.id].isNullOrEmpty()) c else c.copy(aliases = (c.aliases + aliases[c.id].orEmpty()).distinct())
        }
        return rankContacts(withAliases, spokenName)
    }

    /** كل جهات الاتصال بأرقامها (للحوار/المنسق). null عند غياب الإذن. */
    fun readAllContacts(context: Context): List<ContactChoice>? {
        val cols = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL
        )
        val cursor = try {
            context.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols, null, null, null)
        } catch (e: SecurityException) {
            null
        } ?: return null
        val byId = LinkedHashMap<Long, ContactChoice>()
        cursor.use { c ->
            val iId = c.getColumnIndexOrThrow(cols[0])
            val iName = c.getColumnIndexOrThrow(cols[1])
            val iNum = c.getColumnIndexOrThrow(cols[2])
            val iType = c.getColumnIndexOrThrow(cols[3])
            val iLabel = c.getColumnIndex(cols[4])
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                val name = c.getString(iName).orEmpty().trim()
                val number = c.getString(iNum).orEmpty().trim()
                if (name.isBlank() || number.isBlank()) continue
                val type = c.getInt(iType)
                val label = when (type) {
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "جوال"
                    ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "بيت"
                    ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "عمل"
                    else -> if (iLabel >= 0) c.getString(iLabel).orEmpty() else ""
                }
                val option = PhoneOption(number, label, type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                val existing = byId[id]
                byId[id] = if (existing == null) {
                    ContactChoice(id, name, listOf(option))
                } else {
                    // إزالة تكرار الرقم نفسه بصيغ مختلفة (+249… مقابل 09…) قدر الإمكان
                    val dup = existing.numbers.any { sameNumber(it.number, number) }
                    if (dup) existing else existing.copy(numbers = existing.numbers + option)
                }
            }
        }
        return byId.values.toList()
    }

    internal fun sameNumber(a: String, b: String): Boolean {
        val da = a.filter { it.isDigit() }
        val db = b.filter { it.isDigit() }
        if (da == db) return true
        val ta = da.trimStart('0')
        val tb = db.trimStart('0')
        return ta.length >= 9 && tb.length >= 9 && (ta.endsWith(tb.takeLast(9)) && tb.endsWith(ta.takeLast(9)))
    }

    /**
     * ترتيب نقي للمرشحين. تشابه متقارب (فرق ≤10 وكلاهما قوي) = غموض يُسأل عنه،
     * واسم واحد بأرقام مختلفة = [Resolution.MultipleNumbers] يُسأل عنه.
     */
    private val ASSISTANT_WORDS = setOf("مساعد", "مساعدي", "المساعد", "مساعدتي", "يامساعدي")

    /** هل الكلمة المنطوقة هي كلمة مناداة المساعد نفسها؟ */
    fun isAssistantWord(spoken: String): Boolean {
        val k = key(spoken).replace(" ", "")
        return k.isNotEmpty() && k in ASSISTANT_WORDS.map { key(it).replace(" ", "") }
    }

    fun rankContacts(contacts: List<ContactChoice>, spoken: String): Resolution {
        // كل صيغ التهجئة الغامضة (جي=j/g، اي=e/i/a) تُجرَّب؛ اختيار صيغة
        // واحدة أولًا كان يجعل «جي إي إن…» لا تصل إلى Jennifer أبدًا.
        // كلمة المناداة («مساعد/مساعدي») ليست اسم جهة اتصال أبدًا: تسرّبها من
        // التعرف على الكلام كان يجعل المساعد يبحث عن شخص اسمه «مساعد».
        if (isAssistantWord(spoken)) return Resolution.NotFound
        val queries = (parseSpelledNameVariants(spoken) + spoken).distinct()
        val scored = contacts.mapNotNull { c ->
            var best = queries.maxOfOrNull { matchScore(c.displayName, it) } ?: 0
            var via = c.displayName
            for (alias in c.aliases) {
                val s = queries.maxOfOrNull { matchScore(alias, it) } ?: 0
                if (s > best) { best = s; via = alias }
            }
            if (best < WEAK_MIN_SCORE) null else ScoredContact(c, best, via)
        }.sortedWith(compareByDescending<ScoredContact> { it.score }.thenBy { it.contact.displayName })
        if (scored.isEmpty()) return Resolution.NotFound
        val top = scored.first()
        if (top.score < MIN_SCORE) return Resolution.Maybe(top)
        val close = scored.filter { it.score >= MIN_SCORE && top.score - it.score <= AMBIGUITY_MARGIN }
        if (close.size > 1) return Resolution.Ambiguous(close.take(4))
        val distinctNumbers = top.contact.numbers.distinctBy { it.number.filter { ch -> ch.isDigit() } }
        return if (distinctNumbers.size > 1) {
            Resolution.MultipleNumbers(top.contact.copy(numbers = distinctNumbers), top.score, top.matchedVia)
        } else {
            Resolution.Unique(top.contact, top.score, top.matchedVia)
        }
    }

    // ───────────────────────── التهجئة حرفًا حرفًا ─────────────────────────

    private val arabicLetterNames = mapOf(
        "الف" to 'ا', "باء" to 'ب', "با" to 'ب', "تاء" to 'ت', "تا" to 'ت',
        "ثاء" to 'ث', "ثا" to 'ث', "جيم" to 'ج', "حاء" to 'ح', "حا" to 'ح',
        "خاء" to 'خ', "خا" to 'خ', "دال" to 'د', "ذال" to 'ذ', "راء" to 'ر', "را" to 'ر',
        "زاي" to 'ز', "زين" to 'ز', "سين" to 'س', "شين" to 'ش', "صاد" to 'ص',
        "ضاد" to 'ض', "طاء" to 'ط', "طا" to 'ط', "ظاء" to 'ظ', "ظا" to 'ظ',
        "عين" to 'ع', "غين" to 'غ', "فاء" to 'ف', "فا" to 'ف', "قاف" to 'ق',
        "كاف" to 'ك', "لام" to 'ل', "ميم" to 'م', "نون" to 'ن', "هاء" to 'ه',
        "ها" to 'ه', "واو" to 'و', "ياء" to 'ي', "يا" to 'ي', "همزه" to 'ا', "همزة" to 'ا'
    ).mapKeys { LocalCommands.normalize(it.key) }

    private val englishLetterNames = mapOf(
        "a" to 'a', "اي" to 'a', "b" to 'b', "بي" to 'b', "c" to 'c', "سي" to 'c',
        "d" to 'd', "دي" to 'd', "e" to 'e', "ايي" to 'e', "f" to 'f', "اف" to 'f',
        "g" to 'g', "جي" to 'g', "h" to 'h', "اتش" to 'h', "ايتش" to 'h',
        "i" to 'i', "اياي" to 'i', "j" to 'j', "جيه" to 'j', "k" to 'k', "كي" to 'k',
        "l" to 'l', "ال" to 'l', "m" to 'm', "ام" to 'm', "ايم" to 'm',
        "n" to 'n', "ان" to 'n', "o" to 'o', "او" to 'o', "p" to 'p', "بيي" to 'p',
        "q" to 'q', "كيو" to 'q', "r" to 'r', "ار" to 'r', "s" to 's', "اس" to 's',
        "t" to 't', "تي" to 't', "u" to 'u', "يو" to 'u', "v" to 'v', "في" to 'v',
        "w" to 'w', "دبليو" to 'w', "x" to 'x', "اكس" to 'x', "y" to 'y', "واي" to 'y',
        "z" to 'z', "زد" to 'z', "زي" to 'z',
        "جاي" to 'j', "ايه" to 'a', "اييي" to 'e', "آي" to 'i', "إي" to 'e',
        "إف" to 'f', "آر" to 'r', "إس" to 's', "إم" to 'm', "إن" to 'n',
        "إل" to 'l', "إتش" to 'h', "دبليوو" to 'w',
        "إكس" to 'x', "وايي" to 'y', "كيي" to 'k', "فيي" to 'v',
        "اين" to 'n', "إنن" to 'n', "ايف" to 'f', "اير" to 'r',
        "ايس" to 's', "ايم" to 'm', "ايل" to 'l', "دبل يو" to 'w',
        "ديه" to 'd', "تيه" to 't'
    ).mapKeys { LocalCommands.normalize(it.key) }

    /** أسماء حروف إنجليزية منطوقة عربيًا قد تعني أكثر من حرف؛ لا نحسمها مبكرًا. */
    private val ambiguousEnglishLetterNames: Map<String, List<Char>> = mapOf(
        "جي" to listOf('j', 'g'),
        "اي" to listOf('a', 'e', 'i'),
        "ايه" to listOf('a', 'e'),
        "بي" to listOf('b', 'p'),
        "سي" to listOf('c', 's'),
        "في" to listOf('v', 'f'),
        "زي" to listOf('z', 'g'),
        "كي" to listOf('k', 'q'),
        "او" to listOf('o', 'u'),
        "يو" to listOf('u', 'y'),
        "بيه" to listOf('b', 'p'), "سيه" to listOf('c', 's'),
        "فيه" to listOf('v', 'f'), "كيه" to listOf('k', 'q'),
        "جيه" to listOf('j', 'g')
    ).mapKeys { LocalCommands.normalize(it.key) }

    private fun letterOptions(tok: String): List<Char> = when {
        tok.length == 1 && tok[0].isLetter() -> listOf(tok[0])
        ambiguousEnglishLetterNames.containsKey(tok) -> ambiguousEnglishLetterNames.getValue(tok)
        arabicLetterNames.containsKey(tok) -> listOf(arabicLetterNames.getValue(tok))
        englishLetterNames.containsKey(tok) -> listOf(englishLetterNames.getValue(tok))
        else -> emptyList()
    }

    /**
     * كل صيغ اسم مهجّى داخل الكلام، لا التهجئة وحدها فقط: «ابحث بالواتس
     * جي إي إن إن آي إف إي آر» و«J E N N I F E R» وتهجئة جزئية «J E N N».
     * كلمات مسافة/واصلة تفصل الاسمين، ومكرر/دبل يكرر الحرف السابق.
     * يلزم ٣ حروف على الأقل داخل جملة حتى لا تُبتلع كلمات عادية قصيرة.
     */
    fun parseSpelledNameVariants(input: String): List<String> {
        var text = input.trim()
        val prefixes = listOf(
            "اسمه يتهجى", "اسمها يتهجى", "يتهجى", "التهجئة", "تهجئة",
            "حرف حرف", "بالحروف", "الاسبيلنج", "اسبيلنج", "spelling"
        )
        val normWhole = LocalCommands.normalize(text)
        for (p in prefixes) {
            val np = LocalCommands.normalize(p)
            if (normWhole.startsWith("$np ")) { text = normWhole.removePrefix("$np "); break }
        }
        val tokens = LocalCommands.normalize(text).split(" ").filter { it.isNotEmpty() }
            .flatMap { segmentJoinedLetterNames(it) }
        if (tokens.size < 2) return emptyList()
        val separators = setOf("مسافه", "مسافة", "space", "سبيس", "واصله", "واصلة", "شرطه", "شرطة", "داش", "hyphen", "هايفن")
            .map { LocalCommands.normalize(it) }.toSet()
        val repeaters = setOf("مكرر", "مكرره", "دبل", "double", "مرتين", "مرتان").map { LocalCommands.normalize(it) }.toSet()
        fun isRunToken(tok: String): Boolean =
            tok in separators || tok in repeaters || tok == "و" || letterOptions(tok).isNotEmpty()
        // أطول سلسلة حروف متصلة داخل الجملة
        var bestStart = -1; var bestEnd = -1; var bestLetters = 0
        var i = 0
        while (i < tokens.size) {
            if (!isRunToken(tokens[i])) { i++; continue }
            var j = i; var letters = 0
            while (j < tokens.size && isRunToken(tokens[j])) {
                if (letterOptions(tokens[j]).isNotEmpty()) letters++
                j++
            }
            if (letters > bestLetters) { bestLetters = letters; bestStart = i; bestEnd = j }
            i = j
        }
        if (bestStart < 0) return emptyList()
        val wholeIsSpelling = bestStart == 0 && bestEnd == tokens.size
        if (bestLetters < if (wholeIsSpelling) 2 else 3) return emptyList()
        var variants = listOf("")
        var previousOptions: List<Char> = emptyList()
        for (tok in tokens.subList(bestStart, bestEnd)) {
            when {
                tok == "و" -> Unit
                tok in separators -> variants = variants.map { "$it " }
                tok in repeaters -> {
                    if (previousOptions.isEmpty()) return emptyList()
                    variants = variants.flatMap { v -> previousOptions.map { v + it } }.distinct().take(512)
                }
                else -> {
                    val options = letterOptions(tok)
                    if (options.isEmpty()) return emptyList()
                    previousOptions = options
                    variants = variants.flatMap { v -> options.map { v + it } }.distinct().take(512)
                }
            }
        }
        return variants.map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.replace(" ", "").length >= 2 }.distinct()
    }

    /** يفك كلمة واحدة كتبها التحويل ملتصقة من أسماء حروف، إن أمكن كاملة. */
    private fun segmentJoinedLetterNames(token: String): List<String> {
        if (token.length < 6 || letterOptions(token).isNotEmpty()) return listOf(token)
        val names = (englishLetterNames.keys + ambiguousEnglishLetterNames.keys)
            .filter { it.length >= 2 }.sortedByDescending { it.length }
        fun rec(pos: Int, parts: List<String>): List<String>? {
            if (pos == token.length) return if (parts.size >= 3) parts else null
            for (name in names) {
                if (token.startsWith(name, pos)) {
                    rec(pos + name.length, parts + name)?.let { return it }
                }
            }
            return null
        }
        return rec(0, emptyList()) ?: listOf(token)
    }

    /**
     * يفك تهجئة الاسم: «M O H A M E D» أو «م ح م د» أو «ميم حا ميم دال»
     * أو أسماء حروف إنجليزية منطوقة عربيًا («ايم او اتش…»). يعيد الاسم
     * المجموع أو null إن لم تكن تهجئة (كلمتان فأكثر، كلها حروف مفردة/أسماؤها).
     * كلمة «مسافة/space» تفصل بين الاسم الأول والأخير.
     */
    fun parseSpelledName(input: String): String? =
        parseSpelledNameVariants(input).firstOrNull()

    // ───────────────────────── المطابقة (دوال نقية) ─────────────────────────

    /** يبقي الحروف والأرقام والمسافات فقط بعد التطبيع العربي/اللاتيني. */
    internal fun key(s: String): String =
        LocalCommands.normalize(s).filter { it.isLetterOrDigit() || it == ' ' }
            .replace(Regex("\\s+"), " ").trim()

    /** تطبيع اسم للمقارنة: «ال» التعريف، أبو/ابن، عبد الله/عبدالله، تكرار الحروف. */
    internal fun nameKey(s: String): String {
        val toks = key(s).split(" ").filter { it.isNotEmpty() }.map { stripAl(it) }
        val merged = ArrayList<String>()
        var i = 0
        while (i < toks.size) {
            when {
                toks[i] == "عبد" && i + 1 < toks.size -> { merged.add("عبد" + toks[i + 1]); i += 2 }
                toks[i] == "ابو" || toks[i] == "ابا" -> { merged.add("ابو"); i++ }
                toks[i] == "ابن" || toks[i] == "بن" -> { merged.add("بن"); i++ }
                else -> { merged.add(toks[i]); i++ }
            }
        }
        return merged.joinToString(" ")
    }

    private fun stripAl(t: String): String =
        if (t != "الله" && t.length > 3 && t.startsWith("ال")) t.substring(2) else t

    private val KINSHIP: List<Set<String>> = listOf(
        setOf("امي", "ماما", "الوالده", "والدتي", "ام", "يمه", "يما", "ماميتي", "mom", "mother", "mama", "mum", "mommy"),
        setOf("ابي", "ابوي", "بابا", "الوالد", "والدي", "ابويا", "بابي", "يابا", "dad", "father", "papa", "daddy"),
        setOf("اخوي", "اخي", "اخويا", "اخونا", "brother", "bro"),
        setOf("اختي", "اختى", "اختنا", "sister", "sis"),
        setOf("زوجتي", "حرمتي", "مرتي", "ام العيال", "wife"),
        setOf("زوجي", "رجلي", "ابو العيال", "husband"),
        setOf("خالو", "خالي", "uncle"),
        setOf("عمو", "عمي", "uncle"),
        setOf("خالتو", "خالتي", "aunt"),
        setOf("عمتو", "عمتي", "aunt"),
        setOf("جدي", "grandfather", "grandpa"),
        setOf("جدتي", "حبوبه", "حبوبتي", "grandmother", "grandma")
    ).map { group -> group.map { key(it) }.toSet() }

    /**
     * قاموس نطق أسماء شائعة عربي↔لاتيني (كل مجموعة صيغ للاسم نفسه).
     * يغطي أسماء عربية محفوظة بالإنجليزية وأسماء إنجليزية منطوقة عربيًا.
     */
    private val NAME_EQUIVALENTS: List<Set<String>> = listOf(
        setOf("محمد", "mohamed", "mohammed", "muhammad", "mohammad", "mohamad", "محمّد"),
        setOf("احمد", "ahmed", "ahmad", "ahmet"),
        setOf("محمود", "mahmoud", "mahmud"),
        setOf("علي", "ali", "aly"),
        setOf("عمر", "omar", "omer", "umar"),
        setOf("خالد", "khalid", "khaled"),
        setOf("حسن", "hassan", "hasan"),
        setOf("حسين", "hussein", "hussain", "husain", "hossein"),
        setOf("ابراهيم", "ibrahim", "ebraheem"),
        setOf("يوسف", "yusuf", "yousef", "youssef", "joseph", "جوزيف"),
        setOf("عثمان", "osman", "othman", "uthman", "usman"),
        setOf("عبدالله", "abdullah", "abdalla", "abdallah"),
        setOf("عبدالرحمن", "abdulrahman", "abdelrahman", "abdulrahman"),
        setOf("سعيد", "said", "saeed", "sayeed"),
        setOf("طارق", "tarek", "tariq"),
        setOf("سامي", "sami", "samy"),
        setOf("كريم", "karim", "kareem"),
        setOf("نبيل", "nabil", "nabeel"),
        setOf("وليد", "walid", "waleed"),
        setOf("ياسر", "yasser", "yaser", "yasir"),
        setOf("هشام", "hesham", "hisham"),
        setOf("مصطفى", "mustafa", "mostafa"),
        setOf("حامد", "hamid", "hamed"),
        setOf("الطيب", "altayeb", "eltayeb", "tayeb", "الطيّب"),
        setOf("الامين", "alamin", "elamin", "amin", "امين"),
        setOf("الزبير", "alzubair", "zubair", "zubeir"),
        setOf("الشريف", "alsharif", "sharif", "sherif"),
        setOf("بشير", "bashir", "basheer"),
        setOf("ناصر", "nasser", "naser", "nasir"),
        setOf("فهد", "fahad", "fahd"),
        setOf("سلمان", "salman"),
        setOf("فيصل", "faisal", "faysal"),
        setOf("ماجد", "majed", "majid"),
        setOf("رامي", "rami", "ramy"),
        setOf("زياد", "ziad", "ziyad"),
        setOf("عمار", "ammar", "amar"),
        setOf("بلال", "bilal", "belal"),
        setOf("انس", "anas"),
        setOf("ايمن", "ayman", "aiman"),
        setOf("اشرف", "ashraf"),
        setOf("جمال", "jamal", "gamal"),
        setOf("كمال", "kamal"),
        setOf("صلاح", "salah"),
        setOf("عادل", "adel", "adil"),
        setOf("حاتم", "hatem", "hatim"),
        setOf("وسيم", "wassim", "wasim"),
        setOf("فاطمه", "fatima", "fatimah", "fatma", "فاطمة"),
        setOf("مريم", "mariam", "maryam", "mariam", "ماريام"),
        setOf("سارة", "sarah", "sara", "ساره"),
        setOf("نورة", "noura", "nora", "nura", "نوره"),
        setOf("هند", "hind"),
        setOf("هدى", "huda", "hoda", "هدي"),
        setOf("خديجة", "khadija", "khadijah", "خديجه"),
        setOf("عائشة", "aisha", "ayesha", "عايشه", "عائشه"),
        setOf("زينب", "zainab", "zeinab", "zaynab"),
        setOf("ريم", "reem", "rim"),
        setOf("دانا", "dana"),
        setOf("لينا", "lina", "leena", "lena"),
        setOf("ليلى", "layla", "laila", "leila", "ليلي"),
        setOf("منى", "mona", "muna", "مني"),
        setOf("رنا", "rana"),
        setOf("سلمى", "salma", "selma", "سلمي"),
        setOf("اماني", "amani", "amany"),
        setOf("ايمان", "iman", "eman"),
        setOf("حنان", "hanan"),
        setOf("وفاء", "wafaa", "wafa"),
        setOf("سحر", "sahar"),
        setOf("نادية", "nadia", "nadya", "ناديه"),
        setOf("رشا", "rasha"),
        setOf("دينا", "dina", "deena"),
        setOf("هبة", "heba", "hiba", "هبه"),
        // أسماء إنجليزية منطوقة عربيًا
        setOf("جون", "john", "jon"),
        setOf("مايكل", "michael", "mike", "مايك"),
        setOf("ديفيد", "david"),
        setOf("جيمس", "james", "jim", "جيم"),
        setOf("ماري", "mary", "marie"),
        setOf("انا", "anna", "ana", "anne", "آن", "ان"),
        setOf("بيتر", "peter", "pete"),
        setOf("بول", "paul"),
        setOf("جورج", "george"),
        setOf("كريس", "chris", "كريستوفر", "christopher"),
        setOf("سام", "sam", "ساميول", "samuel"),
        setOf("توم", "tom", "توماس", "thomas"),
        setOf("ليزا", "lisa"),
        setOf("جينيفر", "jennifer", "جين", "jen", "jenny"),
        setOf("روبرت", "robert", "بوب", "bob", "rob"),
        setOf("ويليام", "william", "بيل", "bill", "will"),
        setOf("ريتشارد", "richard", "ريك", "rick"),
        setOf("تشارلز", "charles", "تشارلي", "charlie"),
        setOf("ادوارد", "edward", "اد", "ed"),
        setOf("هنري", "henry"),
        setOf("اليكس", "alex", "الكسندر", "alexander"),
        setOf("كاتي", "katie", "kate", "كيت"),
        setOf("جوليا", "julia", "جولي", "julie"),
        setOf("صوفيا", "sophia", "sofia", "صوفي", "sophie"),
        setOf("ايما", "emma"),
        setOf("اوليفيا", "olivia"),
        setOf("ليام", "liam"),
        setOf("نوح", "noah"),
        setOf("ادم", "adam", "آدم"),
        setOf("ايفا", "eva", "ava", "ايفا"),
        setOf("سارة جون", "sarah john")
    ).map { group -> group.map { nameKey(it) }.toSet() }

    private fun equivalentsOf(token: String): Set<String> {
        val t = nameKey(token)
        val out = LinkedHashSet<String>()
        for (g in NAME_EQUIVALENTS) if (t in g) out.addAll(g)
        for (g in KINSHIP) if (t in g) out.addAll(g)
        return out
    }

    private fun queryVariants(spoken: String): List<String> {
        val spelledVariants = parseSpelledNameVariants(spoken)
        val q = nameKey(spelledVariants.firstOrNull() ?: spoken)
        val out = LinkedHashSet<String>()
        if (q.isEmpty() && spelledVariants.isEmpty()) return emptyList()
        if (q.isNotEmpty()) out.add(q)
        for (v in spelledVariants) out.add(nameKey(v))
        val toks = q.split(" ")
        val first = toks.first()
        // «بأحمد» أو «لأحمد»: احذف حرف الجر الملتصق
        if (first.length > 3 && (first.startsWith("ب") || first.startsWith("ل"))) {
            out.add((listOf(first.substring(1)) + toks.drop(1)).joinToString(" "))
        }
        // بدائل كل كلمة (قرابة/نطق) مع إبقاء بقية الاسم
        for (base in out.toList()) {
            val bt = base.split(" ")
            for (i in bt.indices) {
                for (alt in equivalentsOf(bt[i])) {
                    if (alt.contains(" ")) continue
                    out.add((bt.take(i) + alt + bt.drop(i + 1)).joinToString(" "))
                }
            }
            for (g in KINSHIP) if (base in g) out.addAll(g)
        }
        return out.toList()
    }


    // ───────────────── تحويل صوتي عام عربي ↔ لاتيني ─────────────────
    // القاموس أعلاه يغطي أسماء شائعة، لكن جهات اتصال سها الإنجليزية قد
    // تكون أي اسم. التحويل العام يجعل «جينيفر» تقابل Jennifer و«سارة»
    // تقابل Sarah حتى لو لم يكونا في القاموس، والعكس لتلميح التعرف.

    private val AR_TO_LAT = mapOf(
        'ا' to "a", 'ب' to "b", 'ت' to "t", 'ث' to "th", 'ج' to "j", 'ح' to "h",
        'خ' to "kh", 'د' to "d", 'ذ' to "z", 'ر' to "r", 'ز' to "z", 'س' to "s",
        'ش' to "sh", 'ص' to "s", 'ض' to "d", 'ط' to "t", 'ظ' to "z", 'ع' to "a",
        'غ' to "gh", 'ف' to "f", 'ق' to "q", 'ك' to "k", 'ل' to "l", 'م' to "m",
        'ن' to "n", 'ه' to "h", 'و' to "w", 'ي' to "y"
    )

    /** «جينيفر» → "jynyfr" تقريبًا؛ للمطابقة لا للعرض. */
    internal fun arabicToLatin(word: String): String {
        val w = key(word).replace(" ", "")
        if (w.isEmpty() || w.any { it in 'a'..'z' }) return ""
        val sb = StringBuilder()
        var i = 0
        while (i < w.length) {
            val ch = w[i]
            val next = w.getOrNull(i + 1)
            when {
                // مدّات: «اي» = i طويلة، «او» = o، «يا» بداية = ya
                ch == 'ا' && next == 'ي' -> { sb.append("i"); i += 2 }
                ch == 'ا' && next == 'و' -> { sb.append("o"); i += 2 }
                ch == 'ي' && next == 'ا' && i == 0 -> { sb.append("ya"); i += 2 }
                ch == 'و' && i > 0 -> { sb.append("o"); i++ }
                ch == 'ي' && i > 0 -> { sb.append("i"); i++ }
                ch == 'ة' || ch == 'ه' && i == w.length - 1 -> { sb.append("a"); i++ }
                else -> { sb.append(AR_TO_LAT[ch] ?: ""); i++ }
            }
        }
        return sb.toString()
    }

    private val LAT_DIGRAPHS = listOf(
        "tch" to "تش", "sch" to "ش", "sh" to "ش", "ch" to "تش", "th" to "ث",
        "ph" to "ف", "kh" to "خ", "gh" to "غ", "ck" to "ك", "qu" to "كو",
        "ee" to "ي", "ea" to "ي", "oo" to "و", "ou" to "او", "ow" to "او",
        "ai" to "اي", "ay" to "اي", "ey" to "ي", "ie" to "ي", "ei" to "اي"
    )
    private val LAT_TO_AR = mapOf(
        'a' to "ا", 'b' to "ب", 'c' to "ك", 'd' to "د", 'e' to "ي", 'f' to "ف",
        'g' to "ج", 'h' to "ه", 'i' to "ي", 'j' to "ج", 'k' to "ك", 'l' to "ل",
        'm' to "م", 'n' to "ن", 'o' to "و", 'p' to "ب", 'q' to "ك", 'r' to "ر",
        's' to "س", 't' to "ت", 'u' to "و", 'v' to "ف", 'w' to "و", 'x' to "كس",
        'y' to "ي", 'z' to "ز"
    )

    /** "Jennifer" → «جينيفر» تقريبًا؛ لتلميح التعرف على الكلام وللمطابقة. */
    internal fun latinToArabic(word: String): String {
        val w = word.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        if (w.isEmpty()) return ""
        val sb = StringBuilder()
        var i = 0
        while (i < w.length) {
            // e صامتة في النهاية (Kate, George جزئيًا)
            if (w[i] == 'e' && i == w.length - 1 && w.length > 2) { i++; continue }
            val tri = w.substring(i, minOf(i + 3, w.length))
            val bi = w.substring(i, minOf(i + 2, w.length))
            val dg = LAT_DIGRAPHS.firstOrNull { tri.startsWith(it.first) || bi == it.first }
            if (dg != null && (bi == dg.first || tri.startsWith(dg.first))) {
                sb.append(dg.second); i += dg.first.length; continue
            }
            // c قبل e/i/y تنطق س
            if (w[i] == 'c' && w.getOrNull(i + 1) in listOf('e', 'i', 'y')) {
                sb.append("س"); i++; continue
            }
            // g قبل e/i/y غالبًا ج
            sb.append(LAT_TO_AR[w[i]] ?: "")
            i++
        }
        return sb.toString()
    }

    /** صيغ نطق إضافية لاسم: تحويل كل كلمة للاتيني أو العربي حسب لغتها. */
    internal fun transliterationVariants(name: String): List<String> {
        val toks = nameKey(name).split(" ").filter { it.isNotEmpty() }
        if (toks.isEmpty()) return emptyList()
        val converted = toks.map { tok ->
            when {
                tok.any { it in 'a'..'z' } -> latinToArabic(tok)
                else -> arabicToLatin(tok)
            }
        }
        if (converted.any { it.isBlank() }) return emptyList()
        val joined = converted.joinToString(" ")
        return if (joined == nameKey(name)) emptyList() else listOf(joined)
    }

    /** درجة تطابق اسم جهة الاتصال مع ما نطقه المستخدم: 0 (لا تطابق) إلى 100 (تطابق تام). */
    fun matchScore(contactName: String, spoken: String): Int {
        val name = nameKey(contactName)
        if (name.isEmpty()) return 0
        val variants = queryVariants(spoken)
        var best = 0
        for (q in variants) best = maxOf(best, scoreOne(name, q))
        if (best >= 100) return best
        // اسم جهة الاتصال نفسه قد يكون بصيغة نطق بديلة: جرّب بدائل كلماته أيضًا
        val nToks = name.split(" ")
        for (i in nToks.indices) {
            for (alt in equivalentsOf(nToks[i])) {
                if (alt.contains(" ")) continue
                val altName = (nToks.take(i) + alt + nToks.drop(i + 1)).joinToString(" ")
                for (q in variants) best = maxOf(best, scoreOne(altName, q))
            }
        }
        // تحويل صوتي عام: اسم إنجليزي منطوق عربيًا أو العكس، خارج القاموس
        for (altName in transliterationVariants(name)) {
            for (q in variants) best = maxOf(best, scoreOne(altName, q))
            for (q in variants) {
                for (altQ in transliterationVariants(q)) {
                    best = maxOf(best, scoreOne(altName, altQ))
                }
            }
        }
        for (q in variants) {
            for (altQ in transliterationVariants(q)) {
                best = maxOf(best, scoreOne(name, altQ))
            }
        }
        return best
    }

    private fun scoreOne(name: String, q: String): Int {
        if (q.length < 2) return 0
        val nT = name.split(" ").map { stripAl(it) }
        val qT = q.split(" ").map { stripAl(it) }
        val nn = nT.joinToString(" ")
        val qq = qT.joinToString(" ")
        if (nn == qq) return 100
        val compactName = nn.replace(" ", "")
        val compactQuery = qq.replace(" ", "")
        if (compactQuery.length >= 3 && compactName == compactQuery) return 100
        if (nn.startsWith("$qq ")) return 90
        if (qT.all { it in nT }) return 85
        // تهجئة جزئية: «JENN» بداية Jennifer، أو اسم كامل بمسافة/واصلة
        // منطوق ملتصقًا. درجة قوية لكن دون التطابق التام حتى يُسأل عند تعدد.
        if (compactQuery.length >= 3 && compactName.startsWith(compactQuery)) return if (compactQuery.length >= 4) 78 else 68
        if (compactName.length >= 3 && compactQuery.startsWith(compactName)) return 62
        if (qq.length >= 3 && nn.contains(qq)) return 70
        val whole = similarity(nn, qq)
        val tokenBest = if (qT.size == 1) nT.maxOf { similarity(it, qq) } else 0.0
        val sim = maxOf(whole, tokenBest)
        if (sim >= 0.75) return 40 + (sim * 20).toInt()
        val weakPlain = if (sim >= 0.6) 30 + ((sim - 0.6) * 50).toInt() else 0
        return maxOf(weakPlain, skeletonScore(nT, qT))
    }

    private val AR_MAP = mapOf(
        'ب' to 'b', 'ت' to 't', 'ث' to 'T', 'ج' to 'j', 'ح' to 'h', 'خ' to 'x', 'د' to 'd', 'ذ' to 'T',
        'ر' to 'r', 'ز' to 'z', 'س' to 's', 'ش' to 'S', 'ص' to 's', 'ض' to 'd', 'ط' to 't', 'ظ' to 'z',
        'غ' to 'g', 'ف' to 'f', 'ق' to 'q', 'ك' to 'k', 'ل' to 'l', 'م' to 'm', 'ن' to 'n', 'ه' to 'h',
        'ع' to 'E', 'ا' to 'a'
    )
    private val LAT_MAP = mapOf(
        'b' to 'b', 'c' to 'k', 'd' to 'd', 'f' to 'f', 'g' to 'g', 'h' to 'h', 'j' to 'j', 'k' to 'k',
        'l' to 'l', 'm' to 'm', 'n' to 'n', 'p' to 'b', 'q' to 'q', 'r' to 'r', 's' to 's', 't' to 't',
        'v' to 'f', 'x' to 'x', 'z' to 'z'
    )

    /** هيكل الحروف الساكنة للكلمة (عربي أو لاتيني) مع إسقاط حروف العلة. */
    internal fun skeletonWord(word: String): String {
        val w = word.lowercase(Locale.ROOT)
        val out = StringBuilder()
        var i = 0
        while (i < w.length) {
            val ch = w[i]
            val two = if (i + 1 < w.length) w.substring(i, i + 2) else ""
            var consumed = 1
            var emit: Char? = null
            when {
                two == "kh" -> { emit = 'x'; consumed = 2 }
                two == "sh" -> { emit = 'S'; consumed = 2 }
                two == "th" || two == "dh" -> { emit = 'T'; consumed = 2 }
                two == "gh" -> { emit = 'g'; consumed = 2 }
                two == "ph" -> { emit = 'f'; consumed = 2 }
                two == "ch" -> { emit = 'S'; consumed = 2 }
                two == "ck" -> { emit = 'k'; consumed = 2 }
                ch == 'ع' -> emit = 'E'
                AR_MAP.containsKey(ch) && ch != 'ا' -> emit = AR_MAP[ch]
                ch == 'و' || ch == 'ي' -> if (i == 0) emit = if (ch == 'و') 'w' else 'y'
                LAT_MAP.containsKey(ch) -> emit = LAT_MAP[ch]
                ch == 'w' || ch == 'y' -> if (i == 0) emit = ch
            }
            if (emit != null && (out.isEmpty() || out[out.length - 1] != emit)) out.append(emit)
            i += consumed
        }
        return out.toString()
    }

    private fun skeletonVariants(tokens: List<String>): List<String> {
        val sk = tokens.map { skeletonWord(it) }.filter { it.isNotEmpty() }
        if (sk.isEmpty()) return emptyList()
        val full = sk.joinToString("")
        val noTrailingH = if (full.length > 2 && full.endsWith("h")) full.dropLast(1) else full
        val noAyn = full.replace("E", "")
        return listOf(full, noTrailingH, noAyn, noAyn.removeSuffix("h")).distinct()
    }

    private fun skeletonScore(nameTokens: List<String>, queryTokens: List<String>): Int {
        val q = skeletonVariants(queryTokens)
        if (q.isEmpty()) return 0
        val names = ArrayList<List<String>>()
        names.add(skeletonVariants(nameTokens))
        if (queryTokens.size == 1) for (t in nameTokens) names.add(skeletonVariants(listOf(t)))
        var best = 0.0
        for (n in names) for (a in n) for (b in q) {
            if (a.length < 2 || b.length < 2) continue
            best = maxOf(best, similarity(a, b))
        }
        if (best == 0.0) best = phoneticFallback(nameTokens, queryTokens)
        return when {
            best >= 0.8 -> 50 + ((best - 0.8) * 50).toInt()
            best >= 0.6 -> 30 + ((best - 0.6) * 50).toInt()
            else -> 0
        }
    }

    /**
     * أسماء قصيرة كثيرة حروف العلة («رؤى» ↔ Ruaa/Roaa) هيكل حروفها الساكنة
     * حرف واحد فلا تُقارَن بالهيكل. نقارنها بمفتاح صوتي يحتفظ بحروف العلة
     * مع كلفة منخفضة لاستبدال علّة بعلّة، ويشترط تطابق أول حرف.
     */
    private fun phoneticFallback(nameTokens: List<String>, queryTokens: List<String>): Double {
        val q = phoneticKey(queryTokens.joinToString(""))
        if (q.length < 3) return 0.0
        val names = ArrayList<String>()
        names.add(phoneticKey(nameTokens.joinToString("")))
        if (queryTokens.size == 1) for (t in nameTokens) names.add(phoneticKey(t))
        var best = 0.0
        for (n in names) {
            if (n.length < 3 || n[0] != q[0]) continue
            best = maxOf(best, phoneticSimilarity(n, q))
        }
        // لا نعتمد على هذا المسار وحده لدرجة «تطابق قوي»
        return minOf(best, 0.85)
    }

    private fun isPhoneticVowel(c: Char) = c == 'a' || c == 'u' || c == 'i'

    /** مفتاح صوتي واعٍ بحروف العلة، مشترك بين العربية واللاتينية. */
    internal fun phoneticKey(word: String): String {
        val w = word.lowercase(Locale.ROOT)
        val out = StringBuilder()
        fun add(c: Char) { if (out.isEmpty() || out[out.length - 1] != c) out.append(c) }
        var i = 0
        while (i < w.length) {
            val ch = w[i]
            val two = if (i + 1 < w.length) w.substring(i, i + 2) else ""
            var consumed = 1
            when {
                two == "kh" -> { add('x'); consumed = 2 }
                two == "sh" || two == "ch" -> { add('S'); consumed = 2 }
                two == "th" || two == "dh" -> { add('T'); consumed = 2 }
                two == "gh" -> { add('g'); consumed = 2 }
                two == "ph" -> { add('f'); consumed = 2 }
                two == "ck" -> { add('k'); consumed = 2 }
                ch == 'ا' || ch == 'ى' || ch == 'ع' || ch == 'a' -> add('a')
                ch == 'و' || ch == 'ؤ' || ch == 'o' || ch == 'u' || ch == 'w' -> add('u')
                ch == 'ي' || ch == 'ئ' || ch == 'e' || ch == 'i' || ch == 'y' -> add('i')
                (ch == 'ه' || ch == 'ة' || ch == 'h') && i == w.length - 1 && i > 0 -> {}
                AR_MAP.containsKey(ch) -> add(AR_MAP[ch]!!)
                LAT_MAP.containsKey(ch) -> add(LAT_MAP[ch]!!)
            }
            i += consumed
        }
        return out.toString()
    }

    /** مسافة تحرير موزونة: علّة↔علّة أرخص من أي استبدال آخر. */
    internal fun phoneticSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val d = Array(a.length + 1) { DoubleArray(b.length + 1) }
        for (i in 1..a.length) d[i][0] = d[i - 1][0] + (if (isPhoneticVowel(a[i - 1])) 0.5 else 1.0)
        for (j in 1..b.length) d[0][j] = d[0][j - 1] + (if (isPhoneticVowel(b[j - 1])) 0.5 else 1.0)
        for (i in 1..a.length) for (j in 1..b.length) {
            val x = a[i - 1]; val y = b[j - 1]
            val sub = when {
                x == y -> 0.0
                isPhoneticVowel(x) && isPhoneticVowel(y) -> 0.4
                else -> 1.0
            }
            d[i][j] = minOf(
                d[i - 1][j] + (if (isPhoneticVowel(x)) 0.5 else 1.0),
                d[i][j - 1] + (if (isPhoneticVowel(y)) 0.5 else 1.0),
                d[i - 1][j - 1] + sub
            )
        }
        return 1.0 - d[a.length][b.length] / maxOf(a.length, b.length)
    }

    /** أسماء من جهات الاتصال تُرسل كتلميح للتعرف على الكلام (عربية ولاتينية). */
    fun sampleNames(context: Context, limit: Int = 25): List<String> {
        val cursor = try {
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME, ContactsContract.Contacts.TIMES_CONTACTED),
                "${ContactsContract.Contacts.HAS_PHONE_NUMBER}=1", null,
                "${ContactsContract.Contacts.TIMES_CONTACTED} DESC"
            )
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        val out = ArrayList<String>()
        cursor.use { c ->
            while (c.moveToNext() && out.size < maxOf(limit, 200)) {
                val n = c.getString(0).orEmpty().filter { it.isLetter() || it == ' ' }.trim()
                if (n.length in 2..24 && n.any { it.isLetter() } && n !in out) out.add(n)
            }
        }
        // الأسماء اللاتينية أولًا: هي التي يفشل التحويل فيها، وكانت تضيع
        // خلف أسماء عربية كثيرة الاتصال ثم يقتطعها حد التلميح.
        return out.sortedByDescending { n -> n.any { it in 'a'..'z' || it in 'A'..'Z' } }
            .take(limit)
    }

    /**
     * أسماء جهات الاتصال مع نطقها العربي إن كانت إنجليزية، لتلميح التعرف
     * على الكلام: «Jennifer، جينيفر». التعرف العربي يكتب ما يسمعه عربيًا
     * غالبًا، فالتلميح بالنطق العربي يرفع فهم الأسماء الإنجليزية كثيرًا.
     * لا تُسجَّل هذه الأسماء في سجلات التشخيص.
     */
    fun sampleNamesWithPronunciation(context: Context, limit: Int = 25): List<String> {
        val names = sampleNames(context, limit)
        val out = LinkedHashSet<String>()
        for (n in names) {
            out.add(n)
            if (n.any { it in 'a'..'z' || it in 'A'..'Z' }) {
                for (alt in transliterationVariants(n)) out.add(alt)
            }
        }
        return out.toList()
    }

    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
        }
        return 1.0 - d[a.length][b.length].toDouble() / maxOf(a.length, b.length)
    }

    /**
     * تلميح تحويل ضمن حد الخادم الحالي (٣٠٠ حرف): أسماء جهات الاتصال
     * ونطقها أولًا، ثم أوامر قصيرة. سابقًا كانت الأوامر أولًا فاقتُطع
     * معظم الأسماء قبل أن تصل Whisper أصلًا.
     */
    fun sttHint(namesWithPronunciation: List<String>): String {
        val commands = "دق لي، رسل واتس، افتح البوتيم، هسي الساعة كم، شغل أغنية، تخطي الإعلان، اقرأ الشاشة"
        val out = StringBuilder()
        for (name in namesWithPronunciation) {
            val add = if (out.isEmpty()) name else "، $name"
            if (out.length + add.length > 205) break
            out.append(add)
        }
        if (out.isNotEmpty()) out.append("، ")
        out.append(commands)
        return out.toString().take(290)
    }

    /** يبحث عن صف بيانات واتساب (مكالمة صوتية) لجهة اتصال معيّنة. */
    fun findWhatsAppCallData(context: Context, contactId: Long): Uri? {
        if (contactId <= 0) return null
        val cursor = try {
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data._ID),
                "${ContactsContract.Data.CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                arrayOf(contactId.toString(), WHATSAPP_CALL_MIME),
                null
            )
        } catch (e: SecurityException) {
            null
        } ?: return null
        cursor.use { c ->
            if (c.moveToFirst()) {
                return Uri.parse("content://com.android.contacts/data/${c.getLong(0)}")
            }
        }
        return null
    }

    private const val MIN_SCORE = 50
    private const val WEAK_MIN_SCORE = 30
    private const val AMBIGUITY_MARGIN = 10
}
