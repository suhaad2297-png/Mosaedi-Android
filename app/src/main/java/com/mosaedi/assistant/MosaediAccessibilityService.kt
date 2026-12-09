package com.mosaedi.assistant

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * خدمة وصول محدودة بواتساب فقط: بعد أن يفتح التطبيق محادثة جاهزة النص، تضغط زر «إرسال» بدل المستخدم
 * (أو زر الاتصال الصوتي)، ثم تعيد المستخدم إلى مساعدي ليسمع النتيجة.
 * لا تعمل إلا خلال مهلة قصيرة بعد طلب صريح ومؤكَّد من المستخدم.
 */
class MosaediAccessibilityService : AccessibilityService() {

    enum class Task { SEND, CALL }

    private val main = Handler(Looper.getMainLooper())
    private var lastAttempt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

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

    private fun attempt() {
        val t = task ?: return
        val now = SystemClock.elapsedRealtime()
        if (now > deadline) { task = null; return }
        if (now - lastAttempt < 250) return
        lastAttempt = now

        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        if (!pkg.startsWith("com.whatsapp")) return

        val done = when (t) {
            Task.SEND -> click(findById(root, "$pkg:id/send") ?: findByDescription(root, SEND_WORDS))
            Task.CALL -> click(findByDescription(root, CALL_WORDS))
        }
        if (done) {
            task = null
            if (t == Task.SEND) main.postDelayed({ returnToApp(RESULT_SENT) }, 900)
        }
    }

    override fun onInterrupt() {}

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
            // قد يمنع النظام فتح التطبيق من الخلفية؛ تبقى الرسالة قد أُرسلت
        }
    }

    companion object {
        const val EXTRA_RESULT = "mosaedi_result"
        const val RESULT_SENT = "wa_sent"

        @Volatile var instance: MosaediAccessibilityService? = null
            private set
        @Volatile private var task: Task? = null
        @Volatile private var deadline = 0L

        private val SEND_WORDS = setOf("send", "إرسال", "ارسال")
        private val CALL_WORDS = setOf("voice call", "audio call", "اتصال صوتي", "مكالمة صوتية", "اتصال")

        /** يطلب من الخدمة تنفيذ خطوة واحدة في واتساب خلال مهلة قصيرة. */
        fun expect(t: Task, timeoutMs: Long = 20_000L) {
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
