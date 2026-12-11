package com.mosaedi.assistant

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * خدمة وصول تعطي المساعد قدرة التحكم بالجهاز لمستخدم كفيف:
 *  1) واتساب: بعد فتح محادثة جاهزة النص تضغط «إرسال» (أو الاتصال الصوتي) خلال مهلة قصيرة بعد طلب مؤكَّد.
 *  2) أوامر الجهاز بطلب صريح من المستخدم: رجوع، الرئيسية، الأخيرة، الإشعارات، قراءة الشاشة، ضغط عنصر، كتابة نص، تمرير.
 *  3) تبقى حيّة في الخلفية وتلتقط فتح قفل الشاشة لتفتح المساعد.
 * لا ترسل شيئًا مما على الشاشة إلى أي خادم؛ القراءة تُنطق محليًا فقط.
 */
class MosaediAccessibilityService : AccessibilityService() {

    enum class Task { SEND, CALL, PLAY }

    private val main = Handler(Looper.getMainLooper())
    private var lastAttempt = 0L
    private var callStage = 0
    private var callStageAt = 0L
    private var unlockReceiver: BroadcastReceiver? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: Pair<String, (() -> Unit)?>? = null
    private var onSpeechDone: (() -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerUnlockReceiver()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        unregisterUnlockReceiver()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unregisterUnlockReceiver()
        try { tts?.shutdown() } catch (e: Exception) { /* تجاهل */ }
        tts = null
        super.onDestroy()
    }

    private fun registerUnlockReceiver() {
        if (unlockReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                ScreenOnService.handleScreenEvent(context, intent.action)
            }
        }
        unlockReceiver = r
        try {
            ContextCompat.registerReceiver(this, r, ScreenOnService.screenFilter(), ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            unlockReceiver = null
        }
    }

    private fun unregisterUnlockReceiver() {
        unlockReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { /* تجاهل */ } }
        unlockReceiver = null
    }

    // ───────────── واتساب: إرسال/اتصال تلقائي ─────────────

    /** يفحص الشاشة كل نصف ثانية: الاعتماد على أحداث النافذة وحدها غير كافٍ لأن واتساب قد يتوقف عن إصدارها. */
    private val poller = object : Runnable {
        override fun run() {
            if (task == null) return
            attempt()
            if (task != null) main.postDelayed(this, 500)
        }
    }

    fun startPolling() {
        main.removeCallbacks(poller)
        main.postDelayed(poller, 700)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        attempt()
    }

    override fun onInterrupt() {}

    // ───────────── استدعاء المساعد بزري الصوت ─────────────

    private var volUpDown = false
    private var volDownDown = false
    private var comboRunnable: Runnable? = null

    /** اضغط زري الصوت (رفع + خفض) معًا لمدة ثانية لاستدعاء المساعد في أي وقت. لا نستهلك الحدث فيبقى الصوت يعمل كالمعتاد. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpDown = down else volDownDown = down
        if (volUpDown && volDownDown) {
            if (comboRunnable == null) {
                val r = Runnable {
                    comboRunnable = null
                    if (volUpDown && volDownDown) ScreenOnService.trigger(this, force = true)
                }
                comboRunnable = r
                main.postDelayed(r, 1_000)
            }
        } else {
            comboRunnable?.let { main.removeCallbacks(it) }
            comboRunnable = null
        }
        return false
    }

    private fun attempt() {
        val t = task ?: return
        val now = SystemClock.elapsedRealtime()
        if (now > deadline) {
            // لم ننجح: سجّل ما على الشاشة لنعرف أسماء العناصر الحقيقية في هذا الجهاز
            if (!(t == Task.PLAY && playStage == 1)) {
                DebugLog.add(this, "a11y", "انتهت المهلة task=$t شاشة=[" + readScreen(25) + "]")
            }
            task = null
            callStage = 0
            playStage = 0
            return
        }
        if (now - lastAttempt < 250) return
        lastAttempt = now

        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        val packageOk = if (t == Task.PLAY) pkg.contains("youtube") else pkg.startsWith("com.whatsapp")
        if (!packageOk) return

        when (t) {
            Task.SEND -> if (click(findById(root, "$pkg:id/send") ?: findByDescription(root, SEND_WORDS))) {
                DebugLog.add(this, "a11y", "ضغطت إرسال")
                task = null
                main.postDelayed({ returnToApp(RESULT_SENT) }, 900)
            }
            Task.CALL -> attemptCall(root, now)
            Task.PLAY -> {
                if (playStage == 0) {
                    if (clickFirstVideo(root)) {
                        DebugLog.add(this, "a11y", "ضغطت أول نتيجة (غير إعلان) في يوتيوب")
                        playStage = 1
                        deadline = SystemClock.elapsedRealtime() + 25_000L
                    }
                } else {
                    // قد يبدأ إعلان قبل المقطع: اضغط «تخطي» عند ظهوره
                    val skip = findLabelWithin(root, listOf("تخطي", "skip"), emptyList())
                    if (skip != null && click(skip)) {
                        DebugLog.add(this, "a11y", "تخطيت إعلانًا")
                        task = null
                        playStage = 0
                    }
                }
            }
        }
    }

    private fun attemptCall(root: AccessibilityNodeInfo, now: Long) {
        if (callStage == 0) {
            val btn = findLabelWithin(root, VOICE_CALL_HINTS, listOf("video", "فيديو"))
                ?: findLabelWithin(root, listOf("call", "اتصال"), listOf("video", "فيديو"))
            if (btn != null && click(btn)) {
                callStage = 1
                callStageAt = now
                DebugLog.add(this, "a11y", "ضغطت زر الاتصال")
            }
        } else {
            // نافذة التأكيد التي يعرضها واتساب أحيانًا
            val confirm = findExactLabel(root, CONFIRM_CALL_WORDS)
            if (confirm != null && click(confirm)) {
                DebugLog.add(this, "a11y", "أكدت المكالمة")
                task = null; callStage = 0
            } else if (now - callStageAt > 5_000) {
                task = null; callStage = 0
            }
        }
    }

    private fun top(n: AccessibilityNodeInfo): Int {
        val r = Rect()
        n.getBoundsInScreen(r)
        return r.top
    }

    /** يضغط أول نتيجة فيديو **ليست إعلانًا** في يوتيوب ليبدأ التشغيل. */
    private fun clickFirstVideo(root: AccessibilityNodeInfo): Boolean {
        val ads = ArrayList<Rect>()
        collectAdRects(root, ads, 0)
        val cards = ArrayList<AccessibilityNodeInfo>()
        collectClickable(root, cards, 0)
        val candidates = ArrayList<Pair<AccessibilityNodeInfo, Int>>()
        for (n in cards) {
            val r = Rect()
            n.getBoundsInScreen(r)
            // صفوف النتائج كبيرة وتقع تحت شريط البحث؛ نتجاهل الأزرار الصغيرة وشريط التنقل
            if (r.top < 250 || r.height() < 180) continue
            // أي صف يحوي كلمة «إعلان» هو إعلان
            if (ads.any { it.centerY() in r.top..r.bottom }) continue
            candidates.add(Pair(n, r.top))
        }
        candidates.sortBy { it.second }
        for (c in candidates) if (click(c.first)) return true
        return false
    }

    /** مواضع أي عنصر مكتوب عليه «إعلان / Ad / Sponsored». */
    private fun collectAdRects(node: AccessibilityNodeInfo?, out: MutableList<Rect>, depth: Int) {
        if (node == null || depth > 30) return
        if (node.isVisibleToUser) {
            val isAd = labelsOf(node).any { label -> label.split(AD_SPLIT).any { it in AD_WORDS } }
            if (isAd) {
                val r = Rect()
                node.getBoundsInScreen(r)
                out.add(r)
            }
        }
        for (i in 0 until node.childCount) collectAdRects(node.getChild(i), out, depth + 1)
    }

    private fun collectClickable(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (node == null || depth > 30) return
        if (node.isClickable && node.isVisibleToUser) out.add(node)
        for (i in 0 until node.childCount) collectClickable(node.getChild(i), out, depth + 1)
    }

    /** أول عنصر ظاهر يحوي أحد الكلمات ولا يحوي أيًّا من المستبعدة (مقارنة بعد التطبيع). */
    private fun findLabelWithin(node: AccessibilityNodeInfo?, include: List<String>, exclude: List<String>, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isVisibleToUser) {
            val inc = include.map { LocalCommands.normalize(it) }
            val exc = exclude.map { LocalCommands.normalize(it) }
            val hit = labelsOf(node).any { l -> inc.any { l.contains(it) } && exc.none { l.contains(it) } }
            if (hit) return node
        }
        for (i in 0 until node.childCount) {
            val found = findLabelWithin(node.getChild(i), include, exclude, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findExactLabel(node: AccessibilityNodeInfo?, words: Set<String>, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isVisibleToUser && labelsOf(node).any { it in words }) return node
        for (i in 0 until node.childCount) {
            val found = findExactLabel(node.getChild(i), words, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // ───────────── التحكم بالجهاز ─────────────

    /** ينفذ أمرًا على الشاشة الحالية (التطبيق الذي خلف المساعد)، ثم ينطق النتيجة ويعيد المساعد للاستماع. */
    fun runDevice(kind: CommandParser.Device, arg: String) {
        val ack = try { performDevice(kind, arg) } catch (e: Exception) { getString(R.string.dev_failed) }
        val describeAfter = when (kind) {
            CommandParser.Device.BACK, CommandParser.Device.HOME, CommandParser.Device.RECENTS,
            CommandParser.Device.NOTIFICATIONS, CommandParser.Device.CLICK,
            CommandParser.Device.SCROLL_DOWN, CommandParser.Device.SCROLL_UP -> true
            else -> false
        }
        if (!describeAfter) {
            speakThen(ack) { returnToApp(RESULT_LISTEN) }
            return
        }
        // انتظر استقرار الشاشة الجديدة ثم صفها للمستخدم
        main.postDelayed({
            val screen = readScreen(SHORT_READ_ITEMS)
            speakThen(if (screen.isEmpty()) ack else ack + " " + getString(R.string.dev_screen_prefix) + " " + screen) {
                returnToApp(RESULT_LISTEN)
            }
        }, 900)
    }

    private fun performDevice(kind: CommandParser.Device, arg: String): String = when (kind) {
        CommandParser.Device.BACK -> global(GLOBAL_ACTION_BACK, R.string.dev_back)
        CommandParser.Device.HOME -> global(GLOBAL_ACTION_HOME, R.string.dev_home)
        CommandParser.Device.RECENTS -> global(GLOBAL_ACTION_RECENTS, R.string.dev_recents)
        CommandParser.Device.NOTIFICATIONS -> global(GLOBAL_ACTION_NOTIFICATIONS, R.string.dev_notifications)
        CommandParser.Device.LOCK ->
            if (Build.VERSION.SDK_INT >= 28) global(GLOBAL_ACTION_LOCK_SCREEN, R.string.dev_lock)
            else getString(R.string.dev_lock_unsupported)
        CommandParser.Device.READ -> {
            val text = readScreen(LONG_READ_ITEMS)
            if (text.isEmpty()) getString(R.string.dev_screen_empty) else getString(R.string.dev_screen_prefix) + " " + text
        }
        CommandParser.Device.SCROLL_DOWN -> scroll(true)
        CommandParser.Device.SCROLL_UP -> scroll(false)
        CommandParser.Device.CLICK -> clickLabel(arg)
        CommandParser.Device.TYPE -> typeText(arg)
    }

    private fun global(action: Int, doneRes: Int): String =
        if (performGlobalAction(action)) getString(doneRes) else getString(R.string.dev_failed)

    private fun readScreen(limit: Int): String {
        val root = rootInActiveWindow ?: return ""
        val items = ArrayList<String>()
        collect(root, items, limit, 0)
        return items.joinToString("، ")
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<String>, limit: Int, depth: Int) {
        if (node == null || out.size >= limit || depth > 30) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val s = if (text.isNotEmpty()) text else desc
            if (s.isNotEmpty() && s !in out) out.add(s.take(120))
        }
        for (i in 0 until node.childCount) collect(node.getChild(i), out, limit, depth + 1)
    }

    private fun labelsOf(node: AccessibilityNodeInfo): List<String> =
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            .map { LocalCommands.normalize(it) }
            .filter { it.isNotEmpty() }

    private fun findLabel(node: AccessibilityNodeInfo?, target: String, exact: Boolean, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isVisibleToUser) {
            val hit = labelsOf(node).any { if (exact) it == target else it.contains(target) }
            if (hit) return node
        }
        for (i in 0 until node.childCount) {
            val found = findLabel(node.getChild(i), target, exact, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun clickLabel(label: String): String {
        val target = LocalCommands.normalize(label)
        if (target.isEmpty()) return getString(R.string.dev_failed)
        val root = rootInActiveWindow ?: return getString(R.string.dev_failed)
        val node = findLabel(root, target, true) ?: findLabel(root, target, false)
            ?: return getString(R.string.dev_not_found, label)
        return if (click(node)) getString(R.string.dev_clicked, label) else getString(R.string.dev_not_found, label)
    }

    private fun findScrollable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findScrollable(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun scroll(forward: Boolean): String {
        val node = findScrollable(rootInActiveWindow) ?: return getString(R.string.dev_cannot_scroll)
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return if (node.performAction(action)) getString(R.string.dev_scrolled) else getString(R.string.dev_cannot_scroll)
    }

    private fun findEditable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findEditable(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun typeText(text: String): String {
        if (text.isBlank()) return getString(R.string.dev_failed)
        val root = rootInActiveWindow ?: return getString(R.string.dev_failed)
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(root)
            ?: return getString(R.string.dev_no_field)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) getString(R.string.dev_typed)
        else getString(R.string.dev_no_field)
    }

    // ───────────── النطق من الخلفية ─────────────

    private val speechListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) { finishSpeech() }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { finishSpeech() }
    }

    private fun finishSpeech() {
        main.post {
            val cb = onSpeechDone
            onSpeechDone = null
            cb?.invoke()
        }
    }

    private fun speakThen(text: String, then: (() -> Unit)?) {
        val engine = tts
        if (engine == null) {
            pendingSpeech = Pair(text, then)
            tts = TextToSpeech(applicationContext) { status ->
                val e = tts
                if (status == TextToSpeech.SUCCESS && e != null) {
                    ttsReady = true
                    e.language = Locale("ar")
                    e.setOnUtteranceProgressListener(speechListener)
                    val p = pendingSpeech
                    pendingSpeech = null
                    if (p != null) doSpeak(e, p.first, p.second)
                } else {
                    val p = pendingSpeech
                    pendingSpeech = null
                    p?.second?.invoke()
                }
            }
            return
        }
        if (!ttsReady) { pendingSpeech = Pair(text, then); return }
        doSpeak(engine, text, then)
    }

    private fun doSpeak(engine: TextToSpeech, text: String, then: (() -> Unit)?) {
        val prefs = Prefs(this)
        onSpeechDone = then
        engine.setSpeechRate(prefs.speechRate)
        engine.setPitch(prefs.pitch)
        val r = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mosaedi-device")
        if (r != TextToSpeech.SUCCESS) finishSpeech()
    }

    // ───────────── مساعدات ─────────────

    private fun findById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isVisibleToUser }

    private fun findByDescription(node: AccessibilityNodeInfo?, words: Set<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        val d = node.contentDescription?.toString()?.trim()?.lowercase()
        if (d != null && d in words && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findByDescription(node.getChild(i), words)
            if (found != null) return found
        }
        return null
    }

    private fun click(node: AccessibilityNodeInfo?): Boolean {
        var n = node
        while (n != null && !n.isClickable) n = n.parent
        return n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun returnToApp(result: String) {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_RESULT, result)
            )
        } catch (e: Exception) {
            // قد يمنع النظام فتح التطبيق من الخلفية
        }
    }

    companion object {
        const val EXTRA_RESULT = "mosaedi_result"
        const val RESULT_SENT = "wa_sent"
        const val RESULT_LISTEN = "listen_again"
        private const val SHORT_READ_ITEMS = 12
        private const val LONG_READ_ITEMS = 40

        @Volatile var instance: MosaediAccessibilityService? = null
            private set
        @Volatile private var task: Task? = null
        @Volatile private var deadline = 0L

        private val SEND_WORDS = setOf("send", "إرسال", "ارسال")
        private val VOICE_CALL_HINTS = listOf("voice call", "audio call", "اتصال صوتي", "مكالمة صوتية", "مكالمه صوتيه", "صوتي")
        private val PLAY_HINTS = listOf("play video", "تشغيل الفيديو", "مشاهدة الفيديو")
        private val CONFIRM_CALL_WORDS = setOf("call", "اتصال", "اتصل", "مكالمة", "موافق", "ok", "start call").map { LocalCommands.normalize(it) }.toSet()
        private val AD_WORDS = setOf("اعلان", "اعلانات", "ad", "ads", "sponsored", "ممول")
        private val AD_SPLIT = Regex("[^\\p{L}\\p{N}]+")
        @Volatile private var playStage = 0

        /** يطلب من الخدمة تنفيذ خطوة واحدة في واتساب خلال مهلة قصيرة. */
        fun expect(t: Task, timeoutMs: Long = 20_000L) {
            playStage = 0
            task = t
            deadline = SystemClock.elapsedRealtime() + timeoutMs
            instance?.startPolling()
        }

        /** هل الخدمة تعمل الآن فعلًا (متصلة بالنظام)؟ */
        fun isConnected(): Boolean = instance != null

        fun isEnabled(context: Context): Boolean {
            val setting = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            val me = ComponentName(context, MosaediAccessibilityService::class.java)
            // النظام قد يخزّن الاسم مختصرًا («pkg/.Cls») أو كاملًا؛ نقارن المكوّنات لا النصوص
            return setting.split(':').any { entry ->
                val c = ComponentName.unflattenFromString(entry.trim())
                c != null && c == me
            } || isConnected()
        }
    }
}
