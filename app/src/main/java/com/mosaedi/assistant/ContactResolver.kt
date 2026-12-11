package com.mosaedi.assistant

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract

/** يبحث في جهات الاتصال عن الاسم الذي نطقه المستخدم (يتطلب إذن READ_CONTACTS). */
object ContactResolver {

    data class Contact(val id: Long, val name: String, val number: String)

    sealed class Result {
        data class Found(val contact: Contact) : Result()
        data class Ambiguous(val names: List<String>) : Result()
        /** تطابق ضعيف: نسأل المستخدم «هل تقصد …؟» بدل أن نرفض. */
        data class Maybe(val contact: Contact) : Result()
        object NotFound : Result()
    }

    const val WHATSAPP_CALL_MIME = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"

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

    fun find(context: Context, spokenName: String): Result {
        if (key(spokenName).isEmpty()) return Result.NotFound

        // لكل جهة اتصال: أفضل رقم (نفضّل الجوال) مع درجة تطابق الاسم
        class Candidate(val contact: Contact, val score: Int, val isMobile: Boolean)
        val candidates = LinkedHashMap<Long, Candidate>()
        val cols = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE
        )
        val cursor = try {
            context.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols, null, null, null)
        } catch (e: SecurityException) {
            null
        } ?: return Result.NotFound

        cursor.use { c ->
            val iId = c.getColumnIndexOrThrow(cols[0])
            val iName = c.getColumnIndexOrThrow(cols[1])
            val iNum = c.getColumnIndexOrThrow(cols[2])
            val iType = c.getColumnIndexOrThrow(cols[3])
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                val name = c.getString(iName).orEmpty()
                val number = c.getString(iNum).orEmpty()
                if (name.isBlank() || number.isBlank()) continue
                val sc = matchScore(name, spokenName)
                if (sc < WEAK_MIN_SCORE) continue
                val isMobile = c.getInt(iType) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                val existing = candidates[id]
                if (existing == null || (isMobile && !existing.isMobile)) {
                    candidates[id] = Candidate(Contact(id, name, number), sc, isMobile)
                }
            }
        }
        if (candidates.isEmpty()) return Result.NotFound

        val sorted = candidates.values.sortedByDescending { it.score }
        val top = sorted.first().score
        val best = sorted.filter { it.score == top }
        if (top < MIN_SCORE) {
            // لا تطابق قوي: اعرض أقرب اسم للتأكيد
            return Result.Maybe(best.first().contact)
        }
        return if (best.size == 1) Result.Found(best.first().contact)
        else Result.Ambiguous(best.take(3).map { it.contact.name })
    }

    // ───────────── المطابقة (دوال نقية قابلة للاختبار) ─────────────

    /** يبقي الحروف والأرقام والمسافات فقط (يزيل الرموز والإيموجي) بعد التطبيع العربي. */
    internal fun key(s: String): String =
        LocalCommands.normalize(s).filter { it.isLetterOrDigit() || it == ' ' }
            .replace(Regex("\\s+"), " ").trim()

    private fun stripAl(t: String): String = if (t.length > 3 && t.startsWith("ال")) t.substring(2) else t

    private val KINSHIP: List<Set<String>> = listOf(
        setOf("امي", "ماما", "الوالده", "والدتي", "ام", "يمه", "ماميتي", "mom", "mother", "mama", "mum", "mommy"),
        setOf("ابي", "ابوي", "بابا", "الوالد", "والدي", "ابويا", "بابي", "dad", "father", "papa", "daddy"),
        setOf("اخوي", "اخي", "اخويا", "brother", "bro"),
        setOf("اختي", "اختى", "sister", "sis"),
        setOf("زوجتي", "حرمتي", "مرتي", "wife"),
        setOf("زوجي", "رجلي", "husband")
    )

    private fun queryVariants(spoken: String): List<String> {
        val q = key(spoken)
        val out = LinkedHashSet<String>()
        if (q.isEmpty()) return emptyList()
        out.add(q)
        val toks = q.split(" ")
        val first = toks.first()
        // «بأحمد» أو «لأحمد»: احذف حرف الجر الملتصق
        if (first.length > 3 && (first.startsWith("ب") || first.startsWith("ل"))) {
            out.add((listOf(first.substring(1)) + toks.drop(1)).joinToString(" "))
        }
        for (v in out.toList()) for (g in KINSHIP) if (v in g) out.addAll(g)
        return out.toList()
    }

    /** درجة تطابق اسم جهة الاتصال مع ما نطقه المستخدم: 0 (لا تطابق) إلى 100 (تطابق تام). */
    fun matchScore(contactName: String, spoken: String): Int {
        val name = key(contactName)
        if (name.isEmpty()) return 0
        var best = 0
        for (q in queryVariants(spoken)) best = maxOf(best, scoreOne(name, q))
        return best
    }

    private fun scoreOne(name: String, q: String): Int {
        if (q.length < 2) return 0
        val nT = name.split(" ").map { stripAl(it) }
        val qT = q.split(" ").map { stripAl(it) }
        val nn = nT.joinToString(" ")
        val qq = qT.joinToString(" ")
        if (nn == qq) return 100
        if (nn.startsWith("$qq ")) return 90
        if (qT.all { it in nT }) return 85
        if (qq.length >= 3 && nn.contains(qq)) return 70
        // تقريبي: يعالج أخطاء التعرف على الكلام (مثلًا «احمد» ↔ «أحمد»، «خالد» ↔ «خالدد»)
        val whole = similarity(nn, qq)
        val tokenBest = if (qT.size == 1) nT.maxOf { similarity(it, qq) } else 0.0
        val sim = maxOf(whole, tokenBest)
        if (sim >= 0.75) return 40 + (sim * 20).toInt()
        // عبر الأبجديات: «أحمد» ↔ «Ahmed» (كثيرون يحفظون الأسماء بالإنجليزية)
        val weakPlain = if (sim >= 0.6) 30 + ((sim - 0.6) * 50).toInt() else 0
        return maxOf(weakPlain, skeletonScore(nT, qT))
    }

    private val AR_MAP = mapOf(
        'ب' to 'b', 'ت' to 't', 'ث' to 'T', 'ج' to 'j', 'ح' to 'h', 'خ' to 'x', 'د' to 'd', 'ذ' to 'T',
        'ر' to 'r', 'ز' to 'z', 'س' to 's', 'ش' to 'S', 'ص' to 's', 'ض' to 'd', 'ط' to 't', 'ظ' to 'z',
        'غ' to 'g', 'ف' to 'f', 'ق' to 'q', 'ك' to 'k', 'ل' to 'l', 'م' to 'm', 'ن' to 'n', 'ه' to 'h'
    )
    private val LAT_MAP = mapOf(
        'b' to 'b', 'c' to 'k', 'd' to 'd', 'f' to 'f', 'g' to 'g', 'h' to 'h', 'j' to 'j', 'k' to 'k',
        'l' to 'l', 'm' to 'm', 'n' to 'n', 'p' to 'b', 'q' to 'q', 'r' to 'r', 's' to 's', 't' to 't',
        'v' to 'f', 'x' to 'x', 'z' to 'z'
    )

    /** هيكل الحروف الساكنة للكلمة (عربي أو لاتيني) مع إسقاط الحركات وحروف العلة. */
    internal fun skeletonWord(word: String): String {
        val w = word.lowercase(java.util.Locale.ROOT)
        val out = StringBuilder()
        var i = 0
        while (i < w.length) {
            val ch = w[i]
            val two = if (i + 1 < w.length) w.substring(i, i + 2) else ""
            var consumed = 1
            var emit: Char? = null
            when {
                AR_MAP.containsKey(ch) -> emit = AR_MAP[ch]
                ch == 'و' || ch == 'ي' -> if (i == 0) emit = if (ch == 'و') 'w' else 'y'
                two == "kh" -> { emit = 'x'; consumed = 2 }
                two == "sh" -> { emit = 'S'; consumed = 2 }
                two == "th" || two == "dh" -> { emit = 'T'; consumed = 2 }
                two == "gh" -> { emit = 'g'; consumed = 2 }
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
        // «ة» تُكتب «ه» بعد التطبيع وهي في الإنجليزية حرف علة: «نورة» ↔ Noura
        val noTrailingH = if (full.length > 2 && full.endsWith("h")) full.dropLast(1) else full
        return listOf(full, noTrailingH).distinct()
    }

    private fun skeletonScore(nameTokens: List<String>, queryTokens: List<String>): Int {
        val q = skeletonVariants(queryTokens)
        if (q.isEmpty()) return 0
        // الاسم كاملًا، أو أي كلمة منه إذا كان المنطوق كلمة واحدة
        val names = ArrayList<List<String>>()
        names.add(skeletonVariants(nameTokens))
        if (queryTokens.size == 1) for (t in nameTokens) names.add(skeletonVariants(listOf(t)))
        var best = 0.0
        for (n in names) for (a in n) for (b in q) {
            if (a.length < 2 || b.length < 2) continue
            best = maxOf(best, similarity(a, b))
        }
        return when {
            best >= 0.8 -> 50 + ((best - 0.8) * 50).toInt()
            best >= 0.6 -> 30 + ((best - 0.6) * 50).toInt()
            else -> 0
        }
    }

    /** أسماء من جهات الاتصال تُرسل كتلميح للتعرف على الكلام فيكتب الأسماء بشكل أدق. */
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
            while (c.moveToNext() && out.size < limit) {
                val n = c.getString(0).orEmpty().filter { it.isLetter() || it == ' ' }.trim()
                // الأسماء العربية فقط: تساعد Whisper على كتابتها
                if (n.length in 2..20 && n.any { it in '\u0600'..'\u06FF' }) out.add(n)
            }
        }
        return out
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
}
