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
import android.view.View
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
class SettingsActivity : AppCompatActivity(), TtsController.Listener, WavRecorder.Callback {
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
    private var wakeRecorder: WavRecorder? = null
    private var wakeSamples = ArrayList<WakeWord.Template>()
    private var wakeEnrolling = false
    private var wakeTesting = false
    private var wakeTestWaitingTts = false
    private var wakeTestResult: TextView? = null
    private var developerMode = false
    private var safeCheckResult: TextView? = null
    private var updateStatusView: TextView? = null
    private var updateRetryButton: Button? = null
    private var updateRetryVisible = false
    private var waitingInstallPermission = false
    private var ttsReadyState: Boolean? = null
    private var ttsArabicState: Boolean? = null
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
            val text = BackgroundAssistant.Diagnostics.summary(this) + "\n" + DebugLog.read(this, 150)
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
        setAdvancedVisible(false)
        refreshDebugLog()
    }

    // ───────── معالج إعداد الخلفية ─────────

    private data class Step(
        val title: String,
        val done: Boolean,
        val explanation: String,
        val buttonLabel: String?,
        // تأكيد يدوي لإعداد لا تستطيع واجهات Android كشفه (تشغيل هواوي مثلًا)
        val confirmLabel: String? = null,
        val confirmAction: (() -> Unit)? = null,
        val alwaysShowButton: Boolean = false,
        // أخيرًا حتى يعمل كـ trailing lambda في بقية الخطوات
        val action: (() -> Unit)? = null
    )

    /** الواجهة المختصرة افتراضيًا؛ التفاصيل البرمجية للمطور فقط في نسخ debug. */
    private fun setAdvancedVisible(show: Boolean) {
        val effective = BuildConfig.DEBUG && show
        val vis = if (effective) View.VISIBLE else View.GONE
        listOf<View>(
            backendUrl.parent as View, appToken.parent as View,
            findViewById(R.id.testAiButton), testResult,
            findViewById(R.id.speakSwitch), findViewById(R.id.autoListenSwitch),
            pitchSeek, findViewById(R.id.installVoiceButton), voiceStatus,
            findViewById(R.id.autoStartSwitch), findViewById(R.id.overlayButton),
            findViewById(R.id.batteryButton), autoStatus, debugLogView,
            findViewById(R.id.debugCopyButton), findViewById(R.id.debugClearButton)
        ).forEach { it.visibility = vis }
        val parent = autoStatus.parent as? LinearLayout ?: return
        val advancedHeaders = setOf(
            getString(R.string.settings_section_ai), getString(R.string.settings_section_auto),
            getString(R.string.settings_debug_title), getString(R.string.settings_pitch),
            getString(R.string.settings_ai_note), getString(R.string.settings_autostart_note)
        )
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child is TextView && child.text?.toString() in advancedHeaders) {
                child.visibility = vis
            }
        }
    }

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
                "٦) التشغيل التلقائي عند الشركة المصنعة", prefs.manufacturerAutostartConfirmed,
                "لا تستطيع واجهات Android كشف هذا الإعداد، لذلك لا أفترض أنه مضبوط. " +
                    ScreenOnService.manufacturerGuidance() +
                    " بعد ضبطه اضغط زر التأكيد أسفل هذه الخطوة.",
                "افتح إعداد التشغيل التلقائي",
                confirmLabel = "ضبطته بنفسي، أكّد",
                confirmAction = {
                    prefs.manufacturerAutostartConfirmed = true
                    Toast.makeText(this, "تم تأكيد ضبط تشغيل التطبيق", Toast.LENGTH_LONG).show()
                    refreshAll()
                },
                action = { openAutostartSettings() }
            )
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
        list.add(
            Step(
                "١٠) كلمة التنبيه «${prefs.assistantName}»",
                prefs.wakeWordEnabled && BackgroundAssistant.Diagnostics.engineReady(),
                "محرك sherpa-onnx العصبي يسمع اسم «${prefs.assistantName}» على الجهاز فقط، " +
                    "دون تسجيل عيّنات ودون رفع أي صوت قبل سماع الاسم. " +
                    "نادِ «${prefs.assistantName}» في أي وقت ومن أي تطبيق، فيرد «نعم، تفضّل» ويستمع دون فتح التطبيق. " +
                    "الاستماع الدائم يستهلك بطارية أكثر من الوضع العادي، ويمكن إيقافه من إشعار الخدمة أو من هنا.",
                "فعّل كلمة التنبيه «${prefs.assistantName}»",
                alwaysShowButton = true
            ) { enableWakeEngine() }
        )
        return list
    }

    private fun refreshWizard() {
        val container = wizardContainer ?: return
        container.removeAllViews()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        container.addView(TextView(this).apply {
            text = "المناداة والحالة"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(20), 0, dp(4))
        })
        val missing = steps().count { !it.done }
        container.addView(TextView(this).apply {
            text = if (missing == 0 && prefs.wakeWordEnabled) {
                "جاهز. نادِ «${prefs.assistantName}» من خارج التطبيق."
            } else if (!prefs.wakeWordEnabled) {
                "غير جاهز: المناداة بالاسم متوقفة."
            } else {
                "غير جاهز: ينقص $missing إعداد، موضح أسفل."
            }
            textSize = 16f
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        })

        for (step in steps().filter { !it.done }) {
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
            if ((!step.done || step.alwaysShowButton) && step.buttonLabel != null && step.action != null) {
                container.addView(Button(this).apply {
                    text = step.buttonLabel
                    minHeight = dp(52)
                    setOnClickListener { step.action.invoke() }
                })
            }
            if (!step.done && step.confirmLabel != null && step.confirmAction != null) {
                container.addView(Button(this).apply {
                    text = step.confirmLabel
                    minHeight = dp(52)
                    setOnClickListener { step.confirmAction.invoke() }
                })
            }
        }

        // تشخيص كلمة التنبيه وزر اختبارها: يعرض الدرجة وسبب الرفض بدل الصمت
        container.addView(TextView(this).apply {
            text = if (developerMode) "تشخيص للمطوّر" else "اختبار المناداة"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(24), 0, dp(4))
        })
        if (developerMode) container.addView(TextView(this).apply {
            text = BackgroundAssistant.Diagnostics.summary(this@SettingsActivity)
            textSize = 15f
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        val testResultView = TextView(this).apply {
            text = wakeTestResult?.text ?: "اضغط الزر وقول «${prefs.assistantName}» بصوتك الطبيعي."
            textSize = 16f
            setPadding(0, dp(8), 0, dp(4))
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        wakeTestResult = testResultView
        container.addView(testResultView)
        container.addView(Button(this).apply {
            text = if (wakeTesting) "جارٍ الاختبار… قول «${prefs.assistantName}»" else "اختبر كلمة التنبيه الآن"
            minHeight = dp(52)
            contentDescription = "اختبر كلمة التنبيه الآن"
            setOnClickListener { startWakeTest() }
        })

        // زر «هل كل شيء يعمل؟» الصوتي الآمن (متاح في جميع النسخ للمستخدم الكفيف)
        container.addView(Button(this).apply {
            text = "هل كل شيء يعمل؟ (فحص صوتي)"
            contentDescription = "هل كل شيء يعمل؟ يفحص الميكروفون والخدمة والخادم والنطق ويقرأ النتيجة صوتيًا"
            minHeight = dp(52)
            setOnClickListener { runSafeVoiceCheck() }
        })
        val checkView = TextView(this).apply {
            text = safeCheckResult?.text ?: ""
            textSize = 15f
            visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(4), 0, dp(8))
        }
        safeCheckResult = checkView
        container.addView(checkView)

        // إرشاد الإعداد الصوتي للمستخدم الكفيف
        container.addView(Button(this).apply {
            text = "اقرأ خطوات الإعداد صوتيًا"
            contentDescription = "اقرأ خطوات الإعداد الناقصة صوتيًا بالترتيب"
            minHeight = dp(52)
            setOnClickListener {
                val guide = SafeDiagnostics.spokenOnboardingSteps(this@SettingsActivity, prefs)
                tts.speak(guide, prefs.speechRate, prefs.pitch)
            }
        })

        // اختيار صوت النطق العربي
        container.addView(Button(this).apply {
            val currentLabel = if (prefs.ttsVoiceName.isBlank()) "تلقائي (أعلى جودة)" else prefs.ttsVoiceName.substringAfterLast('-')
            text = "اختيار صوت النطق ($currentLabel)"
            contentDescription = "اختيار صوت النطق العربي من الأصوات المثبتة على الهاتف"
            minHeight = dp(52)
            setOnClickListener { showVoicePicker() }
        })

        // التحديث التلقائي ورقم الإصدار الحالي
        container.addView(TextView(this).apply {
            text = "التحديثات والإصدار"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(20), 0, dp(4))
        })
        container.addView(TextView(this).apply {
            text = "الإصدار الحالي: ${BuildConfig.VERSION_NAME} (رمز ${BuildConfig.VERSION_CODE})"
            textSize = 16f
            setPadding(0, 0, 0, dp(4))
        })
        val pendingUpdate = AppUpdater.getPendingUpdate(this)
        val statusView = TextView(this).apply {
            text = updateStatusView?.text ?: if (pendingUpdate != null) {
                "يوجد تحديث جاهز: ${pendingUpdate.versionName}" +
                    if (pendingUpdate.notes.isNotBlank()) " — ${pendingUpdate.notes}" else ""
            } else ""
            textSize = 15f
            visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(2), 0, dp(6))
        }
        updateStatusView = statusView
        container.addView(statusView)
        if (pendingUpdate != null) {
            container.addView(Button(this).apply {
                text = "ثبّت التحديث ${pendingUpdate.versionName}"
                contentDescription = "ثبّت التحديث الجديد رقم ${pendingUpdate.versionName}"
                minHeight = dp(52)
                setOnClickListener { installPendingFromSettings() }
            })
            if (pendingUpdate.notes.isNotBlank()) {
                container.addView(Button(this).apply {
                    text = "اقرأ ملخص التحديث"
                    contentDescription = "اقرأ ملخص التحديث الجديد رقم ${pendingUpdate.versionName} صوتيًا"
                    minHeight = dp(48)
                    setOnClickListener {
                        tts.speak(AppUpdater.notesSpeechFor(pendingUpdate), prefs.speechRate, prefs.pitch)
                    }
                })
            }
        }
        val retryBtn = Button(this).apply {
            text = "إعادة المحاولة"
            contentDescription = "إعادة محاولة التحقق من التحديث وتنزيله"
            minHeight = dp(52)
            visibility = if (updateRetryVisible) View.VISIBLE else View.GONE
            setOnClickListener { checkForUpdatesManually() }
        }
        updateRetryButton = retryBtn
        container.addView(retryBtn)
        container.addView(Button(this).apply {
            text = "تحقق من التحديث الآن"
            contentDescription = "تحقق من وجود تحديث جديد لتطبيق مساعدي الآن"
            minHeight = dp(52)
            setOnClickListener { checkForUpdatesManually() }
        })

        if (BuildConfig.DEBUG && developerMode) container.addView(Button(this).apply {
            text = "حدّث تشخيص كلمة التنبيه"
            minHeight = dp(52)
            setOnClickListener { refreshAll() }
        })

        // إعلان الإشعارات + مدة صمت إنهاء التسجيل + مسح البيانات
        container.addView(TextView(this).apply {
            text = if (developerMode) "إعلانات وخصوصية" else "المناداة"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(24), 0, dp(4))
        })
        container.addView(SwitchMaterial(this).apply {
            text = "المناداة باسم «${prefs.assistantName}»"
            textSize = 17f
            minHeight = dp(52)
            isChecked = prefs.wakeWordEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.wakeWordEnabled = checked
                if (checked) {
                    prefs.autoStart = true
                    ScreenOnService.start(this@SettingsActivity)
                } else {
                    ScreenOnService.instance?.let { svc ->
                        svc.startService(
                            Intent(svc, ScreenOnService::class.java)
                                .setAction(ScreenOnService.ACTION_STOP_WAKE)
                        )
                    }
                }
                refreshWizard()
            }
        })
        if (BuildConfig.DEBUG && developerMode) {
        if (tts.chosenVoiceName.isNotEmpty()) {
            container.addView(TextView(this).apply {
                text = "صوت النطق العربي المستخدم: ${tts.chosenVoiceName}. " +
                    "إن كان الصوت آليًا فهذا حدّ محرك النطق في الجهاز؛ " +
                    "تثبيت صوت عربي أحدث من إعدادات الجهاز يحسّنه."
                textSize = 15f
                setPadding(0, dp(8), 0, 0)
            })
        }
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
            max = 19 // 1.2 .. 5.0 ثانية بخطوة 0.2
            progress = ((prefs.silenceStopMs - 1_200) / 200).toInt().coerceIn(0, 19)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    prefs.silenceStopMs = 1_200L + value * 200L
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
        if (BuildConfig.DEBUG) {
            container.addView(Button(this).apply {
                text = if (developerMode) "إخفاء تشخيص المطوّر" else "تشخيص للمطوّر"
                minHeight = dp(52)
                setOnClickListener {
                    developerMode = !developerMode
                    setAdvancedVisible(developerMode)
                    refreshWizard()
                }
            })
        }
    }

    /** فحص آمن لا ينهار: يعرض النتيجة ويقرؤها صوتيًا للمستخدم الكفيف. */
    private fun runSafeVoiceCheck() {
        saveConnection()
        safeCheckResult?.apply {
            visibility = View.VISIBLE
            text = "جارٍ فحص المساعد…"
        }
        executor.execute {
            val report = try {
                SafeDiagnostics.runWithNetwork(this, prefs, ttsReadyState, ttsArabicState)
            } catch (t: Throwable) {
                SafeDiagnostics.Report(
                    listOf(SafeDiagnostics.Check("diag", "الفحص", false, "تعذّر إكمال الفحص", "أعد المحاولة."))
                )
            }
            val detail = report.detailText()
            val spoken = report.spokenSummary()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                safeCheckResult?.apply {
                    visibility = View.VISIBLE
                    text = detail
                }
                tts.speak(spoken, prefs.speechRate, prefs.pitch)
            }
        }
    }

    /** نافذة اختيار صوت النطق العربي المثبت على الجهاز. */
    private fun showVoicePicker() {
        try {
            val voices = tts.availableArabicVoices()
            if (voices.isEmpty()) {
                val msg = "ما لقيت أصوات عربية إضافية. تقدر تنزّل صوت عربي من إعدادات الهاتف."
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                tts.speak(msg, prefs.speechRate, prefs.pitch)
                return
            }
            val labels = (listOf("تلقائي (أعلى جودة متاحة)") + voices.map { it.second }).toTypedArray()
            val names = listOf("") + voices.map { it.first }
            val currentIdx = names.indexOf(prefs.ttsVoiceName).coerceAtLeast(0)
            android.app.AlertDialog.Builder(this)
                .setTitle("اختيار صوت النطق العربي")
                .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                    val chosen = names[which]
                    prefs.ttsVoiceName = chosen
                    tts.applyPreferredVoice(chosen)
                    dialog.dismiss()
                    refreshWizard()
                    tts.speak("هذا هو الصوت الجديد. كيف تسمعه؟", prefs.speechRate, prefs.pitch)
                }
                .setNegativeButton("إلغاء", null)
                .show()
        } catch (t: Throwable) {
            Toast.makeText(this, "تعذّر عرض قائمة الأصوات.", Toast.LENGTH_SHORT).show()
        }
    }

    /** فحص يدوي للتحديثات مع إعلان نصي وصوتي واضح وزر إعادة المحاولة عند أخطاء الشبكة. */
    private fun checkForUpdatesManually() {
        updateRetryVisible = false
        updateRetryButton?.visibility = View.GONE
        updateStatusView?.apply {
            visibility = View.VISIBLE
            text = "جارٍ التحقق من وجود تحديث…"
        }
        AppUpdater.checkAsync(this, force = true) { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val canRetry = result is AppUpdater.CheckResult.NoNetwork ||
                    (result is AppUpdater.CheckResult.Failed && result.isRetryable)
                updateRetryVisible = canRetry
                updateRetryButton?.visibility = if (canRetry) View.VISIBLE else View.GONE
                val message = when (result) {
                    is AppUpdater.CheckResult.UpdateReady ->
                        "يوجد تحديث جاهز رقم ${result.update.versionName}. اضغط ثبّت التحديث."
                    is AppUpdater.CheckResult.UpToDate ->
                        "لديك أحدث إصدار (${result.currentVersionName})."
                    is AppUpdater.CheckResult.NoNetwork ->
                        "لا يوجد اتصال بالإنترنت حاليًا. اضغط إعادة المحاولة عند عودة الشبكة."
                    is AppUpdater.CheckResult.Skipped ->
                        "يجري التحقق الآن، انتظر قليلًا."
                    is AppUpdater.CheckResult.Failed ->
                        result.reason
                }
                updateStatusView?.apply {
                    visibility = View.VISIBLE
                    text = message
                }
                tts.speak(message, prefs.speechRate, prefs.pitch)
                if (result is AppUpdater.CheckResult.UpdateReady ||
                    (result is AppUpdater.CheckResult.Failed && !result.isRetryable)
                ) {
                    refreshWizard()
                }
            }
        }
    }

    private fun installPendingFromSettings() {
        when (val outcome = AppUpdater.installUpdate(this)) {
            is AppUpdater.InstallOutcome.Started -> { /* فُتحت نافذة النظام */ }
            is AppUpdater.InstallOutcome.NeedsPermission -> {
                tts.speak(AppUpdater.PERMISSION_GUIDANCE, prefs.speechRate, prefs.pitch)
                waitingInstallPermission = true
                if (!AppUpdater.openInstallPermissionSettings(this)) {
                    waitingInstallPermission = false
                    tts.speak(AppUpdater.PERMISSION_DENIED_TEXT, prefs.speechRate, prefs.pitch)
                }
            }
            is AppUpdater.InstallOutcome.NoPendingUpdate -> {
                refreshWizard()
            }
            is AppUpdater.InstallOutcome.Failed -> {
                updateStatusView?.apply {
                    visibility = View.VISIBLE
                    text = outcome.reason
                }
                Toast.makeText(this, outcome.reason, Toast.LENGTH_LONG).show()
                tts.speak(outcome.reason, prefs.speechRate, prefs.pitch)
                refreshWizard()
            }
        }
    }

    // ───────── تسجيل كلمة التنبيه ─────────

    private fun enableWakeEngine() {
        prefs.wakeWordEnabled = true
        prefs.autoStart = true
        ScreenOnService.start(this)
        ScreenOnService.resumeWake(this)
        Toast.makeText(this, "فعّلت كلمة التنبيه «${prefs.assistantName}» بمحرك sherpa-onnx المحلي", Toast.LENGTH_LONG).show()
        tts.speak("فعّلت كلمة التنبيه. ناديني ${prefs.assistantName} في أي وقت", prefs.speechRate, prefs.pitch)
        refreshAll()
    }

    private fun startWakeEnrollment() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            runtimePermission.launch(Manifest.permission.RECORD_AUDIO)
            Toast.makeText(this, "امنح إذن الميكروفون أولًا ثم سجّل كلمة التنبيه", Toast.LENGTH_LONG).show()
            return
        }
        wakeSamples = ArrayList()
        wakeEnrolling = true
        // أوقف كشف الخلفية فعلًا أثناء التسجيل حتى لا ينافس الميكروفون
        // فيلتقط التسجيل صمتًا أو صوتًا مشوّهًا على هواوي
        ScreenOnService.pauseWake(this)
        Toast.makeText(this, "قول «${prefs.assistantName}» بصوتك الطبيعي… (١ من ٣)", Toast.LENGTH_LONG).show()
        tts.speak("قول ${prefs.assistantName} بصوتك الطبيعي", prefs.speechRate, prefs.pitch)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (wakeEnrolling) {
                if (wakeRecorder == null) wakeRecorder = WavRecorder(this)
                wakeRecorder?.start(1_200L)
            }
        }, 1_600L)
        refreshWizard()
    }

    private val wakeTestHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val wakeTestFallback = Runnable { beginWakeTestRecording() }

    /** اختبار فوري: يسمع «مساعدي» مرة ويعرض الدرجة والعتبة وسبب الرفض. */
    private fun startWakeTest() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            runtimePermission.launch(Manifest.permission.RECORD_AUDIO)
            Toast.makeText(this, "امنح إذن الميكروفون أولًا ثم اختبر كلمة التنبيه", Toast.LENGTH_LONG).show()
            return
        }
        wakeTestHandler.removeCallbacks(wakeTestFallback)
        wakeTesting = true
        wakeTestWaitingTts = true
        ScreenOnService.pauseWake(this)
        wakeTestResult?.text = "أسمعك الحين… انتظر انتهاء النطق ثم قول «${prefs.assistantName}»."
        tts.speak("قول ${prefs.assistantName}", prefs.speechRate, prefs.pitch)
        // التسجيل يبدأ عند انتهاء النطق (onSpeakDone) حتى لا يلتقط صوت المساعد
        // نفسه؛ مؤقّت احتياطي إن لم يصل إشعار الانتهاء.
        wakeTestHandler.postDelayed(wakeTestFallback, 4_500L)
        refreshWizard()
    }

    private fun beginWakeTestRecording() {
        if (!wakeTesting || !wakeTestWaitingTts) return
        wakeTestHandler.removeCallbacks(wakeTestFallback)
        wakeTestWaitingTts = false
        wakeTestResult?.text = "تحدث الآن… قول «${prefs.assistantName}» بصوتك الطبيعي."
        try {
            if (wakeRecorder == null) wakeRecorder = WavRecorder(this)
            wakeRecorder?.start(2_000L, normalizeGain = true, maxMs = 6_000L)
        } catch (t: Throwable) {
            wakeTesting = false
            val msg = "تعذر بدء تسجيل الاختبار: ${t.message ?: t.javaClass.simpleName}"
            wakeTestResult?.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            ScreenOnService.resumeWake(this)
            refreshAll()
        }
    }

    override fun onRecordingStarted() {}

    override fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean) {
        if (wakeTesting) {
            wakeTesting = false
            val pcm = wav?.let { WakeWord.pcmFromWav(it) }
            if (pcm == null) {
                val result = "ما وصل أي صوت للاختبار أصلًا؛ الميكروفون لم يسلّم تسجيلًا. " +
                    "لا تعيد أي تسجيل؛ أرسل صورة التشخيص كاملة."
                BackgroundAssistant.Diagnostics.lastTest = result
                wakeTestResult?.text = result
                Toast.makeText(this, result, Toast.LENGTH_LONG).show()
                tts.speak(result, prefs.speechRate, prefs.pitch)
                DebugLog.add(this, "wake-test", result)
                ScreenOnService.resumeWake(this)
                refreshAll()
                return
            }
            wakeTestResult?.text = "وصل الصوت؛ أتحقق الآن بمرحلتين…"
            // الاختبار نفسه مسار المناداة الحقيقي: sherpa مرشح صامت فقط،
            // ثم بوابة محلية وWhisper ومطابقة الاسم. لا حكم للمحرك الإنجليزي
            // وحده على كلام واضح، ولا شبكة على خيط الواجهة.
            executor.execute {
                val pair = try {
                    val r = SherpaWakeEngine.testPcm(this, prefs.assistantName, pcm)
                    val gate = WakeVerify.localGate(pcm)
                    var stage2Available = false
                    var stage2Accepted = false
                    var stage2Text = ""
                    var stage2Reason = gate.reason
                    var stage2Ms = -1L
                    if (gate.pass && AiClient.normalizeBaseUrl(prefs.backendUrl) != null &&
                        Net.isOnline(this)
                    ) {
                        val startedAt = System.currentTimeMillis()
                        try {
                            stage2Text = AiClient.transcribe(
                                prefs.backendUrl, prefs.appToken,
                                WakeVerify.wavFromPcm(pcm), hint = "",
                                deviceId = prefs.deviceId,
                                connectTimeoutMs = WakeVerify.VERIFY_CONNECT_TIMEOUT_MS,
                                readTimeoutMs = WakeVerify.VERIFY_READ_TIMEOUT_MS,
                                purpose = "wake"
                            )
                            stage2Available = true
                            val match = WakeVerify.matchesName(stage2Text, prefs.assistantName)
                            stage2Accepted = match.accepted
                            stage2Reason = if (!match.accepted && WakeVerify.isHallucination(stage2Text)) {
                                "Whisper أعاد عبارة شائعة للصمت/الصوت الضعيف («$stage2Text»)"
                            } else {
                                match.reason
                            }
                        } catch (e: Exception) {
                            stage2Reason = "تعذر التحقق (${e.javaClass.simpleName})"
                        } finally {
                            stage2Ms = System.currentTimeMillis() - startedAt
                        }
                    } else if (gate.pass) {
                        stage2Reason = "لا خادم أو لا شبكة للمرحلة الثانية"
                    }
                    val outcome = WakeLoopHealth.testOutcome(
                        r.keyword, stage2Available, stage2Accepted, stage2Reason
                    )
                    val speechMs = (r.voicedRatio * r.durationMs).toLong()
                    val audioSummary = "مستوى الصوت: ذروة=${r.peak}، RMS=${r.rms.toInt()}، " +
                        "مدة الكلام=${speechMs}ms من أصل ${r.durationMs}ms"
                    val stage1 = if (r.rejectReason.startsWith("المحرك المحلي غير متوفر"))
                        "المرحلة الأولى (محلي): غير متوفرة؛ ${r.rejectReason}"
                    else if (r.keyword.isNotEmpty())
                        "المرحلة الأولى (sherpa): رشّحت بصيغة ${r.keyword} في تمريرة ${r.pass}"
                    else
                        "المرحلة الأولى (sherpa): لم تطابق أي صيغة محملة"
                    val stage2 = "المرحلة الثانية (تحقق الاسم): " +
                        if (stage2Available)
                            "النص «$stage2Text»؛ $stage2Reason" +
                                if (stage2Ms >= 0) " (${stage2Ms}ms)" else ""
                        else stage2Reason
                    val detail = "$audioSummary، نسبة الكلام ${(r.voicedRatio * 100).toInt()}٪. " +
                        "الصيغ المحملة: ${r.loadedVariants.joinToString("، ")} " +
                        "(دفع ${SherpaWakeEngine.SCORE}، عتبة ${SherpaWakeEngine.THRESHOLD})."
                    val full = if (outcome.success) {
                        "نجح الاختبار بمرحلتين. $stage1. $stage2. $detail جرّبها الحين من خارج التطبيق."
                    } else {
                        "ما نجح الاختبار. ${outcome.reason}. $stage1. $stage2. $detail " +
                            "لا تعيد أي تسجيل؛ أرسل صورة التشخيص كاملة."
                    }
                    val brief = if (outcome.success) {
                        "سمعت الاسم. جرّب المناداة من خارج التطبيق."
                    } else {
                        "ما سمعت الاسم زين. ${outcome.reason}. $audioSummary."
                    }
                    full to brief
                } catch (t: Throwable) {
                    val err = "تعذر إكمال اختبار كلمة التنبيه: ${t.message ?: t.javaClass.simpleName}. أرسل صورة التشخيص كاملة."
                    err to err
                }
                val result = pair.first
                val briefResult = pair.second
                runOnUiThread {
                    BackgroundAssistant.Diagnostics.lastTest = result
                    val shown = if (developerMode) result else briefResult
                    wakeTestResult?.text = shown
                    Toast.makeText(this, shown, Toast.LENGTH_LONG).show()
                    tts.speak(shown, prefs.speechRate, prefs.pitch)
                    DebugLog.add(this, "wake-test", result)
                    ScreenOnService.resumeWake(this)
                    // تحديث بعد مهلة قصيرة ليرى التشخيص الحلقة وقد عادت ونبضت
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        if (!isFinishing && !isDestroyed) refreshAll()
                    }, 1_200L)
                    refreshAll()
                }
            }
            return
        }
        if (!wakeEnrolling) return
        val pcm = wav?.let { WakeWord.pcmFromWav(it) }
        val template = pcm?.let { WakeWord.extractTemplate(it) }
        if (template == null || !heardSpeech) {
            Toast.makeText(
                this, "ما سمعتها زين. قرّب الهاتف وقول «${prefs.assistantName}» مرة تانية",
                Toast.LENGTH_LONG
            ).show()
            tts.speak("ما سمعتها زين، قولها مرة تانية", prefs.speechRate, prefs.pitch)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (wakeEnrolling) wakeRecorder?.start(1_200L)
            }, 1_800L)
            return
        }
        // بوابة جودة: عيّنة بعيدة جدًا عن سابقاتها غالبًا ضجيج أو صوت
        // التطبيق نفسه؛ حفظها يفسد المعايرة فيُطلب إعادتها بدل قبولها.
        if (wakeSamples.isNotEmpty()) {
            val nearest = WakeWord.bestDistance(template, wakeSamples)
            if (nearest > 5.5) {
                Toast.makeText(
                    this, "هذه المرة ما تشبه سابقاتها (درجة ${"%.2f".format(nearest)}). قول «${prefs.assistantName}» مرة تانية بصوتك الطبيعي",
                    Toast.LENGTH_LONG
                ).show()
                tts.speak("ما تشبه سابقاتها، قولها مرة تانية", prefs.speechRate, prefs.pitch)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (wakeEnrolling) wakeRecorder?.start(1_200L)
                }, 1_800L)
                return
            }
        }
        wakeSamples.add(template)
        if (wakeSamples.size < 3) {
            val next = wakeSamples.size + 1
            Toast.makeText(this, "تمام. قول «${prefs.assistantName}» مرة تانية… ($next من ٣)", Toast.LENGTH_LONG).show()
            tts.speak("تمام، قولها مرة تانية", prefs.speechRate, prefs.pitch)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (wakeEnrolling) wakeRecorder?.start(1_200L)
            }, 1_800L)
            return
        }
        wakeEnrolling = false
        val wakeName = prefs.assistantName
        val readBack = prefs.saveWakeTemplates(wakeSamples, wakeName)
        if (readBack < 3) {
            // لا «تم» كاذبة: الحفظ لم يُقرأ راجعًا من التخزين
            val msg = "ما قدرت أحفظ عيّنات «$wakeName» وأقرأها راجعة " +
                "(المقروء $readBack من ٣). أعد التسجيل من الخطوة ١٠، " +
                "وإن تكرر فأرسل صورة تشخيص كلمة التنبيه."
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            tts.speak(msg, prefs.speechRate, prefs.pitch)
            DebugLog.add(this, "wake-enroll", msg)
            ScreenOnService.resumeWake(this)
            refreshAll()
            return
        }
        prefs.wakeWordEnabled = true
        prefs.autoStart = true
        ScreenOnService.start(this)
        ScreenOnService.resumeWake(this)
        // النجاح فقط بعد تحميل العيّنات في حلقة الكشف فعلًا
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var attempts = 0
        fun confirmLoop() {
            attempts++
            val inLoop = BackgroundAssistant.Diagnostics.templatesInLoop
            val running = BackgroundAssistant.Diagnostics.loopRunning
            when {
                inLoop >= 3 && running && BackgroundAssistant.Diagnostics.engineReady() -> {
                    val msg = "تم تسجيل كلمة التنبيه «$wakeName». " +
                        "العيّنات المحفوظة ٣ وفي حلقة الكشف $inLoop. نادِ «$wakeName» في أي وقت"
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    tts.speak(
                        "تم. ناديني $wakeName في أي وقت، وأنا أرد عليك",
                        prefs.speechRate, prefs.pitch
                    )
                    refreshAll()
                }
                attempts < 8 -> handler.postDelayed({ confirmLoop() }, 500L)
                else -> {
                    val msg = "حفظت عيّنات «$wakeName» وقرأتها راجعة ٣، " +
                        "لكن حلقة الكشف لم تحملها بعد (في الحلقة $inLoop). " +
                        "راجع تشخيص كلمة التنبيه أسفل الشاشة وأرسل صورته."
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    tts.speak(msg, prefs.speechRate, prefs.pitch)
                    DebugLog.add(this, "wake-enroll", msg)
                    refreshAll()
                }
            }
        }
        handler.postDelayed({ confirmLoop() }, 600L)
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
            } catch (t: Throwable) {
                "تعذّر إكمال الفحص: ${t.javaClass.simpleName}. جرّب مرة ثانية."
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
        ttsReadyState = ready
        ttsArabicState = arabicAvailable
        voiceStatus.text = when {
            !ready -> getString(R.string.tts_init_failed)
            !arabicAvailable -> getString(R.string.tts_no_arabic)
            else -> ""
        }
    }

    override fun onSpeakStart() {}
    override fun onSpeakDone() {
        if (wakeTesting && wakeTestWaitingTts) {
            wakeTestHandler.removeCallbacks(wakeTestFallback)
            wakeTestHandler.postDelayed({
                beginWakeTestRecording()
            }, 650L)
        }
    }
    override fun onVolumeTooLow() {
        voiceStatus.text = "مستوى الصوت مكتوم؛ ارفع صوت الوسائط لتسمع النطق."
    }

    override fun onResume() {
        super.onResume()
        // عودة من شاشات إعداد النظام: حدّث الحالة وأعد ضمان الخدمة
        ScreenOnService.ensureRunning(this)
        if (waitingInstallPermission) {
            waitingInstallPermission = false
            if (AppUpdater.canRequestInstallPackages(this)) {
                installPendingFromSettings()
            } else {
                tts.speak(AppUpdater.PERMISSION_DENIED_TEXT, prefs.speechRate, prefs.pitch)
            }
        }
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
        try {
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
                (if (ScreenOnService.lastLaunchResult.isNotEmpty()) {
                    "\nآخر محاولة فتح عند فتح القفل: " + ScreenOnService.lastLaunchResult
                } else "") +
                "\n" + BackgroundAssistant.Diagnostics.summary(this)
        } catch (t: Throwable) {
            autoStatus.text = "تعذّر تحديث حالة الإعداد."
        }
    }

    override fun onPause() {
        saveConnection()
        super.onPause()
    }

    override fun onDestroy() {
        wakeTestHandler.removeCallbacks(wakeTestFallback)
        wakeRecorder?.cancel()
        tts.shutdown()
        executor.shutdown()
        super.onDestroy()
    }
}
