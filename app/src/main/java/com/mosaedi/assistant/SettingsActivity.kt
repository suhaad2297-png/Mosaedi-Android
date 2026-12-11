package com.mosaedi.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * الإعدادات + معالج إعداد الخلفية خطوة بخطوة.
 * المعالج يُبنى برمجيًا داخل التخطيط الحالي (لا تعديل على ملفات التخطيط):
 * كل خطوة بحالة واضحة (✓/✗) وزر يفتح شاشة الإعداد الصحيحة وإرشاد للشركة.
 */
class SettingsActivity : AppCompatActivity(), TtsController.Listener {
    private lateinit var prefs: Prefs
    private lateinit var tts: TtsController
    private lateinit var backendUrl: TextInputEditText
    private lateinit var appToken: TextInputEditText
    private lateinit var assistantName: TextInputEditText
    private lateinit var autoStatus: TextView
    private lateinit var testResult: TextView
    private lateinit var voiceStatus: TextView
    private lateinit var rateSeek: SeekBar
    private lateinit var pitchSeek: SeekBar
    private lateinit var debugLogView: TextView
    private var wizardContainer: LinearLayout? = null
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private val runtimePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshAll() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)
        tts = TtsController(this, this)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        backendUrl = findViewById(R.id.backendUrl)
        appToken = findViewById(R.id.appToken)
        assistantName = findViewById(R.id.assistantName)
        autoStatus = findViewById(R.id.autoStatus)
        assistantName.setText(prefs.assistantName)
        testResult = findViewById(R.id.testAiResult)
        voiceStatus = findViewById(R.id.voiceStatus)
        rateSeek = findViewById(R.id.rateSeek)
        pitchSeek = findViewById(R.id.pitchSeek)
        debugLogView = findViewById(R.id.debugLog)

        backendUrl.setText(prefs.backendUrl)
        appToken.setText(prefs.appToken)

        val speakSwitch = findViewById<SwitchMaterial>(R.id.speakSwitch)
        speakSwitch.isChecked = prefs.speakReplies
        speakSwitch.setOnCheckedChangeListener { _, checked -> prefs.speakReplies = checked }

        val autoSwitch = findViewById<SwitchMaterial>(R.id.autoListenSwitch)
        autoSwitch.isChecked = prefs.autoListen
        autoSwitch.setOnCheckedChangeListener { _, checked -> prefs.autoListen = checked }

        rateSeek.progress = valueToProgress(prefs.speechRate)
        pitchSeek.progress = valueToProgress(prefs.pitch)
        rateSeek.setOnSeekBarChangeListener(seekListener { prefs.speechRate = progressToValue(it) })
        pitchSeek.setOnSeekBarChangeListener(seekListener { prefs.pitch = progressToValue(it) })

        findViewById<Button>(R.id.testVoiceButton).setOnClickListener {
            tts.speak(getString(R.string.settings_voice_sample), prefs.speechRate, prefs.pitch)
        }
        findViewById<Button>(R.id.installVoiceButton).setOnClickListener {
            try {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.settings_no_data_installer, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.testAiButton).setOnClickListener { testAi() }

        val autoStartSwitch = findViewById<SwitchMaterial>(R.id.autoStartSwitch)
        autoStartSwitch.isChecked = prefs.autoStart
        autoStartSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.autoStart = checked
            if (checked) {
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    runtimePermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (!ScreenOnService.start(this)) {
                    Toast.makeText(this, R.string.autostart_failed, Toast.LENGTH_LONG).show()
                }
            } else {
                ScreenOnService.stop(this)
            }
            refreshAll()
        }
        findViewById<Button>(R.id.overlayButton).setOnClickListener { openOverlaySettings() }
        findViewById<Button>(R.id.batteryButton).setOnClickListener { openBatterySettings() }

        // سجل التشخيص: عرض ونسخ ومسح موصولة فعلًا (كانت أزرارًا بلا مستمعين)
        findViewById<Button>(R.id.debugCopyButton).setOnClickListener {
            val text = DebugLog.read(this, 150)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("mosaedi-debug", text))
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.debugClearButton).setOnClickListener {
            val cleared = DebugLog.clear(this)
            refreshDebugLog()
            Toast.makeText(
                this,
                if (cleared) "تم مسح سجل التشخيص" else "تعذر مسح السجل",
                Toast.LENGTH_SHORT
            ).show()
        }

        buildWizard()
        refreshDebugLog()
    }

    // ───────── معالج إعداد الخلفية ─────────

    private data class Step(
        val title: String,
        val done: Boolean,
        val explanation: String,
        val buttonLabel: String?,
        val action: (() -> Unit)?
    )

    private fun buildWizard() {
        // نضيف المعالج برمجيًا بعد قسم الفتح التلقائي داخل الحاوية الحالية
        val parent = autoStatus.parent as? LinearLayout ?: return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val index = parent.indexOfChild(autoStatus)
        parent.addView(container, index + 1)
        wizardContainer = container
        refreshWizard()
    }

    private fun steps(): List<Step> {
        val list = ArrayList<Step>()
        list.add(
            Step(
                "١) إذن الميكروفون", ScreenOnService.micGranted(this),
                "بدونه يفتح المساعد عند فتح القفل ثم يطلب الإذن بدل أن يستمع.",
                "امنح إذن الميكروفون"
            ) { runtimePermission.launch(Manifest.permission.RECORD_AUDIO) }
        )
        list.add(
            Step(
                "٢) إذن الإشعارات", ScreenOnService.notificationsGranted(this),
                "إشعار الخدمة الدائم وتنبيه بدء الاستماع يحتاجانه (Android 13 فأحدث).",
                "امنح إذن الإشعارات"
            ) {
                if (Build.VERSION.SDK_INT >= 33) runtimePermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else openAppNotificationSettings()
            }
        )
        list.add(
            Step(
                "٣) الظهور فوق التطبيقات", ScreenOnService.overlayGranted(this),
                "أوثق طريق لفتح المساعد من الخلفية عند فتح القفل على Android الحديث.",
                "اسمح بالظهور فوق التطبيقات"
            ) { openOverlaySettings() }
        )
        if (Build.VERSION.SDK_INT >= 34) {
            list.add(
                Step(
                    "٤) تنبيه ملء الشاشة", ScreenOnService.fullScreenIntentAllowed(this),
                    "على Android 14 فأحدث لا يُمنح تلقائيًا لغير تطبيقات الاتصال والمنبه؛ " +
                        "فعّله يدويًا ليفتح المساعد نفسه عند فتح القفل إن منع النظام الفتح المباشر.",
                    "فعّل تنبيه ملء الشاشة"
                ) { openFullScreenIntentSettings() }
            )
        }
        list.add(
            Step(
                "٥) استثناء البطارية والتشغيل التلقائي", ScreenOnService.batteryExempt(this),
                ScreenOnService.manufacturerGuidance(),
                "استثنِ من توفير البطارية"
            ) { openBatterySettings() }
        )
        list.add(
            Step(
                "٦) التشغيل التلقائي عند الشركة المصنعة", ScreenOnService.batteryExempt(this),
                "بعض الشركات (شاومي/هواوي/سامسونج) توقف التطبيق رغم كل الأذونات ما لم يُسمح له بالتشغيل التلقائي. " +
                    ScreenOnService.manufacturerGuidance(),
                "افتح إعداد التشغيل التلقائي"
            ) { openAutostartSettings() }
        )
        list.add(
            Step(
                "٧) خدمة إمكانية الوصول", ScreenOnService.accessibilityEnabled(this),
                "لتنفيذ الخطوات داخل واتساب/ايمو/بوتيم، وطريق إضافي لفتح المساعد عند فتح القفل. " +
                    "إن كان الزر رماديًا: معلومات التطبيق ← ⋮ ← السماح بالإعدادات المقيدة (Restricted Settings)، ثم عد وفعّلها.",
                "افتح إعدادات إمكانية الوصول"
            ) { openAccessibilitySettings() }
        )
        list.add(
            Step(
                "٨) الوصول إلى الإشعارات", ScreenOnService.notificationListenerEnabled(this),
                "لقراءة الإشعارات الواردة صوتيًا (منو الرسّل لي؟). إن كان الزر رماديًا فعّل " +
                    "«السماح بالإعدادات المقيدة» من معلومات التطبيق أولًا.",
                "افتح إعدادات الوصول للإشعارات"
            ) { openNotificationListenerSettings() }
        )
        list.add(
            Step(
                "٩) الخدمة الخلفية تعمل الآن", ScreenOnService.running,
                "إن كانت متوقفة رغم تفعيل الفتح التلقائي فالنظام أو الشركة أوقفها؛ اضغط لبدئها ثم اقفل الشاشة وافتحها للاختبار.",
                "ابدأ الخدمة واختبر"
            ) {
                prefs.autoStart = true
                val ok = ScreenOnService.start(this)
                Toast.makeText(
                    this,
                    if (ok) "بدأت الخدمة. اقفل الشاشة ثم افتح قفلها للاختبار." else "تعذر بدء الخدمة؛ راجع سجل التشخيص أسفل الشاشة.",
                    Toast.LENGTH_LONG
                ).show()
                refreshAll()
            }
        )
        return list
    }

    private fun refreshWizard() {
        val container = wizardContainer ?: return
        container.removeAllViews()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        container.addView(TextView(this).apply {
            text = "معالج إعداد الخلفية (خطوة بخطوة)"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(20), 0, dp(4))
        })
        val missing = steps().count { !it.done }
        container.addView(TextView(this).apply {
            text = if (missing == 0) {
                "✓ كل الخطوات مكتملة. اقفل الشاشة وافتح قفلها: يجب أن يرحّب المساعد ويستمع."
            } else {
                "ينقص $missing خطوة. أكملها بالترتيب، ثم اقفل الشاشة وافتح قفلها للاختبار."
            }
            textSize = 16f
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        })

        for (step in steps()) {
            container.addView(TextView(this).apply {
                text = (if (step.done) "✓ " else "✗ ") + step.title +
                    if (step.done) " — مكتملة" else " — ناقصة"
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(14), 0, dp(2))
            })
            container.addView(TextView(this).apply {
                text = step.explanation
                textSize = 15f
            })
            if (!step.done && step.buttonLabel != null && step.action != null) {
                container.addView(Button(this).apply {
                    text = step.buttonLabel
                    minHeight = dp(52)
                    setOnClickListener { step.action.invoke() }
                })
            }
        }

        // إعلان الإشعارات + مدة صمت إنهاء التسجيل + مسح البيانات
        container.addView(TextView(this).apply {
            text = "إعلانات وخصوصية"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(24), 0, dp(4))
        })
        container.addView(SwitchMaterial(this).apply {
            text = "إعلان الإشعارات الواردة صوتيًا"
            textSize = 17f
            minHeight = dp(52)
            isChecked = prefs.readNotifications
            setOnCheckedChangeListener { _, checked -> prefs.readNotifications = checked }
        })
        val silenceLabel = TextView(this).apply {
            text = "مدة الصمت قبل إنهاء الاستماع: ${prefs.silenceStopMs / 1000.0} ثانية (أطول يناسب الصوت الواطي والوقفات)"
            textSize = 16f
            setPadding(0, dp(10), 0, 0)
        }
        container.addView(silenceLabel)
        container.addView(SeekBar(this).apply {
            max = 7 // 1.5 .. 5.0 ثانية بخطوة 0.5
            progress = ((prefs.silenceStopMs - 1_500) / 500).toInt().coerceIn(0, 7)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    prefs.silenceStopMs = 1_500L + value * 500L
                    silenceLabel.text =
                        "مدة الصمت قبل إنهاء الاستماع: ${prefs.silenceStopMs / 1000.0} ثانية (أطول يناسب الصوت الواطي والوقفات)"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        container.addView(Button(this).apply {
            text = "مسح كل المحادثات"
            setOnClickListener { confirmClearChats() }
        })
        container.addView(Button(this).apply {
            text = "مسح رمز الخادم المحفوظ"
            setOnClickListener {
                prefs.appToken = ""
                appToken.setText("")
                Toast.makeText(this@SettingsActivity, "تم مسح رمز الخادم", Toast.LENGTH_SHORT).show()
            }
        })
        container.addView(Button(this).apply {
            text = "قراءة حالة الإعداد صوتيًا"
            setOnClickListener { speakSetupStatus() }
        })
    }

    private fun speakSetupStatus() {
        val steps = steps()
        val missing = steps.filter { !it.done }
        val text = if (missing.isEmpty()) {
            "إعداد الخلفية مكتمل. الخدمة تعمل، وكل الأذونات ممنوحة."
        } else {
            "ينقص إعداد الخلفية: " + missing.joinToString("، ") { it.title.substringAfter(") ") } +
                ". أكمل الخطوات في شاشة الإعدادات."
        }
        tts.speak(text, prefs.speechRate, prefs.pitch)
    }

    private fun confirmClearChats() {
        MaterialAlertDialogBuilder(this)
            .setTitle("مسح كل المحادثات")
            .setMessage("حذف جميع المحادثات نهائيًا من هذا الجهاز؟")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                executor.execute {
                    ChatDb(this).deleteAll()
                    prefs.currentConversationId = -1L
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "تم مسح كل المحادثات", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    // ───────── فتح شاشات الإعداد الصحيحة ─────────

    private fun openOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            openAppDetails()
        }
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            catch (e2: Exception) { openAppDetails() }
        }
    }

    private fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))
                )
                return
            } catch (e: Exception) { /* التالي */ }
        }
        openAppNotificationSettings()
    }

    private fun openAppNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (e: Exception) { openAppDetails() }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) { openAppDetails() }
    }

    private fun openNotificationListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) { openAppDetails() }
    }

    /** شاشات التشغيل التلقائي الخاصة بالشركات، مع بديل عام. */
    private fun openAutostartSettings() {
        val candidates = listOf(
            // Xiaomi / Redmi / POCO
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            // Huawei / Honor
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            // Oppo / Realme
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            // Vivo
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            // Samsung Device Care
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
        )
        for (component in candidates) {
            try {
                startActivity(Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: Exception) { /* جرّب التالي */ }
        }
        // بديل عام: معلومات التطبيق (بطارية/أذونات/إعدادات مقيدة)
        Toast.makeText(this, ScreenOnService.manufacturerGuidance(), Toast.LENGTH_LONG).show()
        openAppDetails()
    }

    private fun openAppDetails() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        } catch (e: Exception) { /* لا شيء آخر */ }
    }

    // ───────── اختبار الذكاء الاصطناعي ─────────

    private fun testAi() {
        saveConnection()
        if (AiClient.normalizeBaseUrl(prefs.backendUrl) == null) {
            testResult.text = "عنوان الخادم غير صالح. استخدم عنوان HTTPS كاملًا (HTTP للمحلي فقط)."
            return
        }
        if (!Net.isOnline(this)) {
            testResult.text = UiText.aiError(this, AiException.Kind.NO_INTERNET)
            return
        }
        // رسالة صبورة: بدء Render البارد قد يتجاوز 50 ثانية
        testResult.text = UiText.wakingServer()
        val url = prefs.backendUrl
        val token = prefs.appToken
        executor.execute {
            val message = try {
                val health = AiClient.health(url, token, prefs.deviceId)
                if (health.aiConfigured == false) {
                    getString(R.string.test_ai_not_configured)
                } else {
                    val reply = AiClient.chat(url, token, listOf(ChatMessage.ROLE_USER to "أجب بكلمة واحدة فقط: جاهز"), prefs.deviceId)
                    getString(R.string.test_ai_ok, health.model ?: "-", reply)
                }
            } catch (e: AiException) {
                UiText.aiError(this, e.kind)
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) testResult.text = message
            }
        }
    }

    private fun saveConnection() {
        prefs.assistantName = assistantName.text?.toString().orEmpty()
        prefs.backendUrl = backendUrl.text?.toString().orEmpty()
        prefs.appToken = appToken.text?.toString().orEmpty()
    }

    private fun seekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    // مقياس 0..15 ↔ 0.5..2.0
    private fun progressToValue(progress: Int): Float = 0.5f + progress * 0.1f
    private fun valueToProgress(value: Float): Int = Math.round((value - 0.5f) / 0.1f).coerceIn(0, 15)

    override fun onInitResult(ready: Boolean, arabicAvailable: Boolean) {
        voiceStatus.text = when {
            !ready -> getString(R.string.tts_init_failed)
            !arabicAvailable -> getString(R.string.tts_no_arabic)
            else -> ""
        }
    }

    override fun onSpeakStart() {}
    override fun onSpeakDone() {}
    override fun onVolumeTooLow() {
        voiceStatus.text = "مستوى الصوت مكتوم؛ ارفع صوت الوسائط لتسمع النطق."
    }

    override fun onResume() {
        super.onResume()
        // عودة من شاشات إعداد النظام: حدّث الحالة وأعد ضمان الخدمة
        ScreenOnService.ensureRunning(this)
        refreshAll()
    }

    private fun refreshAll() {
        refreshAutoStatus()
        refreshWizard()
        refreshDebugLog()
    }

    private fun refreshDebugLog() {
        val text = DebugLog.read(this, 60)
        debugLogView.text = if (text.isEmpty()) "السجل فارغ." else text
    }

    private fun yesNo(b: Boolean) = getString(if (b) R.string.status_yes else R.string.status_no)

    /** يعرض حالة كل شرط يلزم للتشغيل في الخلفية، ليعرف المستخدم (وقارئ الشاشة) ما الناقص. */
    private fun refreshAutoStatus() {
        val last = ScreenOnService.lastEventAt
        val lastText = if (last == 0L) getString(R.string.status_none)
            else getString(R.string.status_seconds_ago, (System.currentTimeMillis() - last) / 1000)
        val base = getString(
            R.string.status_report,
            yesNo(prefs.autoStart), yesNo(ScreenOnService.running),
            yesNo(ScreenOnService.overlayGranted(this)),
            yesNo(MosaediAccessibilityService.isEnabled(this)),
            lastText
        )
        autoStatus.text = base +
            "\nالميكروفون: " + yesNo(ScreenOnService.micGranted(this)) +
            "\nالإشعارات: " + yesNo(ScreenOnService.notificationsGranted(this)) +
            "\nتنبيه ملء الشاشة: " + yesNo(ScreenOnService.fullScreenIntentAllowed(this)) +
            "\nاستثناء البطارية: " + yesNo(ScreenOnService.batteryExempt(this)) +
            "\nالوصول للإشعارات: " + yesNo(ScreenOnService.notificationListenerEnabled(this)) +
            if (ScreenOnService.lastLaunchResult.isNotEmpty()) {
                "\nآخر محاولة فتح عند فتح القفل: " + ScreenOnService.lastLaunchResult
            } else ""
    }

    override fun onPause() {
        saveConnection()
        super.onPause()
    }

    override fun onDestroy() {
        tts.shutdown()
        executor.shutdown()
        super.onDestroy()
    }
}
