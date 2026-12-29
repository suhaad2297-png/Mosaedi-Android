package com.mosaedi.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * غلاف SpeechRecognizer للتعرف على الكلام العربي.
 * يتحقق من توفر خدمة التعرف قبل إنشاء الجلسة، ويحوّل أخطاء البدء المتزامنة
 * إلى callback واضح بدل ترك الواجهة في حالة «جاري الاستماع» بلا خدمة فعالة.
 */
class VoiceController(private val context: Context, private val callback: Callback) {

    enum class ErrorKind { NO_MATCH, SPEECH_TIMEOUT, NETWORK, PERMISSION, BUSY, AUDIO, LANGUAGE, SERVER, OTHER }

    interface Callback {
        fun onListening()
        fun onPartial(text: String)
        fun onResult(text: String)
        fun onError(kind: ErrorKind, code: Int)
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var languageAttempts: List<String> = LANGUAGE_CHAIN
    private var busyRetried = false

    var isListening: Boolean = false
        private set

    fun isAvailable(): Boolean =
        try {
            SpeechRecognizer.isRecognitionAvailable(context)
        } catch (_: Exception) {
            false
        }

    fun start(languageTag: String = "ar-SA") {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { start(languageTag) }
            return
        }
        languageAttempts = (listOf(languageTag) + LANGUAGE_CHAIN).distinct()
        busyRetried = false
        startAttempt()
    }

    private fun startAttempt() {
        release()
        if (!isAvailable()) {
            callback.onError(ErrorKind.OTHER, -2)
            return
        }

        val languageTag = languageAttempts.firstOrNull() ?: "ar"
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
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2_800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2_200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 600L)
            }

            // تُضبط قبل startListening لأن بعض الخدمات ترسل callback سريعًا جدًا.
            isListening = true
            r.startListening(intent)
        } catch (e: SecurityException) {
            isListening = false
            releaseRecognizerOnly()
            callback.onError(ErrorKind.PERMISSION, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        } catch (e: IllegalStateException) {
            isListening = false
            releaseRecognizerOnly()
            callback.onError(ErrorKind.BUSY, SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        } catch (e: Exception) {
            isListening = false
            releaseRecognizerOnly()
            callback.onError(ErrorKind.OTHER, -1)
        }
    }

    fun finish() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { finish() }
            return
        }
        try {
            recognizer?.stopListening()
        } catch (_: Exception) {
            isListening = false
            callback.onError(ErrorKind.OTHER, -3)
        }
    }

    fun cancel() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { cancel() }
            return
        }
        isListening = false
        languageAttempts = emptyList()
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
            releaseRecognizerOnly()
        }
    }

    fun destroy() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { destroy() }
            return
        }
        release()
    }

    private fun releaseRecognizerOnly() {
        try { recognizer?.destroy() } catch (_: Exception) { }
        recognizer = null
    }

    private fun release() {
        isListening = false
        releaseRecognizerOnly()
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (isListening) callback.onListening()
        }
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
            if (text.isBlank()) callback.onError(ErrorKind.NO_MATCH, SpeechRecognizer.ERROR_NO_MATCH)
            else callback.onResult(text)
            releaseRecognizerOnly()
        }

        override fun onError(error: Int) {
            if (!isListening) return
            val kind = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> ErrorKind.NO_MATCH
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ErrorKind.SPEECH_TIMEOUT
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> ErrorKind.NETWORK
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ErrorKind.PERMISSION
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> ErrorKind.BUSY
                SpeechRecognizer.ERROR_AUDIO -> ErrorKind.AUDIO
                SpeechRecognizer.ERROR_SERVER -> ErrorKind.SERVER
                12, 13 -> ErrorKind.LANGUAGE
                else -> ErrorKind.OTHER
            }

            if (kind == ErrorKind.LANGUAGE && languageAttempts.size > 1) {
                languageAttempts = languageAttempts.drop(1)
                isListening = false
                main.post { startAttempt() }
                return
            }
            if (kind == ErrorKind.BUSY && !busyRetried) {
                busyRetried = true
                isListening = false
                main.postDelayed({ startAttempt() }, 450)
                return
            }

            isListening = false
            releaseRecognizerOnly()
            callback.onError(kind, error)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    companion object {
        val LANGUAGE_CHAIN = listOf("ar-SA", "ar-EG", "ar-SD", "ar")
    }
}
