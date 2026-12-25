package com.mosaedi.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * محرك المساعد في الخلفية: كلمة تنبيه محلية «مساعدي»، رد فوري
 * «نعم، تفضّل»، تسجيل الأمر وتنفيذه أو الرد عليه صوتيًا — كل ذلك
 * دون فتح واجهة التطبيق. الواجهة للكتابة والإعدادات والسجل فقط.
 *
 * الخصوصية: الكشف الأول محرك sherpa-onnx KWS محلي بالاسم الذي يختاره
 * الكفيف، لكنه يرشّح أي صوت قريب. لذلك المرشح صامت تمامًا: لا نطق ولا
 * اهتزاز ولا جلسة، ويُتحقق من مقطع قصير حوله عبر Whisper قبل أي تنشيط
 * مسموع. مفاضلة صريحة: عند مرشح فقط قد يغادر مقطع نحو ١٫٥ ثانية الجهاز
 * للتحقق قبل تأكيد الاسم؛ لا حفظ، ولا إرسال عند صمت/نقر/ضوضاء ترفضها
 * البوابة المحلية. بعد تأكيد الاسم فقط يُسجَّل الأمر كما كان.
 *
 * آلة حالات + مراقب تعليق: أي حالة تتجاوز مهلتها تُعاد لانتظار
 * كلمة التنبيه مع نطق سبب قصير، بدل تجميد صامت.
 */
class BackgroundAssistant(
    private val context: Context,
    private val host: Host
) : TtsController.Listener, WavRecorder.Callback, VoiceController.Callback {

    interface Host {
        /** ترقية/تخفيض نوع الخدمة الأمامية للميكروفون + تحديث الإشعار. */
        fun onMicActive(active: Boolean, listeningForWake: Boolean)
    }

    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext)
    private val main = Handler(Looper.getMainLooper())
    // خيطا عمل منفصلان: تحقق كلمة التنبيه لا ينتظر أمرًا سابقًا، وأمر جديد
    // لا ينتظر تحققًا قديمًا. كل مهمة تتحقق من معرّف جلستها قبل بدئها وبعده.
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val verifyExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val machine = AssistantStateMachine()
    private val tts = TtsController(appContext, this)
    private val recorder = WavRecorder(this)
    private val voice = VoiceController(appContext, this)
    private val actions = ActionExecutor(appContext, prefs)
    private var tone: ToneGenerator? = null

    @Volatile private var wakeThread: Thread? = null
    @Volatile private var wakeStop = false
    @Volatile private var wakePaused = false
    @Volatile private var wakeGeneration = 0
    @Volatile private var templates: List<WakeWord.Template> = emptyList()
    @Volatile private var templatesLoadedAt = -1L
    @Volatile private var lastWakeAt = 0L
    @Volatile private var silentMicWarnedAt = 0L
    // حماية صدى: لا كشف أثناء نطق البرنامج نفسه ولا ١٫٦ ثانية بعده،
    // حتى لا يسمع صوته فينشّط نفسه ويقول أشياء لم تُقل.
    @Volatile private var echoGuardUntil = 0L
    @Volatile private var ttsSpeaking = false
    @Volatile private var wakeSource = ""
    @Volatile private var pendingWakeKeyword = ""
    @Volatile private var activeWakeRecorder: AudioRecord? = null
    @Volatile private var wakeRestartScheduled = false
    private val candidateThrottle = WakeVerify.CandidateThrottle()
    @Volatile private var verifyInFlight = false
    private val verifyBufferLock = Any()
    private var verifyBuffer = ArrayList<Short>()
    @Volatile private var pendingPreRollPcm: ShortArray? = null
    @Volatile private var candidateAtMs = 0L
    @Volatile private var verifyAcceptedAtMs = 0L
    @Volatile private var sessionBeginAtMs = 0L
    @Volatile private var followUpUntilMs = 0L
    @Volatile private var sessionReason: WakeVerify.ListenReason? = null

    private var afterSpeak: (() -> Unit)? = null
    private var afterSpeakSessionId = 0L
    private var speechCallbackSeq = 0L
    private var dialogueState: DialogueState? = null
    private var pendingPlan: ActionExecutor.Plan? = null
    private var pendingPlanExpiresAt = 0L
    private var pendingOpenChatContact: String? = null
    /** أوامر متتابعة في جملة واحدة («اتصل بفلان وبعدها كم الساعة»): تُنفَّذ بالدور. */
    private val queuedCommands = ArrayDeque<String>()
    private var queueDrainToken = 0
    private val sessionGate = SessionGate()
    private var sessionSeq = 0L
    private var recordingSessionId = 0L
    private var recordingReason: WakeVerify.ListenReason? = null
    private var noSpeechRetries = 0
    private var unknownAnswerRetries = 0
    private var pendingCancelConfirm = false
    @Volatile private var lastReplyForRepeat: String = ""
    @Volatile private var lastSpokenText: String = ""
    @Volatile private var lastSpokenAtMs: Long = 0L
    @Volatile private var serverSttRetryAtMs = 0L

    private val MAX_NO_SPEECH_RETRIES = 1
    private val MAX_UNKNOWN_ANSWER_RETRIES = 1
    private val ECHO_GUARD_AFTER_SPEAK_MS = 700L

    val state: AssistantStateMachine.State get() = machine.state
    val isWakeListening: Boolean get() = wakeThread != null

    // ───────────────────────── دورة الحياة ─────────────────────────

    /** ينشّط البرنامج في الخلفية: انتظار كلمة التنبيه دون فتح واجهة. */
    fun activate(reason: String) {
        AiClient.warmUp(prefs.backendUrl, prefs.appToken, prefs.deviceId)
        if (!prefs.wakeWordEnabled) {
            Diagnostics.setEngineState(Diagnostics.EngineState.STOPPED, "كلمة التنبيه مطفأة")
            machine.force(AssistantStateMachine.State.STOPPED, reason)
            host.onMicActive(false, false)
            return
        }
        if (machine.state == AssistantStateMachine.State.STOPPED) {
            machine.force(AssistantStateMachine.State.WAKE_LISTENING, reason)
        }
        // لا تصفير لحالة محرك حي: activate تُستدعى عند كل start-command،
        // وكانت تجعل التشخيص يقول «غير محمّل» والحلقة تعمل فعلًا.
        if (!wakePaused && !machine.isBusy) ensureWakeLoopSoon(reason)
        MosaediAccessibilityService.youtubeSuggestionListener = { title ->
            main.post { onYoutubeSuggestion(title) }
        }
        startWatchdog()
        DebugLog.add(appContext, "wake", "تنشيط خلفي ($reason) محرك=sherpa-kws")
    }

    fun shutdown() {
        MosaediAccessibilityService.youtubeSuggestionListener = null
        resetSessionContext("shutdown")
        stopWakeLoop(Diagnostics.EngineState.STOPPED)
        main.removeCallbacks(watchdog)
        recorder.cancel()
        voice.destroy()
        tts.shutdown()
        tone?.release()
        executor.shutdown()
        verifyExecutor.shutdown()
        machine.force(AssistantStateMachine.State.STOPPED, "shutdown")
        host.onMicActive(false, false)
    }

    /** إيقاف صريح للاستماع الدائم من الإشعار/الإعدادات. */
    fun stopWakeListening(speak: Boolean = true) {
        resetSessionContext("user-stop")
        prefs.wakeWordEnabled = false
        stopWakeLoop(Diagnostics.EngineState.STOPPED)
        machine.force(AssistantStateMachine.State.STOPPED, "user-stop")
        host.onMicActive(false, false)
        if (speak) speakOnly("تمام، وقّفت سماع كلمة التنبيه. تقدر تشغّلها من الإعدادات.")
    }

    fun onScreenLocked() {
        // القفل يلغي أي تأكيد معلّق، لكن كلمة التنبيه تبقى تعمل
        val st = dialogueState
        resetSessionContext("locked")
        if (st != null) ConversationDialogue.onLock(st)
        if (machine.isBusy) {
            recorder.cancel()
            voice.cancel()
            machine.force(AssistantStateMachine.State.WAKE_LISTENING, "locked")
        }
        if (!wakePaused) ensureWakeLoopSoon("locked")
    }

    // ───────────────────────── مراقب التعليق ─────────────────────────

    private val watchdog = object : Runnable {
        override fun run() {
            val wasBusy = machine.isBusy
            if (machine.watchdogTick()) {
                DebugLog.add(appContext, "watchdog", "استرداد من تعليق: ${machine.lastTransitionReason}")
                Diagnostics.lastError = "تعليق: ${machine.lastTransitionReason}"
                recorder.cancel()
                voice.cancel()
                tts.stop()
                resetSessionContext("watchdog")
                if (wasBusy) speakOnly(WhiteDialect.STUCK_RECOVERED)
                main.postDelayed({ ensureWakeLoopSoon("watchdog-session") }, 1_700L)
            }
            // إحياء ذاتي: حلقة ماتت أو علّقت (لا نبض) تُعاد بدل صمت دائم،
            // وهو ما يفعله EMUI حين يقتل الميكروفون في الخلفية.
            if (prefs.wakeWordEnabled && prefs.autoStart && !wakePaused &&
                machine.state == AssistantStateMachine.State.WAKE_LISTENING
            ) {
                val now = System.currentTimeMillis()
                val heartbeatStale = Diagnostics.lastHeartbeatAt > 0 &&
                    now - Diagnostics.lastHeartbeatAt > 8_000L &&
                    now - Diagnostics.loopStartedAt > 8_000L
                if (wakeThread?.isAlive != true) {
                    ensureWakeLoopSoon("watchdog-dead")
                } else if (heartbeatStale) {
                    // interrupt وحده لا يفك AudioRecord.read المحجوب على EMUI.
                    // نحرّر المسجل قسرًا من خيط المراقب، ثم لا نبدأ منافسة
                    // حتى يموت الخيط القديم فعلًا وتظهر نبضة الحلقة الجديدة.
                    Diagnostics.recoveryCount++
                    Diagnostics.lastRecoveryAt = now
                    Diagnostics.lastError = "حلقة كشف علّقت؛ حُرّر الميكروفون قسرًا وتُستعاد الحلقة"
                    DebugLog.add(appContext, "wake", Diagnostics.lastError)
                    stopWakeLoop(Diagnostics.EngineState.RECOVERING)
                    ensureWakeLoopSoon("watchdog-stale")
                }
            }
            if (machine.state != AssistantStateMachine.State.STOPPED) {
                main.postDelayed(this, 2_000L)
            }
        }
    }

    private fun startWatchdog() {
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 2_000L)
    }

    // ───────────────────────── كلمة التنبيه ─────────────────────────

    @Synchronized
    private fun startWakeLoop() {
        if (wakeThread?.isAlive == true || wakePaused || machine.isBusy) return
        if (!prefs.wakeWordEnabled) {
            Diagnostics.setEngineState(Diagnostics.EngineState.STOPPED, "كلمة التنبيه مطفأة")
            host.onMicActive(false, false)
            return
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Diagnostics.setEngineState(Diagnostics.EngineState.ERROR, "لا إذن ميكروفون")
            Diagnostics.lastRejectReason = "لا إذن ميكروفون لكلمة التنبيه"
            host.onMicActive(false, false)
            DebugLog.add(appContext, "wake", "لا إذن ميكروفون لكلمة التنبيه")
            return
        }
        wakeStop = false
        val gen = ++wakeGeneration
        Diagnostics.beginLoop(gen)
        val t = Thread { wakeLoop(gen) }
        t.isDaemon = true
        wakeThread = t
        host.onMicActive(true, true)
        t.start()
    }

    /** إعادة بدء حتمية بعد موت خيط قديم، دون حلقة منافسة على الميكروفون. */
    private fun ensureWakeLoopSoon(reason: String, attempt: Int = 0) {
        if (wakePaused || machine.isBusy || !prefs.wakeWordEnabled || !prefs.autoStart) return
        val thread = wakeThread
        when {
            thread?.isAlive != true -> {
                wakeRestartScheduled = false
                startWakeLoop()
            }
            !wakeStop && Diagnostics.loopGeneration == wakeGeneration &&
                Diagnostics.engineState != Diagnostics.EngineState.RECOVERING -> {
                wakeRestartScheduled = false
            }
            attempt < 60 -> {
                if (attempt == 0) {
                    if (wakeRestartScheduled) return
                    wakeRestartScheduled = true
                }
                main.postDelayed({
                    if (attempt >= 59) wakeRestartScheduled = false
                    ensureWakeLoopSoon(reason, attempt + 1)
                }, 250L)
            }
            else -> {
                wakeRestartScheduled = false
                Diagnostics.setEngineState(
                    Diagnostics.EngineState.RECOVERING,
                    "حلقة قديمة لم تمت بعد تحرير الميكروفون؛ المراقب سيعيد المحاولة"
                )
                DebugLog.add(appContext, "wake", "تعذر استرداد حلقة الكشف بعد $reason؛ الخيط القديم حي")
            }
        }
    }

    @Synchronized
    private fun stopWakeLoop(nextState: Diagnostics.EngineState = Diagnostics.EngineState.RECOVERING) {
        wakeStop = true
        wakeGeneration++
        Diagnostics.setEngineState(nextState, Diagnostics.loopError)
        // تحرير قسري يفك read المحجوب؛ interrupt وحده كان يترك وعدًا معلقًا.
        activeWakeRecorder?.let { rec ->
            try { rec.stop() } catch (e: Exception) { /* قد يكون متوقفًا */ }
            try { rec.release() } catch (e: Exception) { /* تحرير مكرر آمن عمليًا */ }
        }
        activeWakeRecorder = null
        wakeThread?.interrupt()
        if (wakeThread?.isAlive != true) wakeThread = null
    }

    /** يوقف الحلقة دون حجب الخيط الرئيسي؛ التسجيل ينتظر موتها فعليًا. */
    private fun stopWakeLoopAndWait() {
        stopWakeLoop(Diagnostics.EngineState.SESSION)
    }

    /** تصفير كل سياق جلسة: لا نص ولا نية ولا تأكيد ولا متابعة تتسرب للتالية. */
    private fun resetSessionContext(reason: String) {
        val closedId = sessionGate.currentId()
        sessionGate.finish()
        sessionSeq = 0L
        recordingSessionId = 0L
        recordingReason = null
        followUpUntilMs = 0L
        sessionReason = null
        speechCallbackSeq++
        afterSpeak = null
        afterSpeakSessionId = 0L
        dialogueState = null
        pendingPlan = null
        pendingPlanExpiresAt = 0L
        pendingOpenChatContact = null
        queuedCommands.clear()
        queueDrainToken++
        noSpeechRetries = 0
        unknownAnswerRetries = 0
        pendingCancelConfirm = false
        if (closedId != 0L) Diagnostics.recordSession(closedId, reason, "أُغلقت وصُفّر سياقها")
    }

    /** إلغاء فوري كامل: لا نطق ولا تنفيذ ولا جلسة شبح بعدها. */
    private fun cancelSession(reason: String) {
        recorder.cancel()
        voice.cancel()
        tts.stop()
        resetSessionContext(reason)
        Diagnostics.lastError = "أُلغيت الجلسة: $reason"
    }

    /**
     * حلقة كشف محلية: VAD طاقة بسيط يقطع مقاطع كلام قصيرة، وكل مقطع
     * يُقارن ببصمات «مساعدي». لا تسجيل محفوظ ولا رفع قبل الكشف.
     */
    @SuppressLint("MissingPermission")
    private fun wakeLoop(gen: Int) {
        // إعادة محاولة ذاتية: فشل فتح الميكروفون أو قراءته لا يقتل الكشف
        // للأبد؛ يُسجَّل السبب في التشخيص ويُعاد بعد ثانيتين ما لم يُطلب الإيقاف.
        while (!wakeStop && gen == wakeGeneration && !Thread.currentThread().isInterrupted) {
            val ok = wakeLoopOnce(gen)
            if (ok) break // إيقاف مقصود
            if (gen == wakeGeneration && !wakeStop) {
                Diagnostics.setEngineState(Diagnostics.EngineState.RECOVERING, Diagnostics.loopError)
                Diagnostics.recoveryCount++
                Diagnostics.lastRecoveryAt = System.currentTimeMillis()
            }
            var slept = 0L
            while (slept < 2_000L && !wakeStop && gen == wakeGeneration) {
                if (gen == wakeGeneration) Diagnostics.lastHeartbeatAt = System.currentTimeMillis()
                try { Thread.sleep(250L) } catch (e: InterruptedException) { break }
                slept += 250L
            }
        }
        val isCurrentThread = wakeThread === Thread.currentThread()
        if (isCurrentThread) wakeThread = null
        if (gen == wakeGeneration && !wakePaused && !machine.isBusy &&
            Diagnostics.engineState == Diagnostics.EngineState.RUNNING
        ) {
            Diagnostics.setEngineState(Diagnostics.EngineState.RECOVERING, Diagnostics.loopError)
        }
        // الجلسة تبدأ بعد تحرير الميكروفون فعلًا لا أثناء امتلاك الحلقة له؛
        // البدء المتزامن كان يسجّل صمتًا فيبدو معلّقًا ولا يسمعها.
        val pending = pendingWakeKeyword
        if (pending.isNotEmpty()) {
            pendingWakeKeyword = ""
            main.post { beginCommandSession("wake-word", pending, verified = true) }
        }
    }

    /** يعيد true عند إيقاف مقصود، وfalse عند فشل يستحق إعادة محاولة. */
    @SuppressLint("MissingPermission")
    private fun wakeLoopOnce(gen: Int): Boolean {
        val rate = WakeWord.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Diagnostics.loopError = "حجم مخزن الميكروفون غير صالح"
            return false
        }
        // محرك sherpa-onnx: يُبنى مرة في الحلقة ويُغذّى بثًا مستمرًا؛
        // لا عيّنات ولا بوابات نقر ترفض الصوت الحقيقي قبل الدرجة.
        val loopAssistantName = prefs.assistantName
        val detector: WakeDetector = SherpaWakeEngine.createOrFallback(appContext, loopAssistantName)
        if (detector is CloudOnlyDetector) {
            // لا نقتل الحلقة: مقاطع الكلام + تحقق Whisper تعمل بدون النموذج المحلي
            Diagnostics.lastRejectReason = "المحرك المحلي غير متوفر (${detector.reason}); تحقق سحابي فقط"
            DebugLog.add(appContext, "wake", Diagnostics.lastRejectReason)
        }
        if (gen == wakeGeneration) {
            Diagnostics.publishEngineLoaded(gen, detector.keywordLines, detector.engineLabel)
            Diagnostics.lastThreshold = SherpaWakeEngine.THRESHOLD.toDouble()
        }
        // MIC أولًا كما في تسجيل العيّنات (WavRecorder): اختلاف مصدر الصوت
        // ومعالجته بين التسجيل والكشف يغيّر البصمة فيرفض الصوت نفسه.
        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        )
        var rec: AudioRecord? = null
        for (source in sources) {
            val candidate = try {
                AudioRecord(
                    source, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, max(minBuf, rate * 2)
                )
            } catch (e: Exception) { null }
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                rec = candidate; break
            }
            candidate?.release()
        }
        val recorderDev = rec ?: run {
            Diagnostics.loopError = "تعذر فتح الميكروفون"
            DebugLog.add(appContext, "wake", "تعذر فتح الميكروفون لكلمة التنبيه")
            detector.release()
            return false
        }
        if (gen == wakeGeneration) activeWakeRecorder = recorderDev
        val effects = ArrayList<android.media.audiofx.AudioEffect>()
        try {
            // كسب تلقائي فقط للصوت الواطي؛ تقليل الضوضاء وإلغاء الصدى
            // يأكلان بداية الكلمة الواطية ويشوّهان البصمة على هواوي.
            val session = recorderDev.audioSessionId
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(session)?.apply { enabled = true; effects.add(this) }
            }
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(session)?.apply { enabled = true; effects.add(this) }
            }
        } catch (e: Exception) { /* مؤثرات اختيارية */ }

        val chunk = ShortArray(rate / 50) // 20ms
        var peak = 0
        var readErrors = 0
        val startedAt = System.currentTimeMillis()
        var deadChecked = false
        // مخزن دائري في الذاكرة فقط لالتقاط الاسم نفسه قبل المرشح وبعده
        val ring = WakeVerify.RingBuffer(WakeWord.SAMPLE_RATE * 3)
        val speechCandidate = WakeVerify.SpeechSegmentCandidate()
        try {
            Diagnostics.recordMicOpen("حلقة كشف كلمة التنبيه", ttsSpeaking)
            recorderDev.startRecording()
            if (recorderDev.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Diagnostics.loopError = "الميكروفون لم يدخل حالة التسجيل"
                return false
            }
            if (gen == wakeGeneration) Diagnostics.publishLoopRunning(gen)
            while (!wakeStop && gen == wakeGeneration && !Thread.currentThread().isInterrupted) {
                Diagnostics.lastHeartbeatAt = System.currentTimeMillis()
                if (machine.state != AssistantStateMachine.State.WAKE_LISTENING) {
                    return true
                }
                if (prefs.assistantName != loopAssistantName) {
                    return false
                }
                if (Net.isInCall(appContext)) {
                    Thread.sleep(400)
                    continue
                }
                val n = recorderDev.read(chunk, 0, chunk.size)
                if (n <= 0) {
                    if (++readErrors >= 25) {
                        Diagnostics.loopError = "قراءة الميكروفون تفشل (رمز $n)"
                        return false
                    }
                    Thread.sleep(20); continue
                }
                readErrors = 0
                ring.add(chunk, n)
                var sum = 0.0
                var chunkPeak = 0
                for (i in 0 until n) {
                    val v = chunk[i].toInt()
                    sum += v.toDouble() * v
                    val a = if (v < 0) -v else v
                    if (a > peak) peak = a
                    if (a > chunkPeak) chunkPeak = a
                }
                val rms = sqrt(sum / n)
                Diagnostics.micRms = rms
                if (peak > Diagnostics.micPeak) Diagnostics.micPeak = peak
                if (rms > 60.0) Diagnostics.lastHeardAt = System.currentTimeMillis()
                if (!deadChecked && System.currentTimeMillis() - startedAt > 4_000L) {
                    deadChecked = true
                    if (peak < 3) {
                        Diagnostics.loopError = "ميكروفون صامت في الخلفية"
                        Diagnostics.lastRejectReason =
                            "الميكروفون لا يلتقط صوتًا في الخلفية؛ تأكد من إذنه وضبط تشغيل هواوي"
                    }
                }
                val now = System.currentTimeMillis()
                if (verifyInFlight) {
                    synchronized(verifyBufferLock) {
                        if (verifyBuffer.size < WakeWord.SAMPLE_RATE * 8) {
                            for (i in 0 until n) verifyBuffer.add(chunk[i])
                        }
                    }
                }
                if (SpeechGuard.suppressed(now) || WakeWord.shouldSuppressCandidate(
                        now, echoGuardUntil, ttsSpeaking, machine.isBusy
                    )
                ) {
                    // لا نغذّي المحرك بصوت البرنامج نفسه، ونصفّر البث بعده
                    detector.reset()
                    speechCandidate.reset()
                    continue
                }
                val sherpaKeyword = detector.feed(chunk, n)
                val segmentChunks = speechCandidate.feed(rms, chunkPeak)
                val keyword = when {
                    sherpaKeyword.isNotEmpty() -> sherpaKeyword
                    segmentChunks > 0 -> "speech-segment"
                    else -> ""
                }
                Diagnostics.lastHeartbeatAt = System.currentTimeMillis()
                if (keyword.isNotEmpty()) {
                    // مرشح صامت فقط: لا نطق ولا اهتزاز ولا جلسة ولا تنفيذ.
                    // تضييق الصيغ لم يكفِ على هاتف سها؛ الحكم لبوابة تحقق
                    // تقارن نص Whisper بالاسم المسجل، والرفض صمت تام.
                    Diagnostics.candidateCount++
                    Diagnostics.lastCandidateAt = now
                    Diagnostics.lastCandidateKeyword = keyword
                    Diagnostics.lastDistance = -1.0
                    if (now - lastWakeAt < 3_000L || verifyInFlight ||
                        !candidateThrottle.shouldVerify(now)
                    ) {
                        Diagnostics.suppressedEchoCount++
                        Diagnostics.lastVerifyReason =
                            if (candidateThrottle.inCooldown(now))
                                "مرشح أثناء تهدئة بعد رفض متتالٍ؛ كُتم بصمت"
                            else "مرشح قريب من تحقق سابق؛ كُتم بصمت"
                        continue
                    }
                    // أكمل المقطع بعد المرشح حتى يُلتقط الاسم كاملًا، مع
                    // بقاء حلقة الكشف مالكة الميكروفون وحدها.
                    if (keyword == "speech-segment") {
                        // المقطع اكتمل في المخزن؛ خذ بدايته مع هامش قصير،
                        // ولا تنتظر صوتًا إضافيًا قد يكون أمرًا بعد الاسم.
                        val wanted = ((segmentChunks + 25) * WakeWord.SAMPLE_RATE / 50)
                            .coerceIn(WakeWord.SAMPLE_RATE * 4 / 5, WakeWord.SAMPLE_RATE * 2)
                        val snap = ring.snapshot(wanted)
                        val clip = if (snap.size > WakeWord.SAMPLE_RATE * 31 / 20)
                            snap.copyOf(WakeWord.SAMPLE_RATE * 31 / 20) else snap
                        candidateAtMs = now
                        synchronized(verifyBufferLock) {
                            verifyBuffer = ArrayList(ring.snapshot(WakeWord.SAMPLE_RATE * 3).asList())
                        }
                        verifyCandidate(keyword, clip)
                        detector.reset()
                        continue
                    }
                    val pre = ring.snapshot(WakeVerify.PRE_SAMPLES)
                    val post = ShortArray(WakeVerify.POST_SAMPLES)
                    var postFilled = 0
                    while (postFilled < post.size && !wakeStop &&
                        gen == wakeGeneration && !Thread.currentThread().isInterrupted
                    ) {
                        val want = min(chunk.size, post.size - postFilled)
                        val m = recorderDev.read(chunk, 0, want)
                        if (m <= 0) break
                        ring.add(chunk, m)
                        System.arraycopy(chunk, 0, post, postFilled, m)
                        postFilled += m
                        Diagnostics.lastHeartbeatAt = System.currentTimeMillis()
                    }
                    val clip = pre + post.copyOf(postFilled)
                    candidateAtMs = now
                    synchronized(verifyBufferLock) {
                        verifyBuffer = ArrayList(clip.asList())
                    }
                    verifyCandidate(keyword, clip)
                    detector.reset()
                }
            }
            return true
        } catch (e: InterruptedException) {
            return true
        } catch (e: Exception) {
            Diagnostics.loopError = "توقفت حلقة التنبيه: ${e.javaClass.simpleName}: ${e.message}"
            DebugLog.add(appContext, "wake", Diagnostics.loopError)
            return false
        } finally {
            if (activeWakeRecorder === recorderDev) activeWakeRecorder = null
            detector.release()
            try { recorderDev.stop() } catch (e: Exception) { /* تجاهل */ }
            effects.forEach { try { it.release() } catch (e: Exception) { /* تجاهل */ } }
            try { recorderDev.release() } catch (e: Exception) { /* تجاهل */ }
            if (gen == wakeGeneration && Diagnostics.engineState == Diagnostics.EngineState.RUNNING) {
                Diagnostics.setEngineState(Diagnostics.EngineState.RECOVERING, Diagnostics.loopError)
            }
        }
    }

    /**
     * بوابة التحقق الصامتة: مرشح المحرك لا ينشّط شيئًا مسموعًا. بوابة
     * محلية ترفض صمت/نقر/ضوضاء دون إرسال، ثم Whisper على أقصر مقطع
     * وبلا تلميح فيه الاسم حتى لا يتحيّز لاختلاقه. القبول فقط عند مطابقة
     * الاسم المسجل؛ الرفض والخطأ وانقطاع الشبكة كلها صمت وعودة للانتظار.
     */
    private fun verifyCandidate(keyword: String, clip: ShortArray) {
        val gate = WakeVerify.localGate(clip)
        if (!gate.pass) {
            Diagnostics.silentRejectedCount++
            Diagnostics.rejectedCount++
            Diagnostics.lastVerifyText = ""
            Diagnostics.lastVerifyReason = gate.reason
            Diagnostics.lastRejectReason = gate.reason
            candidateThrottle.onRejected(System.currentTimeMillis())
            synchronized(verifyBufferLock) { verifyBuffer.clear() }
            pendingPreRollPcm = null
            DebugLog.add(appContext, "wake", "مرشح $keyword رُفض محليًا بصمت: ${gate.reason}")
            return
        }
        if (!shouldUseServerStt()) {
            Diagnostics.silentRejectedCount++
            Diagnostics.rejectedCount++
            Diagnostics.lastVerifyText = ""
            Diagnostics.lastVerifyReason =
                "لا خادم أو لا شبكة للتحقق؛ رُفض المرشح بصمت وبقيت المناداة اللمسية"
            Diagnostics.lastRejectReason = Diagnostics.lastVerifyReason
            candidateThrottle.onRejected(System.currentTimeMillis())
            synchronized(verifyBufferLock) { verifyBuffer.clear() }
            pendingPreRollPcm = null
            return
        }
        if (AiClient.isWakeRateLimited()) {
            Diagnostics.silentRejectedCount++
            Diagnostics.rejectedCount++
            Diagnostics.lastVerifyText = ""
            Diagnostics.lastVerifyReason = "توقف التحقق الصامت مؤقتًا بسبب حد الطلبات"
            Diagnostics.lastRejectReason = Diagnostics.lastVerifyReason
            synchronized(verifyBufferLock) { verifyBuffer.clear() }
            pendingPreRollPcm = null
            return
        }
        verifyInFlight = true
        val name = prefs.assistantName
        val startedAt = System.currentTimeMillis()
        verifyExecutor.execute {
            var accepted = false
            try {
                val text = AiClient.transcribe(
                    prefs.backendUrl, prefs.appToken,
                    WakeVerify.wavFromPcm(clip),
                    hint = "", deviceId = prefs.deviceId,
                    connectTimeoutMs = WakeVerify.VERIFY_CONNECT_TIMEOUT_MS,
                    readTimeoutMs = WakeVerify.VERIFY_READ_TIMEOUT_MS,
                    purpose = "wake"
                )
                val elapsed = System.currentTimeMillis() - startedAt
                Diagnostics.lastVerifyMs = elapsed
                Diagnostics.lastVerifyText = text
                val match = WakeVerify.matchesName(text, name)
                Diagnostics.lastVerifyReason = match.reason
                if (match.accepted) {
                    accepted = true
                    candidateThrottle.onAccepted()
                    Diagnostics.acceptedCount++
                    Diagnostics.lastActivationAt = System.currentTimeMillis()
                    Diagnostics.lastActivationSource =
                        "مناداة مؤكدة «$name» بصيغة $keyword"
                    Diagnostics.lastActivationReason =
                        "${match.reason} (تحقق ${elapsed}ms)"
                    lastWakeAt = System.currentTimeMillis()
                    verifyAcceptedAtMs = lastWakeAt
                    Diagnostics.lastWakeToReplyMs = verifyAcceptedAtMs - candidateAtMs
                    synchronized(verifyBufferLock) {
                        pendingPreRollPcm = ShortArray(verifyBuffer.size) { verifyBuffer[it] }
                        verifyBuffer.clear()
                    }
                    DebugLog.add(appContext, "wake",
                        "مناداة مؤكدة بعد تحقق صامت: $keyword في ${elapsed}ms")
                    main.post {
                        if (machine.state == AssistantStateMachine.State.WAKE_LISTENING &&
                            !machine.isBusy
                        ) {
                            pendingWakeKeyword = keyword
                            stopWakeLoop(Diagnostics.EngineState.SESSION)
                        }
                    }
                } else {
                    Diagnostics.silentRejectedCount++
                    Diagnostics.rejectedCount++
                    Diagnostics.lastRejectReason = match.reason
                    candidateThrottle.onRejected(System.currentTimeMillis())
                    DebugLog.add(appContext, "wake",
                        "مرشح $keyword رُفض بصمت بعد تحقق ${elapsed}ms")
                }
            } catch (e: Exception) {
                Diagnostics.lastVerifyMs = System.currentTimeMillis() - startedAt
                Diagnostics.lastVerifyText = ""
                val isRateLimited = e is AiException && e.kind == AiException.Kind.RATE_LIMITED
                Diagnostics.lastVerifyReason = if (isRateLimited) {
                    "توقف التحقق الصامت مؤقتًا بسبب حد الطلبات؛ رُفض المرشح بصمت"
                } else {
                    "تعذر التحقق (${e.javaClass.simpleName})؛ رُفض المرشح بصمت"
                }
                Diagnostics.lastRejectReason = Diagnostics.lastVerifyReason
                Diagnostics.silentRejectedCount++
                Diagnostics.rejectedCount++
                candidateThrottle.onRejected(System.currentTimeMillis())
                if (isRateLimited) DebugLog.add(appContext, "wake", Diagnostics.lastVerifyReason)
            } finally {
                verifyInFlight = false
                if (!accepted) {
                    synchronized(verifyBufferLock) { verifyBuffer.clear() }
                    pendingPreRollPcm = null
                    // لا شيء مسموعًا؛ الحلقة ما زالت تنتظر المناداة
                }
            }
        }
    }

    // ───────────────────────── جلسة أمر ─────────────────────────

    /** مناداة: رد فوري ثم استماع، دون فتح واجهة. */
    fun beginCommandSession(source: String, keyword: String = "", verified: Boolean = false) {
        if (Net.isInCall(appContext)) return
        // جلسة كلمة تنبيه لا تبدأ إلا بعد تحقق مرحلتين؛ أي استدعاء آخر
        // بهذا المصدر يُرفض ويُسجل ولا يصدر أي صوت.
        if (source == "wake-word" && !verified) {
            Diagnostics.rejectedListenCount++
            Diagnostics.lastError = "رُفضت جلسة كلمة تنبيه غير مؤكدة بمرحلتين"
            DebugLog.add(appContext, "listen", Diagnostics.lastError)
            return
        }
        // لا جلسات متداخلة: تنشيط ثانٍ أثناء جلسة جارية يُرفض ويُعدّ،
        // إلا بديل لمسي صريح يلغي الجارية أولًا بوعي المستخدم.
        if (machine.isBusy) {
            // مناداة مؤكدة أو لمس صريح أثناء جلسة سابقة أمر جديد يقطعها،
            // لا يُرفض فيبقى سياق الأول يبتلع الثاني أو يعيد تنفيذه.
            cancelSession(if (source == "wake-word") "wake-replace" else "touch-replace")
        }
        // جلسة جديدة معزولة تمامًا حتى لو بقي حوار/تأكيد/متابعة من سابقتها
        // في حالة انتظار جواب؛ هذا كان يجعل الأمر الثاني يُبتلع جوابًا للأول
        // أو يعيد تنفيذه. لا شيء يرث: لا نص ولا نية ولا جهة ولا تأكيد.
        resetSessionContext("new-session")
        val session = sessionGate.begin(source)
        sessionSeq = session.id
        Diagnostics.recordSession(session.id, source, "بدأت")
        noSpeechRetries = 0
        wakeSource = source
        Diagnostics.lastActivationSource = when (source) {
            "wake-word" -> "مناداة «${prefs.assistantName}» بصيغة $keyword"
            "notification" -> "لمس صريح: زر «استمع الآن» في الإشعار"
            "tile" -> "لمس صريح: بلاطة «استمع»"
            "volume-buttons" -> "لمس صريح: زرا الصوت معًا"
            else -> "لمس صريح: $source"
        }
        if (source != "wake-word") {
            Diagnostics.lastActivationReason = "بديل لمسي قصدته المستخدمة بنفسها"
        }
        Diagnostics.lastActivationAt = System.currentTimeMillis()
        sessionBeginAtMs = Diagnostics.lastActivationAt
        stopWakeLoopAndWait()
        host.onMicActive(true, false)
        machine.force(AssistantStateMachine.State.PROMPTING, source)
        vibrate(60)
        beep(ToneGenerator.TONE_PROP_BEEP, 90)
        sessionReason = if (source == "wake-word") WakeVerify.ListenReason.WAKE_CONFIRMED
            else WakeVerify.ListenReason.MANUAL
        // تسجيل فوري بلا فجوة نطق: اهتزاز ونغمة قصيرة فقط، حتى لا تتكلم
        // فوق «نعم، تفضّل» فيضيع أول أمرها أو تشعر بالمقاطعة. مخزن ما قبل
        // الكلام من أثناء التحقق يُمرر للتسجيل فيُسمع الأمر من أوله.
        startListening(sessionReason)
        startWatchdog()
    }

    /** نافذة متابعة ٦ ثوانٍ بعد سؤال يحتاج جوابًا، ثم تغلق. لا يُفتح الميكروفون إلا بعد انتهاء النطق + فاصل أمان. */
    private fun startFollowUp(attempt: Int = 0) {
        val now = System.currentTimeMillis()
        if ((ttsSpeaking || SpeechGuard.speaking || now < echoGuardUntil) && attempt < 20) {
            val seq = sessionSeq
            val wait = (echoGuardUntil - now).coerceIn(150L, 1_000L)
            main.postDelayed({
                if (sessionGate.isCurrent(seq)) startFollowUp(attempt + 1)
            }, wait)
            return
        }
        followUpUntilMs = System.currentTimeMillis() + WakeVerify.FOLLOW_UP_WINDOW_MS
        startListening(WakeVerify.ListenReason.FOLLOW_UP)
    }

    /**
     * الدالة الوحيدة التي تفتح ميكروفون الأوامر. أسباب مسموحة فقط: كلمة
     * تنبيه مؤكدة بمرحلتين، إشارة يدوية صريحة، أو متابعة داخل نافذة
     * ٦ ثوانٍ بعد سؤال يحتاج جوابًا. أي استدعاء آخر يُرفض ويُسجل، فلا
     * استماع بعد رد ولا عند فتح قفل ولا إعادة محاولة ولا عودة بعد أمر.
     */
    private fun startListening(reason: WakeVerify.ListenReason?, attempt: Int = 0) {
        if (machine.state == AssistantStateMachine.State.STOPPED) return
        if (!WakeVerify.listenAllowed(reason, System.currentTimeMillis(), followUpUntilMs)) {
            Diagnostics.rejectedListenCount++
            Diagnostics.lastError = "رُفض فتح استماع بسبب غير مسموح: $reason"
            DebugLog.add(appContext, "listen", Diagnostics.lastError)
            backToWake()
            return
        }
        // لا تسجيل أمر وحلقة الكشف ما زالت تمسك الميكروفون؛ الانتظار
        // القصير هنا يمنع تسجيل صمت يبدو تعليقًا ولا يسمعها.
        if (wakeThread?.isAlive == true) {
            if (attempt == 20) stopWakeLoop(Diagnostics.EngineState.SESSION)
            if (attempt < 120) {
                val seq = sessionSeq
                main.postDelayed({ if (sessionGate.isCurrent(seq)) startListening(reason, attempt + 1) }, 25L)
                return
            }
            Diagnostics.lastError = "حلقة الكشف لم تحرر الميكروفون؛ لم يبدأ تسجيل منافس"
            speakThen("علّق الميكروفون عندي، ناديني من جديد بعد شوي.") { backToWake() }
            return
        }
        if (!sessionGate.isCurrent(sessionSeq)) {
            Diagnostics.rejectedListenCount++
            Diagnostics.lastError = "رُفض فتح استماع لجلسة منتهية"
            return
        }
        recordingSessionId = sessionSeq
        recordingReason = reason
        tts.stop()
        echoGuardUntil = maxOf(echoGuardUntil, System.currentTimeMillis() + ECHO_GUARD_AFTER_SPEAK_MS)
        machine.force(AssistantStateMachine.State.RECORDING, "record")
        host.onMicActive(true, false)
        Diagnostics.recordMicOpen(
            reason!!.label, ttsSpeaking || SpeechGuard.speaking
        )
        vibrate(45)
        if (shouldUseServerStt()) {
            // بدء فوري، وتسجيل أمر حساس محدود: ٨ ثوانٍ كحد أقصى،
            // و٦ ثوانٍ لنافذة متابعة بعد سؤال، ثم ينتهي بصمت.
            // نافذة المتابعة ٦ ثوانٍ لبدء الجواب، لكن إن بدأت تتكلم يمتد
            // التسجيل حتى ٢٠ ثانية ولا يقاطعها حد قصير وهي تكمل جملتها.
            val preRoll = pendingPreRollPcm?.takeIf { SpeechEndpoint.preRollUseful(it) }
            pendingPreRollPcm = null
            recorder.start(
                SpeechEndpoint.requiredSilenceMs(prefs.silenceStopMs),
                // أمر عادي ١٢ ثانية؛ نص رسالة طويل فقط ٢٠ (ضجيج الغرفة لا يمدّ التسجيل)
                maxMs = if (dialogueState?.step == DialogueStep.NEED_TEXT) WakeVerify.COMMAND_MAX_MS else 12_000L,
                preRollPcm = preRoll
            )
        } else if (voice.isAvailable()) {
            voice.start()
        } else {
            speakThen("ما قدرت أفتح الميكروفون. تأكد من إذنه في الإعدادات.") { backToWake() }
        }
    }

    private fun shouldUseServerStt(): Boolean =
        System.currentTimeMillis() >= serverSttRetryAtMs &&
            AiClient.rateLimitRemainingSec() == 0L &&
            AiClient.normalizeBaseUrl(prefs.backendUrl) != null && Net.isOnline(appContext)

    override fun onRecordingStarted() {
        val now = System.currentTimeMillis()
        if (verifyAcceptedAtMs > 0) {
            Diagnostics.lastAcceptedToRecordMs = now - verifyAcceptedAtMs
            Diagnostics.lastWakeToRecordMs = now - candidateAtMs
        } else if (sessionBeginAtMs > 0) {
            Diagnostics.lastAcceptedToRecordMs = now - sessionBeginAtMs
        }
    }

    override fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean) {
        if (machine.state != AssistantStateMachine.State.RECORDING) return
        if (!sessionGate.isCurrent(recordingSessionId)) return
        val finishedReason = recordingReason
        recordingSessionId = 0L
        recordingReason = null
        // نافذة متابعة بلا سؤال/حوار/تأكيد معلّق لا تصنع أمرًا من خلفية
        if (finishedReason == WakeVerify.ListenReason.FOLLOW_UP &&
            dialogueState == null && pendingPlan == null && pendingOpenChatContact == null
        ) {
            backToWake()
            return
        }
        beep(ToneGenerator.TONE_PROP_ACK, 90)
        if (wav == null || !heardSpeech || !wavHasClearSpeech(wav)) {
            val awaitingAnswer = dialogueState != null || pendingPlan != null ||
                pendingOpenChatContact != null
            if (awaitingAnswer && noSpeechRetries < MAX_NO_SPEECH_RETRIES) {
                noSpeechRetries++
                speakThen("ما سمعتك، عيدها.") {
                    machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "no-speech-retry")
                    startFollowUp()
                }
                return
            }
            // لا كلام واضح: إغلاق صامت بلا رد إضافي ولا إعادة استماع
            if (wakeSource == "wake-word") Diagnostics.suspectedFalseCount++
            if (awaitingAnswer) resetSessionContext("no-speech")
            backToWake()
            return
        }
        machine.force(AssistantStateMachine.State.THINKING, "transcribe")
        val seq = sessionSeq
        executor.execute {
            if (!sessionGate.isCurrent(seq)) return@execute
            try {
                val hint = buildSttHint()
                val text = AiClient.transcribe(
                    prefs.backendUrl, prefs.appToken, wav, hint, prefs.deviceId
                )
                main.post {
                    if (!sessionGate.isCurrent(seq)) return@post
                    val awaitingAnswer = dialogueState != null || pendingPlan != null ||
                        pendingOpenChatContact != null
                    val trimmed = text.trim()
                    // أمر إنهاء صريح مثل «شكرا» يُمرَّر رغم أنها قد تكون هلوسة أثناء الانتظار
                    val dismissDuringAwait = awaitingAnswer && isDismissPhrase(trimmed)
                    val tooShortOrHallucination = trimmed.isBlank() ||
                        LocalCommands.normalize(trimmed).length < 2 ||
                        (!awaitingAnswer && isHallucination(trimmed)) ||
                        (awaitingAnswer && !dismissDuringAwait && WakeVerify.isHallucination(trimmed))
                    if (tooShortOrHallucination) {
                        if (awaitingAnswer && noSpeechRetries < MAX_NO_SPEECH_RETRIES) {
                            noSpeechRetries++
                            speakThen("ما سمعتك، عيدها.") {
                                machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "no-speech-retry")
                                startFollowUp()
                            }
                            return@post
                        }
                        if (wakeSource == "wake-word") Diagnostics.suspectedFalseCount++
                        if (awaitingAnswer) resetSessionContext("no-speech")
                        backToWake()
                    } else if (System.currentTimeMillis() - lastSpokenAtMs < 25_000L &&
                        CommandIsolation.isEchoOfLastSpoken(trimmed, lastSpokenText)
                    ) {
                        DebugLog.add(appContext, "echo", "تُجاهل صدى صوت المساعد")
                        backToWake()
                    } else {
                        handleText(trimmed)
                    }
                }
            } catch (e: AiException) {
                main.post {
                    if (!sessionGate.isCurrent(seq)) return@post
                    if (e.kind == AiException.Kind.AI_UNAVAILABLE) {
                        serverSttRetryAtMs = System.currentTimeMillis() + 60_000L
                        speakThen("الخادم ما رد الحين. ناديني من جديد بعد شوي.") { backToWake() }
                    } else if (e.kind == AiException.Kind.RATE_LIMITED) {
                        serverSttRetryAtMs = maxOf(serverSttRetryAtMs, AiClient.rateLimitUntilMs)
                        val msg = if (voice.isAvailable()) {
                            "خادم الصوت وصل لحد الطلبات مؤقتًا، بأستخدم تعرف الجهاز في المرة الجاية. الأوامر المحلية شغالة."
                        } else {
                            "${UiText.aiError(appContext, e.kind)} الأوامر المحلية شغالة."
                        }
                        speakThen(msg) { backToWake() }
                    } else if (e.kind == AiException.Kind.NO_INTERNET) {
                        speakThen("ما في إنترنت الحين، بس الأوامر المحلية مثل الاتصال والساعة والبطارية وفتح التطبيقات شغالة.") { backToWake() }
                    } else {
                        speakThen(UiText.aiError(appContext, e.kind)) { backToWake() }
                    }
                }
            } catch (e: Exception) {
                main.post {
                    if (sessionGate.isCurrent(seq)) {
                        speakThen("صار عندي خطأ في فهم الكلام. جرّب مرة تانية.") { backToWake() }
                    }
                }
            }
        }
    }

    // تعرف النظام احتياطيًا
    override fun onListening() { /* جاهز */ }
    override fun onPartial(text: String) { /* لا واجهة */ }
    override fun onResult(text: String) {
        if (machine.state != AssistantStateMachine.State.RECORDING) return
        if (!sessionGate.isCurrent(recordingSessionId)) return
        recordingSessionId = 0L
        recordingReason = null
        val trimmed = text.trim()
        if (System.currentTimeMillis() - lastSpokenAtMs < 25_000L &&
            CommandIsolation.isEchoOfLastSpoken(trimmed, lastSpokenText)
        ) {
            DebugLog.add(appContext, "echo", "تُجاهل صدى صوت المساعد (system-stt)")
            backToWake()
            return
        }
        machine.force(AssistantStateMachine.State.THINKING, "system-stt")
        handleText(trimmed)
    }
    override fun onError(kind: VoiceController.ErrorKind, code: Int) {
        if (machine.state != AssistantStateMachine.State.RECORDING) return
        if (!sessionGate.isCurrent(recordingSessionId)) return
        recordingSessionId = 0L
        recordingReason = null
        val soft = kind == VoiceController.ErrorKind.NO_MATCH ||
            kind == VoiceController.ErrorKind.SPEECH_TIMEOUT
        if (soft) backToWake()
        else speakThen(UiText.speechError(appContext, kind, code)) { backToWake() }
    }

    /** بوابة وضوح قبل الخادم: مدة وطاقة كافيتان لكلام حقيقي. */
    private fun wavHasClearSpeech(wav: ByteArray): Boolean {
        val pcm = WakeWord.pcmFromWav(wav) ?: return false
        if (pcm.size < WakeWord.SAMPLE_RATE / 3) return false
        var peak = 0; var sum = 0.0; var voiced = 0
        for (v in pcm) {
            val a = if (v < 0) -v.toInt() else v.toInt()
            if (a > peak) peak = a
            sum += v.toDouble() * v
            if (a > 180) voiced++
        }
        val rms = sqrt(sum / pcm.size)
        return peak >= 220 && rms >= 45.0 && voiced.toDouble() / pcm.size >= 0.04
    }

    /**
     * ينفّذ الأمر التالي من السلسلة داخل الجلسة نفسها بعد انتهاء الأول: يُصفَّر
     * الحوار والتأكيد المعلّق فقط، وينتظر خدمة الوصول حتى تنتهي مهمتها
     * (اتصال/رسالة/يوتيوب) حتى لا يتداخل أمران على الشاشة.
     */
    private fun drainQueuedCommand(): Boolean {
        val next = queuedCommands.removeFirstOrNull() ?: return false
        dialogueState = null
        pendingPlan = null
        pendingPlanExpiresAt = 0L
        pendingOpenChatContact = null
        followUpUntilMs = 0L
        afterSpeak = null
        afterSpeakSessionId = 0L
        speechCallbackSeq++
        noSpeechRetries = 0
        unknownAnswerRetries = 0
        machine.force(AssistantStateMachine.State.THINKING, "queued-command")
        val token = ++queueDrainToken
        main.postDelayed({
            pollQueuedCommand(next, sessionSeq, token, System.currentTimeMillis())
        }, 600L)
        return true
    }

    private fun pollQueuedCommand(next: String, seq: Long, token: Int, startedAt: Long) {
        if (token != queueDrainToken || !sessionGate.isCurrent(seq)) return
        val waited = System.currentTimeMillis() - startedAt
        if ((MosaediAccessibilityService.hasActiveTask() || ttsSpeaking) && waited < 30_000L) {
            main.postDelayed({ pollQueuedCommand(next, seq, token, startedAt) }, 400L)
            return
        }
        handleText(next)
    }

    private fun backToWake() {
        if (queuedCommands.isNotEmpty() && sessionSeq != 0L && sessionGate.isCurrent(sessionSeq) &&
            drainQueuedCommand()
        ) return
        // إغلاق كامل: لا متابعة ولا حوار ولا تأكيد يبقى يستمع لخلفية بعدها
        resetSessionContext("done")
        if (prefs.wakeWordEnabled && prefs.autoStart) {
            machine.force(AssistantStateMachine.State.WAKE_LISTENING, "done")
            host.onMicActive(true, true)
            // حماية صدى بعد آخر نطق قبل أن تسمع الحلقة من جديد
            val wait = (echoGuardUntil - System.currentTimeMillis()).coerceIn(0L, 2_000L)
            if (wait > 0) main.postDelayed({
                if (machine.state == AssistantStateMachine.State.WAKE_LISTENING) ensureWakeLoopSoon("done")
            }, wait) else ensureWakeLoopSoon("done")
        } else {
            machine.force(AssistantStateMachine.State.STOPPED, "done")
            host.onMicActive(false, false)
        }
    }

    // ───────────────────────── فهم الأمر وتنفيذه ─────────────────────────

    private fun handleText(rawText: String) {
        DebugLog.add(appContext, "أمر", "طول=${rawText.length}")
        // اسم المساعد ليس جزءًا من الأمر: «مساعدي اتصل على رؤى» كان يُقرأ
        // «مساعد» اسم جهة اتصال فيقول لا يوجد شخص بهذا الاسم.
        val calledByName = CommandParser.startsWithAssistantName(rawText, prefs.assistantName)
        val text = CommandParser.stripAssistantName(rawText, prefs.assistantName)
        val pendingAtStart = dialogueState != null || pendingPlan != null || pendingOpenChatContact != null
        if (text.isBlank()) {
            if (pendingAtStart) {
                machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "name-only")
                startFollowUp()
            } else backToWake()
            return
        }
        // أوامر متتابعة: الأول الآن والباقي بالدور. لا تقسيم داخل نص رسالة
        // مطلوب كتابته، ولا لرسالة نصها ضمن الجملة نفسها.
        if (dialogueState?.step != DialogueStep.NEED_TEXT) {
            val parts = CommandParser.splitCompound(text)
            val firstIntent = if (parts.size > 1) CommandParser.parseIntent(parts.first()) else null
            val firstIsMessageBody = firstIntent is LocalIntent.SendMessage && !firstIntent.text.isNullOrBlank()
            if (parts.size > 1 && !firstIsMessageBody) {
                queuedCommands.addAll(0, parts.drop(1))
                handleText(parts.first())
                return
            }
        }
        val normalizedAll = LocalCommands.normalize(text)
        val nameNorm = LocalCommands.normalize(prefs.assistantName)
        val stripped = normalizedAll
            .removePrefix("يا $nameNorm ").removePrefix("$nameNorm ")
            .removeSuffix(" يا $nameNorm").removeSuffix(" $nameNorm").trim()
        val inMessageBody = dialogueState?.step == DialogueStep.NEED_TEXT

        // تأكيد إلغاء طلب معلّق بعد عبارة «خلاص ما أبغى شي»
        if (pendingCancelConfirm) {
            if (isHardCancelPhrase(text) || CommandIsolation.isExplicitDismissNothing(stripped)) {
                cancelSession("voice-dismiss-confirmed")
                speakThen("حاضر") { backToWake() }
                return
            }
            when (Confirmation.parse(stripped)) {
                Confirmation.Answer.YES -> {
                    cancelSession("voice-dismiss-confirmed")
                    speakThen("حاضر") { backToWake() }
                    return
                }
                Confirmation.Answer.NO -> {
                    pendingCancelConfirm = false
                    val resume = pendingPlan?.confirmText
                        ?: dialogueState?.let { ConversationDialogue.tick(it, System.currentTimeMillis()).prompt }
                    if (resume != null) {
                        speakThen(resume) {
                            machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "cancel-declined")
                            startFollowUp()
                        }
                    } else {
                        speakThen("تمام") { backToWake() }
                    }
                    return
                }
                Confirmation.Answer.OTHER -> {
                    cancelSession("voice-dismiss-unclear")
                    speakThen("حاضر") { backToWake() }
                    return
                }
            }
        }

        // إلغاء مباشر صريح («الغي» / «وقف» / «توقف» / «stop» / «cancel»)
        if (isHardCancelPhrase(text)) {
            cancelSession("voice-hard-cancel")
            speakThen("حاضر") { backToWake() }
            return
        }

        // «خلاص ما أبغى شي» وأخواتها: مع سياق معلّق نسأل مرة واحدة، وبلا سياق نرد «حاضر» ونغلق فورًا
        val explicitDismiss = !inMessageBody && CommandIsolation.isExplicitDismissNothing(stripped)
        if (explicitDismiss) {
            val hasOngoing = pendingAtStart || queuedCommands.isNotEmpty() ||
                MosaediAccessibilityService.hasActiveTask()
            if (hasOngoing) {
                pendingCancelConfirm = true
                speakThen("أكيد تبي ألغي؟") {
                    machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "confirm-cancel")
                    startFollowUp()
                }
            } else {
                cancelSession("voice-dismiss")
                speakThen("حاضر") { backToWake() }
            }
            return
        }

        // عبارات مجاملة قصيرة («شكرًا» / «تمام»): لا تلغي حوارًا ينتظر جوابًا!
        if (!inMessageBody && CommandIsolation.isCourtesyOnly(stripped)) {
            val isConfirmWord = Confirmation.parse(stripped) == Confirmation.Answer.YES
            if (pendingAtStart) {
                if (!isConfirmWord) {
                    val resume = pendingPlan?.confirmText
                        ?: dialogueState?.let { ConversationDialogue.tick(it, System.currentTimeMillis()).prompt }
                    if (resume != null && unknownAnswerRetries < MAX_UNKNOWN_ANSWER_RETRIES) {
                        unknownAnswerRetries++
                        speakThen("العفو. $resume") {
                            machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "courtesy-resume")
                            startFollowUp()
                        }
                        return
                    }
                    cancelSession("voice-courtesy-end")
                    speakThen("العفو") { backToWake() }
                    return
                }
            } else {
                cancelSession("voice-courtesy")
                speakThen("العفو") { backToWake() }
                return
            }
        }

        // الاسم وحده ليس أمرًا ولا يُرسل للذكاء ليختلق ردًا
        if (normalizedAll == nameNorm) {
            backToWake()
            return
        }
        // طلب إعادة آخر رد منطوق
        if (!inMessageBody && CommandIsolation.isRepeatRequest(stripped)) {
            val repeat = lastReplyForRepeat.ifBlank { "ما قلت شي قبل شوي." }
            speakThen(repeat) { backToWake() }
            return
        }
        // فحص «هل كل شيء يعمل؟» الصوتي الآمن (بلا تفاصيل مطورين)
        if (!inMessageBody && CommandIsolation.isHealthCheckQuestion(stripped)) {
            val seq = sessionSeq
            machine.force(AssistantStateMachine.State.THINKING, "safe-diag")
            executor.execute {
                val report = SafeDiagnostics.runWithNetwork(appContext, prefs)
                main.post {
                    if (sessionGate.isCurrent(seq)) {
                        speakThen(report.spokenSummary()) { backToWake() }
                    }
                }
            }
            return
        }
        val localKind = LocalCommands.match(stripped) ?: LocalCommands.match(text)
        if (localKind == LocalCommands.Kind.TIME ||
            localKind == LocalCommands.Kind.DATE ||
            localKind == LocalCommands.Kind.BATTERY
        ) {
            val st = dialogueState
            val pp = pendingPlan
            val midMessage = st?.step == DialogueStep.NEED_TEXT
            if (!midMessage && (st != null || pp != null)) {
                // سؤال سريع أثناء طلب معلّق: نجيب ثم نعيد السؤال بدل إسقاط الطلب
                val answer = localReply(localKind)
                if (st != null) {
                    val re = ConversationDialogue.tick(st, System.currentTimeMillis())
                    val q = re.prompt
                    if (re.effect is DialogueEffect.Ask && q != null) {
                        dialogueState = re.state
                        speakThen("$answer. نرجع لطلبك. $q") {
                            machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "dialogue-resume")
                            startFollowUp()
                        }
                        return
                    }
                } else if (pp != null) {
                    speakThen("$answer. نرجع لطلبك. " + pp.confirmText) {
                        machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "confirm-resume")
                        startFollowUp()
                    }
                    return
                }
            }
            dialogueState = null
            pendingPlan = null
            speakThen(localReply(localKind)) { backToWake() }
            return
        }
        // أمر ثانٍ صريح يقطع الأول ولا يُبتلع جوابًا لتأكيده/حواره؛ هذا
        // سبب تكرار الأمر الأول أو اختلاق إكماله. في مرحلة نص الرسالة
        // يلزم ذكر الاسم حتى لا يُقطع محتوى رسالة مقصود يشبه أمرًا.
        var effectiveText = text
        val hasPendingContext = pendingPlan != null || dialogueState != null ||
            pendingOpenChatContact != null
        val confirmationAnswer = (pendingPlan != null ||
            dialogueState?.step == DialogueStep.CONFIRM ||
            dialogueState?.step == DialogueStep.CONFIRM_MAYBE) &&
            Confirmation.parseDetailed(effectiveText) != Confirmation.ConfirmAnswer.UNKNOWN
        if (hasPendingContext && !confirmationAnswer) {
            val inMessageText = dialogueState?.step == DialogueStep.NEED_TEXT
            if (calledByName || (!inMessageText && CommandIsolation.isFreshCommand(stripped))) {
                dialogueState = null
                pendingPlan = null
                pendingPlanExpiresAt = 0L
                pendingOpenChatContact = null
                followUpUntilMs = 0L
                effectiveText = stripped
            }
        }
        // جواب سؤال تطبيق فتح المحادثة
        pendingOpenChatContact?.let { contact ->
            val app = TargetApp.fromSpoken(effectiveText)
            if (app in setOf(TargetApp.WHATSAPP, TargetApp.BOTIM, TargetApp.IMO)) {
                pendingOpenChatContact = null
                handleDialogue(
                    ConversationDialogue.start(
                        LocalIntent.OpenChat(contact, app), System.currentTimeMillis()
                    )
                )
            } else {
                speakThen("قول واتس ولا بوتيم ولا إيمو.") {
                    machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "open-chat-app")
                    startFollowUp()
                }
            }
            return
        }
        // جواب تأكيد إجراء معلّق
        val plan = pendingPlan
        if (plan != null) {
            if (System.currentTimeMillis() > pendingPlanExpiresAt) {
                pendingPlan = null
                speakThen("انتهى وقت التأكيد، لغيت الطلب القديم.") { backToWake() }
                return
            }
            when (Confirmation.parse(effectiveText)) {
                Confirmation.Answer.YES -> {
                    pendingPlan = null
                    if (!claimExecution(plan.action, plan.contact)) { backToWake(); return }
                    learnAlias(plan.action.contact, plan.contact)
                    machine.force(AssistantStateMachine.State.EXECUTING, "confirm-yes")
                    val outcome = actions.execute(plan)
                    speakThen(outcome.message) { backToWake() }
                }
                Confirmation.Answer.NO -> {
                    pendingPlan = null
                    speakThen(WhiteDialect.CANCELLED) { backToWake() }
                }
                Confirmation.Answer.OTHER ->
                    if (unknownAnswerRetries < MAX_UNKNOWN_ANSWER_RETRIES) {
                        unknownAnswerRetries++
                        speakThen("ما فهمت جوابك. " + plan.confirmText) {
                            machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "confirm-retry")
                            startFollowUp()
                        }
                    } else {
                        pendingPlan = null
                        unknownAnswerRetries = 0
                        speakThen("ما فهمت جوابك، لغيت الطلب.") { backToWake() }
                    }
            }
            return
        }
        // حوار استكمال (شخص/تطبيق/نص/تأكيد)
        dialogueState?.let { st ->
            val unclearConfirm = (st.step == DialogueStep.CONFIRM ||
                st.step == DialogueStep.CONFIRM_MAYBE) &&
                Confirmation.parseDetailed(effectiveText) == Confirmation.ConfirmAnswer.UNKNOWN
            if (unclearConfirm && unknownAnswerRetries >= MAX_UNKNOWN_ANSWER_RETRIES) {
                dialogueState = null
                unknownAnswerRetries = 0
                speakThen("ما فهمت جوابك، لغيت الطلب.") { backToWake() }
                return
            }
            if (unclearConfirm) unknownAnswerRetries++
            handleDialogue(ConversationDialogue.onInput(st, effectiveText, System.currentTimeMillis()))
            return
        }
        // مفتاح إيقاف سريع اختياري بأمر صريح منها فقط، لا افتراضيًا
        val n0 = LocalCommands.normalize(text)
        if (n0 in setOf("اسكت", "توقف عن الاستماع", "اوقف الاستماع", "وقف الاستماع")) {
            stopWakeListening()
            return
        }
        // إيقاف كلمة التنبيه صوتيًا
        val n = n0
        if ((n.contains("وقف") || n.contains("اوقف") || n.contains("طفي")) &&
            (n.contains("تنبيه") || n.contains("استماع") || n.contains("مناداه") || n.contains("مناداة"))
        ) {
            stopWakeListening()
            return
        }
        // «شغل الأغنية» وحده: لا يعيد طلب جلسة سابقة أبدًا؛ يسأل من جديد
        if (CommandParser.isBarePlayRequest(effectiveText)) {
            speakThen("شنو أشغّل لك؟ قول اسم الأغنية أو السورة.") {
                machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "media-ask")
                startFollowUp()
            }
            return
        }
        // أوامر محلية فورية: وقت/تاريخ/بطارية/تحية — لا خادم ولا انتظار
        LocalCommands.match(effectiveText)?.let { kind ->
            speakThen(localReply(kind)) { backToWake() }
            return
        }
        // نية محلية: اتصال/رسالة/فتح/تشغيل/إشعارات/وقت
        CommandParser.parseIntent(effectiveText)?.let { intent ->
            handleDialogue(ConversationDialogue.start(intent, System.currentTimeMillis()))
            return
        }
        // تحكم بالجهاز عبر خدمة الوصول
        CommandParser.parseDevice(effectiveText)?.let { device ->
            val svc = MosaediAccessibilityService.instance
            if (svc == null) {
                speakThen("فعّل خدمة إمكانية الوصول من الإعدادات عشان أتحكم بالجهاز.") { backToWake() }
            } else {
                machine.force(AssistantStateMachine.State.EXECUTING, "device")
                svc.runDevice(device.kind, device.arg)
                backToWake()
            }
            return
        }
        CommandParser.parseRename(effectiveText)?.let { newName ->
            prefs.assistantName = newName
            speakThen("تمام، اسمي الحين $newName.") { backToWake() }
            return
        }
        CommandParser.parsePlay(effectiveText)?.let { play ->
            prefs.lastMediaQuery = play.text
            startAction(play)
            return
        }
        CommandParser.parseCall(effectiveText)?.let { call ->
            startAction(call)
            return
        }
        // لا نرسل كلامًا غير واضح أو حديث خلفية طويل بلا نية/سؤال للذكاء الاصطناعي
        if (CommandIsolation.shouldSkipAi(effectiveText)) {
            speakThen("ما فهمت، عيد طلبك.") { backToWake() }
            return
        }
        // أي شيء آخر: ذكاء اصطناعي، مع إعلان تقدّم
        askAi(effectiveText)
    }

    private fun localReply(kind: LocalCommands.Kind): String = when (kind) {
        LocalCommands.Kind.TIME -> SpokenTime.now()
        LocalCommands.Kind.DATE -> SpokenTime.today()
        LocalCommands.Kind.BATTERY -> {
            val intent = appContext.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) "بطارية الهاتف ${level * 100 / scale} بالمئة"
            else "ما قدرت أعرف نسبة البطارية"
        }
        LocalCommands.Kind.GREETING -> "أهلًا فيك، أنا ${prefs.assistantName}. كيف أقدر أساعدك؟"
        LocalCommands.Kind.AUTOSTART_ON -> {
            prefs.autoStart = true
            prefs.wakeWordEnabled = true
            activate("voice-on")
            "تمام، شغّلت كلمة التنبيه. ناديني باسمي في أي وقت."
        }
        LocalCommands.Kind.AUTOSTART_OFF -> {
            prefs.autoStart = false
            stopWakeListening(speak = false)
            "تمام، وقّفت التشغيل في الخلفية."
        }
        LocalCommands.Kind.ACCESSIBILITY ->
            "افتح التطبيق ثم الإعدادات، وفعّل خدمة إمكانية الوصول من معالج الإعداد."
    }

    private fun handleDialogue(transition: DialogueTransition) {
        val prevStep = dialogueState?.step
        dialogueState = transition.state
        val newStep = transition.state?.step
        if (newStep == DialogueStep.CONFIRM && prevStep != DialogueStep.CONFIRM) {
            unknownAnswerRetries = 0
        }
        when (val e = transition.effect) {
            is DialogueEffect.Ask -> speakThen(e.prompt) {
                machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "dialogue-ask")
                startFollowUp()
            }
            is DialogueEffect.ResolveContact -> {
                val st = transition.state ?: return
                val seq = sessionSeq
                machine.force(AssistantStateMachine.State.THINKING, "resolve-contact")
                executor.execute {
                    if (!sessionGate.isCurrent(seq)) return@execute
                    val resolution = try {
                        ContactResolver.findDetailed(appContext, e.spokenName, prefs)
                    } catch (ex: Exception) {
                        ContactResolver.Resolution.NotFound
                    }
                    main.post {
                        if (sessionGate.isCurrent(seq) && dialogueState === st) {
                            handleDialogue(
                                ConversationDialogue.onContactResolution(
                                    st, resolution, System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
            }
            is DialogueEffect.Execute -> executeResolved(e.action)
            is DialogueEffect.Cancelled ->
                if (e.prompt.isNotBlank()) speakThen(e.prompt) { backToWake() } else backToWake()
            is DialogueEffect.Expired -> speakThen(e.prompt) { backToWake() }
        }
    }

    private fun executeResolved(resolved: ResolvedAction) {
        when (val intent = resolved.intent) {
            LocalIntent.AskTime -> speakThen(SpokenTime.now()) { backToWake() }
            is LocalIntent.ReadNotifications -> {
                val sender = MosaediNotificationListenerService.pendingSender()
                val app = MosaediNotificationListenerService.pendingApp()
                val wanted = intent.app?.id
                val reply = when {
                    sender == null -> "ما في إشعارات جديدة من واتساب أو إيمو أو بوتيم"
                    wanted != null && app != null && app.name.lowercase() != wanted ->
                        "آخر إشعار من $sender على ${app.displayName}، مو من التطبيق اللي طلبته"
                    else -> {
                        val text = MosaediNotificationListenerService.consumePendingText()
                        if (text.isNullOrBlank()) "آخر رسالة من $sender، وما فيها نص أقرأه"
                        else "رسالة من $sender: $text"
                    }
                }
                speakThen(reply) { backToWake() }
            }
            is LocalIntent.OpenApp, is LocalIntent.PlayMedia -> {
                if (intent is LocalIntent.PlayMedia) prefs.lastMediaQuery = intent.query
                val req = CommandParser.toActionRequest(intent)
                if (req != null) startAction(req)
                else speakThen("ما قدرت أفتح المطلوب.") { backToWake() }
            }
            is LocalIntent.OpenChat -> {
                if (intent.app == null) {
                    pendingOpenChatContact = intent.contact
                    speakThen("أبحث عنه في واتس ولا بوتيم ولا إيمو؟") {
                        machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "open-chat-app")
                        startFollowUp()
                    }
                } else {
                    // بحث بالاسم/التهجئة وحلّ جهة الاتصال وتأكيد كامل في startAction
                    val req = CommandParser.toActionRequest(intent)
                    if (req != null) startAction(req)
                    else speakThen("ما عرفت اسم الشخص. عيد الاسم أو تهجئته.") {
                        machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "open-chat-name")
                        startFollowUp()
                    }
                }
            }
            is LocalIntent.Call, is LocalIntent.SendMessage -> {
                val req = CommandParser.toActionRequest(intent)
                val contact = resolved.contact
                val number = resolved.e164 ?: resolved.phone?.number
                if (req == null || contact == null || number.isNullOrBlank()) {
                    speakThen("ما اكتملت بيانات الاتصال، لغيت الطلب عشان ما أنفذ لشخص غلط.") {
                        backToWake()
                    }
                    return
                }
                // التأكيد الكامل تم في الحوار؛ نفّذ بالرقم المحسوم نفسه
                // وتعلّم الاسم كما نطقه المستخدم (إنجليزي منطوق عربيًا مثلًا)
                // حتى لا يتكرر العناء في المرة الجاية
                val spoken = when (intent) {
                    is LocalIntent.Call -> intent.contact
                    is LocalIntent.SendMessage -> intent.contact
                    else -> null
                }
                if (!spoken.isNullOrBlank() && contact.id > 0 &&
                    !spoken.equals(contact.displayName, ignoreCase = true)
                ) {
                    try { prefs.saveAlias(ContactAlias(contact.id, spoken)) } catch (e: Exception) { }
                }
                if (!claimExecution(req, ContactResolver.Contact(contact.id, contact.displayName, number))) {
                    backToWake(); return
                }
                machine.force(AssistantStateMachine.State.EXECUTING, "resolved")
                val plan = ActionExecutor.Plan(
                    req, ContactResolver.Contact(contact.id, contact.displayName, number), ""
                )
                val outcome = actions.execute(plan)
                speakThen(outcome.message) { backToWake() }
            }
        }
    }

    /** حفظ الاسم المنطوق اسمًا مستعارًا محليًا بعد تأكيد المستخدم. */
    private fun learnAlias(spoken: String, contact: ContactResolver.Contact?) {
        if (contact == null || contact.id <= 0 || spoken.isBlank()) return
        if (spoken.equals(contact.name, ignoreCase = true)) return
        try { prefs.saveAlias(ContactAlias(contact.id, spoken)) } catch (e: Exception) { }
    }

    /** تنفيذ واحد فقط لكل إجراء داخل الجلسة؛ أي رد مكرر يُتجاهل بصمت. */
    private fun claimExecution(action: ActionRequest, contact: ContactResolver.Contact?): Boolean {
        val key = CommandIsolation.executionKey(action, contact?.name, contact?.number)
        val claimed = sessionGate.claimExecution(sessionSeq, key)
        if (!claimed) Diagnostics.lastError = "مُنع تنفيذ مكرر داخل الجلسة"
        return claimed
    }

    private fun startAction(action: ActionRequest) {
        machine.force(AssistantStateMachine.State.THINKING, "prepare")
        val seq = sessionSeq
        executor.execute {
            if (!sessionGate.isCurrent(seq)) return@execute
            val prepared = actions.prepare(action)
            main.post {
                if (!sessionGate.isCurrent(seq)) return@post
                when (prepared) {
                    is ActionExecutor.Prepared.Failed ->
                        speakThen(prepared.message) { backToWake() }
                    is ActionExecutor.Prepared.NeedPermission ->
                        speakThen(
                            "أحتاج إذنًا أكمل به الطلب. افتح التطبيق ووافق على الإذن، ثم ناديني من جديد."
                        ) { backToWake() }
                    is ActionExecutor.Prepared.Ready -> {
                        val plan = prepared.plan
                        if (plan.confirmText.isEmpty()) {
                            if (!claimExecution(plan.action, plan.contact)) { backToWake(); return@post }
                            // فتح تطبيق/تشغيل: انطق أولًا ثم نفّذ حتى لا يختفي
                            // الصوت فوق المقطع أو يعلّق عند فتحه
                            machine.force(AssistantStateMachine.State.EXECUTING, "action")
                            val outcome = actions.execute(plan)
                            speakThen(outcome.message) { backToWake() }
                        } else {
                            pendingPlan = plan
                            pendingPlanExpiresAt = System.currentTimeMillis() + 45_000L
                            unknownAnswerRetries = 0
                            speakThen("فهمت طلبك. " + plan.confirmText) {
                                machine.force(
                                    AssistantStateMachine.State.AWAITING_ANSWER, "confirm"
                                )
                                startFollowUp()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun askAi(text: String) {
        machine.force(AssistantStateMachine.State.THINKING, "ai")
        val seq = sessionSeq
        executor.execute {
            if (!sessionGate.isCurrent(seq)) return@execute
            try {
                if (AiClient.normalizeBaseUrl(prefs.backendUrl) == null) {
                    throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
                }
                if (!Net.isOnline(appContext)) {
                    throw AiException(AiException.Kind.NO_INTERNET, "offline")
                }
                val result = AiClient.chatResult(
                    prefs.backendUrl, prefs.appToken,
                    listOf(ChatMessage.ROLE_USER to text),
                    prefs.assistantName, prefs.deviceId
                )
                main.post {
                    if (!sessionGate.isCurrent(seq)) return@post
                    val action = result.action
                    if (action != null) {
                        // أمر لم يفهمه المحلل المحلي فاقترحه الذكاء: لا تشغيل ولا فتح بلا موافقة منطوقة
                        if (action.type == ActionExecutor.TYPE_PLAY_MEDIA ||
                            action.type == ActionExecutor.TYPE_OPEN_APP
                        ) {
                            val what = if (action.type == ActionExecutor.TYPE_PLAY_MEDIA)
                                "تشغيل ${action.text}" else "فتح ${action.app}"
                            val plan = ActionExecutor.Plan(
                                action, null, "فهمت إنك تبي $what. أنفّذ؟ قول نعم أو لا."
                            )
                            pendingPlan = plan
                            pendingPlanExpiresAt = System.currentTimeMillis() + 45_000L
                            speakThen(plan.confirmText) {
                                machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "ai-confirm")
                                startFollowUp()
                            }
                        } else startAction(action)
                    }
                    else speakThen(result.reply) { backToWake() }
                }
            } catch (e: AiException) {
                DebugLog.add(appContext, "ai", "kind=${e.kind} ${AiClient.lastChatDiagnostic}")
                main.post {
                    if (sessionGate.isCurrent(seq)) {
                        val msg = if (e.kind == AiException.Kind.NO_INTERNET) {
                            "ما في إنترنت الحين، بس الأوامر المحلية مثل الاتصال والساعة والبطارية وفتح التطبيقات شغالة."
                        } else {
                            UiText.aiError(appContext, e.kind)
                        }
                        speakThen(msg) { backToWake() }
                    }
                }
            } catch (e: Exception) {
                main.post {
                    if (sessionGate.isCurrent(seq)) {
                        speakThen("صار عندي خطأ. جرّب مرة تانية.") { backToWake() }
                    }
                }
            }
        }
        main.postDelayed({
            if (sessionGate.isCurrent(seq) && machine.state == AssistantStateMachine.State.THINKING) {
                speakOnly(WhiteDialect.SERVER_SLOW)
            }
        }, 8_000L)
    }

    // ───────────────────────── نطق ─────────────────────────

    private fun speakThen(text: String, then: () -> Unit) {
        val token = ++speechCallbackSeq
        afterSpeak = then
        afterSpeakSessionId = sessionSeq
        lastSpokenText = text
        lastSpokenAtMs = System.currentTimeMillis()
        if (text.isNotBlank() && text != "ما قلت شي قبل شوي.") lastReplyForRepeat = text
        // حارس صدى بزمن النطق المقدّر لا ٣٠ ثانية ثابتة كانت تبتلع
        // المناداة التالية فتتكلم ولا يسمعها.
        echoGuardUntil = System.currentTimeMillis() +
            (1_500L + text.length * 160L).coerceAtMost(20_000L)
        machine.force(AssistantStateMachine.State.SPEAKING, "speak")
        tts.speak(text, prefs.speechRate, prefs.pitch)
        // مراقب TTS داخلي يكمل؛ وهذه مهلة إضافية حتى لا تعلق الجلسة
        main.postDelayed({
            // مهلة نطق قديم لا تُطلق متابعة نطق أحدث في الجلسة نفسها
            if (token == speechCallbackSeq && machine.state == AssistantStateMachine.State.SPEAKING &&
                afterSpeak != null && sessionGate.isCurrent(afterSpeakSessionId)
            ) {
                val next = afterSpeak
                afterSpeak = null
                afterSpeakSessionId = 0L
                speechCallbackSeq++
                next?.invoke()
            }
        }, (text.length * 220L).coerceIn(3_000L, 30_000L))
    }

    private fun speakOnly(text: String) {
        // نطق تقدم لا يمسح متابعة معلقة (سؤال/تأكيد) ولا يطلقها مبكرًا
        if (afterSpeak != null) return
        speechCallbackSeq++
        lastSpokenText = text
        lastSpokenAtMs = System.currentTimeMillis()
        echoGuardUntil = System.currentTimeMillis() +
            (1_500L + text.length * 160L).coerceAtMost(20_000L)
        tts.speak(text, prefs.speechRate, prefs.pitch)
    }

    override fun onInitResult(ready: Boolean, arabicAvailable: Boolean) {
        if (!ready || !arabicAvailable) {
            DebugLog.add(appContext, "tts", "محرك النطق ready=$ready arabic=$arabicAvailable")
        }
    }

    override fun onSpeakStart() {
        ttsSpeaking = true
    }

    override fun onSpeakDone() {
        ttsSpeaking = false
        echoGuardUntil = System.currentTimeMillis() + ECHO_GUARD_AFTER_SPEAK_MS
        val token = speechCallbackSeq
        val next = afterSpeak
        val nextSession = afterSpeakSessionId
        if (next != null) {
            afterSpeak = null
            afterSpeakSessionId = 0L
            speechCallbackSeq++
            main.post {
                if (token + 1 == speechCallbackSeq && sessionGate.isCurrent(nextSession)) next.invoke()
            }
        }
    }

    override fun onVolumeTooLow() {
        DebugLog.add(appContext, "tts", "صوت الوسائط مكتوم")
    }

    // ───────────────────────── أدوات ─────────────────────────

    private fun buildSttHint(): String {
        val names = if (
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
        ) ContactResolver.sampleNamesWithPronunciation(appContext, 25) else emptyList()
        // لا اسم تنبيه في التلميح حتى لا يتحيز التحويل لاختلاقه؛ أوامر
        // لهجية وجهات اتصال ونطقها وتهجئة فقط لدقة ما تقوله بالضبط.
        return ContactResolver.sttHint(names)
    }

    private val extraCommandHallucinations = setOf(
        "نعم", "ايوه", "حسنا", "تمام", "مرحبا"
    ).map { LocalCommands.normalize(it) }.toSet()

    private fun isHallucination(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        return n.isEmpty() || WakeVerify.isHallucination(text) || n in extraCommandHallucinations
    }

    private val hardCancelPhrases = setOf(
        "الغاء", "الغي", "الغيه", "الغيها", "الغي الموضوع", "انسى", "انسى الموضوع",
        "cancel", "stop", "وقف", "اوقف", "توقف", "ايقاف", "اطفي"
    ).map { LocalCommands.normalize(it) }.toSet()

    private fun stripAssistantFromDismiss(text: String): String {
        val nameNorm = LocalCommands.normalize(prefs.assistantName)
        return LocalCommands.normalize(text)
            .removePrefix("يا $nameNorm ").removePrefix("$nameNorm ")
            .removeSuffix(" يا $nameNorm").removeSuffix(" $nameNorm").trim()
    }

    private fun isHardCancelPhrase(text: String): Boolean {
        val s = stripAssistantFromDismiss(text)
        return s in hardCancelPhrases
    }

    private fun isDismissPhrase(text: String): Boolean {
        val s = stripAssistantFromDismiss(text)
        return s in hardCancelPhrases ||
            CommandIsolation.isExplicitDismissNothing(s) ||
            CommandIsolation.isCourtesyOnly(s)
    }

    /** يسأل المستخدم صوتيًا قبل تشغيل نتيجة يوتيوب قريبة لم تطابق حرفيًا. */
    private fun onYoutubeSuggestion(title: String) {
        if (machine.state == AssistantStateMachine.State.STOPPED) return
        if (machine.isBusy) cancelSession("youtube-suggest-replace")
        resetSessionContext("youtube-suggest")
        val session = sessionGate.begin("youtube-suggest")
        sessionSeq = session.id
        stopWakeLoopAndWait()
        val prompt = "لقيت $title، أشغّله؟ قل أيوه أو لا."
        val plan = ActionExecutor.Plan(
            ActionRequest(ActionExecutor.TYPE_PLAY_MEDIA, "", title, TargetApp.YOUTUBE.id),
            null,
            prompt
        )
        pendingPlan = plan
        pendingPlanExpiresAt = System.currentTimeMillis() + 45_000L
        unknownAnswerRetries = 0
        noSpeechRetries = 0
        speakThen(prompt) {
            machine.force(AssistantStateMachine.State.AWAITING_ANSWER, "yt-suggest")
            startFollowUp()
        }
    }

    private fun vibrate(ms: Long) {
        try {
            val v = appContext.getSystemService(Vibrator::class.java) ?: return
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) { /* مؤشر إضافي */ }
    }

    private fun beep(toneType: Int, ms: Int) {
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone?.startTone(toneType, ms)
        } catch (e: Exception) { /* النغمة اختيارية */ }
    }

    /** إيقاف مؤقت لحلقة الكشف أثناء تسجيل العيّنات/اختبارها حتى لا تنافس الميكروفون. */
    fun pauseWakeLoop() {
        wakePaused = true
        stopWakeLoop(Diagnostics.EngineState.PAUSED)
        host.onMicActive(false, false)
        Diagnostics.loopError = "متوقفة مؤقتًا للتسجيل أو الاختبار"
    }

    /** استئناف بعد التسجيل/الاختبار مع إعادة تحميل العيّنات المحفوظة توًا. */
    fun resumeWakeLoop(reason: String) {
        wakePaused = false
        if (prefs.wakeWordEnabled && prefs.autoStart) {
            if (machine.state == AssistantStateMachine.State.STOPPED) {
                machine.force(AssistantStateMachine.State.WAKE_LISTENING, reason)
            }
            ensureWakeLoopSoon(reason)
            startWatchdog()
        }
        DebugLog.add(appContext, "wake", "استئناف كلمة التنبيه ($reason)")
    }

    /** إعلان إشعار وارد صوتيًا دون فتح واجهة، إن لم نكن مشغولين. */
    fun announce(text: String): Boolean {
        // لا تنشيط ولا كلام إلا بمناداة مؤكدة أو بديل لمسي صريح؛
        // الإشعار الوارد يصل إشعارًا صامتًا، وتقرأه عند مناداتها وطلبها.
        Diagnostics.lastError = "إشعار وارد بانتظار طلب القراءة"
        return false
    }

    /**
     * تشخيص ذاتي لكلمة التنبيه يقرأه الإعدادات والإشعار وسجل التشخيص.
     * الهدف: لا صمت يوحي أنها تعمل وهي لا تعمل؛ كل حالة لها سبب مكتوب.
     */
    object Diagnostics {
        enum class EngineState(val label: String) {
            STOPPED("متوقف"), STARTING("يُحمَّل"), RUNNING("محمّل والحلقة تعمل"),
            PAUSED("متوقف مؤقتًا للاختبار"), SESSION("جلسة أمر جارية"),
            RECOVERING("يُستعاد"), ERROR("خطأ")
        }

        @Volatile var engineState = EngineState.STOPPED
        @Volatile var engineLoaded = false
        @Volatile var loopGeneration = 0
        @Volatile var recoveryCount = 0
        @Volatile var lastRecoveryAt = 0L
        @Volatile var loopRunning = false
        @Volatile var loopStartedAt = 0L
        @Volatile var lastHeartbeatAt = 0L
        @Volatile var micRms = 0.0
        @Volatile var micPeak = 0
        @Volatile var lastHeardAt = 0L
        @Volatile var lastDistance = -1.0
        @Volatile var lastThreshold = -1.0
        @Volatile var lastCandidateAt = 0L
        @Volatile var lastRejectReason = "لم يُسمع مرشح بعد"
        @Volatile var loopError = ""
        @Volatile var templatesInLoop = 0
        @Volatile var engineName = "لم يُحمَّل بعد"
        @Volatile var keywordLoaded = ""
        @Volatile var acceptedCount = 0
        @Volatile var rejectedCount = 0
        @Volatile var candidateCount = 0
        @Volatile var silentRejectedCount = 0
        @Volatile var lastCandidateKeyword = ""
        @Volatile var lastVerifyText = ""
        @Volatile var lastVerifyReason = "لم يُتحقق من مرشح بعد"
        @Volatile var lastVerifyMs = -1L
        @Volatile var lastWakeToReplyMs = -1L
        @Volatile var lastAcceptedToRecordMs = -1L
        @Volatile var lastWakeToRecordMs = -1L
        @Volatile var suspectedFalseCount = 0
        @Volatile var suppressedEchoCount = 0
        @Volatile var lastActivationAt = 0L
        @Volatile var lastActivationSource = "لا تنشيط بعد"
        @Volatile var lastActivationReason = "—"
        @Volatile var lastError = ""
        @Volatile var lastTest = "لم يُجرَ اختبار كلمة تنبيه بعد في هذه النسخة"
        @Volatile var rejectedListenCount = 0
        private val micOpenCounts = LinkedHashMap<String, Int>()
        private val micOpenRecent = ArrayDeque<String>()
        private val sessionRecent = ArrayDeque<String>()

        @Synchronized
        fun beginLoop(generation: Int) {
            loopGeneration = generation
            engineState = EngineState.STARTING
            engineLoaded = false
            templatesInLoop = 0
            keywordLoaded = ""
            loopRunning = false
            loopStartedAt = System.currentTimeMillis()
            lastHeartbeatAt = loopStartedAt
            loopError = ""
        }

        @Synchronized
        fun publishEngineLoaded(generation: Int, keywordLines: List<String>, label: String = SherpaWakeEngine.ENGINE_NAME) {
            if (generation != loopGeneration) return
            engineName = label
            // كاشف سحابي فقط: لا صيغ محلية، لكن الحلقة سليمة وتعمل بمقاطع الكلام + Whisper
            keywordLoaded = if (keywordLines.isEmpty()) "تحقق سحابي بالاسم" else keywordLines.joinToString(" | ")
            templatesInLoop = maxOf(1, keywordLines.size)
            engineLoaded = true
        }

        @Synchronized
        fun publishLoopRunning(generation: Int) {
            if (generation != loopGeneration || !engineLoaded) return
            engineState = EngineState.RUNNING
            loopRunning = true
            lastHeartbeatAt = System.currentTimeMillis()
            loopError = ""
        }

        @Synchronized
        fun setEngineState(state: EngineState, error: String = loopError) {
            engineState = state
            loopError = error
            if (state != EngineState.RUNNING) {
                loopRunning = false
                engineLoaded = false
                templatesInLoop = 0
                if (state == EngineState.STOPPED || state == EngineState.PAUSED ||
                    state == EngineState.SESSION
                ) keywordLoaded = ""
            }
        }

        fun heartbeatFresh(now: Long = System.currentTimeMillis()): Boolean =
            lastHeartbeatAt > 0 && now - lastHeartbeatAt <= 15_000L

        /** مصدر الحقيقة الوحيد لجاهزية المحرك والحلقة في كل الشاشات. */
        fun engineReady(now: Long = System.currentTimeMillis()): Boolean =
            WakeLoopHealth.ready(
                engineState == EngineState.RUNNING, engineLoaded, templatesInLoop,
                loopRunning, lastHeartbeatAt, now
            )

        fun wakeMissingReason(context: Context): String? {
            val prefs = Prefs(context)
            if (!prefs.autoStart || !prefs.wakeWordEnabled) return null
            if (engineState == EngineState.SESSION) return null
            if (engineReady()) {
                return if (lastHeardAt > 0L) null
                else "المحرك محمّل والحلقة تعمل، لكن لم يُسمع صوت بعد؛ تكلّم قرب الهاتف وحدّث التشخيص لترى المستوى يتحرك"
            }
            return "محرك/حلقة كلمة التنبيه غير جاهزة (${engineState.label})" +
                if (loopError.isNotBlank()) ": $loopError" else ""
        }

        /** آخر جلسات أوامر: معرّف وسبب وحالة، دون نص كلام المستخدم. */
        @Synchronized
        fun recordSession(id: Long, reason: String, state: String) {
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
                .format(java.util.Date())
            sessionRecent.addLast("$time جلسة $id سبب=$reason حالة=$state")
            while (sessionRecent.size > 8) sessionRecent.removeFirst()
        }

        @Synchronized
        fun sessionSummary(): String =
            if (sessionRecent.isEmpty()) "لا جلسات أوامر مسجلة بعد"
            else "آخر جلسات: " + sessionRecent.joinToString("؛ ")

        /** قياس كل فتح ميكروفون: وقت وسبب وهل كان المساعد ينطق. */
        @Synchronized
        fun recordMicOpen(reason: String, speaking: Boolean) {
            micOpenCounts[reason] = (micOpenCounts[reason] ?: 0) + 1
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
                .format(java.util.Date())
            micOpenRecent.addLast("$time $reason" + if (speaking) " (أثناء نطق)" else "")
            while (micOpenRecent.size > 8) micOpenRecent.removeFirst()
        }

        @Synchronized
        fun micOpenSummary(): String {
            if (micOpenCounts.isEmpty()) return "لا فتحات ميكروفون مسجلة بعد"
            val counts = micOpenCounts.entries.joinToString(" | ") { "${it.key}: ${it.value}" }
            return "فتحات الميكروفون حسب السبب: $counts\n" +
                "آخر فتحات: " + micOpenRecent.joinToString("؛ ")
        }

        fun summary(context: Context): String {
            val prefs = Prefs(context)
            val mic = ScreenOnService.micGranted(context)
            val now = System.currentTimeMillis()
            val heartbeat = if (lastHeartbeatAt == 0L) "لا نبض بعد"
                else "قبل ${(now - lastHeartbeatAt) / 1000} ثانية"
            val heard = if (lastHeardAt == 0L) "لم يُسمع صوت بعد"
                else "قبل ${(now - lastHeardAt) / 1000} ثانية"
            val dist = if (lastDistance < 0) "لا درجة بعد"
                else "%.2f".format(lastDistance)
            val thr = if (lastThreshold < 0) "—" else "%.2f".format(lastThreshold)
            val verdict = verdict(context)
            return buildString {
                append("تشخيص كلمة التنبيه: ").append(verdict).append('\n')
                append("اسم المناداة: «").append(prefs.assistantName).append("»")
                append(" | منقول صوتيًا: ").append(SherpaWakeEngine.transliterate(prefs.assistantName)).append('\n')
                append("المحرك: ").append(engineName)
                append(" | حالة المحرك: ").append(engineState.label)
                append(" | محمّل فعلًا: ").append(if (engineLoaded) "✓" else "✗").append('\n')
                append("صيغ الكلمة المحملة في الحلقة: ").append(templatesInLoop)
                append(" | ").append(keywordLoaded).append('\n')
                                append("الخدمة: ").append(if (ScreenOnService.running) "تعمل" else "متوقفة")
                append(" | حلقة الكشف: ").append(if (loopRunning) "تعمل" else "متوقفة")
                append(" | نبض الحلقة: ").append(heartbeat)
                append(" | استردادات الحلقة: ").append(recoveryCount).append('\n')
                append("إذن الميكروفون: ").append(if (mic) "ممنوح" else "غير ممنوح")
                append(" | مستوى الصوت الحالي RMS=").append("%.0f".format(micRms))
                append(" ذروة=").append(micPeak)
                append(" | آخر صوت مسموع: ").append(heard).append('\n')
                append("دفع الكلمة: ").append(SherpaWakeEngine.SCORE)
                append(" | عتبة القبول: ").append(thr)
                append(" | آخر نتيجة محرك: ").append(dist).append('\n')
                append("آخر اختبار كلمة تنبيه: ").append(lastTest).append('\n')
                append("التنشيطات: مرشحة صامتة ").append(candidateCount)
                append(" | مقبولة بعد تحقق ").append(acceptedCount)
                append(" | مرفوضة صامتة ").append(silentRejectedCount)
                append(" | تنشيط مسموع كاذب مرشح (بلا كلام واضح) ").append(suspectedFalseCount)
                append(" | مكتمة صدى/تداخل/تهدئة ").append(suppressedEchoCount).append('\n')
                val candTime = if (lastCandidateAt == 0L) "لا مرشح بعد"
                    else java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
                        .format(java.util.Date(lastCandidateAt))
                append("آخر مرشح: ").append(candTime)
                append(" | صيغته: ").append(lastCandidateKeyword.ifBlank { "—" })
                append(" | نص التحقق: ").append(lastVerifyText.ifBlank { "—" })
                append(" | زمن التحقق: ")
                append(if (lastVerifyMs < 0) "—" else "${lastVerifyMs}ms").append('\n')
                append("سبب قبول/رفض آخر تحقق: ").append(lastVerifyReason).append('\n')
                append("زمن المناداة للرد: ")
                append(if (lastWakeToReplyMs < 0) "—" else "${lastWakeToReplyMs}ms")
                append(" | من التأكيد لبدء التسجيل: ")
                append(if (lastAcceptedToRecordMs < 0) "—" else "${lastAcceptedToRecordMs}ms")
                append(" | من المناداة لبدء التسجيل: ")
                append(if (lastWakeToRecordMs < 0) "—" else "${lastWakeToRecordMs}ms").append('\n')
                append(micOpenSummary()).append('\n')
                append(sessionSummary()).append('\n')
                append("فتحات استماع مرفوضة لسبب غير مسموح: ").append(rejectedListenCount).append('\n')
                val actTime = if (lastActivationAt == 0L) "لا تنشيط بعد"
                    else java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
                        .format(java.util.Date(lastActivationAt))
                append("آخر تنشيط: ").append(actTime).append(" | ")
                append(lastActivationSource)
                append(" | سببه: ").append(lastActivationReason).append('\n')
                if (lastError.isNotEmpty()) append("آخر خطأ: ").append(lastError).append('\n')
                append("سبب آخر رفض/حالة: ").append(lastRejectReason)
                if (loopError.isNotEmpty()) append("\nخطأ الحلقة: ").append(loopError)
                // حالة كل خطوة إعداد كما هي محفوظة/مقروءة الآن، حتى يظهر
                // إن كانت خطوة مكتملة تُقرأ ناقصة بعد الرجوع للتطبيق
                fun yn(b: Boolean) = if (b) "✓" else "✗"
                append("\nخطوات الإعداد: ميكروفون ").append(yn(mic))
                append(" | إشعارات ").append(yn(ScreenOnService.notificationsGranted(context)))
                append(" | ظهور فوق التطبيقات ").append(yn(ScreenOnService.overlayGranted(context)))
                append(" | استثناء بطارية ").append(yn(ScreenOnService.batteryExempt(context)))
                append(" | تأكيد تشغيل الشركة محفوظ ").append(yn(prefs.manufacturerAutostartConfirmed))
                append(" | إمكانية وصول ").append(yn(ScreenOnService.accessibilityEnabled(context)))
                append(" | وصول إشعارات ").append(yn(ScreenOnService.notificationListenerEnabled(context)))
                append(" | محرك كلمة التنبيه محمّل ").append(yn(engineLoaded && templatesInLoop > 0))
                val missing = ScreenOnService.criticalSetupMissing(context)
                append("\nالناقص الحقيقي: ")
                append(if (missing.isEmpty()) "لا شيء، الإعداد مكتمل" else missing.joinToString("، "))
            }
        }

        /** حكم واحد قصير: ما الذي ينقص بالضبط، أو أنها جاهزة. */
        fun verdict(context: Context): String {
            val prefs = Prefs(context)
            val now = System.currentTimeMillis()
            return when {
                !prefs.autoStart -> "التشغيل في الخلفية مطفأ من الإعدادات"
                !prefs.wakeWordEnabled -> "كلمة التنبيه مطفأة من الإعدادات أو الإشعار"
                !ScreenOnService.micGranted(context) -> "ينقص إذن الميكروفون"
                !ScreenOnService.running ->
                    "الخدمة الخلفية متوقفة؛ افتح التطبيق أو اضغط «ابدأ الخدمة واختبر»، " +
                        "وإن عادت للموت فإعداد تشغيل هواوي اليدوي غير مضبوط"
                engineState == EngineState.SESSION ->
                    "جلسة أمر جارية؛ حلقة الكشف ستعود بعد انتهائها"
                engineState == EngineState.PAUSED ->
                    "حلقة الكشف متوقفة مؤقتًا للتسجيل أو الاختبار وستُستأنف بعده"
                !engineReady(now) ->
                    "محرك/حلقة كلمة التنبيه غير جاهزة (${engineState.label})" +
                        if (loopError.isNotBlank()) ": $loopError" else ""
                lastHeardAt == 0L ->
                    "المحرك محمّل والحلقة تعمل ونبضها حي، لكن لم يصل صوت بعد؛ " +
                        "تحدث قرب الهاتف ثم حدّث التشخيص لترى مستوى الصوت يتحرك"
                else -> "جاهزة: المحرك محمّل والحلقة تعمل ونبضها حي؛ نادِ «${prefs.assistantName}» من خارج التطبيق"
            }
        }
    }
}
