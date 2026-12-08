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
        val q = LocalCommands.normalize(spokenName)
        if (q.isEmpty()) return Result.NotFound
        val qTokens = q.split(" ")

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
                val sc = score(LocalCommands.normalize(name), q, qTokens)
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

    internal fun score(normalizedName: String, q: String, qTokens: List<String>): Int {
        if (normalizedName == q) return 100
        if (normalizedName.startsWith("$q ")) return 90
        if (normalizedName.contains(q)) return 80
        val nameTokens = normalizedName.split(" ")
        if (qTokens.all { it in nameTokens }) return 70
        return 0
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

    private const val MIN_SCORE = 70
}
