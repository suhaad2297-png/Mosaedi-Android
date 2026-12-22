package com.mosaedi.assistant

import android.content.Context

/** تحويل أنواع الأخطاء إلى رسائل عربية للمستخدم. */
object UiText {
    fun aiError(context: Context, kind: AiException.Kind): String = when (kind) {
        // مهلة الخادم قد تعني بدءًا باردًا على Render: رسالة صبورة لا تُخيف المستخدم
        AiException.Kind.TIMEOUT ->
            "الخادم بطيء في الرد، وربما كان نائمًا ويستيقظ الآن. انتظر قليلًا ثم أعد المحاولة."
        AiException.Kind.NOT_CONFIGURED -> context.getString(R.string.err_ai_not_configured)
        AiException.Kind.NO_INTERNET -> context.getString(R.string.err_no_internet)
        AiException.Kind.UNAUTHORIZED -> context.getString(R.string.err_unauthorized)
        AiException.Kind.RATE_LIMITED -> {
            val sec = AiClient.rateLimitRemainingSec()
            if (sec > 0L) "وصلنا لحد الطلبات مؤقتًا. انتظر $sec ثانية ثم أعد المحاولة."
            else context.getString(R.string.err_rate_limited)
        }
        AiException.Kind.AI_UNAVAILABLE -> context.getString(R.string.err_ai_unavailable)
        AiException.Kind.SERVER -> context.getString(R.string.err_server)
        AiException.Kind.BAD_RESPONSE -> context.getString(R.string.err_bad_response)
    }

    /** رسالة أثناء انتظار خادم قد يكون في بدء بارد. */
    fun wakingServer(): String =
        "جارٍ الاتصال بالخادم… إن كان نائمًا فقد يستغرق الاستيقاظ حتى دقيقة، انتظر قليلًا."

    fun inCall(): String = "أنت في مكالمة الآن، لن أستمع حتى تنتهي المكالمة."

    fun speechError(context: Context, kind: VoiceController.ErrorKind, code: Int): String = when (kind) {
        VoiceController.ErrorKind.NO_MATCH -> context.getString(R.string.err_no_match)
        VoiceController.ErrorKind.SPEECH_TIMEOUT -> context.getString(R.string.err_speech_timeout)
        VoiceController.ErrorKind.NETWORK -> context.getString(R.string.err_speech_network)
        VoiceController.ErrorKind.PERMISSION -> context.getString(R.string.err_permission)
        VoiceController.ErrorKind.BUSY -> context.getString(R.string.err_busy)
        VoiceController.ErrorKind.AUDIO -> context.getString(R.string.err_audio)
        VoiceController.ErrorKind.LANGUAGE -> context.getString(R.string.err_language)
        VoiceController.ErrorKind.SERVER -> context.getString(R.string.err_speech_server)
        VoiceController.ErrorKind.OTHER -> context.getString(R.string.err_speech_other, code)
    }
}
