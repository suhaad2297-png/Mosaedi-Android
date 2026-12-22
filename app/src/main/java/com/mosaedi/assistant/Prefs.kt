package com.mosaedi.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * تشفير نصوص حساسة بمفتاح AES-GCM داخل Android Keystore (دون أي مكتبة خارجية).
 * الصيغة: "enc:v1:" + Base64(IV) + ":" + Base64(ciphertext).
 * يستخدمه Prefs (رمز الخادم) وChatDb (نصوص المحادثات وعناوينها).
 * عند فشل Keystore (نادر جدًا) يعيد encrypt القيمة كما هي حتى لا يفقد المستخدم
 * بياناته، ويعيد decrypt النص الأصلي إن لم يكن مشفرًا (توافق مع بيانات قديمة).
 */
internal object SecureStore {
    private const val PREFIX = "enc:v1:"
    private const val ALIAS = "mosaedi_store_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty() || isEncrypted(plain)) return plain
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ct = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            "$PREFIX$iv:$ct"
        } catch (e: Exception) {
            plain // لا نضيّع البيانات إن تعذر Keystore؛ يُسجَّل الفشل في سجل التشخيص عند الاستدعاء
        }
    }

    fun decrypt(stored: String): String {
        if (!isEncrypted(stored)) return stored
        return try {
            val parts = stored.removePrefix(PREFIX).split(":", limit = 2)
            if (parts.size != 2) return ""
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            "" // مفتاح تغيّر/بيانات تالفة: لا نعرض نصًا مشفرًا للمستخدم
        }
    }
}

/** إعدادات التطبيق. لا تحتوي أي مفتاح سري للذكاء الاصطناعي؛ رمز الوصول اختياري ويخص خادمك أنت فقط، ويُحفظ مشفرًا. */
class Prefs(context: Context) : ContactAliasStore {
    private val sp = context.applicationContext.getSharedPreferences("mosaedi_prefs", Context.MODE_PRIVATE)

    var backendUrl: String
        get() = sp.getString(K_URL, null) ?: BuildConfig.DEFAULT_BACKEND_URL
        set(v) = sp.edit().putString(K_URL, v.trim()).apply()

    /** رمز الخادم: يُحفظ مشفرًا بـ Keystore. قيمة قديمة صريحة تُرحَّل تلقائيًا عند أول قراءة. */
    var appToken: String
        get() {
            val stored = sp.getString(K_TOKEN, "") ?: ""
            if (stored.isEmpty()) return ""
            if (!SecureStore.isEncrypted(stored)) {
                // ترحيل من التخزين الصريح القديم
                sp.edit().putString(K_TOKEN, SecureStore.encrypt(stored)).apply()
                return stored
            }
            return SecureStore.decrypt(stored)
        }
        set(v) {
            val clean = v.trim()
            sp.edit().putString(K_TOKEN, if (clean.isEmpty()) "" else SecureStore.encrypt(clean)).apply()
        }

    /** معرّف تثبيت عشوائي لتحديد معدل الخادم لكل جهاز؛ لا يرتبط بهوية المستخدم ولا يُعرض. */
    val deviceId: String
        get() {
            val stored = sp.getString(K_DEVICE_ID, null)
            if (!stored.isNullOrBlank()) return stored
            val created = UUID.randomUUID().toString()
            sp.edit().putString(K_DEVICE_ID, created).apply()
            return created
        }

    var speakReplies: Boolean
        get() = sp.getBoolean(K_SPEAK, true)
        set(v) = sp.edit().putBoolean(K_SPEAK, v).apply()

    var autoListen: Boolean
        get() = sp.getBoolean(K_AUTO, false)
        set(v) = sp.edit().putBoolean(K_AUTO, v).apply()

    var speechRate: Float
        get() = sp.getFloat(K_RATE, 0.95f)
        set(v) = sp.edit().putFloat(K_RATE, v).apply()

    var pitch: Float
        get() = sp.getFloat(K_PITCH, 1.0f)
        set(v) = sp.edit().putFloat(K_PITCH, v).apply()

    /** اسم المساعد: يختاره المستخدم (مثلًا «سعد»)، ويُقرأ في الترحيب ويُرسل للذكاء الاصطناعي. */
    var assistantName: String
        get() = sp.getString(K_NAME, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_NAME
        set(v) { sp.edit().putString(K_NAME, v.trim().take(MAX_NAME_LENGTH).ifEmpty { DEFAULT_NAME }).commit() }

    /** تشغيل المساعد تلقائيًا (استماع) عند فتح قفل الشاشة. الافتراضي: مفعّل، ويُطفأ بأمر صوتي أو من الإعدادات. */
    var autoStart: Boolean
        get() = sp.getBoolean(K_AUTOSTART, true) // يعمل دائمًا حتى يطفئه المستخدم
        // commit: حالة إعداد حرجة لا يجوز أن تضيع إن قتل EMUI العملية قبل كتابة apply
        set(v) { sp.edit().putBoolean(K_AUTOSTART, v).commit() }

    var currentConversationId: Long
        get() = sp.getLong(K_CONV, -1L)
        set(v) = sp.edit().putLong(K_CONV, v).apply()

    /** اسم صوت النطق العربي المختار من الإعدادات (فارغ = اختيار تلقائي لأعلى جودة). */
    var ttsVoiceName: String
        get() = sp.getString(K_TTS_VOICE, "") ?: ""
        set(v) = sp.edit().putString(K_TTS_VOICE, v.trim()).apply()

    /**
     * مدة الصمت (مللي ثانية) التي تنهي التسجيل بعد الكلام. أطول من المعتاد
     * لأن صوت المستخدم واطٍ ووقفاته أطول؛ قابلة للضبط من الإعدادات (1200..5000).
     */
    var silenceStopMs: Long
        get() = sp.getLong(K_SILENCE, DEFAULT_SILENCE_STOP_MS).coerceIn(1_200L, 5_000L)
        set(v) = sp.edit().putLong(K_SILENCE, v.coerceIn(1_200L, 5_000L)).apply()

    /**
     * تأكيد يدوي أن المستخدم ضبط تشغيل التطبيق عند الشركة المصنعة
     * (هواوي: تعطيل الإدارة التلقائية وتفعيل التشغيل التلقائي/الثانوي/الخلفية).
     * لا توجد واجهة Android تكشف هذا الإعداد، فلا يدّعي المعالج معرفته:
     * يبقى «ناقصًا» حتى يؤكده المستخدم بنفسه بعد ضبطه.
     */
    var manufacturerAutostartConfirmed: Boolean
        get() = sp.getBoolean(K_OEM_AUTOSTART, false)
        set(v) { sp.edit().putBoolean(K_OEM_AUTOSTART, v).commit() }

    /** آخر طلب تشغيل يوتيوب ووقته، حتى يفهم «شغل الأغنية» وحده إشارةً له. */
    var lastMediaQuery: String
        get() = sp.getString(K_LAST_MEDIA, "") ?: ""
        set(v) = sp.edit().putString(K_LAST_MEDIA, v.trim().take(160))
            .putLong(K_LAST_MEDIA_AT, System.currentTimeMillis()).apply()

    val lastMediaAt: Long get() = sp.getLong(K_LAST_MEDIA_AT, 0L)

    /** كلمة التنبيه «مساعدي»: استماع محلي دائم في الخلفية. الافتراضي مفعّل. */
    var wakeWordEnabled: Boolean
        get() = sp.getBoolean(K_WAKE_ENABLED, true)
        set(v) { sp.edit().putBoolean(K_WAKE_ENABLED, v).commit() }

    /** الاسم الذي سُجلت به عيّنات كلمة التنبيه؛ قديمًا كان دائمًا «مساعدي». */
    val wakeTemplatesName: String
        get() = sp.getString(K_WAKE_TEMPLATES_NAME, null)?.takeIf { it.isNotBlank() }
            ?: if (wakeTemplatesCount > 0) DEFAULT_NAME else assistantName

    /** كلمة التنبيه تتبع اسم المساعد المختار نفسه، بلا التباس. */
    val wakeNameMatchesAssistant: Boolean
        get() = WakeWord.templatesMatchName(wakeTemplatesName, assistantName)

    /** عيّنات محفوظة لكن فك تشفيرها/قراءتها يفشل: حالة مختلفة عن عدم التسجيل. */
    fun wakeTemplatesUnreadable(): Boolean {
        val stored = sp.getString(K_WAKE_TEMPLATES, "") ?: ""
        return stored.isNotEmpty() && rawWakeTemplates().size < 3
    }

    /** آخر تنبيه نقص إعداد وبصمته، محفوظان حتى لا يتكرر التنبيه كل رجوع. */
    var setupWarnSignature: String
        get() = sp.getString(K_SETUP_WARN_SIG, "") ?: ""
        set(v) { sp.edit().putString(K_SETUP_WARN_SIG, v).commit() }
    var setupWarnAt: Long
        get() = sp.getLong(K_SETUP_WARN_AT, 0L)
        set(v) { sp.edit().putLong(K_SETUP_WARN_AT, v).commit() }

    /** كل العيّنات القابلة للقراءة بصرف النظر عن الاسم المسجلة به. */
    fun rawWakeTemplates(): List<WakeWord.Template> {
        val raw = SecureStore.decrypt(sp.getString(K_WAKE_TEMPLATES, "") ?: "")
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { WakeWord.Template.deserialize(it) }
    }

    /** بصمات كلمة التنبيه لاسم المساعد الحالي فقط، مشفرة محليًا لا تغادر الجهاز. */
    fun wakeTemplates(): List<WakeWord.Template> =
        if (wakeNameMatchesAssistant) rawWakeTemplates() else emptyList()

    /**
     * يحفظ ثم يقرأ راجعًا من التخزين ويتحقق من العدد؛ لا نجاح معلن
     * قبل قراءة فعلية. يعيد عدد العيّنات المقروءة راجعة (٠ عند الفشل).
     */
    fun saveWakeTemplates(
        templates: List<WakeWord.Template>,
        name: String = assistantName
    ): Int {
        val raw = templates.joinToString("\n") { it.serialize() }
        val committed = sp.edit()
            .putString(K_WAKE_TEMPLATES, if (raw.isEmpty()) "" else SecureStore.encrypt(raw))
            .putString(K_WAKE_TEMPLATES_NAME, name.trim())
            .putLong(K_WAKE_TEMPLATES_AT, System.currentTimeMillis())
            .putInt(K_WAKE_TEMPLATES_COUNT, templates.size)
            .commit()
        if (!committed) return 0
        return wakeTemplates().size
    }

    fun clearWakeTemplates() {
        sp.edit().remove(K_WAKE_TEMPLATES).remove(K_WAKE_TEMPLATES_NAME)
            .putLong(K_WAKE_TEMPLATES_AT, System.currentTimeMillis())
            .putInt(K_WAKE_TEMPLATES_COUNT, 0)
            .commit()
    }

    /** طابع آخر حفظ للعيّنات؛ حلقة الكشف تراقبه لتعيد التحميل دون إعادة تشغيل. */
    val wakeTemplatesUpdatedAt: Long get() = sp.getLong(K_WAKE_TEMPLATES_AT, 0L)

    /** عدد العيّنات المحفوظة دون فك تشفير، للتشخيص والإشعار. */
    val wakeTemplatesCount: Int get() = sp.getInt(K_WAKE_TEMPLATES_COUNT, -1)

    /** إعلان الإشعارات الواردة صوتيًا (تقرأه خدمة الإشعارات عند ربطها). */
    var readNotifications: Boolean
        get() = sp.getBoolean(K_READ_NOTIF, true)
        set(v) = sp.edit().putBoolean(K_READ_NOTIF, v).apply()

    // ───────── رمز جلسة الاستماع التلقائي ─────────
    // MainActivity مصدّرة (Launcher)، فلا يجوز أن يبدأ الاستماع لمجرد وصول
    // extra باسم mosaedi_auto_listen من أي تطبيق. الخدمة الداخلية تصدر رمزًا
    // عشوائيًا أحادي الاستعمال قصير العمر وتحفظه هنا (تخزين خاص بالتطبيق)،
    // وMainActivity لا تستمع تلقائيًا إلا برمز مطابق لم يُستهلك ولم ينتهِ.

    /** يصدر رمز جلسة جديدًا (يلغي أي رمز سابق) ويعيده ليُرفق بـ Intent داخلي. */
    fun issueListenToken(ttlMs: Long = LISTEN_TOKEN_TTL_MS): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        sp.edit()
            .putString(K_LISTEN_TOKEN, token)
            .putLong(K_LISTEN_TOKEN_EXPIRY, System.currentTimeMillis() + ttlMs)
            .commit() // commit: يجب أن يصل قبل أن يصل الـ Intent إلى MainActivity
        return token
    }

    /** يتحقق من الرمز ويستهلكه (يُحذف سواء صحّ أم لا، فلا يُعاد استعماله). */
    fun consumeListenToken(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        val stored = sp.getString(K_LISTEN_TOKEN, null)
        val expiry = sp.getLong(K_LISTEN_TOKEN_EXPIRY, 0L)
        sp.edit().remove(K_LISTEN_TOKEN).remove(K_LISTEN_TOKEN_EXPIRY).apply()
        if (stored.isNullOrEmpty() || System.currentTimeMillis() > expiry) return false
        // مقارنة ثابتة الزمن تقريبًا
        var diff = stored.length xor candidate.length
        for (i in 0 until minOf(stored.length, candidate.length)) {
            diff = diff or (stored[i].code xor candidate[i].code)
        }
        return diff == 0
    }

    // أسماء مستعارة لجهات الاتصال، مشفرة محليًا (لا تغادر الجهاز)
    override fun aliasesFor(contactId: Long): List<String> = allAliases()[contactId].orEmpty()
    override fun allAliases(): Map<Long, List<String>> {
        val raw = SecureStore.decrypt(sp.getString(K_ALIASES, "") ?: "")
        if (raw.isBlank()) return emptyMap()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split("\t", limit = 2)
            val id = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val alias = parts.getOrNull(1)?.trim().orEmpty()
            if (alias.isEmpty()) null else id to alias
        }.groupBy({ it.first }, { it.second })
    }
    override fun saveAlias(alias: ContactAlias) {
        val clean = alias.alias.trim().replace("\t", " ").replace("\n", " ")
        if (clean.isEmpty()) return
        val all = allAliases().toMutableMap()
        val list = (all[alias.contactId].orEmpty() + clean).distinctBy { it.lowercase() }
        all[alias.contactId] = list
        persistAliases(all)
    }
    override fun removeAlias(contactId: Long, alias: String) {
        val all = allAliases().toMutableMap()
        all[contactId] = all[contactId].orEmpty().filterNot { it.equals(alias.trim(), true) }
        persistAliases(all)
    }
    private fun persistAliases(all: Map<Long, List<String>>) {
        val raw = all.entries.flatMap { (id, aliases) -> aliases.map { "$id\t$it" } }.joinToString("\n")
        sp.edit().putString(K_ALIASES, if (raw.isEmpty()) "" else SecureStore.encrypt(raw)).apply()
    }

    companion object {
        const val DEFAULT_NAME = "مساعدي"
        const val MAX_NAME_LENGTH = 24
        const val DEFAULT_SILENCE_STOP_MS = 2_400L
        /** عمر رمز الجلسة: يكفي لضغط إشعار التنبيه، ولا يصلح لإعادة استعمال لاحقة. */
        const val LISTEN_TOKEN_TTL_MS = 5 * 60_000L
        private const val K_NAME = "assistant_name"
        private const val K_AUTOSTART = "auto_start"
        private const val K_URL = "backend_url"
        private const val K_TOKEN = "app_token"
        private const val K_DEVICE_ID = "device_id"
        private const val K_SPEAK = "speak_replies"
        private const val K_AUTO = "auto_listen"
        private const val K_RATE = "speech_rate"
        private const val K_PITCH = "pitch"
        private const val K_TTS_VOICE = "tts_voice_name"
        private const val K_CONV = "current_conversation"
        private const val K_ALIASES = "contact_aliases_enc"
        private const val K_SILENCE = "silence_stop_ms"
        private const val K_OEM_AUTOSTART = "oem_autostart_confirmed"
        private const val K_LAST_MEDIA = "last_media_query"
        private const val K_LAST_MEDIA_AT = "last_media_at"
        private const val K_READ_NOTIF = "notif_announce_enabled" // نفس مفتاح MosaediNotificationListenerService.Keys
        private const val K_WAKE_ENABLED = "wake_word_enabled"
        private const val K_WAKE_TEMPLATES = "wake_templates_enc"
        private const val K_WAKE_TEMPLATES_AT = "wake_templates_at"
        private const val K_WAKE_TEMPLATES_COUNT = "wake_templates_count"
        private const val K_WAKE_TEMPLATES_NAME = "wake_templates_name"
        private const val K_SETUP_WARN_SIG = "setup_warn_signature"
        private const val K_SETUP_WARN_AT = "setup_warn_at"
        private const val K_LISTEN_TOKEN = "listen_session_token"
        private const val K_LISTEN_TOKEN_EXPIRY = "listen_session_token_expiry"
    }
}
