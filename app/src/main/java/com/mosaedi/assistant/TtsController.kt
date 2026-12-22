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
    // بعض الأجهزة (هواوي بلا محرك نطق مثلًا) قد ترمي عند إنشاء المحرك؛
    // فشل النطق لا يجوز أن يمنع فتح التطبيق، ومهلة التهيئة تبلّغ الفشل.
    private var engine: TextToSpeech? = try { TextToSpeech(appContext, this) } catch (e: Exception) { null }
    private var ready = false
    private var initFailed = false
    private var initReported = false
    private var counter = 0
    private var pending: Triple<String, Float, Float>? = null
    private val activeUtterances = HashSet<String>()
    private var focusRequest: AudioFocusRequest? = null

    var arabicAvailable: Boolean = false
        private set
    /** اسم الصوت العربي المختار، لعرضه في الإعدادات وحدود جودته. */
    var chosenVoiceName: String = ""
        private set

    private val initTimeout = Runnable {
        if (!initReported) {
            initReported = true
            initFailed = true
            listener.onInitResult(false, false)
            // لا تعليق: أي نطق منتظر ينتهي فورًا لتعود الواجهة لحالة جاهز
            if (pending != null) {
                pending = null
                SpeechGuard.markDone()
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
                SpeechGuard.markDone()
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
        // أفضل صوت عربي متاح: إن اختارت المستخدمة صوتًا بعينه في الإعدادات نطبّقه أولًا،
        // وإلا نختار أعلى جودة (مع دعم الأصوات العصبية/الشبكية الأوضح)، ثم النسائي الواضح.
        try {
            val savedName = Prefs(appContext).ttsVoiceName
            val arabicVoices = tts.voices?.filter { it.locale.language == "ar" }.orEmpty()
            val chosen = arabicVoices.firstOrNull { savedName.isNotBlank() && it.name == savedName }
                ?: arabicVoices.maxByOrNull { voiceScore(it, online = Net.isOnline(appContext)) }
            if (chosen != null) {
                tts.voice = chosen
                arabicAvailable = true
                chosenVoiceName = chosen.name
            }
        } catch (e: Exception) { /* بعض المحركات ترمي هنا؛ اللغة المضبوطة تكفي */ }
        try {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (e: Exception) { /* تحسين اختياري */ }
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

    /** الأصوات العربية المتاحة على الجهاز مرتّبة بالأفضلية، لاختيار المستخدم في الإعدادات. */
    fun availableArabicVoices(): List<Pair<String, String>> = try {
        val online = Net.isOnline(appContext)
        engine?.voices
            ?.filter { it.locale.language == "ar" }
            ?.sortedByDescending { voiceScore(it, online) }
            ?.map { v -> v.name to formatVoiceLabel(v) }
            .orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    /** يطبّق صوتًا محددًا فورًا دون إعادة تهيئة المحرك. */
    fun applyPreferredVoice(voiceName: String): Boolean {
        val tts = engine ?: return false
        return try {
            val target = if (voiceName.isBlank()) {
                tts.voices?.filter { it.locale.language == "ar" }
                    ?.maxByOrNull { voiceScore(it, Net.isOnline(appContext)) }
            } else {
                tts.voices?.firstOrNull { it.name == voiceName }
            }
            if (target != null) {
                tts.voice = target
                chosenVoiceName = target.name
                true
            } else false
        } catch (e: Exception) {
            false
        }
    }

    private fun formatVoiceLabel(voice: android.speech.tts.Voice): String {
        val country = when (voice.locale.country.uppercase(java.util.Locale.ROOT)) {
            "SA" -> "سعودي"
            "EG" -> "مصري"
            "SD" -> "سوداني"
            "AE" -> "إماراتي"
            "JO" -> "أردني"
            "MA" -> "مغربي"
            else -> "عربي"
        }
        val quality = when {
            voice.quality >= android.speech.tts.Voice.QUALITY_VERY_HIGH -> "جودة عالية جدًا"
            voice.quality >= android.speech.tts.Voice.QUALITY_HIGH -> "جودة عالية"
            else -> "قياسي"
        }
        val net = if (voice.isNetworkConnectionRequired) " · يتطلب نت" else ""
        val short = voice.name.substringAfterLast('-').take(6)
        return "$country ($short) — $quality$net"
    }

    /** تقييم صوت عربي: الجودة العصبية أولًا، ثم توفر الإنترنت للصوت الشبكي، ثم النسائي الواضح، ثم اللهجة الأقرب. */
    internal fun voiceScore(voice: android.speech.tts.Voice, online: Boolean = true): Int {
        var score = voice.quality * 10 - voice.latency
        val name = voice.name.lowercase(java.util.Locale.ROOT)
        if ("neural" in name || "wavenet" in name || "natural" in name) score += 120
        if (voice.isNetworkConnectionRequired) {
            score += if (online) 40 else -500
        } else {
            score += if (online) 20 else 400
        }
        if ("female" in name || "-f-" in name || name.endsWith("-f")) score += 100
        if ("male" in name && "female" !in name) score -= 50
        score += when (voice.locale.country.uppercase(java.util.Locale.ROOT)) {
            "SA" -> 45; "SD" -> 30; "EG" -> 25; "" -> 20; else -> 10
        }
        return score
    }

    private fun utteranceFinished(utteranceId: String?) {
        if (utteranceId != null) activeUtterances.remove(utteranceId)
        if (activeUtterances.isEmpty()) {
            SpeechGuard.markDone()
            abandonFocus()
            listener.onSpeakDone()
        }
    }

    fun speak(text: String, rate: Float, pitch: Float) {
        SpeechGuard.markSpeaking(text.length, rate)
        // كل رد منطوق بلهجة بيضاء قصيرة مفهومة
        val clean = WhiteDialect.polish(text)
        if (clean.isEmpty()) {
            SpeechGuard.markDone()
            listener.onSpeakDone()
            return
        }
        val tts = engine
        if (tts == null || initFailed) {
            SpeechGuard.markDone()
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
            SpeechGuard.markDone()
            abandonFocus()
            listener.onSpeakDone()
        } else {
            // مراقب نطق: محرك عالق لا يجمّد المساعد؛ بعد زمن مقدّر + هامش
            // نعتبر النطق منتهيًا ونحرّر التركيز الصوتي.
            val watchdogMs = (clean.length * 140L / rate.coerceIn(0.5f, 2.0f)).toLong()
                .coerceIn(6_000L, 60_000L)
            val ids = HashSet(activeUtterances)
            main.postDelayed({
                if (activeUtterances.isNotEmpty() && activeUtterances.all { it in ids }) {
                    activeUtterances.clear()
                    SpeechGuard.markDone()
                    abandonFocus()
                    listener.onSpeakDone()
                }
            }, watchdogMs)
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
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                // فقد التركيز (مكالمة/مقطع جديد) يوقف نطقنا بوضوح بدل
                // صوت يختفي ويرجع متقطعًا فوق المقطع
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        main.post {
                            if (activeUtterances.isNotEmpty()) {
                                activeUtterances.clear()
                                SpeechGuard.markDone()
                                engine?.stop()
                                abandonFocus()
                                listener.onSpeakDone()
                            }
                        }
                    }
                }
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
        // إيقاف النطق يحرّر حارس الصدى فورًا؛ بقاؤه ٣٠ ثانية كان
        // يبتلع المناداة التالية فتتكلم ولا يسمعها.
        SpeechGuard.markDone()
        engine?.stop()
        abandonFocus()
    }

    fun shutdown() {
        main.removeCallbacks(initTimeout)
        pending = null
        activeUtterances.clear()
        SpeechGuard.markDone()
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
