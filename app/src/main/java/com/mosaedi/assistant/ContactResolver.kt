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
                if (sc < MIN_SCORE) continue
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
        setOf("امي", "ماما", "الوالده", "والدتي", "ام", "يمه", "ماميتي"),
        setOf("ابي", "ابوي", "بابا", "الوالد", "والدي", "ابويا", "بابي"),
        setOf("اخوي", "اخي", "اخويا"),
        setOf("اختي", "اختى"),
        setOf("زوجتي", "حرمتي", "مرتي"),
        setOf("زوجي", "رجلي")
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
        return if (sim >= 0.75) 40 + (sim * 20).toInt() else 0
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
}
