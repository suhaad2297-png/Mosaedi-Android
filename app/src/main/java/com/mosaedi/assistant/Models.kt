package com.mosaedi.assistant

enum class AssistantState { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

data class ChatMessage(
    val id: Long,
    val conversationId: Long,
    val role: String,
    val content: String,
    /** true إذا كان الرد منفّذًا محليًا (وقت/تاريخ/بطارية/تحية) وليس من الذكاء الاصطناعي. */
    val isLocal: Boolean,
    val createdAt: Long
) {
    val isUser: Boolean get() = role == ROLE_USER

    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
    }
}

data class Conversation(val id: Long, val title: String, val updatedAt: Long)

// ───────────────────────── نماذج النية المحلية ─────────────────────────

/**
 * التطبيق المستهدف صراحةً في كلام المستخدم.
 *
 * قاعدة سلامة: إذا ذُكر تطبيق (مثل BOTIM) تبقى النية عليه ولا تُحوَّل صامتًا
 * إلى WhatsApp أو مكالمة عادية؛ إن لم يدعمه المنفّذ بعدُ يفشل بصوت واضح.
 * [id] ثابت للتخزين/الربط، و[spokenAr] ما يُقرأ على المستخدم.
 */
enum class TargetApp(val id: String, val spokenAr: String) {
    PHONE("phone", "مكالمة عادية"),
    WHATSAPP("whatsapp", "الواتساب"),
    BOTIM("botim", "البوتيم"),
    IMO("imo", "الإيمو"),
    SMS("sms", "رسالة نصية"),
    YOUTUBE("youtube", "يوتيوب");

    companion object {
        fun fromId(id: String?): TargetApp? =
            entries.firstOrNull { it.id == id?.trim()?.lowercase(java.util.Locale.ROOT) }

        /** تطبيق منطوق عربيًا/إنجليزيًا في جواب سؤال واحد. */
        fun fromSpoken(text: String): TargetApp? {
            val n = LocalCommands.normalize(text)
            return when {
                listOf("واتس", "واتساب", "whatsapp").any { n.contains(it) } -> WHATSAPP
                listOf("بوتيم", "botim").any { n.contains(it) } -> BOTIM
                listOf("ايمو", "إيمو", "imo").any { LocalCommands.normalize(it) in n } -> IMO
                else -> null
            }
        }
    }
}

enum class MediaKind { SURAH, QURAN, SONG, GENERAL }

/**
 * نية مفهومة محليًا دون إنترنت. الحقول الناقصة (null) تعني أن الحوار
 * (انظر ConversationDialogue في Confirmation.kt) يسأل عنها سؤالًا واحدًا،
 * ولا تعني افتراض قيمة من عندنا.
 */
sealed class LocalIntent {
    /** اتصال بشخص؛ [app] null = لم يُذكر تطبيق بعد. [contact] null = ضمير («دق ليهو») أو ناقص. */
    data class Call(val contact: String?, val app: TargetApp?, val video: Boolean = false) : LocalIntent()

    /** إرسال رسالة؛ [text] هو النص الأصلي كما نُطق قدر الإمكان. */
    data class SendMessage(val contact: String?, val app: TargetApp?, val text: String?) : LocalIntent()

    data class OpenApp(val app: TargetApp) : LocalIntent()

    /** تشغيل محتوى (سورة/أغنية/…) عبر يوتيوب؛ [query] نص البحث. */
    data class PlayMedia(val query: String, val kind: MediaKind) : LocalIntent()

    /** بحث عن شخص وفتح محادثته فقط، دون اتصال أو إرسال. */
    data class OpenChat(val contact: String?, val app: TargetApp?) : LocalIntent()

    object AskTime : LocalIntent()

    /** قراءة الإشعارات/الجديد؛ [app] null = كل التطبيقات. */
    data class ReadNotifications(val app: TargetApp?) : LocalIntent()
}

// ───────────────────────── جهات الاتصال والأسماء المستعارة ─────────────────────────

/** رقم واحد لجهة اتصال، مع وسمه (جوال/بيت/عمل) إن وُجد. */
data class PhoneOption(val number: String, val label: String = "", val isMobile: Boolean = false) {
    /** آخر أربعة أرقام لتمييز الرقم صوتيًا دون قراءة الرقم كاملًا إلا عند الحاجة. */
    val lastDigits: String get() = number.filter { it.isDigit() }.takeLast(4)
}

/** جهة اتصال مرشحة كما يعرفها المنسق/التخزين، بكل أرقامها وأسمائها المستعارة. */
data class ContactChoice(
    val id: Long,
    val displayName: String,
    val numbers: List<PhoneOption>,
    val aliases: List<String> = emptyList()
)

/** اسم مستعار محلي يعلّمه المستخدم («الحاج» = فلان). الربط بالتخزين على المنسق. */
data class ContactAlias(val contactId: Long, val alias: String, val createdAtMillis: Long = 0L)

/**
 * واجهة حفظ الأسماء المستعارة. ينفّذها المنسق فوق التخزين المحلي
 * (Prefs/قاعدة البيانات) ويمرّرها إلى ContactResolver.findDetailed.
 */
interface ContactAliasStore {
    fun aliasesFor(contactId: Long): List<String>
    fun allAliases(): Map<Long, List<String>>
    fun saveAlias(alias: ContactAlias)
    fun removeAlias(contactId: Long, alias: String)
}

/** تنفيذ ذاكري مرجعي للاختبار وللاستخدام المؤقت قبل ربط التخزين الدائم. */
class InMemoryContactAliasStore(initial: List<ContactAlias> = emptyList()) : ContactAliasStore {
    private val items = initial.toMutableList()

    override fun aliasesFor(contactId: Long): List<String> =
        items.filter { it.contactId == contactId }.map { it.alias }

    override fun allAliases(): Map<Long, List<String>> =
        items.groupBy({ it.contactId }, { it.alias })

    override fun saveAlias(alias: ContactAlias) {
        val clean = alias.alias.trim()
        if (clean.isEmpty()) return
        items.removeAll { it.contactId == alias.contactId && it.alias.equals(clean, ignoreCase = true) }
        items.add(alias.copy(alias = clean))
    }

    override fun removeAlias(contactId: Long, alias: String) {
        items.removeAll { it.contactId == contactId && it.alias.equals(alias.trim(), ignoreCase = true) }
    }
}
