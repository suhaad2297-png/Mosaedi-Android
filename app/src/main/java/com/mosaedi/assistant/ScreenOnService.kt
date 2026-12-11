package com.mosaedi.assistant

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * خدمة تعمل في الخلفية (بإشعار دائم) وتنتظر فتح قفل الشاشة؛ فإذا فُتح القفل تفتح مساعدي
 * بصوت الترحيب ثم تبدأ الاستماع مباشرة. خدمة الوصول تستمع للحدث نفسه أيضًا (احتياطًا)،
 * ودالة trigger مشتركة بينهما وفيها منع التكرار.
 */
class ScreenOnService : Service() {

    private var receiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        val notification = buildOngoingNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ID_ONGOING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ID_ONGOING, notification)
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                handleScreenEvent(context, intent.action)
            }
        }
        receiver = r
        running = true
        ContextCompat.registerReceiver(this, r, screenFilter(), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        receiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { /* تجاهل */ } }
        receiver = null
        super.onDestroy()
    }

    private fun buildOngoingNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.screenon_ongoing_title, Prefs(this).assistantName))
            .setContentText(getString(R.string.screenon_ongoing_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CH_ONGOING = "mosaedi_ongoing"
        private const val CH_PROMPT = "mosaedi_prompt"
        private const val ID_ONGOING = 41
        const val ID_PROMPT = 42

        @Volatile var running = false
            private set
        @Volatile var lastEventAt = 0L
            private set
        @Volatile var lastEventName = ""
            private set
        @Volatile private var lastTriggerAt = 0L

        fun screenFilter(): IntentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }

        /** يُستدعى من خدمتين (هذه وخدمة الوصول) عند أحداث الشاشة. */
        fun handleScreenEvent(context: Context, action: String?) {
            lastEventAt = System.currentTimeMillis()
            lastEventName = action ?: ""
            DebugLog.add(context, "screen", action ?: "?")
            when (action) {
                Intent.ACTION_USER_PRESENT -> trigger(context)
                // أجهزة بلا قفل أو بقفل «تمرير» قد لا ترسل USER_PRESENT: نتصرف عند إضاءة الشاشة إن لم تكن مقفلة
                Intent.ACTION_SCREEN_ON -> {
                    val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    if (km != null && !km.isKeyguardLocked) trigger(context)
                }
            }
        }

        /** يفتح المساعد ليرحّب ويستمع، بأكثر من طريقة، مع منع التكرار. */
        fun trigger(context: Context, force: Boolean = false) {
            if (!force && !Prefs(context).autoStart) return
            val now = System.currentTimeMillis()
            if (now - lastTriggerAt < 4_000) return
            lastTriggerAt = now
            DebugLog.add(context, "trigger", "فتح المساعد force=$force overlay=${Settings.canDrawOverlays(context)} a11y=${MosaediAccessibilityService.instance != null}")

            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)

            // إشعار احتياطي دائمًا؛ يُلغى تلقائيًا إذا فتح التطبيق وحده
            postPrompt(context, intent)

            // 0) أوثق طريقة: نافذة شفافة صغيرة (بإذن «العرض فوق التطبيقات») تجعل النظام يسمح بفتح الشاشة من الخلفية
            if (launchWithOverlay(context, intent)) return

            // 1) عبر خدمة الوصول إن كانت متصلة
            val a11y = MosaediAccessibilityService.instance
            if (a11y != null) {
                try { a11y.startActivity(intent); return } catch (e: Exception) { /* التالي */ }
            }
            // 2) مباشرة إن مُنح إذن «العرض فوق التطبيقات»
            if (Settings.canDrawOverlays(context)) {
                try { context.startActivity(intent) } catch (e: Exception) { /* يبقى الإشعار */ }
            }
        }

        private fun launchWithOverlay(context: Context, intent: Intent): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
            return try {
                val view = View(context)
                val lp = WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                )
                wm.addView(view, lp)
                val h = Handler(Looper.getMainLooper())
                h.postDelayed({ try { context.startActivity(intent) } catch (e: Exception) { /* يبقى الإشعار */ } }, 150)
                h.postDelayed({ try { wm.removeView(view) } catch (e: Exception) { /* تجاهل */ } }, 3_000)
                true
            } catch (e: Exception) {
                false
            }
        }

        private fun postPrompt(context: Context, intent: Intent) {
            createChannels(context)
            val pi = PendingIntent.getActivity(context, 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(context, CH_PROMPT)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(context.getString(R.string.screenon_prompt_title, Prefs(context).assistantName))
                .setContentText(context.getString(R.string.screenon_prompt_text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setTimeoutAfter(15_000)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .build()
            try {
                context.getSystemService(NotificationManager::class.java).notify(ID_PROMPT, n)
            } catch (e: SecurityException) { /* إذن الإشعارات غير ممنوح */ }
        }

        private fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_ONGOING, context.getString(R.string.screenon_channel_ongoing), NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_PROMPT, context.getString(R.string.screenon_channel_prompt), NotificationManager.IMPORTANCE_HIGH)
            )
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ScreenOnService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenOnService::class.java))
        }

        /** هل يعمل «الفتح التلقائي» بكامل قدرته؟ يلزم إذن العرض فوق التطبيقات. */
        fun overlayGranted(context: Context): Boolean = Settings.canDrawOverlays(context)
    }
}
