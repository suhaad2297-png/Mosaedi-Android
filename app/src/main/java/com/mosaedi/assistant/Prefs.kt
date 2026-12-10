package com.mosaedi.assistant

import android.content.Context

/** إعدادات التطبيق. لا تحتوي أي مفتاح سري للذكاء الاصطناعي؛ رمز الوصول اختياري ويخص خادمك أنت فقط. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("mosaedi_prefs", Context.MODE_PRIVATE)

    var backendUrl: String
        get() = sp.getString(K_URL, null) ?: BuildConfig.DEFAULT_BACKEND_URL
        set(v) = sp.edit().putString(K_URL, v.trim()).apply()

    var appToken: String
        get() = sp.getString(K_TOKEN, "") ?: ""
        set(v) = sp.edit().putString(K_TOKEN, v.trim()).apply()

    var speakReplies: Boolean
        get() = sp.getBoolean(K_SPEAK, true)
        set(v) = sp.edit().putBoolean(K_SPEAK, v).apply()

    var autoListen: Boolean
        get() = sp.getBoolean(K_AUTO, false)
        set(v) = sp.edit().putBoolean(K_AUTO, v).apply()

    var speechRate: Float
        get() = sp.getFloat(K_RATE, 1.0f)
        set(v) = sp.edit().putFloat(K_RATE, v).apply()

    var pitch: Float
        get() = sp.getFloat(K_PITCH, 1.0f)
        set(v) = sp.edit().putFloat(K_PITCH, v).apply()

    /** اسم المساعد: يختاره المستخدم (مثلًا «سعد»)، ويُقرأ في الترحيب ويُرسل للذكاء الاصطناعي. */
    var assistantName: String
        get() = sp.getString(K_NAME, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_NAME
        set(v) = sp.edit().putString(K_NAME, v.trim().take(MAX_NAME_LENGTH).ifEmpty { DEFAULT_NAME }).apply()

    /** تشغيل المساعد تلقائيًا (استماع) عند فتح قفل الشاشة. الافتراضي: مفعّل، ويُطفأ بأمر صوتي أو من الإعدادات. */
    var autoStart: Boolean
        get() = sp.getBoolean(K_AUTOSTART, true) // يعمل دائمًا حتى يطفئه المستخدم
        set(v) = sp.edit().putBoolean(K_AUTOSTART, v).apply()

    var currentConversationId: Long
        get() = sp.getLong(K_CONV, -1L)
        set(v) = sp.edit().putLong(K_CONV, v).apply()

    companion object {
        const val DEFAULT_NAME = "مساعدي"
        const val MAX_NAME_LENGTH = 24
        private const val K_NAME = "assistant_name"
        private const val K_AUTOSTART = "auto_start"
        private const val K_URL = "backend_url"
        private const val K_TOKEN = "app_token"
        private const val K_SPEAK = "speak_replies"
        private const val K_AUTO = "auto_listen"
        private const val K_RATE = "speech_rate"
        private const val K_PITCH = "pitch"
        private const val K_CONV = "current_conversation"
    }
}
