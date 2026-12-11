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
import android.os.Looper
import android.provider.Settings
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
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
    /** إجراء ينتظر منح إذن من النظام ثم يُعاد تحضيره. */
    private var pendingPermissionAction: ActionRequest? = null
    private var listenAfterSpeak = false
    private var usingRecorder = false
    private var serverSttOk = true
    private var noSpeechRetries = 0

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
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

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val startupPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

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
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        db = ChatDb(this)
        voice = VoiceController(this, this)
        tts = TtsController(this, this)
        recorder = WavRecorder(this)
        actions = ActionExecutor(this)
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
        loadConversation()
        setState(AssistantState.IDLE)
        handleResultIntent(intent)
        handleAutoListenIntent(intent)
        ensureBackgroundService()
    }

    /** مرة واحدة عند أول تشغيل: اطلب كل الأذونات دفعة واحدة (جهات الاتصال، الاتصال، الرسائل، الإشعارات)
     *  حتى لا يُفاجأ المستخدم الكفيف بنافذة إذن في منتصف أمر صوتي. */
    private fun requestStartupPermissions() {
        val flags = getSharedPreferences("mosaedi_flags", MODE_PRIVATE)
        if (flags.getBoolean("asked_permissions", false)) return
        val wanted = ArrayList<String>()
        wanted.add(Manifest.permission.READ_CONTACTS)
        wanted.add(Manifest.permission.CALL_PHONE)
        wanted.add(Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        flags.edit().putBoolean("asked_permissions", true).apply()
        if (missing.isNotEmpty()) startupPermissions.launch(missing.toTypedArray())
    }

    /** الخدمة الخلفية تعمل دائمًا حتى يطفئها المستخدم (بأمر صوتي أو من الإعدادات). */
    private fun ensureBackgroundService() {
        requestStartupPermissions()
        if (!prefs.autoStart) return
        try { ScreenOnService.start(this) } catch (e: Exception) { /* يظهر السبب في شاشة الإعدادات */ }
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
        if (r == MosaediAccessibilityService.RESULT_SENT) localAnnounce(getString(R.string.act_wa_sent_confirmed))
        if (r == MosaediAccessibilityService.RESULT_LISTEN) {
            resetToIdle()
            requestListening()
        }
    }

    /** يُفتح التطبيق تلقائيًا عند فتح قفل الشاشة: رحّب ثم استمع. */
    /** يعيد المساعد إلى حالة نظيفة مهما كانت حالته السابقة (خطأ، تفكير، نطق...) قبل بدء استماع جديد. */
    private fun resetToIdle() {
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
        try { getSystemService(android.app.NotificationManager::class.java).cancel(ScreenOnService.ID_PROMPT) } catch (e: Exception) { /* تجاهل */ }
        resetToIdle()
        DebugLog.add(this, "auto", "فتح تلقائي: ترحيب ثم استماع")
        if (prefs.speakReplies) {
            listenAfterSpeak = true
            setState(AssistantState.SPEAKING)
            tts.speak(getString(R.string.auto_greeting, prefs.assistantName), prefs.speechRate, prefs.pitch)
        } else {
            requestListening()
        }
    }

    override fun onResume() {
        super.onResume()
        toolbarView.title = prefs.assistantName
        if (prefs.currentConversationId != conversationId) {
            conversationId = prefs.currentConversationId
            loadConversation()
        }
        updateEmptyView()
    }

    override fun onStop() {
        recorder.cancel()
        usingRecorder = false
        if (state == AssistantState.LISTENING) {
            voice.cancel()
            setState(AssistantState.IDLE)
        }
        tts.stop()
        if (state == AssistantState.SPEAKING || state == AssistantState.ERROR) setState(AssistantState.IDLE)
        super.onStop()
    }

    override fun onDestroy() {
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
            val list = if (db.conversationExists(id)) db.messages(id) else emptyList()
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
        DebugLog.add(this, "سمع", clean + if (fromVoice) " (صوت)" else " (كتابة)")
        tts.stop()
        voice.cancel()
        recorder.cancel()
        usingRecorder = false
        lastWasVoice = fromVoice
        input.text = null

        val plan = pendingPlan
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
                Confirmation.Answer.OTHER -> Unit // أمر جديد: تجاهل الإجراء المعلّق
            }
        }

        noSpeechRetries = 0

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

    /** يعمل على الخيط الخلفي. */
    private fun askAi(convId: Long, seq: Int) {
        try {
            if (AiClient.normalizeBaseUrl(prefs.backendUrl) == null) {
                throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
            }
            if (!Net.isOnline(this)) throw AiException(AiException.Kind.NO_INTERNET, "offline")
            val history = db.messages(convId).takeLast(HISTORY_LIMIT).map { it.role to it.content }
            val result = AiClient.chatResult(prefs.backendUrl, prefs.appToken, history, prefs.assistantName)
            val action = result.action
            DebugLog.add(this, "ai", "action=${action?.type} contact='${action?.contact}' text='${action?.text?.take(40)}' reply='${result.reply.take(60)}'")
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
        DebugLog.add(this, "prepare", preparedResult.toString().take(200))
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

    private val hallucinations = listOf(
        "اشتركوا في القناة", "اشترك في القناة", "شكرا للمشاهدة", "شكرا لمشاهدتكم",
        "ترجمة نانسي قنقر", "لا تنسوا الاشتراك", "تابعونا", "موسيقى"
    ).map { LocalCommands.normalize(it) }

    /** Whisper يختلق أحيانًا جملًا مألوفة من الضجيج؛ نتجاهلها. */
    private fun isHallucination(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        return n.isEmpty() || hallucinations.any { n == it || (it.contains(" ") && n.contains(it)) }
    }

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
        val id = db.createConversation(firstText.take(TITLE_LENGTH))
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
        DebugLog.add(this, "خطأ", "ai/stt kind=$kind")
        val message = UiText.aiError(this, kind)
        if (kind == AiException.Kind.NOT_CONFIGURED || kind == AiException.Kind.UNAUTHORIZED) {
            showError(message, getString(R.string.open_settings)) { startActivity(Intent(this, SettingsActivity::class.java)) }
        } else {
            showError(message, getString(R.string.retry)) { retryLast() }
        }
    }

    private fun deliverReply(m: ChatMessage) {
        appendMessage(m)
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
        if (listenAfterSpeak || (prefs.autoListen && lastWasVoice)) requestListening()
    }

    // ───────────── الأوامر المحلية ─────────────

    /** الوقت بالكلمات العربية (يتجنب أخطاء قراءة الأرقام في محركات النطق). */
    private fun spokenTime(): String {
        val cal = java.util.Calendar.getInstance()
        val h24 = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val m = cal.get(java.util.Calendar.MINUTE)
        val hours = arrayOf(
            "الثانية عشرة", "الواحدة", "الثانية", "الثالثة", "الرابعة", "الخامسة",
            "السادسة", "السابعة", "الثامنة", "التاسعة", "العاشرة", "الحادية عشرة"
        )
        val ones = arrayOf(
            "", "واحدة", "اثنتان", "ثلاث", "أربع", "خمس", "ست", "سبع", "ثمان", "تسع", "عشر",
            "إحدى عشرة", "اثنتا عشرة", "ثلاث عشرة", "أربع عشرة", "خمس عشرة", "ست عشرة", "سبع عشرة", "ثمان عشرة", "تسع عشرة"
        )
        val tens = arrayOf("", "", "عشرون", "ثلاثون", "أربعون", "خمسون")
        fun minutes(n: Int): String = when {
            n < 20 -> ones[n]
            n % 10 == 0 -> tens[n / 10]
            else -> ones[n % 10] + " و" + tens[n / 10]
        }
        val nextHour = (h24 + 1) % 24
        val spokenHour = hours[h24 % 12]
        val part = when {
            m == 0 -> "$spokenHour تمامًا"
            m == 15 -> "$spokenHour والربع"
            m == 30 -> "$spokenHour والنصف"
            m == 45 -> hours[nextHour % 12] + " إلا ربعًا"
            m < 30 -> "$spokenHour و" + minutes(m) + (if (m == 1) " دقيقة" else " دقيقة")
            else -> hours[nextHour % 12] + " إلا " + minutes(60 - m) + " دقيقة"
        }
        val reference = if (m == 45 || m > 30) nextHour else h24
        val period = when (reference) {
            in 0..3 -> "ليلًا"
            in 4..11 -> "صباحًا"
            in 12..14 -> "ظهرًا"
            in 15..17 -> "عصرًا"
            else -> "مساءً"
        }
        return "$part $period"
    }

    private fun localReply(kind: LocalCommands.Kind): String = when (kind) {
        LocalCommands.Kind.TIME -> getString(R.string.local_time, spokenTime())
        LocalCommands.Kind.DATE -> getString(
            R.string.local_date, SimpleDateFormat("EEEE، d MMMM yyyy", Locale("ar")).format(Date())
        )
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
        serverSttOk && AiClient.normalizeBaseUrl(prefs.backendUrl) != null && Net.isOnline(this)

    private fun beginListening() {
        listenAfterSpeak = false
        if (shouldUseServerStt()) {
            // نعمل عبر الخادم: يصلح على الأجهزة التي لا تحتوي خدمة تعرف على الكلام من Google
            usingRecorder = true
            setState(AssistantState.LISTENING)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            uiHandler.postDelayed({
                if (state == AssistantState.LISTENING && usingRecorder && !recorder.isRecording) recorder.start()
            }, 300)
            return
        }
        if (voice.isAvailable()) {
            voice.start()
            setState(AssistantState.LISTENING)
            return
        }
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
            }
            setState(AssistantState.LISTENING)
            speechFallback.launch(intent)
        } catch (e: ActivityNotFoundException) {
            showError(getString(R.string.err_speech_unavailable))
        }
    }

    override fun onRecordingStarted() {
        if (state == AssistantState.LISTENING) statusText.setText(R.string.state_listening)
    }

    override fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean) {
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
                val text = AiClient.transcribe(prefs.backendUrl, prefs.appToken, wav, hint)
                postUi {
                    if (seq != requestSeq) return@postUi
                    DebugLog.add(this, "stt", "'$text' (wav=${wav.size / 1024}KB)")
                    if (text.isBlank() || isHallucination(text)) {
                        retryListening(getString(R.string.err_didnt_understand))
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
            ContactResolver.sampleNames(this, 15) else emptyList()
        val base = "اتصل بـ، أرسل رسالة واتساب إلى، شغّل أغنية، ${prefs.assistantName}"
        return if (names.isEmpty()) base else base + "، " + names.joinToString("، ")
    }

    private fun onSttFailure(kind: AiException.Kind) {
        if (kind == AiException.Kind.AI_UNAVAILABLE) {
            // الخادم بلا مفتاح تحويل الكلام: ارجع إلى تعرف النظام
            serverSttOk = false
            showError(getString(R.string.err_stt_unavailable))
            return
        }
        onAiFailure(kind)
    }

    override fun onListening() { setState(AssistantState.LISTENING) }

    override fun onPartial(text: String) {
        statusText.text = getString(R.string.state_listening_partial, text)
    }

    override fun onResult(text: String) { submit(text, fromVoice = true) }

    override fun onError(kind: VoiceController.ErrorKind, code: Int) {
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

    override fun onSpeakStart() {
        if (state != AssistantState.LISTENING && state != AssistantState.THINKING) setState(AssistantState.SPEAKING)
    }

    override fun onSpeakDone() {
        if (state == AssistantState.SPEAKING) {
            setState(AssistantState.IDLE)
            maybeAutoListen()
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

    private fun setState(newState: AssistantState) {
        state = newState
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
        postUi {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            try { ScreenOnService.start(this) } catch (e: Exception) { /* يظهر الخطأ في الإعدادات */ }
            if (!overlay) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (e: ActivityNotFoundException) { /* تجاهل */ }
            }
        }
        return getString(if (overlay) R.string.autostart_on else R.string.autostart_need_overlay)
    }

    companion object {
        const val EXTRA_AUTO_LISTEN = "mosaedi_auto_listen"
        private const val MAX_SILENT_RETRIES = 2
        private const val HISTORY_LIMIT = 20
        private const val TITLE_LENGTH = 40
    }
}
