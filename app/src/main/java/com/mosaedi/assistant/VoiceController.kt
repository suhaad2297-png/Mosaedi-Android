package com.mosaedi.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** غلاف حول SpeechRecognizer للتعرف على الكلام العربي. يجب استدعاؤه من الخيط الرئيسي. */
class VoiceController(private val context: Context, private val callback: Callback) {

    enum class ErrorKind { NO_MATCH, SPEECH_TIMEOUT, NETWORK, PERMISSION, BUSY, AUDIO, LANGUAGE, SERVER, OTHER }

    interface Callback {
        fun onListening()
        fun onPartial(text: String)
        fun onResult(text: String)
        fun onError(kind: ErrorKind, code: Int)
    }

    private var recognizer: SpeechRecognizer? = null

    var isListening: Boolean = false
        private set

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun start(languageTag: String = "ar-SA") {
        release()
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(context)
            r.setRecognitionListener(listener)
            recognizer = r
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            }
            isListening = true
            r.startListening(intent)
        } catch (e: SecurityException) {
            isListening = false
            callback.onError(ErrorKind.PERMISSION, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        } catch (e: Exception) {
            isListening = false
            callback.onError(ErrorKind.OTHER, -1)
        }
    }

    /** ينهي التسجيل ويطلب النتيجة من الكلام الذي سُمع حتى الآن. */
    fun finish() {
        recognizer?.stopListening()
    }

    /** يلغي الاستماع دون نتيجة. */
    fun cancel() {
        isListening = false
        recognizer?.cancel()
    }

    fun destroy() {
        release()
    }

    private fun release() {
        isListening = false
        recognizer?.destroy()
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { callback.onListening() }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!isListening) return
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isNotBlank()) callback.onPartial(text)
        }

        override fun onResults(results: Bundle?) {
            if (!isListening) return
            isListening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isBlank()) callback.onError(ErrorKind.NO_MATCH, SpeechRecognizer.ERROR_NO_MATCH) else callback.onResult(text)
        }

        override fun onError(error: Int) {
            if (!isListening) return // خطأ ناتج عن إلغاء مقصود
            isListening = false
            val kind = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> ErrorKind.NO_MATCH
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ErrorKind.SPEECH_TIMEOUT
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> ErrorKind.NETWORK
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ErrorKind.PERMISSION
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> ErrorKind.BUSY
                SpeechRecognizer.ERROR_AUDIO -> ErrorKind.AUDIO
                SpeechRecognizer.ERROR_SERVER -> ErrorKind.SERVER
                12, 13 -> ErrorKind.LANGUAGE // ERROR_LANGUAGE_NOT_SUPPORTED / ERROR_LANGUAGE_UNAVAILABLE
                else -> ErrorKind.OTHER
            }
            callback.onError(kind, error)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
