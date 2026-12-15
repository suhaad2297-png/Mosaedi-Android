package com.mosaedi.assistant

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * خدمة أمامية تراقب فتح قفل الشاشة فتفتح المساعد ليرحّب ويستمع.
 *
 * لماذا كان «لا يعمل بالخلفية مهما أعطت صلاحيات»؟
 * 1) طريقة النافذة الشفافة كانت تُعلن النجاح فور جدولة المحاولة وتعود، فلا
 *    تُجرَّب البدائل (خدمة الوصول/الفتح المباشر) أبدًا، ولا يُتحقق أن MainActivity
 *    ظهرت فعلًا. على Android 10+ (BAL) وخاصة 14+ النافذة 1x1 لا تكفي وحدها.
 * 2) إشعار ملء الشاشة كان يُرسل دون فحص canUseFullScreenIntent: على Android 14+
 *    يُرفض افتراضيًا لغير تطبيقات الاتصال/المنبه فيتحول لإشعار عادي لا يراه كفيف.
 * 3) الخدمة لا تُعاد ضمانها عند onResume، فإذا قتلها النظام وبقي التطبيق في
 *    «الأخيرة» لم تعد تعمل. وأخطاء بدء الخدمة كانت تُبتلع بصمت.
 * 4) إذن الميكروفون لم يكن ضمن أذونات أول تشغيل أصلًا.
 *
 * الآن: محاولات متتابعة دون إعلان نجاح مبكر، تحقق بعد مهلة أن الواجهة ظهرت،
 * تصعيد بإشعار ملء شاشة إن كان مسموحًا، وتسجيل سبب كل فشل في سجل التشخيص.
 *
 * نقاط ربط للمنسق/الزملاء:
 * - خدمة الإشعارات: ScreenOnService.announceNotification(context, text)
 * - خدمة الوصول عند فتح القفل: ScreenOnService.handleScreenEvent(context, action)
 *   أو trigger(context) — وكلاهما يصدر رمز جلسة داخليًا تلقائيًا.
 * - فحوص الإعداد: micGranted/notificationsGranted/overlayGranted/
 *   fullScreenIntentAllowed/batteryExempt/accessibilityEnabled/
 *   notificationListenerEnabled/manufacturerGuidance/criticalSetupMissing
 */
class ScreenOnService : Service(), BackgroundAssistant.Host {

    private var receiver: BroadcastReceiver? = null
    private var assistant: BackgroundAssistant? = null
    @Volatile private var micForeground = false
    @Volatile private var temporaryForMic = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        // النوع عند الإنشاء: specialUse فقط. نوع الميكروفون يُضاف لاحقًا فقط
        // أثناء تسجيل بدأ من واجهة ظاهرة (قيود Android 12+/15 على البدء من الخلفية/الإقلاع).
        startForegroundCompat(mic = false)
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                handleScreenEvent(context, intent.action)
            }
        }
        receiver = r
        running = true
        // مستقبِل ديناميكي غير مصدّر: بثوث النظام (USER_PRESENT/SCREEN_ON/OFF)
        // تصل إليه رغم عدم التصدير، ولا يستطيع تطبيق آخر إرسالها إليه.
        // على Android 12 فأقل (مثل EMUI 12) يشترط ContextCompat تعريف إذن
        // DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION في المانيفست ويرمي
        // RuntimeException إن غاب؛ فشل التسجيل لا يجوز أن يُسقط التطبيق كله.
        try {
            ContextCompat.registerReceiver(this, r, screenFilter(), ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            receiver = null
            DebugLog.add(this, "service", "فشل تسجيل مستقبل الشاشة: ${e.javaClass.simpleName} ${e.message?.take(80)}")
        }
        try { installNotificationListener(this) } catch (e: Exception) { /* إعلان الإشعارات اختياري */ }
        assistant = BackgroundAssistant(this, this)
        instance = this
        // تنشيط خلفي: انتظار كلمة التنبيه «مساعدي» دون فتح واجهة
        assistant?.activate("service-create")
        DebugLog.add(this, "service", "بدأت خدمة المساعد الخلفي وكلمة التنبيه")
    }

    override fun onMicActive(active: Boolean, listeningForWake: Boolean) {
        micForeground = active
        if (active) startForegroundCompat(mic = true)
        else if (Prefs(this).autoStart) startForegroundCompat(mic = false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_WAKE -> {
                assistant?.stopWakeListening()
                startForegroundCompat(mic = false)
            }
            ACTION_ACTIVATE -> assistant?.activate("activate")
            ACTION_PAUSE_WAKE -> assistant?.pauseWakeLoop()
            ACTION_RESUME_WAKE -> assistant?.resumeWakeLoop("resume")
            ACTION_STOP_AUTO -> {
                Prefs(this).autoStart = false
                DebugLog.add(this, "service", "أُوقف الفتح التلقائي من إشعار الخدمة")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TRIGGER_NOW -> assistant?.beginCommandSession("notification")
            ACTION_MIC_START -> {
                temporaryForMic = !Prefs(this).autoStart
                if (micGranted(this)) {
                    micForeground = true
                    startForegroundCompat(mic = true)
                }
            }
            ACTION_MIC_STOP -> {
                micForeground = false
                if (temporaryForMic && !Prefs(this).autoStart) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundCompat(mic = false)
            }
            else -> {
                // إعادة ضمان: كل بدء (إقلاع/فتح تطبيق/onResume/بعد تسجيل
                // العيّنات) يعيد التنشيط وتحميل العيّنات، لا تجديد الإشعار فقط.
                // غياب هذا كان سببًا مرجحًا لصمت كلمة التنبيه: حلقة تعمل
                // بقائمة عيّنات فارغة من لحظة إنشاء الخدمة.
                if (!Prefs(this).autoStart && !micForeground) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                assistant?.activate("start-command")
                startForegroundCompat(mic = micForeground)
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // مسح التطبيق من «الأخيرة» لا يجب أن يقتل المساعد؛ بعض الشركات تقتله رغم ذلك.
        DebugLog.add(this, "service", "أُزيلت مهمة التطبيق؛ الخدمة مستمرة")
        if (Prefs(this).autoStart) {
            try { start(this) } catch (e: Exception) {
                DebugLog.add(this, "service", "تعذر إعادة البدء بعد إزالة المهمة: ${e.javaClass.simpleName}")
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        assistant?.shutdown()
        assistant = null
        if (instance === this) instance = null
        running = false
        receiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { /* تجاهل */ } }
        receiver = null
        DebugLog.add(this, "service", "توقفت خدمة مراقبة فتح القفل")
        super.onDestroy()
    }

    private fun startForegroundCompat(mic: Boolean) {
        // بناء الإشعار نفسه قد يفشل (موارد/شركة مصنعة)؛ إن لم يُستدعَ
        // startForeground بعد startForegroundService يقتل النظام العملية،
        // لذا إشعار احتياطي بسيط بأيقونة نظام عند أي فشل.
        val notification = try { buildOngoingNotification(mic) } catch (e: Exception) {
            DebugLog.add(this, "service", "فشل بناء إشعار الخدمة: ${e.javaClass.simpleName}")
            NotificationCompat.Builder(this, CH_ONGOING)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("مساعدي")
                .setOngoing(true)
                .build()
        }
        try {
            when {
                Build.VERSION.SDK_INT >= 34 -> {
                    var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    if (mic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    startForeground(ID_ONGOING, notification, type)
                }
                Build.VERSION.SDK_INT >= 30 && mic ->
                    startForeground(ID_ONGOING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                Build.VERSION.SDK_INT >= 29 ->
                    startForeground(ID_ONGOING, notification, 0)
                else -> startForeground(ID_ONGOING, notification)
            }
        } catch (e: Exception) {
            // لا نبتلع بصمت: السبب يظهر في سجل التشخيص وشاشة الإعدادات
            DebugLog.add(this, "service", "فشل startForeground mic=$mic: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            if (mic) {
                // ارجع لنوع specialUse حتى لا تموت الخدمة كلها بسبب الميكروفون
                try { startForegroundCompat(mic = false) } catch (e2: Exception) { /* سُجّل أعلاه */ }
            }
        }
    }

    private fun buildOngoingNotification(mic: Boolean): Notification {
        val openPi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val listenPi = PendingIntent.getService(
            this, 3, Intent(this, ScreenOnService::class.java).setAction(ACTION_TRIGGER_NOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 4, Intent(this, ScreenOnService::class.java).setAction(ACTION_STOP_WAKE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // إشعار صادق: لا «الميكروفون يعمل» إن نقص إذن أو عيّنات أو ماتت الحلقة
        val prefs = Prefs(this)
        val wakeReady = mic && prefs.wakeWordEnabled && micGranted(this) &&
            BackgroundAssistant.Diagnostics.engineReady()
        val title: String
        val text: String
        when {
            wakeReady -> {
                title = "الميكروفون يعمل — نادِ «${prefs.assistantName}» في أي وقت"
                text = "يستمع لكلمة التنبيه؛ أي صوت مرشح يُتحقق منه بصمت قبل أي رد."
            }
            !prefs.wakeWordEnabled -> {
                title = getString(R.string.screenon_ongoing_title, prefs.assistantName)
                text = "كلمة التنبيه متوقفة. اضغط «استمع الآن» أو شغّلها من الإعدادات."
            }
            !micGranted(this) -> {
                title = "كلمة التنبيه لا تعمل: ينقص إذن الميكروفون"
                text = "افتح مساعدي ← الإعدادات ← معالج إعداد الخلفية وامنح إذن الميكروفون."
            }
            else -> {
                title = "كلمة التنبيه متوقفة الآن"
                text = BackgroundAssistant.Diagnostics.verdict(this) +
                    " اضغط «استمع الآن» للمناداة الفورية."
            }
        }
        return NotificationCompat.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)
            .addAction(R.drawable.ic_mic, "استمع الآن", listenPi)
            .addAction(R.drawable.ic_stop, "إيقاف كلمة التنبيه", stopPi)
            .build()
    }

    companion object {
        private const val CH_ONGOING = "mosaedi_ongoing"
        private const val CH_PROMPT = "mosaedi_prompt"
        private const val CH_ANNOUNCE = "mosaedi_announce"
        private const val ID_ONGOING = 41
        const val ID_PROMPT = 42
        private const val ID_ANNOUNCE = 43

        const val ACTION_STOP_AUTO = "com.mosaedi.assistant.action.STOP_AUTO"
        const val ACTION_TRIGGER_NOW = "com.mosaedi.assistant.action.TRIGGER_NOW"
        const val ACTION_MIC_START = "com.mosaedi.assistant.action.MIC_START"
        const val ACTION_MIC_STOP = "com.mosaedi.assistant.action.MIC_STOP"
        const val ACTION_STOP_WAKE = "com.mosaedi.assistant.action.STOP_WAKE"
        const val ACTION_ACTIVATE = "com.mosaedi.assistant.action.ACTIVATE"
        const val ACTION_PAUSE_WAKE = "com.mosaedi.assistant.action.PAUSE_WAKE"
        const val ACTION_RESUME_WAKE = "com.mosaedi.assistant.action.RESUME_WAKE"

        @Volatile var instance: ScreenOnService? = null
            private set

        @Volatile var running = false
            private set
        @Volatile var lastEventAt = 0L
            private set
        @Volatile var lastEventName = ""
            private set
        @Volatile private var lastTriggerAt = 0L
        @Volatile private var mainForegroundAt = 0L
        @Volatile var lastLaunchResult = ""
            private set

        fun screenFilter(): IntentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }

        /** تستدعيها MainActivity في onResume لإثبات أن الفتح نجح فعلًا. */
        fun noteMainForeground() {
            mainForegroundAt = System.currentTimeMillis()
        }

        fun isMainForegroundRecently(withinMs: Long = 2_500): Boolean =
            System.currentTimeMillis() - mainForegroundAt < withinMs

        /** يُستدعى من خدمتين (هذه وخدمة الوصول) عند أحداث الشاشة. */
        fun handleScreenEvent(context: Context, action: String?) {
            lastEventAt = System.currentTimeMillis()
            lastEventName = action ?: ""
            DebugLog.add(context, "screen", action ?: "?")
            when (action) {
                // فتح القفل ينشّط البرنامج في الخلفية وينتظر كلمة التنبيه،
                // دون فتح واجهة التطبيق كل مرة (طلب سها الصريح)
                Intent.ACTION_USER_PRESENT -> activateBackground(context, "unlock")
                Intent.ACTION_SCREEN_OFF -> {
                    lastTriggerAt = 0L
                    cancelPrompt(context)
                    instance?.assistant?.onScreenLocked()
                }
                Intent.ACTION_SCREEN_ON -> {
                    val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    if (km != null && !km.isKeyguardLocked) {
                        activateBackground(context, "screen-on")
                    }
                }
            }
        }

        /**
         * يفتح المساعد ليرحّب ويستمع. لا يعلن نجاحًا قبل التحقق:
         * يجرب الطرق المتاحة، ثم بعد مهلة يتحقق أن MainActivity ظهرت،
         * وإن لم تظهر يصعّد بإشعار (ملء شاشة إن كان مسموحًا) ويسجل السبب.
         */
        /** تنشيط خلفي عند فتح القفل: كلمة تنبيه جاهزة، بلا واجهة وبلا ترحيب. */
        fun activateBackground(context: Context, reason: String) {
            val prefs = Prefs(context)
            if (!prefs.autoStart) return
            val now = System.currentTimeMillis()
            if (now - lastTriggerAt < 1_500) return
            lastTriggerAt = now
            AiClient.warmUp(prefs.backendUrl, prefs.appToken, prefs.deviceId)
            if (instance == null) start(context)
            instance?.assistant?.activate(reason)
            lastLaunchResult = "نشط في الخلفية"
            DebugLog.add(context, "trigger", "تنشيط خلفي ($reason) دون فتح واجهة")
        }

        /**
         * مناداة صريحة (بلاطة/زرا صوت/إشعار): جلسة أمر صوتية في الخلفية
         * ترد «نعم، تفضّل» وتستمع، دون فتح واجهة التطبيق.
         */
        fun trigger(context: Context, force: Boolean = false, source: String = "trigger") {
            val prefs = Prefs(context)
            if (!force && !prefs.autoStart) return
            if (Net.isInCall(context)) {
                DebugLog.add(context, "trigger", "تُخطّي: مكالمة جارية")
                return
            }
            if (instance == null) {
                start(context)
                // الخدمة تحتاج لحظة للبدء؛ أعد المحاولة بعدها
                Handler(Looper.getMainLooper()).postDelayed({
                    instance?.assistant?.beginCommandSession(source)
                }, 700)
            } else {
                instance?.assistant?.beginCommandSession(source)
            }
            lastLaunchResult = "جلسة صوتية خلفية"
        }

        private fun launchWithOverlayWindow(context: Context, intent: Intent) {
            if (!overlayGranted(context)) return
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            try {
                val view = View(context)
                val lp = WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                )
                wm.addView(view, lp)
                val h = Handler(Looper.getMainLooper())
                h.postDelayed({
                    try { context.startActivity(intent) } catch (e: Exception) { /* سُجّل في التحقق */ }
                }, 200)
                h.postDelayed({ try { wm.removeView(view) } catch (e: Exception) { /* تجاهل */ } }, 2_500)
            } catch (e: Exception) {
                DebugLog.add(context, "trigger", "فشل نافذة overlay: ${e.javaClass.simpleName}")
            }
        }

        @Volatile private var serviceTts: android.speech.tts.TextToSpeech? = null

        /** نطق قصير من الخدمة عند تعذر فتح الواجهة، حتى لا يكون الفشل صامتًا لكفيف. */
        private fun speakFromService(context: Context, text: String) {
            try {
                val existing = serviceTts
                if (existing != null) {
                    existing.language = java.util.Locale("ar")
                    existing.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "mosaedi-service")
                    return
                }
                serviceTts = android.speech.tts.TextToSpeech(context.applicationContext) { status ->
                    val e = serviceTts
                    if (status == android.speech.tts.TextToSpeech.SUCCESS && e != null) {
                        e.language = java.util.Locale("ar")
                        e.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "mosaedi-service")
                    }
                }
            } catch (e: Exception) {
                DebugLog.add(context, "trigger", "تعذر النطق من الخدمة: ${e.javaClass.simpleName}")
            }
        }

        private fun postPrompt(context: Context, intent: Intent, fullScreen: Boolean) {
            createChannels(context)
            val pi = PendingIntent.getActivity(
                context, 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = NotificationCompat.Builder(context, CH_PROMPT)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(context.getString(R.string.screenon_prompt_title, Prefs(context).assistantName))
                .setContentText(context.getString(R.string.screenon_prompt_text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setTimeoutAfter(30_000)
                .setContentIntent(pi)
            // على Android 14+ إرفاق FSI دون منح يحوّل الإشعار لعادي بصمت؛
            // نرفقه فقط عند السماح وندلّ المستخدم في الإعدادات على منحه.
            if (fullScreen) builder.setFullScreenIntent(pi, true)
            try {
                context.getSystemService(NotificationManager::class.java).notify(ID_PROMPT, builder.build())
            } catch (e: SecurityException) {
                DebugLog.add(context, "trigger", "رفض النظام إشعار التنبيه (إذن إشعارات؟)")
            }
        }

        fun cancelPrompt(context: Context) {
            try {
                context.getSystemService(NotificationManager::class.java).cancel(ID_PROMPT)
            } catch (e: Exception) { /* تجاهل */ }
        }

        /**
         * يربط إعلانات خدمة الإشعارات بآليتها الداخلية الآمنة (listener).
         * يُستدعى من ScreenOnService وMainActivity حتى يعمل الإعلان ولو كان
         * الفتح التلقائي مطفأً والخدمة الخلفية متوقفة.
         */
        fun installNotificationListener(context: Context) {
            val appContext = context.applicationContext
            MosaediNotificationListenerService.listener = { incoming ->
                val text = if (incoming.askBeforeReading) {
                    "وصلتك رسالة من ${incoming.sender} في ${incoming.app.displayName}. قل: اقرأ الرسالة، لأقرأها لك."
                } else {
                    "رسالة من ${incoming.sender} في ${incoming.app.displayName}: ${incoming.text}"
                }
                announceNotification(appContext, text)
            }
        }

        /**
         * نقطة ربط خدمة الإشعارات: تعلن إشعارًا واردًا.
         * إن كانت الواجهة ظاهرة تنطقه MainActivity، وإلا يصل كإشعار عالي الأولوية
         * يفتح المساعد عند ضغطه (دون بدء استماع تلقائي — لا رمز جلسة هنا).
         * لا تمرّر رموز تحقق OTP أو محتوى بنكيًا؛ على خدمة الإشعارات حجبها قبل الاستدعاء.
         */
        fun announceNotification(context: Context, text: String) {
            val clean = text.trim().take(300)
            if (clean.isEmpty() || !Prefs(context).readNotifications) return
            if (Net.isInCall(context)) {
                DebugLog.add(context, "notif", "تُخطّي إعلان أثناء مكالمة")
                return
            }
            if (instance?.assistant?.announce(clean) == true) return
            if (MainActivity.announceNotification(clean)) return
            // لا إشعار إضافي ولا صوت ولا جلسة دون مناداة بالاسم؛ الرسالة
            // محفوظة وتُقرأ عند مناداتها وطلب القراءة فقط.
            DebugLog.add(context, "notif", "إشعار وارد بانتظار مناداة وطلب قراءة")
        }

        private fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_ONGOING, context.getString(R.string.screenon_channel_ongoing), NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_PROMPT, context.getString(R.string.screenon_channel_prompt), NotificationManager.IMPORTANCE_HIGH)
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_ANNOUNCE, "إعلانات الإشعارات", NotificationManager.IMPORTANCE_HIGH)
            )
        }

        /** يبدأ الخدمة ويعيد نجاح البدء؛ الفشل يُسجَّل ولا يُبتلع. */
        fun start(context: Context): Boolean {
            return try {
                ContextCompat.startForegroundService(context, Intent(context, ScreenOnService::class.java))
                true
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException وغيرها
                DebugLog.add(context, "service", "فشل بدء الخدمة: ${e.javaClass.simpleName} ${e.message?.take(80)}")
                false
            }
        }

        /** يضمن عمل الخدمة إن كان الفتح التلقائي مفعّلًا. يُستدعى عند فتح التطبيق وonResume والإقلاع. */
        fun ensureRunning(context: Context): Boolean {
            if (!Prefs(context).autoStart) return false
            return start(context)
        }

        /** إيقاف مؤقت لحلقة الكشف أثناء تسجيل العيّنات/اختبارها في الإعدادات. */
        fun pauseWake(context: Context) {
            instance?.assistant?.pauseWakeLoop()
        }

        /** استئناف الكشف بعد التسجيل/الاختبار مع تحميل العيّنات الجديدة. */
        fun resumeWake(context: Context) {
            if (instance == null) start(context)
            instance?.assistant?.resumeWakeLoop("settings")
        }

        fun stop(context: Context) {
            try { context.stopService(Intent(context, ScreenOnService::class.java)) } catch (e: Exception) { /* تجاهل */ }
        }

        /** ترقية/تخفيض نوع الخدمة الأمامية للميكروفون أثناء التسجيل. يُستدعى من واجهة ظاهرة فقط. */
        fun setMicrophoneForeground(context: Context, active: Boolean) {
            try {
                val intent = Intent(context, ScreenOnService::class.java)
                    .setAction(if (active) ACTION_MIC_START else ACTION_MIC_STOP)
                if (active) ContextCompat.startForegroundService(context, intent)
                else context.startService(intent)
            } catch (e: Exception) {
                DebugLog.add(context, "service", "فشل تبديل نوع الميكروفون active=$active: ${e.javaClass.simpleName}")
            }
        }

        // ───────── فحوص الإعداد (معالج الإعداد في Settings/Main) ─────────

        fun micGranted(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

        fun notificationsGranted(context: Context): Boolean =
            Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

        fun overlayGranted(context: Context): Boolean = Settings.canDrawOverlays(context)

        /** Android 14+: هل يسمح النظام بتنبيه ملء الشاشة لهذا التطبيق؟ قبلها: نعم بالإذن وحده. */
        fun fullScreenIntentAllowed(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 34) return true
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            return try { nm.canUseFullScreenIntent() } catch (e: Exception) { false }
        }

        fun batteryExempt(context: Context): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }

        fun accessibilityEnabled(context: Context): Boolean =
            MosaediAccessibilityService.isEnabled(context)

        /** هل خدمة قراءة الإشعارات مفعّلة في إعدادات النظام؟ */
        fun notificationListenerEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners"
            ) ?: return false
            val me = ComponentName(context, "com.mosaedi.assistant.MosaediNotificationListenerService")
            return flat.split(":").any { entry ->
                val cn = ComponentName.unflattenFromString(entry)
                cn != null && cn.packageName == me.packageName && cn.className == me.className
            }
        }

        /**
         * خطوات الإعداد الناقصة الحرجة لعمل الخلفية، بأسماء عربية قصيرة.
         * فارغة = الإعداد مكتمل من ناحية الأذونات (تبقى قيود الشركة/البطارية).
         */
        fun criticalSetupMissing(context: Context): List<String> {
            val missing = ArrayList<String>()
            if (!micGranted(context)) missing.add("إذن الميكروفون")
            if (!notificationsGranted(context)) missing.add("إذن الإشعارات")
            val prefs = Prefs(context)
            if (!accessibilityEnabled(context)) missing.add("خدمة إمكانية الوصول")
            if (!batteryExempt(context)) missing.add("استثناء البطارية")
            val m = Build.MANUFACTURER.lowercase()
            val strictOem = listOf("huawei", "honor", "xiaomi", "redmi", "poco", "oppo", "realme", "vivo", "samsung")
                .any { m.contains(it) }
            if (strictOem && !prefs.manufacturerAutostartConfirmed) {
                missing.add("تأكيد ضبط تشغيل التطبيق عند الشركة المصنعة")
            }
            BackgroundAssistant.Diagnostics.wakeMissingReason(context)?.let { missing.add(it) }
            return missing
        }

        /** إرشاد تشغيل تلقائي/بطارية يتكيف مع شركة الهاتف. */
        fun manufacturerGuidance(): String {
            val m = Build.MANUFACTURER.lowercase()
            return when {
                m.contains("samsung") ->
                    "سامسونج: الإعدادات ← العناية بالجهاز ← البطارية ← حدود الاستخدام في الخلفية: " +
                        "أزل «مساعدي» من التطبيقات النائمة/النائمة بعمق، وأضفه إلى «التطبيقات التي لن تنام أبدًا»."
                m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ->
                    "شاومي: الإعدادات ← التطبيقات ← إدارة التطبيقات ← مساعدي: فعّل «التشغيل التلقائي»، " +
                        "وفي موفر البطارية اختر «بدون قيود»، واسمح بالظهور فوق التطبيقات والنوافذ المنبثقة في الخلفية."
                m.contains("huawei") || m.contains("honor") ->
                    "هواوي/هونر: الإعدادات ← البطارية ← تشغيل التطبيق: عطّل الإدارة التلقائية لـ«مساعدي» " +
                        "وفعّل التشغيل التلقائي والثانوي والعمل في الخلفية."
                m.contains("oppo") || m.contains("realme") || m.contains("oneplus") ->
                    "أوبو/ريلمي/ون بلس: الإعدادات ← البطارية ← إدارة بطارية التطبيق: اسمح بالعمل في الخلفية " +
                        "والتشغيل التلقائي لـ«مساعدي»."
                m.contains("vivo") ->
                    "فيفو: الإعدادات ← البطارية ← استهلاك الخلفية العالي: اسمح لـ«مساعدي»، وفعّل التشغيل التلقائي من إدارة الأذونات."
                m.contains("google") ->
                    "بكسل: الإعدادات ← التطبيقات ← مساعدي ← البطارية: اختر «غير مقيد»."
                else ->
                    "عام: استثنِ «مساعدي» من تحسين البطارية، واسمح له بالتشغيل التلقائي والعمل في الخلفية من إعدادات الشركة المصنعة إن وجدت."
            }
        }
    }
}
