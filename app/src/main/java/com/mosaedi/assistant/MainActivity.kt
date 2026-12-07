package com.mosaedi.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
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

class MainActivity : AppCompatActivity(), VoiceController.Callback, TtsController.Listener {

    private lateinit var prefs: Prefs
    private lateinit var db: ChatDb
    private lateinit var adapter: MessageAdapter
    private lateinit var voice: VoiceController
    private lateinit var tts: TtsController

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        db = ChatDb(this)
        voice = VoiceController(this, this)
        tts = TtsController(this, this)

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
            if (state == AssistantState.LISTENING) voice.finish() else requestListening()
        }
        sendButton.setOnClickListener {
            val text = input.text?.toString().orEmpty()
            if (text.isNotBlank()) submit(text, fromVoice = false)
        }

        conversationId = prefs.currentConversationId
        loadConversation()
        setState(AssistantState.IDLE)
    }

    override fun onResume() {
        super.onResume()
        if (prefs.currentConversationId != conversationId) {
            conversationId = prefs.currentConversationId
            loadConversation()
        }
        updateEmptyView()
    }

    override fun onStop() {
        if (state == AssistantState.LISTENING) {
            voice.cancel()
            setState(AssistantState.IDLE)
        }
        tts.stop()
        if (state == AssistantState.SPEAKING) setState(AssistantState.IDLE)
        super.onStop()
    }

    override fun onDestroy() {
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
        tts.stop()
        voice.cancel()
        lastWasVoice = fromVoice
        input.text = null
        val seq = ++requestSeq
        setState(AssistantState.THINKING)

        executor.execute {
            val convId = ensureConversation(clean)
            val userMsg = db.addMessage(convId, ChatMessage.ROLE_USER, clean)
            postUi { appendMessage(userMsg) }

            val kind = LocalCommands.match(clean)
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
            val reply = AiClient.chat(prefs.backendUrl, prefs.appToken, history)
            val m = db.addMessage(convId, ChatMessage.ROLE_ASSISTANT, reply, isLocal = false)
            postUi { if (seq == requestSeq) deliverReply(m) }
        } catch (e: AiException) {
            postUi { if (seq == requestSeq) onAiFailure(e.kind) }
        } catch (e: Exception) {
            postUi { if (seq == requestSeq) onAiFailure(AiException.Kind.BAD_RESPONSE) }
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
        val message = UiText.aiError(this, kind)
        if (kind == AiException.Kind.NOT_CONFIGURED || kind == AiException.Kind.UNAUTHORIZED) {
            showError(message, getString(R.string.open_settings)) { startActivity(Intent(this, SettingsActivity::class.java)) }
        } else {
            showError(message, getString(R.string.retry)) { retryLast() }
        }
    }

    private fun deliverReply(m: ChatMessage) {
        appendMessage(m)
        if (prefs.speakReplies) {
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
        if (prefs.autoListen && lastWasVoice) requestListening()
    }

    // ───────────── الأوامر المحلية ─────────────

    private fun localReply(kind: LocalCommands.Kind): String = when (kind) {
        LocalCommands.Kind.TIME -> getString(
            R.string.local_time, SimpleDateFormat("hh:mm a", Locale("ar")).format(Date())
        )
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
        LocalCommands.Kind.GREETING -> getString(R.string.local_greeting)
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

    private fun beginListening() {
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

    private companion object {
        const val HISTORY_LIMIT = 20
        const val TITLE_LENGTH = 40
    }
}
