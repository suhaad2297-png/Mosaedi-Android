package com.mosaedi.assistant

import android.os.Build
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Handler
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.Looper
import android.provider.Settings
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.snackbar.Snackbar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.lang.ref.WeakReference

class MainActivity : AppCompatActivity(), VoiceController.Callback, TtsController.Listener, WavRecorder.Callback {

    private lateinit var prefs: Prefs
    private lateinit var db: ChatDb
    private lateinit var adapter: MessageAdapter
    private lateinit var voice: VoiceController
    private lateinit var tts: TtsController
    private lateinit var recorder: WavRecorder
    private lateinit var toolbarView: MaterialToolbar
    private lateinit var actions: ActionExecutor

    private lateinit var root: View
    private lateinit var statusBar: View
    private lateinit var statusText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var emptyView: TextView
    private lateinit var messages: RecyclerView
    private lateinit var input: EditText
    private lateinit var micButton: FloatingActionButton
    private lateinit var sendButton: ImageButton

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var conversationId = -1L
    private var state = AssistantState.IDLE
    private var requestSeq = 0
    private var lastWasVoice = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private var tone: ToneGenerator? = null

    /** إجراء ينتظر قول المستخدم «نعم». */
    private var pendingPlan: ActionExecutor.Plan? = null
    private var pendingPlanExpiresAt = 0L
    private var dialogueState: DialogueState? = null
    private var pendingDangerous: ((Boolean) -> Unit)? = null
    /** إجراء ينتظر منح إذن من النظام ثم يُعاد تحضيره. */
    private var pendingPermissionAction: ActionRequest? = null
    private var listenAfterSpeak = false
    private var micForegroundActive = false
    private var lastSetupWarnAt = 0L
    @Volatile private var deviceCommandRequestedAt = 0L
    private var usingRecorder = false
    private var serverSttOk = true
    private var noSpeechRetries = 0
    private var pendingCancelConfirm = false
    private var pendingUpdateConfirm = false
    private var waitingInstallPermission = false
    private var installUpdateButton: Button? = null
    private var readUpdateNotesButton: Button? = null
    private var unknownAnswerRetries = 0
    @Volatile private var lastSpokenText = ""
    @Volatile private var lastSpokenAtMs = 0L
    @Volatile private var lastReplyForRepeat = ""
    private val autoListenRunnable = Runnable { maybeAutoListen() }

    private val screenOffReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            pendingPlan = null
            pendingCancelConfirm = false
            pendingUpdateConfirm = false
            pendingDangerous?.invoke(false); pendingDangerous = null
            val st = dialogueState
            dialogueState = null
            if (st != null) ConversationDialogue.onLock(st)
        }
    }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            ensureBackgroundService()
            beginListening()
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            // رُفض نهائيًا ("لا تسأل مجددًا"): الحل الوحيد فتح إعدادات التطبيق
            showError(getString(R.string.err_permission_settings), actionLabel = getString(R.string.open_settings)) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        } else {
            showError(getString(R.string.err_permission))
        }
    }

    // احتياطي: إذا لم تتوفر خدمة SpeechRecognizer نستخدم نافذة التعرف على الكلام الجاهزة في النظام
    private val speechFallback = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = if (result.resultCode == RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        } else null
        if (!text.isNullOrBlank()) submit(text, fromVoice = true) else setState(AssistantState.IDLE)
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        ensureBackgroundService()
    }

    private val startupPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ensureBackgroundService()
        warnSetupIncomplete()
    }

    private val actionPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (action == null) return@registerForActivityResult
        if (result.isNotEmpty() && result.values.all { it }) {
            prepareAction(action, permissionAlreadyAsked = true)
        } else {
            localAnnounce(getString(R.string.act_permission_denied))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = WeakReference(this)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        db = ChatDb(this)
        voice = VoiceController(this, this)
        tts = TtsController(this, this)
        recorder = WavRecorder(this)
        actions = ActionExecutor(this, prefs)
        ActionExecutor.smsResultListener = { success, name ->
            postUi {
                localAnnounce(when (success) {
                    true -> "تم إرسال الرسالة النصية إلى $name."
                    false -> "ما قدرت أرسل الرسالة النصية إلى $name."
                    null -> "ما تأكدت من وصول الرسالة النصية إلى $name."
                })
            }
        }
        MosaediAccessibilityService.dangerousActionConfirmer = { label, proceed ->
            postUi {
                pendingDangerous = proceed
                localAnnounce("انتبه: الإجراء الجاي «$label» وقد يكون خطيرًا. قول أيوه للتأكيد، أو لا للإلغاء.")
                listenAfterSpeak = true
            }
        }
        // بث نظام معفى من شرط علم التصدير على Android 14+، ومع ذلك لا
        // يجوز أن يمنع فشل تسجيله فتح الواجهة على أي جهاز.
        try {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        } catch (e: Exception) {
            DebugLog.add(this, "main", "فشل تسجيل مستقبل إطفاء الشاشة: ${e.javaClass.simpleName}")
        }
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 80) } catch (e: Exception) { null }

        root = findViewById(R.id.root)
        statusBar = findViewById(R.id.statusBar)
        statusText = findViewById(R.id.statusText)
        progress = findViewById(R.id.progress)
        emptyView = findViewById(R.id.emptyView)
        messages = findViewById(R.id.messages)
        input = findViewById(R.id.input)
        micButton = findViewById(R.id.micButton)
        sendButton = findViewById(R.id.sendButton)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbarView = toolbar
        toolbar.title = prefs.assistantName
        toolbar.inflateMenu(R.menu.main_menu)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_new -> { newConversation(); true }
                R.id.action_history -> { startActivity(Intent(this, HistoryActivity::class.java)); true }
                R.id.action_settings -> { startActivity(Intent(this, SettingsActivity::class.java)); true }
                else -> false
            }
        }

        adapter = MessageAdapter(
            onAssistantClick = { m -> speakAgain(m.content) },
            onLongClick = { m -> copyToClipboard(m.content) }
        )
        messages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messages.adapter = adapter

        micButton.setOnClickListener {
            if (state == AssistantState.LISTENING) {
                if (usingRecorder) {
                    if (recorder.isRecording) recorder.stop() else { usingRecorder = false; setState(AssistantState.IDLE) }
                } else voice.finish()
            } else requestListening()
        }
        sendButton.setOnClickListener {
            val text = input.text?.toString().orEmpty()
            if (text.isNotBlank()) submit(text, fromVoice = false)
        }

        conversationId = prefs.currentConversationId
        executor.execute { try { db.pruneOld() } catch (e: Exception) { /* تقليم احتفاظ اختياري */ } }
        loadConversation()
        setState(AssistantState.IDLE)
        ScreenOnService.installNotificationListener(this)
        AiClient.warmUp(prefs.backendUrl, prefs.appToken, prefs.deviceId)
        handleResultIntent(intent)
        handleAutoListenIntent(intent)
        ensureBackgroundService()
        AppUpdater.schedulePeriodic(this)
        AppUpdater.checkAsync(this, force = false) { res ->
            if (res is AppUpdater.CheckResult.UpdateReady) {
                postUi { refreshUpdateUi(announceIfReady = true) }
            }
        }
    }

    /** مرة واحدة عند أول تشغيل: اطلب كل الأذونات دفعة واحدة (جهات الاتصال، الاتصال، الرسائل، الإشعارات)
     *  حتى لا يُفاجأ المستخدم الكفيف بنافذة إذن في منتصف أمر صوتي. */
    private fun requestStartupPermissions() {
        val flags = getSharedPreferences("mosaedi_flags", MODE_PRIVATE)
        if (flags.getBoolean("asked_permissions", false)) return
        val wanted = ArrayList<String>()
        // الميكروفون أولًا: بدونه يفتح المساعد عند فتح القفل ثم يطلب الإذن بدل الاستماع
        wanted.add(Manifest.permission.RECORD_AUDIO)
        wanted.add(Manifest.permission.READ_CONTACTS)
        wanted.add(Manifest.permission.CALL_PHONE)
        wanted.add(Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        flags.edit().putBoolean("asked_permissions", true).apply()
        if (missing.isNotEmpty()) {
            try { startupPermissions.launch(missing.toTypedArray()) } catch (e: Exception) {
                DebugLog.add(this, "main", "فشل طلب أذونات البدء: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * الخدمة الخلفية تعمل دائمًا حتى يطفئها المستخدم (بأمر صوتي أو من الإعدادات).
     * تُعاد ضمانها عند كل onResume أيضًا: إذا قتلها النظام وبقي التطبيق في
     * «الأخيرة» فلن يمر onCreate من جديد. الفشل يُسجَّل ويُعرض، لا يُبتلع.
     */
    private fun ensureBackgroundService(): Boolean {
        requestStartupPermissions()
        if (!prefs.autoStart) return false
        val ok = ScreenOnService.start(this)
        if (!ok) {
            DebugLog.add(this, "service", "تعذر ضمان الخدمة الخلفية من الواجهة")
        }
        return ok
    }

    /** تنبيه مرئي (مخنوق زمنيًا) إن نقص إعداد حرج لعمل الخلفية، مع زر للإعدادات. */
    private fun warnSetupIncomplete() {
        if (!prefs.autoStart) return
        val now = System.currentTimeMillis()
        if (now - lastSetupWarnAt < 60_000) return
        val missing = ScreenOnService.criticalSetupMissing(this)
        if (missing.isEmpty()) {
            // اكتمل الإعداد: امسح بصمة التنبيه حتى لا يعود إلا لنقص جديد
            if (prefs.setupWarnSignature.isNotEmpty()) prefs.setupWarnSignature = ""
            return
        }
        // لا تنبيه كل رجوع: مرة واحدة لكل مجموعة نقص حقيقية، ثم بعد يوم
        // كامل على الأكثر، والبصمة محفوظة فلا يصفّرها موت العملية.
        val signature = missing.joinToString("|")
        if (signature == prefs.setupWarnSignature &&
            now - prefs.setupWarnAt < 24 * 60 * 60_000L
        ) return
        prefs.setupWarnSignature = signature
        prefs.setupWarnAt = now
        lastSetupWarnAt = now
        Snackbar.make(root, "إعداد الخلفية ناقص: " + missing.joinToString("، "), Snackbar.LENGTH_LONG)
            .setAction(getString(R.string.open_settings)) {
                startActivity(Intent(this, SettingsActivity::class.java))
            }.show()
    }

    private fun vibrate(ms: Long) {
        try {
            val v = getSystemService(Vibrator::class.java) ?: return
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) { /* الاهتزاز مؤشر إضافي */ }
    }

    /** ترقية خدمة أمامية لنوع الميكروفون أثناء الاستماع فقط، مع مؤشر واضح. */
    private fun setMicForeground(active: Boolean) {
        if (micForegroundActive == active) return
        micForegroundActive = active
        ScreenOnService.setMicrophoneForeground(this, active)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleResultIntent(intent)
        handleAutoListenIntent(intent)
    }

    /** تعيدنا خدمة الوصول إلى هنا بعد إرسال رسالة واتساب لنخبر المستخدم بالنتيجة. */
    private fun handleResultIntent(i: Intent?) {
        if (i == null) return
        val r = i.getStringExtra(MosaediAccessibilityService.EXTRA_RESULT) ?: return
        i.removeExtra(MosaediAccessibilityService.EXTRA_RESULT)
        val resultMsg = i.getStringExtra(MosaediAccessibilityService.EXTRA_RESULT_MESSAGE)
        i.removeExtra(MosaediAccessibilityService.EXTRA_RESULT_MESSAGE)
        if (r == MosaediAccessibilityService.RESULT_SENT) localAnnounce(resultMsg ?: getString(R.string.act_wa_sent_confirmed))
        if (r == MosaediAccessibilityService.RESULT_FAILED) localAnnounce(resultMsg ?: "ما قدرت أنفذ الإجراء. جرّب تاني.")
        if (r == MosaediAccessibilityService.RESULT_LISTEN) {
            // بدء الاستماع من Intent يشترط رمز جلسة داخليًا، أو أمر جهاز
            // طلبه المستخدم بنفسه قبل قليل (مسار خدمة الوصول الحالي).
            // نقطة ربط: على خدمة الوصول إرفاق EXTRA_SESSION_TOKEN مستقبلًا.
            val tokenOk = prefs.consumeListenToken(i.getStringExtra(EXTRA_SESSION_TOKEN))
            val recentDeviceCommand = System.currentTimeMillis() - deviceCommandRequestedAt < 90_000
            i.removeExtra(EXTRA_SESSION_TOKEN)
            if (tokenOk || recentDeviceCommand) {
                resetToIdle()
                requestListening()
            } else {
                DebugLog.add(this, "security", "رُفض بدء استماع من نتيجة دون رمز جلسة")
            }
        }
    }

    /** يُفتح التطبيق تلقائيًا عند فتح قفل الشاشة: رحّب ثم استمع. */
    /** يعيد المساعد إلى حالة نظيفة مهما كانت حالته السابقة (خطأ، تفكير، نطق...) قبل بدء استماع جديد. */
    private fun resetToIdle() {
        setMicForeground(false)
        recorder.cancel()
        usingRecorder = false
        voice.cancel()
        tts.stop()
        requestSeq++
        listenAfterSpeak = false
        setState(AssistantState.IDLE)
    }

    private fun handleAutoListenIntent(i: Intent?) {
        if (i == null || !i.getBooleanExtra(EXTRA_AUTO_LISTEN, false)) return
        i.removeExtra(EXTRA_AUTO_LISTEN)
        // MainActivity مصدّرة: extra وحده لا يكفي لتشغيل الميكروفون.
        // يلزم رمز جلسة داخلي أحادي الاستعمال تصدره ScreenOnService.
        if (!prefs.consumeListenToken(i.getStringExtra(EXTRA_SESSION_TOKEN))) {
            i.removeExtra(EXTRA_SESSION_TOKEN)
            DebugLog.add(this, "security", "رُفض mosaedi_auto_listen دون رمز جلسة صالح")
            return
        }
        i.removeExtra(EXTRA_SESSION_TOKEN)
        try { getSystemService(android.app.NotificationManager::class.java).cancel(ScreenOnService.ID_PROMPT) } catch (e: Exception) { /* تجاهل */ }
        resetToIdle()
        DebugLog.add(this, "auto", "فتح تلقائي: ترحيب ثم استماع")
        if (prefs.speakReplies) {
            listenAfterSpeak = true
            setState(AssistantState.SPEAKING)
            tts.speak(getString(R.string.auto_greeting), prefs.speechRate, prefs.pitch)
            // محرك نطق بطيء/عالق لا يمنع الاستماع: بعد 4 ثوانٍ نستمع على أي حال
            uiHandler.postDelayed({
                if (listenAfterSpeak && state == AssistantState.SPEAKING) {
                    DebugLog.add(this, "auto", "مهلة الترحيب انتهت؛ بدء الاستماع")
                    requestListening()
                }
            }, 4_000L)
        } else {
            requestListening()
        }
    }

    override fun onResume() {
        super.onResume()
        ScreenOnService.noteMainForeground()
        // خدمة خلفية أو تنبيه إعداد لا يجوز أن يُسقطا الواجهة عند الفتح
        try { ensureBackgroundService() } catch (e: Exception) {
            DebugLog.add(this, "main", "فشل ضمان الخدمة عند الاستئناف: ${e.javaClass.simpleName}")
        }
        if (!::toolbarView.isInitialized || !::root.isInitialized) return
        try { warnSetupIncomplete() } catch (e: Exception) { /* تنبيه اختياري */ }
        toolbarView.title = prefs.assistantName
        if (prefs.currentConversationId != conversationId) {
            conversationId = prefs.currentConversationId
            loadConversation()
        }
        updateEmptyView()
        if (waitingInstallPermission) {
            waitingInstallPermission = false
            if (AppUpdater.canRequestInstallPackages(this)) {
                triggerUpdateInstall()
            } else {
                localAnnounce(AppUpdater.PERMISSION_DENIED_TEXT)
            }
        }
        refreshUpdateUi(announceIfReady = true)
    }

    override fun onStop() {
        setMicForeground(false)
        recorder.cancel()
        usingRecorder = false
        if (state == AssistantState.LISTENING) {
            voice.cancel()
            setState(AssistantState.IDLE)
        }
        // لا نوقف النطق عند مغادرة الواجهة: كان صوتها يختفي عند فتح
        // مقطع/تطبيق آخر ثم يرجع متقطعًا. النطق قصير وتركيز الصوت
        // يوقف الوسائط مؤقتًا ثم يعيدها.
        if (state == AssistantState.ERROR) setState(AssistantState.IDLE)
        super.onStop()
    }

    override fun onDestroy() {
        try { unregisterReceiver(screenOffReceiver) } catch (e: Exception) { }
        MosaediAccessibilityService.dangerousActionConfirmer = null
        ActionExecutor.smsResultListener = null
        if (instance?.get() === this) instance = null
        uiHandler.removeCallbacks(autoListenRunnable)
        setMicForeground(false)
        recorder.cancel()
        tone?.release()
        voice.destroy()
        tts.shutdown()
        executor.shutdown()
        super.onDestroy()
    }

    // ───────────── المحادثات ─────────────

    private fun loadConversation() {
        val id = conversationId
        executor.execute {
            // استثناء غير ملتقط على خيط خلفي يقتل العملية كلها؛ قاعدة
            // بيانات تالفة/قديمة لا يجوز أن تمنع فتح الواجهة.
            val list = try {
                if (db.conversationExists(id)) db.messages(id) else emptyList()
            } catch (e: Exception) {
                DebugLog.add(this, "main", "فشل تحميل المحادثة: ${e.javaClass.simpleName}")
                emptyList()
            }
            postUi {
                if (id != conversationId) return@postUi
                adapter.submit(list)
                updateEmptyView()
                if (list.isNotEmpty()) messages.scrollToPosition(list.size - 1)
            }
        }
    }

    private fun newConversation() {
        requestSeq++
        voice.cancel()
        recorder.cancel()
        usingRecorder = false
        pendingPlan = null
        tts.stop()
        conversationId = -1L
        prefs.currentConversationId = -1L
        adapter.submit(emptyList())
        updateEmptyView()
        setState(AssistantState.IDLE)
    }

    private fun updateEmptyView() {
        val noMessages = adapter.itemCount == 0
        emptyView.visibility = if (noMessages) View.VISIBLE else View.GONE
        emptyView.setText(
            if (AiClient.normalizeBaseUrl(prefs.backendUrl) == null) R.string.empty_chat_not_configured else R.string.empty_chat
        )
    }

    // ───────────── الإرسال والرد ─────────────

    private fun submit(text: String, fromVoice: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        DebugLog.add(this, "سمع", "طول=${clean.length} " + if (fromVoice) "(صوت)" else "(كتابة)")
        setMicForeground(false)
        uiHandler.removeCallbacks(autoListenRunnable)
        tts.stop()
        voice.cancel()
        recorder.cancel()
        usingRecorder = false
        lastWasVoice = fromVoice
        listenAfterSpeak = false
        input.text = null

        val nameNorm = LocalCommands.normalize(prefs.assistantName)
        val normalizedAll = LocalCommands.normalize(clean)
        val stripped = normalizedAll
            .removePrefix("يا $nameNorm ").removePrefix("$nameNorm ")
            .removeSuffix(" يا $nameNorm").removeSuffix(" $nameNorm").trim()
        val hasPendingContext = pendingPlan != null || dialogueState != null || pendingDangerous != null
        val inMessageBody = dialogueState?.step == DialogueStep.NEED_TEXT

        // تأكيد إلغاء طلب معلّق بعد «خلاص ما أبغى شي»
        if (pendingCancelConfirm) {
            if (CommandIsolation.isExplicitDismissNothing(stripped) ||
                stripped in setOf("الغي", "الغاء", "وقف", "توقف", "stop", "cancel")
            ) {
                pendingCancelConfirm = false
                pendingPlan = null
                dialogueState = null
                pendingDangerous?.invoke(false); pendingDangerous = null
                localExchange(clean, "حاضر")
                return
            }
            when (Confirmation.parse(stripped)) {
                Confirmation.Answer.YES -> {
                    pendingCancelConfirm = false
                    pendingPlan = null
                    dialogueState = null
                    pendingDangerous?.invoke(false); pendingDangerous = null
                    localExchange(clean, "حاضر")
                    return
                }
                Confirmation.Answer.NO -> {
                    pendingCancelConfirm = false
                    val resume = pendingPlan?.confirmText
                        ?: dialogueState?.let { ConversationDialogue.tick(it, System.currentTimeMillis()).prompt }
                    if (resume != null) {
                        listenAfterSpeak = lastWasVoice
                        localExchange(clean, resume)
                    } else {
                        localExchange(clean, "تمام")
                    }
                    return
                }
                Confirmation.Answer.OTHER -> {
                    pendingCancelConfirm = false
                    pendingPlan = null
                    dialogueState = null
                    pendingDangerous?.invoke(false); pendingDangerous = null
                    localExchange(clean, "حاضر")
                    return
                }
            }
        }

        // تأكيد تثبيت تحديث جاهز بعد الإعلان الصوتي (مع دعم قراءة ملخص التحديث)
        if (pendingUpdateConfirm) {
            if (AppUpdater.isNotesRequest(stripped)) {
                val pending = AppUpdater.getPendingUpdate(this)
                if (pending != null) {
                    listenAfterSpeak = prefs.speakReplies
                    localExchange(
                        clean,
                        AppUpdater.notesSpeechFor(pending) + " قل نعم لتثبيت التحديث أو لا لاحقًا."
                    )
                    return
                }
            }
            pendingUpdateConfirm = false
            when (Confirmation.parse(stripped)) {
                Confirmation.Answer.YES -> {
                    triggerUpdateInstall()
                    return
                }
                Confirmation.Answer.NO -> {
                    localExchange(clean, "تمام، تقدر تثبّت التحديث لاحقًا من الإعدادات.")
                    return
                }
                Confirmation.Answer.OTHER -> {
                    // المستخدم نطق أمرًا آخر: لا نحبسه في سؤال التحديث
                }
            }
        }

        // إلغاء صريح مباشر
        if (stripped in setOf("الغي", "الغاء", "وقف", "اوقف", "توقف", "stop", "cancel", "انسى", "انسى الموضوع")) {
            pendingCancelConfirm = false
            pendingPlan = null
            dialogueState = null
            pendingDangerous?.invoke(false); pendingDangerous = null
            localExchange(clean, "حاضر")
            return
        }

        // «خلاص ما أبغى شي» وأخواتها: مطابقة موحدة مع الخلفية (دون إرسال للذكاء الاصطناعي)
        if (!inMessageBody && CommandIsolation.isExplicitDismissNothing(stripped)) {
            if (hasPendingContext) {
                pendingCancelConfirm = true
                listenAfterSpeak = lastWasVoice
                localExchange(clean, "أكيد تبي ألغي؟")
            } else {
                pendingPlan = null
                dialogueState = null
                localExchange(clean, "حاضر")
            }
            return
        }

        // عبارات المجاملة القصيرة («شكرًا» / «تمام»): لا تلغي حوارًا ينتظر جوابًا!
        if (!inMessageBody && CommandIsolation.isCourtesyOnly(stripped)) {
            val isConfirmWord = Confirmation.parse(stripped) == Confirmation.Answer.YES
            if (hasPendingContext) {
                if (!isConfirmWord) {
                    val resume = pendingPlan?.confirmText
                        ?: dialogueState?.let { ConversationDialogue.tick(it, System.currentTimeMillis()).prompt }
                    if (resume != null && unknownAnswerRetries < MAX_SILENT_RETRIES) {
                        unknownAnswerRetries++
                        listenAfterSpeak = lastWasVoice
                        localExchange(clean, "العفو. $resume")
                    } else {
                        unknownAnswerRetries = 0
                        pendingPlan = null
                        dialogueState = null
                        localExchange(clean, "العفو")
                    }
                    return
                }
            } else {
                localExchange(clean, "العفو")
                return
            }
        }

        // إعادة آخر رد منطوق
        if (!inMessageBody && CommandIsolation.isRepeatRequest(stripped)) {
            localExchange(clean, lastReplyForRepeat.ifBlank { "ما قلت شي قبل شوي." })
            return
        }

        // فحص «هل كل شيء يعمل؟» الصوتي الآمن
        if (!inMessageBody && CommandIsolation.isHealthCheckQuestion(stripped)) {
            val seq = ++requestSeq
            setState(AssistantState.THINKING)
            executor.execute {
                val report = SafeDiagnostics.runWithNetwork(this, prefs)
                val convId = ensureConversation(clean)
                val u = db.addMessage(convId, ChatMessage.ROLE_USER, clean)
                postUi { appendMessage(u) }
                val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, report.spokenSummary(), isLocal = true)
                postUi { if (seq == requestSeq) deliverReply(m) }
            }
            return
        }

        pendingDangerous?.let { proceed ->
            when (Confirmation.parse(clean)) {
                Confirmation.Answer.YES -> { pendingDangerous = null; proceed(true); localExchange(clean, "تمام، أكمل الإجراء."); return }
                Confirmation.Answer.NO -> { pendingDangerous = null; proceed(false); localExchange(clean, "تمام، لغيت الإجراء."); return }
                Confirmation.Answer.OTHER -> { localExchange(clean, "ما فهمت. قول أيوه للتأكيد، أو لا للإلغاء."); listenAfterSpeak = lastWasVoice; return }
            }
        }
        dialogueState?.let { st ->
            handleDialogue(clean, ConversationDialogue.onInput(st, clean, System.currentTimeMillis()))
            return
        }
        val plan = pendingPlan
        if (plan != null && System.currentTimeMillis() > pendingPlanExpiresAt) {
            pendingPlan = null
            localAnnounce("انتهى وقت التأكيد، لغيت الطلب القديم.")
        }
        if (plan != null) {
            pendingPlan = null
            when (Confirmation.parse(clean)) {
                Confirmation.Answer.YES -> {
                    val outcome = actions.execute(plan)
                    localExchange(clean, outcome.message)
                    return
                }
                Confirmation.Answer.NO -> {
                    localExchange(clean, getString(R.string.act_cancelled))
                    return
                }
                Confirmation.Answer.OTHER -> { pendingPlan = plan; localExchange(clean, "ما فهمت جوابك. " + plan.confirmText); listenAfterSpeak = lastWasVoice; return }
            }
        }

        noSpeechRetries = 0
        unknownAnswerRetries = 0

        // إشعار معلّق بانتظار إذن القراءة: «اقرأ الرسالة» / «منو الرسّل لي؟»
        val pendingSender = MosaediNotificationListenerService.pendingSender()
        if (pendingSender != null) {
            val n = LocalCommands.normalize(clean)
            val wantsRead = (n.contains("اقرا") || n.contains("اقرأ")) &&
                (n.contains("رساله") || n.contains("اشعار") || n.contains("ها"))
            val asksWho = n.contains("منو") && (n.contains("رسل") || n.contains("جديد"))
            if (wantsRead) {
                val text = MosaediNotificationListenerService.consumePendingText()
                localExchange(clean, text ?: "لا يوجد نص في آخر إشعار.")
                return
            }
            if (asksWho) {
                val app = MosaediNotificationListenerService.pendingApp()?.displayName ?: ""
                localExchange(clean, "آخر رسالة من $pendingSender في $app. قل: اقرأ الرسالة، لأقرأها لك.")
                return
            }
        }

        // «شغل الأغنية» وحده: لا يعيد تشغيل آخر مقطع قديم تلقائيًا؛ يسأل بوضوح
        if (CommandParser.isBarePlayRequest(clean)) {
            listenAfterSpeak = lastWasVoice
            localExchange(clean, "شنو أشغّل لك؟ قول اسم الأغنية أو السورة.")
            return
        }

        // نية محلية سودانية/عربية دون إنترنت قبل الذكاء الاصطناعي
        val intent = CommandParser.parseIntent(clean)
        if (intent != null) {
            handleDialogue(clean, ConversationDialogue.start(intent, System.currentTimeMillis()))
            return
        }

        // التحكم بالجهاز: «ارجع»، «اقرأ الشاشة»، «اضغط على موافق»، «اكتب هنا ...»
        val device = CommandParser.parseDevice(clean)
        if (device != null) {
            runDeviceCommand(clean, device)
            return
        }

        // تغيير اسم المساعد بالصوت: «غيّر اسمك إلى سعد»
        val newName = CommandParser.parseRename(clean)
        if (newName != null) {
            prefs.assistantName = newName
            toolbarView.title = prefs.assistantName
            localExchange(clean, getString(R.string.renamed, prefs.assistantName))
            return
        }

        // تشغيل أغنية/يوتيوب يُفهم محليًا (بشرط ألا يكون أمرًا محليًا آخر مثل «شغل المساعد عند فتح الشاشة»)
        if (LocalCommands.match(clean) == null) {
            val play = CommandParser.parsePlay(clean)
            if (play != null) {
                prefs.lastMediaQuery = play.text
                startLocalAction(clean, play)
                return
            }
        }

        // اتصال مباشر («اتصل بأحمد») يُفهم محليًا دون الذكاء الاصطناعي
        val localCall = CommandParser.parseCall(clean)
        if (localCall != null) {
            startLocalAction(clean, localCall)
            return
        }
        val seq = ++requestSeq
        setState(AssistantState.THINKING)

        executor.execute {
            val convId = ensureConversation(clean)
            val userMsg = db.addMessage(convId, ChatMessage.ROLE_USER, clean)
            postUi { appendMessage(userMsg) }

            val kind = LocalCommands.match(clean)
            DebugLog.add(this, "route", if (kind != null) "محلي:$kind" else "ذكاء اصطناعي")
            if (kind != null) {
                val reply = localReply(kind)
                val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, reply, isLocal = true)
                postUi { if (seq == requestSeq) deliverReply(m) }
            } else {
                askAi(convId, seq)
            }
        }
    }

    private fun handleDialogue(userText: String, transition: DialogueTransition) {
        dialogueState = transition.state
        when (val e = transition.effect) {
            is DialogueEffect.Ask -> { listenAfterSpeak = lastWasVoice; localExchange(userText, e.prompt) }
            is DialogueEffect.ResolveContact -> {
                val st = transition.state ?: return
                executor.execute {
                    val resolution = try { ContactResolver.findDetailed(this, e.spokenName, prefs) }
                        catch (ex: Exception) { ContactResolver.Resolution.NotFound }
                    postUi {
                        if (dialogueState == st) handleDialogue(userText, ConversationDialogue.onContactResolution(st, resolution, System.currentTimeMillis()))
                    }
                }
            }
            is DialogueEffect.Execute -> executeResolved(userText, e.action)
            is DialogueEffect.Cancelled -> if (e.prompt.isNotBlank()) localExchange(userText, e.prompt)
            is DialogueEffect.Expired -> localExchange(userText, e.prompt)
        }
    }

    private fun executeResolved(userText: String, resolved: ResolvedAction) {
        when (val intent = resolved.intent) {
            LocalIntent.AskTime -> localExchange(userText, spokenTime())
            is LocalIntent.ReadNotifications -> {
                val sender = MosaediNotificationListenerService.pendingSender()
                val app = MosaediNotificationListenerService.pendingApp()
                val wanted = intent.app?.id
                if (sender == null) localExchange(userText, "ما في إشعارات جديدة من واتساب أو إيمو أو بوتيم.")
                else if (wanted != null && app != null && app.name.lowercase() != wanted) localExchange(userText, "آخر إشعار من $sender في ${app.displayName}، مو من التطبيق اللي طلبته.")
                else {
                    val text = MosaediNotificationListenerService.consumePendingText()
                    localExchange(userText, if (text.isNullOrBlank()) "آخر رسالة من $sender، وما فيها نص أقرأه." else "رسالة من $sender: $text")
                }
            }
            is LocalIntent.OpenApp, is LocalIntent.PlayMedia, is LocalIntent.OpenChat -> {
                if (intent is LocalIntent.PlayMedia) prefs.lastMediaQuery = intent.query
                val req = CommandParser.toActionRequest(intent)
                if (req != null) startLocalAction(userText, req)
                else localExchange(userText, "ما عرفت اسم الشخص أو التطبيق. قول الاسم وواتس ولا بوتيم ولا إيمو.")
            }
            is LocalIntent.Call, is LocalIntent.SendMessage -> {
                val req = CommandParser.toActionRequest(intent)
                val contact = resolved.contact
                val number = resolved.e164 ?: resolved.phone?.number
                if (req == null || contact == null || number.isNullOrBlank()) {
                    localExchange(userText, "ما اكتملت بيانات الاتصال، لغيت الطلب عشان ما أنفذ لشخص خطأ.")
                    return
                }
                val needed = when (req.type) {
                    ActionExecutor.TYPE_CALL -> listOf(Manifest.permission.CALL_PHONE)
                    ActionExecutor.TYPE_SMS -> listOf(Manifest.permission.SEND_SMS)
                    else -> emptyList()
                }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
                if (needed.isNotEmpty()) {
                    pendingPermissionAction = req
                    localAnnounce(getString(R.string.act_permission_needed))
                    actionPermissions.launch(needed.toTypedArray())
                    return
                }
                // التأكيد الكامل تم في الحوار؛ نفّذ بالرقم المحسوم نفسه دون إعادة حل الاسم
                val plan = ActionExecutor.Plan(req, ContactResolver.Contact(contact.id, contact.displayName, number), "")
                val outcome = actions.execute(plan)
                localExchange(userText, outcome.message)
            }
        }
    }

    /** يعمل على الخيط الخلفي. */
    private fun askAi(convId: Long, seq: Int) {
        try {
            if (AiClient.normalizeBaseUrl(prefs.backendUrl) == null) {
                throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
            }
            if (!Net.isOnline(this)) throw AiException(AiException.Kind.NO_INTERNET, "offline")
            val history = db.messages(convId).takeLast(HISTORY_LIMIT).map { it.role to it.content }
            val result = AiClient.chatResult(prefs.backendUrl, prefs.appToken, history, prefs.assistantName, prefs.deviceId)
            val action = result.action
            DebugLog.add(this, "ai", "action=${action?.type} replyLen=${result.reply.length}")
            if (action != null) {
                prepareActionOnWorker(convId, seq, action, permissionAlreadyAsked = false)
                return
            }
            val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, result.reply, isLocal = false)
            postUi { if (seq == requestSeq) deliverReply(m) }
        } catch (e: AiException) {
            postUi { if (seq == requestSeq) onAiFailure(e.kind) }
        } catch (e: Exception) {
            postUi { if (seq == requestSeq) onAiFailure(AiException.Kind.BAD_RESPONSE) }
        }
    }

    /** يحضّر الإجراء (بحث جهات الاتصال...) على الخيط الخلفي ثم يطلب التأكيد من المستخدم. */
    private fun prepareActionOnWorker(convId: Long, seq: Int, action: ActionRequest, permissionAlreadyAsked: Boolean) {
        val preparedResult = actions.prepare(action)
        DebugLog.add(this, "prepare", preparedResult.javaClass.simpleName)
        when (val prepared = preparedResult) {
            is ActionExecutor.Prepared.Failed -> {
                val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, prepared.message, isLocal = true)
                postUi { if (seq == requestSeq) deliverReply(m) }
            }
            is ActionExecutor.Prepared.NeedPermission -> {
                if (permissionAlreadyAsked) {
                    val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, getString(R.string.act_permission_denied), isLocal = true)
                    postUi { if (seq == requestSeq) deliverReply(m) }
                } else {
                    postUi {
                        if (seq != requestSeq) return@postUi
                        pendingPermissionAction = action
                        setState(AssistantState.IDLE)
                        if (prefs.speakReplies) tts.speak(getString(R.string.act_permission_needed), prefs.speechRate, prefs.pitch)
                        actionPermissions.launch(prepared.permissions.toTypedArray())
                    }
                }
            }
            is ActionExecutor.Prepared.Ready -> {
                val plan = prepared.plan
                if (plan.confirmText.isEmpty()) {
                    // فتح تطبيق: لا يحتاج تأكيدًا
                    postUi {
                        if (seq != requestSeq) return@postUi
                        val outcome = actions.execute(plan)
                        executor.execute {
                            val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, outcome.message, isLocal = true)
                            postUi { if (seq == requestSeq) deliverReply(m) }
                        }
                    }
                } else {
                    val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, plan.confirmText, isLocal = true)
                    postUi {
                        if (seq != requestSeq) return@postUi
                        pendingPlan = plan
                        pendingPlanExpiresAt = System.currentTimeMillis() + 45_000L
                        listenAfterSpeak = lastWasVoice
                        deliverReply(m)
                    }
                }
            }
        }
    }

    /** بعد منح إذن: أعد تحضير الإجراء نفسه. */
    private fun prepareAction(action: ActionRequest, permissionAlreadyAsked: Boolean) {
        val convId = conversationId
        val seq = ++requestSeq
        setState(AssistantState.THINKING)
        executor.execute { prepareActionOnWorker(convId, seq, action, permissionAlreadyAsked) }
    }

    private fun runDeviceCommand(userText: String, cmd: CommandParser.DeviceCommand) {
        val svc = MosaediAccessibilityService.instance
        if (svc == null) {
            localExchange(userText, getString(R.string.dev_need_service))
            postUi {
                try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (e: ActivityNotFoundException) { /* تجاهل */ }
            }
            return
        }
        deviceCommandRequestedAt = System.currentTimeMillis()
        requestSeq++
        setState(AssistantState.IDLE)
        executor.execute {
            val convId = ensureConversation(userText)
            val u = db.addMessage(convId, ChatMessage.ROLE_USER, userText)
            postUi { appendMessage(u) }
        }
        // اخفِ المساعد ليظهر التطبيق الذي كان خلفه، ثم نفّذ الأمر عليه؛ الخدمة تنطق النتيجة وتعيد المساعد للاستماع
        uiHandler.postDelayed({
            moveTaskToBack(true)
            uiHandler.postDelayed({ svc.runDevice(cmd.kind, cmd.arg) }, 900)
        }, 200)
    }

    /** Whisper يختلق أحيانًا جملًا مألوفة من الضجيج؛ نستخدم الفلتر الموحّد في WakeVerify. */
    private fun isHallucination(text: String): Boolean = WakeVerify.isHallucination(text)

    /** لم نسمع أو لم نفهم: انطق ذلك ثم استمع من جديد (مرتين على الأكثر حتى لا تُستنزف البطارية والحصة). */
    private fun retryListening(message: String) {
        noSpeechRetries++
        if (noSpeechRetries > MAX_SILENT_RETRIES) {
            noSpeechRetries = 0
            showError(message, getString(R.string.mic_start)) { requestListening() }
            return
        }
        if (prefs.speakReplies) {
            listenAfterSpeak = true
            setState(AssistantState.SPEAKING)
            tts.speak(message, prefs.speechRate, prefs.pitch)
        } else {
            requestListening()
        }
    }

    private fun startLocalAction(userText: String, action: ActionRequest) {
        val seq = ++requestSeq
        setState(AssistantState.THINKING)
        executor.execute {
            val convId = ensureConversation(userText)
            val u = db.addMessage(convId, ChatMessage.ROLE_USER, userText)
            postUi { appendMessage(u) }
            prepareActionOnWorker(convId, seq, action, permissionAlreadyAsked = false)
        }
    }

    /** يحفظ رسالة المستخدم وردًا محليًا (بدون الذكاء الاصطناعي) ويقرأه. */
    private fun localExchange(userText: String, reply: String, speak: Boolean = true) {
        val seq = ++requestSeq
        setState(AssistantState.THINKING)
        executor.execute {
            val convId = ensureConversation(userText)
            val u = db.addMessage(convId, ChatMessage.ROLE_USER, userText)
            postUi { appendMessage(u) }
            val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, reply, isLocal = true)
            postUi { if (seq == requestSeq) { if (speak) deliverReply(m) else { appendMessage(m); setState(AssistantState.IDLE) } } }
        }
    }

    /** يعلن نتيجة (بلا رسالة مستخدم) ويقرؤها. */
    private fun localAnnounce(reply: String) {
        val seq = ++requestSeq
        executor.execute {
            val convId = ensureConversation(reply)
            val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, reply, isLocal = true)
            postUi { if (seq == requestSeq) deliverReply(m) }
        }
    }

    private fun ensureConversation(firstText: String): Long {
        val current = conversationId
        if (db.conversationExists(current)) return current
        // عنوان عام بالتاريخ: لا نضع نص أول رسالة عنوانًا (حساسية أقل)
        val title = "محادثة " + SimpleDateFormat("d MMMM، HH:mm", Locale("ar")).format(Date())
        val id = db.createConversation(title)
        conversationId = id
        prefs.currentConversationId = id
        return id
    }

    private fun retryLast() {
        val convId = conversationId
        if (convId <= 0) return
        val seq = ++requestSeq
        setState(AssistantState.THINKING)
        executor.execute { askAi(convId, seq) }
    }

    private fun onAiFailure(kind: AiException.Kind) {
        DebugLog.add(this, "خطأ", "ai/stt kind=$kind ${AiClient.lastChatDiagnostic}")
        val message = when (kind) {
            AiException.Kind.NO_INTERNET ->
                "ما في إنترنت الحين، بس الأوامر المحلية مثل الاتصال والساعة والبطارية وفتح التطبيقات شغالة."
            AiException.Kind.RATE_LIMITED ->
                "${UiText.aiError(this, kind)} الأوامر المحلية مثل الساعة والبطارية والاتصال وفتح التطبيقات شغالة."
            else -> UiText.aiError(this, kind)
        }
        if (kind == AiException.Kind.NOT_CONFIGURED || kind == AiException.Kind.UNAUTHORIZED) {
            showError(message, getString(R.string.open_settings)) { startActivity(Intent(this, SettingsActivity::class.java)) }
        } else if (kind == AiException.Kind.RATE_LIMITED && adapter.itemCount == 0) {
            showError(message)
        } else {
            showError(message, getString(R.string.retry)) { retryLast() }
        }
    }

    private fun deliverReply(m: ChatMessage) {
        appendMessage(m)
        lastSpokenText = m.content
        lastSpokenAtMs = System.currentTimeMillis()
        if (m.content.isNotBlank() && m.content != "ما قلت شي قبل شوي.") {
            lastReplyForRepeat = m.content
        }
        if (prefs.speakReplies || pendingPlan != null) {
            setState(AssistantState.SPEAKING)
            tts.speak(m.content, prefs.speechRate, prefs.pitch)
        } else {
            setState(AssistantState.IDLE)
            maybeAutoListen()
        }
    }

    private fun appendMessage(m: ChatMessage) {
        val pos = adapter.add(m)
        updateEmptyView()
        messages.scrollToPosition(pos)
    }

    private fun speakAgain(text: String) {
        voice.cancel()
        tts.speak(text, prefs.speechRate, prefs.pitch)
    }

    private fun maybeAutoListen() {
        val shouldListen = listenAfterSpeak && !Net.isInCall(this)
        listenAfterSpeak = false
        if (shouldListen) requestListening()
    }

    /** يعرض زر «ثبّت التحديث» وملخصه متوافقَين مع TalkBack ويعلن رقم الإصدار مرة واحدة عند الفراغ. */
    private fun refreshUpdateUi(announceIfReady: Boolean) {
        try {
            val pending = AppUpdater.getPendingUpdate(this)
            val container = root as? LinearLayout
            if (pending == null) {
                installUpdateButton?.visibility = View.GONE
                readUpdateNotesButton?.visibility = View.GONE
                return
            }
            if (installUpdateButton == null && container != null) {
                val density = resources.displayMetrics.density
                val margin = (10 * density).toInt()
                val btn = Button(this).apply {
                    minHeight = (52 * density).toInt()
                    textSize = 17f
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(margin, 0, margin, margin / 2) }
                    setOnClickListener { triggerUpdateInstall() }
                }
                val notesBtn = Button(this).apply {
                    minHeight = (48 * density).toInt()
                    textSize = 15f
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(margin, 0, margin, margin / 2) }
                    setOnClickListener {
                        val current = AppUpdater.getPendingUpdate(this@MainActivity)
                        if (current != null) {
                            localAnnounce(AppUpdater.notesSpeechFor(current))
                        }
                    }
                }
                val insertAt = (container.indexOfChild(statusBar) + 1).coerceIn(0, container.childCount)
                container.addView(btn, insertAt)
                container.addView(notesBtn, (insertAt + 1).coerceIn(0, container.childCount))
                installUpdateButton = btn
                readUpdateNotesButton = notesBtn
            }
            installUpdateButton?.apply {
                text = "ثبّت التحديث ${pending.versionName}"
                contentDescription = "ثبّت التحديث الجديد رقم ${pending.versionName} لتطبيق مساعدي"
                visibility = View.VISIBLE
            }
            readUpdateNotesButton?.apply {
                if (pending.notes.isNotBlank()) {
                    text = "اقرأ ملخص التحديث ${pending.versionName}"
                    contentDescription = "اقرأ ملخص التحديث الجديد رقم ${pending.versionName} صوتيًا"
                    visibility = View.VISIBLE
                } else {
                    visibility = View.GONE
                }
            }
            val busy = state != AssistantState.IDLE ||
                Net.isInCall(this) ||
                pendingPlan != null ||
                dialogueState != null ||
                pendingDangerous != null ||
                pendingCancelConfirm ||
                pendingUpdateConfirm ||
                usingRecorder ||
                recorder.isRecording ||
                MosaediAccessibilityService.hasActiveTask()
            if (announceIfReady && !busy && AppUpdater.shouldAnnounce(this)) {
                AppUpdater.markAnnounced(this, pending.versionName, pending.versionCode)
                pendingUpdateConfirm = true
                listenAfterSpeak = prefs.speakReplies
                localAnnounce(AppUpdater.announcementFor(pending))
            }
        } catch (_: Throwable) {
        }
    }

    private fun triggerUpdateInstall() {
        when (val outcome = AppUpdater.installUpdate(this)) {
            is AppUpdater.InstallOutcome.Started -> {
                DebugLog.add(this, "update", "فُتحت نافذة تثبيت التحديث بعد التحقق الأمني")
            }
            is AppUpdater.InstallOutcome.NeedsPermission -> {
                localAnnounce(AppUpdater.PERMISSION_GUIDANCE)
                if (AppUpdater.shouldAskInstallPermission(this)) {
                    waitingInstallPermission = true
                    uiHandler.postDelayed({
                        if (!isFinishing && !isDestroyed) {
                            val opened = AppUpdater.openInstallPermissionSettings(this)
                            if (!opened) {
                                waitingInstallPermission = false
                                localAnnounce(AppUpdater.PERMISSION_DENIED_TEXT)
                            }
                        }
                    }, 1_800L)
                }
            }
            is AppUpdater.InstallOutcome.NoPendingUpdate -> {
                installUpdateButton?.visibility = View.GONE
                readUpdateNotesButton?.visibility = View.GONE
            }
            is AppUpdater.InstallOutcome.Failed -> {
                installUpdateButton?.visibility = View.GONE
                readUpdateNotesButton?.visibility = View.GONE
                localAnnounce(outcome.reason)
            }
        }
    }

    // ───────────── الأوامر المحلية ─────────────

    /** الوقت من ساعة الجهاز ومنطقته الزمنية، بلهجة بيضاء (انظر SpokenTime). */
    private fun spokenTime(): String = SpokenTime.now()

    private fun localReply(kind: LocalCommands.Kind): String = when (kind) {
        LocalCommands.Kind.TIME -> spokenTime()
        LocalCommands.Kind.DATE -> SpokenTime.today()
        LocalCommands.Kind.BATTERY -> {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) getString(R.string.local_battery, level * 100 / scale)
            else getString(R.string.local_battery_unknown)
        }
        LocalCommands.Kind.GREETING -> getString(R.string.local_greeting, prefs.assistantName)
        LocalCommands.Kind.AUTOSTART_ON -> enableAutoStart()
        LocalCommands.Kind.AUTOSTART_OFF -> {
            prefs.autoStart = false
            ScreenOnService.stop(this)
            getString(R.string.autostart_off)
        }
        LocalCommands.Kind.ACCESSIBILITY -> {
            postUi {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: ActivityNotFoundException) { /* تجاهل */ }
            }
            getString(R.string.local_open_a11y)
        }
    }

    // ───────────── الميكروفون ─────────────

    private fun requestListening() {
        tts.stop()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            beginListening()
        }
    }

    private fun shouldUseServerStt(): Boolean =
        serverSttOk &&
            AiClient.rateLimitRemainingSec() == 0L &&
            AiClient.normalizeBaseUrl(prefs.backendUrl) != null &&
            Net.isOnline(this)

    private fun beginListening() {
        listenAfterSpeak = false
        if (Net.isInCall(this)) {
            showError(UiText.inCall())
            return
        }
        setMicForeground(true)
        vibrate(70)
        if (shouldUseServerStt()) {
            // نعمل عبر الخادم: يصلح على الأجهزة التي لا تحتوي خدمة تعرف على الكلام من Google
            usingRecorder = true
            setState(AssistantState.LISTENING)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            uiHandler.postDelayed({
                if (state == AssistantState.LISTENING && usingRecorder && !recorder.isRecording) {
                    recorder.start(prefs.silenceStopMs)
                }
            }, 120)
            return
        }
        if (voice.isAvailable()) {
            // حدّث الواجهة قبل بدء المحرك؛ بعض خدمات التعرف ترسل onError
            // بشكل متزامن من startListening، ولا ينبغي أن نمحو الخطأ بعدها
            // بإعادة الحالة إلى LISTENING.
            setState(AssistantState.LISTENING)
            voice.start()
            return
        }
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar")
            }
            setState(AssistantState.LISTENING)
            speechFallback.launch(intent)
        } catch (e: ActivityNotFoundException) {
            setMicForeground(false)
            showError(getString(R.string.err_speech_unavailable))
        }
    }

    override fun onRecordingStarted() {
        if (state == AssistantState.LISTENING) statusText.setText(R.string.state_listening)
    }

    override fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean) {
        setMicForeground(false)
        vibrate(45)
        usingRecorder = false
        if (state != AssistantState.LISTENING) return
        tone?.startTone(ToneGenerator.TONE_PROP_ACK, 120)
        if (wav == null) {
            showError(getString(R.string.err_audio), getString(R.string.mic_start)) { requestListening() }
            return
        }
        if (!heardSpeech) {
            DebugLog.add(this, "stt", "لم يُلتقط كلام")
            retryListening(getString(R.string.err_didnt_hear))
            return
        }
        val seq = ++requestSeq
        setState(AssistantState.THINKING)
        executor.execute {
            try {
                val hint = buildSttHint()
                val text = AiClient.transcribe(prefs.backendUrl, prefs.appToken, wav, hint, prefs.deviceId)
                postUi {
                    if (seq != requestSeq) return@postUi
                    DebugLog.add(this, "stt", "طول النص=${text.length} (wav=${wav.size / 1024}KB)")
                    if (text.isBlank() || isHallucination(text)) {
                        retryListening(getString(R.string.err_didnt_understand))
                    } else if (System.currentTimeMillis() - lastSpokenAtMs < 25_000L &&
                        CommandIsolation.isEchoOfLastSpoken(text, lastSpokenText)
                    ) {
                        DebugLog.add(this, "echo", "تُجاهل صدى صوت المساعد (main)")
                        setState(AssistantState.IDLE)
                    } else {
                        submit(text, fromVoice = true)
                    }
                }
            } catch (e: AiException) {
                postUi { if (seq == requestSeq) onSttFailure(e.kind) }
            } catch (e: Exception) {
                postUi { if (seq == requestSeq) onSttFailure(AiException.Kind.BAD_RESPONSE) }
            }
        }
    }

    /** تلميح للتعرف على الكلام: أسماء أشخاص من جهات الاتصال + كلمات الأوامر الشائعة. */
    private fun buildSttHint(): String {
        val names = if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED)
            ContactResolver.sampleNamesWithPronunciation(this, 25) else emptyList()
        return ContactResolver.sttHint(names)
    }

    private fun onSttFailure(kind: AiException.Kind) {
        if (kind == AiException.Kind.AI_UNAVAILABLE) {
            // الخادم بلا مفتاح تحويل الكلام: ارجع إلى تعرف النظام
            serverSttOk = false
            showError(getString(R.string.err_stt_unavailable))
            return
        }
        if (kind == AiException.Kind.RATE_LIMITED && voice.isAvailable() && !Net.isInCall(this)) {
            DebugLog.add(this, "stt", "حد الطلبات مؤقتًا؛ انتقال لتعرف الكلام على الجهاز")
            setMicForeground(true)
            setState(AssistantState.LISTENING)
            voice.start()
            Snackbar.make(
                root,
                "خادم الصوت مشغول مؤقتًا؛ انتقلت للتعرف على الكلام في الجهاز.",
                Snackbar.LENGTH_LONG
            ).show()
            return
        }
        onAiFailure(kind)
    }

    override fun onListening() { setState(AssistantState.LISTENING) }

    override fun onPartial(text: String) {
        statusText.text = getString(R.string.state_listening_partial, text)
    }

    override fun onResult(text: String) {
        setMicForeground(false)
        vibrate(45)
        if (System.currentTimeMillis() - lastSpokenAtMs < 25_000L &&
            CommandIsolation.isEchoOfLastSpoken(text, lastSpokenText)
        ) {
            DebugLog.add(this, "echo", "تُجاهل صدى صوت المساعد (main-system-stt)")
            setState(AssistantState.IDLE)
            return
        }
        submit(text, fromVoice = true)
    }

    override fun onError(kind: VoiceController.ErrorKind, code: Int) {
        setMicForeground(false)
        if (kind == VoiceController.ErrorKind.PERMISSION) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val soft = kind == VoiceController.ErrorKind.NO_MATCH || kind == VoiceController.ErrorKind.SPEECH_TIMEOUT
        showError(UiText.speechError(this, kind, code), if (soft) getString(R.string.mic_start) else null) {
            requestListening()
        }
    }

    // ───────────── النطق ─────────────

    override fun onInitResult(ready: Boolean, arabicAvailable: Boolean) {
        if (!ready) showError(getString(R.string.tts_init_failed))
        else if (!arabicAvailable) showError(getString(R.string.tts_no_arabic))
    }

    override fun onVolumeTooLow() {
        statusText.text = "مستوى الصوت مكتوم؛ ارفع صوت الوسائط لتسمع الرد."
        Snackbar.make(root, "مستوى الصوت مكتوم؛ ارفع صوت الوسائط.", Snackbar.LENGTH_LONG).show()
    }

    override fun onSpeakStart() {
        if (state != AssistantState.LISTENING && state != AssistantState.THINKING) setState(AssistantState.SPEAKING)
    }

    override fun onSpeakDone() {
        if (state == AssistantState.SPEAKING) {
            setState(AssistantState.IDLE)
            uiHandler.removeCallbacks(autoListenRunnable)
            if (listenAfterSpeak) {
                // فاصل أمان بعد انتهاء النطق قبل فتح الميكروفون لتجنب الصدى
                uiHandler.postDelayed(autoListenRunnable, 700L)
            }
        }
    }

    // ───────────── الحالة والواجهة ─────────────

    private fun showError(message: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        setState(AssistantState.ERROR)
        statusText.text = message
        val bar = Snackbar.make(root, message, Snackbar.LENGTH_LONG)
        if (actionLabel != null && action != null) bar.setAction(actionLabel) { action() }
        bar.show()
    }

    private val thinkingProgress = Runnable {
        if (state == AssistantState.THINKING && prefs.speakReplies) {
            tts.speak("لسه شغال على طلبك، انتظر شوي.", prefs.speechRate, prefs.pitch)
            uiHandler.postDelayed(thinkingProgressLate, 14_000L)
        }
    }
    private val thinkingProgressLate = Runnable {
        if (state == AssistantState.THINKING && prefs.speakReplies) {
            tts.speak("الخادم يتأخر، غالبًا يبدأ من جديد.", prefs.speechRate, prefs.pitch)
        }
    }

    private fun setState(newState: AssistantState) {
        val previous = state
        state = newState
        if (newState == AssistantState.THINKING && previous != AssistantState.THINKING) {
            uiHandler.removeCallbacks(thinkingProgress)
            uiHandler.removeCallbacks(thinkingProgressLate)
            uiHandler.postDelayed(thinkingProgress, 6_000L)
        } else if (newState != AssistantState.THINKING) {
            uiHandler.removeCallbacks(thinkingProgress)
            uiHandler.removeCallbacks(thinkingProgressLate)
        }
        val (textRes, colorRes) = when (newState) {
            AssistantState.IDLE -> R.string.state_idle to R.color.status_idle_bg
            AssistantState.LISTENING -> R.string.state_listening to R.color.status_listening_bg
            AssistantState.THINKING -> R.string.state_thinking to R.color.status_thinking_bg
            AssistantState.SPEAKING -> R.string.state_speaking to R.color.status_speaking_bg
            AssistantState.ERROR -> R.string.state_error to R.color.status_error_bg
        }
        if (newState != AssistantState.ERROR) statusText.setText(textRes)
        statusBar.background.mutate().setTint(ContextCompat.getColor(this, colorRes))
        progress.visibility = if (newState == AssistantState.THINKING) View.VISIBLE else View.GONE

        val listening = newState == AssistantState.LISTENING
        micButton.setImageResource(if (listening) R.drawable.ic_stop else R.drawable.ic_mic)
        micButton.contentDescription = getString(if (listening) R.string.mic_stop else R.string.mic_start)
        micButton.isEnabled = newState != AssistantState.THINKING
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("mosaedi", text))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private fun postUi(block: () -> Unit) {
        runOnUiThread { if (!isFinishing && !isDestroyed) block() }
    }

    /** يفعّل الفتح التلقائي عند فتح القفل. يُستدعى من خيط خلفي، فالأعمال المرئية تُرسل للخيط الرئيسي. */
    private fun enableAutoStart(): String {
        prefs.autoStart = true
        val overlay = ScreenOnService.overlayGranted(this)
        val missing = ScreenOnService.criticalSetupMissing(this)
        postUi {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val started = ScreenOnService.start(this)
            if (!started) {
                showError(getString(R.string.autostart_failed), getString(R.string.open_settings)) {
                    startActivity(Intent(this, SettingsActivity::class.java))
                }
            } else if (!overlay) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (e: ActivityNotFoundException) { /* تجاهل */ }
            }
        }
        // لا إعلان نجاح كامل قبل اكتمال الإعداد
        return when {
            missing.isEmpty() -> getString(R.string.autostart_on)
            !overlay -> getString(R.string.autostart_need_overlay)
            else -> "فعّلت الخدمة، لكن ينقص: " + missing.joinToString("، ") +
                ". أكملها من الإعدادات ← معالج إعداد الخلفية."
        }
    }

    companion object {
        const val EXTRA_AUTO_LISTEN = "mosaedi_auto_listen"
        /** رمز جلسة داخلي أحادي الاستعمال يرافق EXTRA_AUTO_LISTEN (انظر Prefs). */
        const val EXTRA_SESSION_TOKEN = "mosaedi_session_token"

        @Volatile private var instance: WeakReference<MainActivity>? = null

        /**
         * نقطة ربط إعلانات الإشعارات: إن كانت الواجهة حية تنطق الإعلان وتعيده
         * في المحادثة وتعيد true؛ وإلا false ليتولى ScreenOnService الإشعار.
         */
        fun announceNotification(text: String): Boolean {
            // لا كلام غير مطلوب: الإشعار الوارد يصل إشعارًا صامتًا،
            // ويقرأه المساعد فقط عند مناداته وطلب القراءة.
            return false
        }
        private const val MAX_SILENT_RETRIES = 1
        private const val HISTORY_LIMIT = 20
        private const val TITLE_LENGTH = 40
    }
}
