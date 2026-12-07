package com.mosaedi.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** الرد الصوتي عبر Text-To-Speech بالعربية. */
class TtsController(context: Context, private val listener: Listener) : TextToSpeech.OnInitListener {

    interface Listener {
        fun onInitResult(ready: Boolean, arabicAvailable: Boolean)
        fun onSpeakStart()
        fun onSpeakDone()
    }

    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var ready = false
    private var counter = 0
    private var pending: Triple<String, Float, Float>? = null

    var arabicAvailable: Boolean = false
        private set

    override fun onInit(status: Int) {
        val tts = engine ?: return
        if (status != TextToSpeech.SUCCESS) {
            listener.onInitResult(false, false)
            return
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { main.post { listener.onSpeakStart() } }
            override fun onDone(utteranceId: String?) { main.post { listener.onSpeakDone() } }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onError(utteranceId: String?) { main.post { listener.onSpeakDone() } }

            override fun onError(utteranceId: String?, errorCode: Int) { main.post { listener.onSpeakDone() } }
        })
        arabicAvailable = listOf(Locale("ar"), Locale("ar", "SA")).any {
            val r = tts.setLanguage(it)
            r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        }
        ready = true
        listener.onInitResult(true, arabicAvailable)
        pending?.let { (text, rate, pitch) ->
            pending = null
            speak(text, rate, pitch)
        }
    }

    fun speak(text: String, rate: Float, pitch: Float) {
        val tts = engine
        if (tts == null || !ready) {
            pending = Triple(text, rate, pitch)
            return
        }
        tts.setSpeechRate(rate)
        tts.setPitch(pitch)
        val limit = TextToSpeech.getMaxSpeechInputLength() - 1
        val result = tts.speak(text.take(limit), TextToSpeech.QUEUE_FLUSH, null, "mosaedi_${counter++}")
        if (result == TextToSpeech.ERROR) listener.onSpeakDone()
    }

    fun stop() {
        pending = null
        engine?.stop()
    }

    fun shutdown() {
        pending = null
        engine?.stop()
        engine?.shutdown()
        engine = null
        ready = false
    }
}
