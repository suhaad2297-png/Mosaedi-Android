package com.mosaedi.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.KeyguardManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * خدمة تعمل في الخلفية (بإشعار دائم) وتنتظر فتح قفل الشاشة؛ فإذا فُتح القفل تفتح مساعدي
 * بصوت الترحيب ثم تبدأ الاستماع مباشرة، دون أن يلمس المستخدم الشاشة.
 */
class ScreenOnService : Service() {

    private var receiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        val notification = buildOngoingNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ID_ONGOING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ID_ONGOING, notification)
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                lastEventAt = System.currentTimeMillis()
                lastEventName = intent.action ?: ""
                when (intent.action) {
                    Intent.ACTION_USER_PRESENT -> onUnlocked()
                    // أجهزة بلا قفل (أو بقفل «تمرير») قد لا ترسل USER_PRESENT: نتصرف عند إضاءة الشاشة إن لم تكن مقفلة
                    Intent.ACTION_SCREEN_ON -> {
                        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        if (km != null && !km.isKeyguardLocked) onUnlocked()
                    }
                }
            }
        }
        receiver = r
        running = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(this, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        receiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { /* تجاهل */ } }
        receiver = null
        super.onDestroy()
    }

    private fun openIntent(): Intent =
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)

    private fun onUnlocked() {
        if (!Prefs(this).autoStart) return
        val now = System.currentTimeMillis()
        if (now - lastTriggerAt < 4_000) return // فتح القفل قد يُرسل حدثين متتاليين
        lastTriggerAt = now
        val intent = openIntent()

        // الإشعار دائمًا (احتياط): يلتقطه قارئ الشاشة ويظهر بملء الشاشة عند السماح، ويُلغى إذا فتح التطبيق وحده
        postPrompt(intent)

        // 1) عبر خدمة الوصول إن كانت متصلة (مسموح لها بفتح الشاشات)
        val a11y = MosaediAccessibilityService.instance
        if (a11y != null) {
            try { a11y.startActivity(intent); return } catch (e: Exception) { /* التالي */ }
        }
        // 2) مباشرة إن مُنح إذن «العرض فوق التطبيقات»
        if (Settings.canDrawOverlays(this)) {
            try { startActivity(intent) } catch (e: Exception) { /* يبقى الإشعار */ }
        }
    }

    private fun postPrompt(intent: Intent) {
        val pi = PendingIntent.getActivity(this, 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH_PROMPT)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.screenon_prompt_title, Prefs(this).assistantName))
            .setContentText(getString(R.string.screenon_prompt_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setTimeoutAfter(15_000)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(ID_PROMPT, n)
        } catch (e: SecurityException) { /* إذن الإشعارات غير ممنوح */ }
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

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_ONGOING, getString(R.string.screenon_channel_ongoing), NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_PROMPT, getString(R.string.screenon_channel_prompt), NotificationManager.IMPORTANCE_HIGH)
        )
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
