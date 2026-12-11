package com.mosaedi.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * الرد الصوتي عبر Text-To-Speech بالعربية.
 * - تركيز صوتي (Audio Focus) أثناء النطق حتى لا يتداخل مع وسائط أخرى.
 * - فحص مستوى الصوت: إن كان مكتومًا يُبلَّغ المستمع بدل نطق صامت.
 * - النص الطويل يُقسَّم على حدود الجمل ولا يُقتطع بصمت؛ onSpeakDone بعد آخر جزء.
 * - فشل/تأخر التهيئة لا يعلّق الواجهة: مهلة، ثم إبلاغ وإنهاء أي نطق منتظر.
 */
class TtsController(context: Context, private val listener: Listener) : TextToSpeech.OnInitListener {

    interface Listener {
        fun onInitResult(ready: Boolean, arabicAvailable: Boolean)
        fun onSpeakStart()
        fun onSpeakDone()
        /** مستوى صوت الوسائط صفر: النطق لن يُسمع. افتراضيًا لا شيء. */
        fun onVolumeTooLow() {}
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = TextToSpeech(appContext, this)
    private var ready = false
    private var initFailed = false
    private var initReported = false
    private var counter = 0
    private var pending: Triple<String, Float, Float>? = null
    private val activeUtterances = HashSet<String>()
    private var focusRequest: AudioFocusRequest? = null

    var arabicAvailable: Boolean = false
        private set

    private val initTimeout = Runnable {
        if (!initReported) {
            initReported = true
            initFailed = true
            listener.onInitResult(false, false)
            // لا تعليق: أي نطق منتظر ينتهي فورًا لتعود الواجهة لحالة جاهز
            if (pending != null) {
                pending = null
                listener.onSpeakDone()
            }
        }
    }

    init {
        main.postDelayed(initTimeout, INIT_TIMEOUT_MS)
    }

    override fun onInit(status: Int) {
        main.removeCallbacks(initTimeout)
        val tts = engine ?: return
        if (status != TextToSpeech.SUCCESS) {
            initFailed = true
            if (!initReported) {
                initReported = true
                listener.onInitResult(false, false)
            }
            if (pending != null) {
                pending = null
                listener.onSpeakDone()
            }
            return
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { main.post { listener.onSpeakStart() } }
            override fun onDone(utteranceId: String?) { main.post { utteranceFinished(utteranceId) } }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onError(utteranceId: String?) { main.post { utteranceFinished(utteranceId) } }

            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post { utteranceFinished(utteranceId) }
            }
        })
        // بدائل عربية: سعودية، مصرية، سودانية، عامة — أول ما يقبله المحرك
        arabicAvailable = listOf(
            Locale("ar", "SA"), Locale("ar", "EG"), Locale("ar", "SD"), Locale("ar")
        ).any {
            val r = tts.setLanguage(it)
            r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        }
        // صوت عربي صريح إن توفر (أوثق من لغة المحرك الافتراضية على بعض الأجهزة)
        try {
            val arabicVoice = tts.voices?.firstOrNull { it.locale.language == "ar" && !it.isNetworkConnectionRequired }
                ?: tts.voices?.firstOrNull { it.locale.language == "ar" }
            if (arabicVoice != null) {
                tts.voice = arabicVoice
                arabicAvailable = true
            }
        } catch (e: Exception) { /* بعض المحركات ترمي هنا؛ اللغة المضبوطة تكفي */ }
        ready = true
        if (!initReported) {
            initReported = true
            listener.onInitResult(true, arabicAvailable)
        }
        pending?.let { (text, rate, pitch) ->
            pending = null
            speak(text, rate, pitch)
        }
    }

    private fun utteranceFinished(utteranceId: String?) {
        if (utteranceId != null) activeUtterances.remove(utteranceId)
        if (activeUtterances.isEmpty()) {
            abandonFocus()
            listener.onSpeakDone()
        }
    }

    fun speak(text: String, rate: Float, pitch: Float) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            listener.onSpeakDone()
            return
        }
        val tts = engine
        if (tts == null || initFailed) {
            listener.onSpeakDone() // لا تعليق بانتظار محرك ميت
            return
        }
        if (!ready) {
            pending = Triple(clean, rate, pitch)
            return
        }
        // مستوى الصوت مكتوم؟ أبلغ بدل نطق لا يُسمع
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            listener.onVolumeTooLow()
        }
        requestFocus()
        tts.setSpeechRate(rate)
        tts.setPitch(pitch)
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        val chunks = chunkText(clean, TextToSpeech.getMaxSpeechInputLength() - 1)
        activeUtterances.clear()
        var queuedAny = false
        chunks.forEachIndexed { index, chunk ->
            val id = "mosaedi_${counter++}"
            activeUtterances.add(id)
            val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = tts.speak(chunk, mode, params, id)
            if (result == TextToSpeech.SUCCESS) queuedAny = true else activeUtterances.remove(id)
        }
        if (!queuedAny) {
            abandonFocus()
            listener.onSpeakDone()
        }
    }

    /** يقسّم نصًا طويلًا على حدود جمل/فواصل دون اقتطاع أي جزء. */
    internal fun chunkText(text: String, limit: Int): List<String> {
        if (limit <= 0 || text.length <= limit) return listOf(text)
        val out = ArrayList<String>()
        var rest = text
        while (rest.length > limit) {
            val window = rest.substring(0, limit)
            var cut = maxOf(
                window.lastIndexOf('。'), window.lastIndexOf('.'),
                window.lastIndexOf('؟'), window.lastIndexOf('!'),
                window.lastIndexOf('،'), window.lastIndexOf(',')
            )
            if (cut < limit / 3) cut = window.lastIndexOf(' ')
            if (cut <= 0) cut = limit - 1
            out.add(rest.substring(0, cut + 1).trim())
            rest = rest.substring(cut + 1).trim()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out.filter { it.isNotEmpty() }
    }

    private fun requestFocus() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { /* نطق قصير: لا نعيد الجدولة عند الفقد */ }
                .build()
            focusRequest = request
            am.requestAudioFocus(request)
        } catch (e: Exception) { /* التركيز تحسين؛ النطق يعمل بدونه */ }
    }

    private fun abandonFocus() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        focusRequest?.let {
            try { am.abandonAudioFocusRequest(it) } catch (e: Exception) { /* تجاهل */ }
        }
        focusRequest = null
    }

    fun stop() {
        pending = null
        activeUtterances.clear()
        engine?.stop()
        abandonFocus()
    }

    fun shutdown() {
        main.removeCallbacks(initTimeout)
        pending = null
        activeUtterances.clear()
        engine?.stop()
        engine?.shutdown()
        engine = null
        ready = false
        abandonFocus()
    }

    private companion object {
        const val INIT_TIMEOUT_MS = 8_000L
    }
}
