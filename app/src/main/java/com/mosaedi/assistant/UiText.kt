package com.mosaedi.assistant

import android.content.Context

/** تحويل أنواع الأخطاء إلى رسائل عربية للمستخدم. */
object UiText {
    fun aiError(context: Context, kind: AiException.Kind): String = context.getString(
        when (kind) {
            AiException.Kind.NOT_CONFIGURED -> R.string.err_ai_not_configured
            AiException.Kind.NO_INTERNET -> R.string.err_no_internet
            AiException.Kind.TIMEOUT -> R.string.err_timeout
            AiException.Kind.UNAUTHORIZED -> R.string.err_unauthorized
            AiException.Kind.RATE_LIMITED -> R.string.err_rate_limited
            AiException.Kind.AI_UNAVAILABLE -> R.string.err_ai_unavailable
            AiException.Kind.SERVER -> R.string.err_server
            AiException.Kind.BAD_RESPONSE -> R.string.err_bad_response
        }
    )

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
