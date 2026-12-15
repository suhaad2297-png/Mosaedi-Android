package com.mosaedi.assistant

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat

/**
 * مصدر الإشعارات الوحيد للمساعد (لا قراءة لستارة الإشعارات عبر إمكانية الوصول).
 *
 * السياسة الافتراضية:
 *  - قائمة سماح فقط: WhatsApp وimo وBOTIM. لا SMS ولا بريد ولا بنوك ولا غيرها.
 *  - أي إشعار يحوي مؤشر رمز تحقق/OTP أو من حزمة مالية يُحذف بصمت، ولا يُعلَن محتواه.
 *  - يُعلَن المرسل والتطبيق فقط، ويُسأل المستخدم قبل قراءة المحتوى
 *    ([NotificationPolicy.Decision.ASK_FIRST]) ما لم يغيّر الإعداد.
 *
 * التسليم للمنسّق/MainActivity بإحدى طريقتين (لا نطق مباشر من هنا حتى لا
 * تتعارض الأصوات مع المحادثة الجارية):
 *  1) تعيين [listener] لاستلام [Incoming] كاملة داخل العملية.
 *  2) بث داخلي [ACTION_NOTIFICATION] مقيّد بحزمة التطبيق؛ يحمل التطبيق والمرسل،
 *     ولا يحمل نص الرسالة إلا إن كان إعداد قراءة المحتوى مباشرة مفعّلًا.
 *     عند السؤال أولًا يبقى النص في الذاكرة فقط ويُستهلك مرة واحدة عبر
 *     [consumePendingText] بعد موافقة المستخدم.
 *
 * الإعدادات تُقرأ من نفس ملف Prefs ("mosaedi_prefs") بمفاتيح معلنة في
 * [Keys] دون تعديل Prefs.kt؛ على شاشة الإعدادات كتابتها عند الحاجة.
 */
class MosaediNotificationListenerService : NotificationListenerService() {

    data class Incoming(
        val app: MessengerApp,
        val packageName: String,
        val sender: String,
        val text: String,
        val postedAt: Long,
        /** true: أعلِن المرسل واسأل قبل قراءة [text]. */
        val askBeforeReading: Boolean
    )

    object Keys {
        const val PREFS_FILE = "mosaedi_prefs"
        const val ANNOUNCE_ENABLED = "notif_announce_enabled"
        const val READ_CONTENT_DIRECTLY = "notif_read_content_directly"
        const val ALLOW_WHATSAPP = "notif_allow_whatsapp"
        const val ALLOW_IMO = "notif_allow_imo"
        const val ALLOW_BOTIM = "notif_allow_botim"
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        // ملخص مجموعة يكرر إشعارات فردية وصلت أصلًا؛ تجاهله يمنع التكرار
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()

        val prefs = getSharedPreferences(Keys.PREFS_FILE, Context.MODE_PRIVATE)
        val decision = NotificationPolicy.decide(
            packageName = pkg,
            title = title,
            text = text,
            announceEnabled = prefs.getBoolean(Keys.ANNOUNCE_ENABLED, true),
            readContentDirectly = prefs.getBoolean(Keys.READ_CONTENT_DIRECTLY, false),
            allowedApps = allowedApps(prefs)
        )
        val app = MessengerApp.values().firstOrNull { pkg in it.packages } ?: return
        when (decision) {
            NotificationPolicy.Decision.DROP -> return
            NotificationPolicy.Decision.ASK_FIRST,
            NotificationPolicy.Decision.READ_DIRECTLY -> {
                val incoming = Incoming(
                    app = app,
                    packageName = pkg,
                    sender = title.ifBlank { app.displayName },
                    text = text,
                    postedAt = sbn.postTime,
                    askBeforeReading = decision == NotificationPolicy.Decision.ASK_FIRST
                )
                if (incoming.askBeforeReading) pending = incoming
                DebugLog.add(this, "notif", "إشعار من ${app.displayName} ask=${incoming.askBeforeReading}")
                listener?.invoke(incoming)
                sendBroadcast(
                    Intent(ACTION_NOTIFICATION)
                        .setPackage(packageName)
                        .putExtra(EXTRA_APP, app.name)
                        .putExtra(EXTRA_PACKAGE, pkg)
                        .putExtra(EXTRA_SENDER, incoming.sender)
                        .putExtra(EXTRA_ASK_BEFORE_READING, incoming.askBeforeReading)
                        .apply {
                            if (!incoming.askBeforeReading) putExtra(EXTRA_TEXT, incoming.text)
                        }
                )
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // لا إجراء: لا نعلن الإزالة ولا نحتفظ بمحتوى بعدها
        if (pending?.packageName == sbn?.packageName) pending = null
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        // اطلب إعادة الربط؛ قد يفصل النظام الخدمة عند تحديث التطبيق
        try {
            requestRebind(ComponentName(this, MosaediNotificationListenerService::class.java))
        } catch (e: Exception) { /* تجاهل */ }
    }

    private fun allowedApps(prefs: android.content.SharedPreferences): Set<MessengerApp> {
        val out = HashSet<MessengerApp>()
        if (prefs.getBoolean(Keys.ALLOW_WHATSAPP, true)) out.add(MessengerApp.WHATSAPP)
        if (prefs.getBoolean(Keys.ALLOW_IMO, true)) out.add(MessengerApp.IMO)
        if (prefs.getBoolean(Keys.ALLOW_BOTIM, true)) out.add(MessengerApp.BOTIM)
        return out
    }

    companion object {
        const val ACTION_NOTIFICATION = "com.mosaedi.assistant.action.NOTIFICATION"
        const val EXTRA_APP = "notif_app"
        const val EXTRA_PACKAGE = "notif_package"
        const val EXTRA_SENDER = "notif_sender"
        const val EXTRA_TEXT = "notif_text"
        const val EXTRA_ASK_BEFORE_READING = "notif_ask_before_reading"

        /** يربطه MainActivity/ScreenOnService؛ يُستدعى على خيط النظام الرئيسي غالبًا. */
        @Volatile var listener: ((Incoming) -> Unit)? = null

        @Volatile private var pending: Incoming? = null

        /** آخر إشعار بانتظار إذن القراءة، دون محتواه في أي بث. */
        fun pendingSender(): String? = pending?.sender

        fun pendingApp(): MessengerApp? = pending?.app

        /** يستهلك نص الإشعار المعلّق مرة واحدة بعد موافقة المستخدم، ثم يمسحه. */
        fun consumePendingText(): String? {
            val p = pending
            pending = null
            return p?.text?.takeIf { it.isNotBlank() }
        }

        fun clearPending() {
            pending = null
        }

        /** هل منح المستخدم إذن الوصول إلى الإشعارات لهذا التطبيق؟ */
        fun isEnabled(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)

        /** نية فتح إعدادات الوصول إلى الإشعارات ليمنحها المستخدم بنفسه. */
        fun settingsIntent(context: Context): Intent =
            if (Build.VERSION.SDK_INT >= 30) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(
                            context.packageName,
                            MosaediNotificationListenerService::class.java.name
                        ).flattenToString()
                    )
            } else {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
    }
}

/** سياسة إشعارات نقية قابلة للاختبار. */
object NotificationPolicy {

    enum class Decision { DROP, ASK_FIRST, READ_DIRECTLY }

    fun decide(
        packageName: String,
        title: String,
        text: String,
        announceEnabled: Boolean = true,
        readContentDirectly: Boolean = false,
        allowedApps: Set<MessengerApp> = MessengerApp.values().toSet()
    ): Decision {
        if (!announceEnabled) return Decision.DROP
        if (A11ySafety.isBlockedPackage(packageName)) return Decision.DROP
        val app = MessengerApp.values().firstOrNull { packageName in it.packages }
            ?: return Decision.DROP // خارج قائمة السماح: SMS/بريد/بنوك/غيرها
        if (app !in allowedApps) return Decision.DROP
        if (A11ySafety.containsOtpCue(title) || A11ySafety.containsOtpCue(text)) {
            return Decision.DROP
        }
        if (title.isBlank() && text.isBlank()) return Decision.DROP
        return if (readContentDirectly) Decision.READ_DIRECTLY else Decision.ASK_FIRST
    }
}
