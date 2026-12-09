package com.mosaedi.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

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
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                try { ScreenOnService.start(this) } catch (e: Exception) {
                    Toast.makeText(this, R.string.autostart_failed, Toast.LENGTH_LONG).show()
                }
            } else {
                ScreenOnService.stop(this)
            }
        }
        findViewById<Button>(R.id.overlayButton).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.autostart_failed, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.batteryButton).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e2: Exception) { /* تجاهل */ }
            }
        }
    }

    private fun testAi() {
        saveConnection()
        if (AiClient.normalizeBaseUrl(prefs.backendUrl) == null) {
            testResult.text = UiText.aiError(this, AiException.Kind.NOT_CONFIGURED)
            return
        }
        if (!Net.isOnline(this)) {
            testResult.text = UiText.aiError(this, AiException.Kind.NO_INTERNET)
            return
        }
        testResult.text = getString(R.string.settings_testing)
        val url = prefs.backendUrl
        val token = prefs.appToken
        executor.execute {
            val message = try {
                val health = AiClient.health(url, token)
                if (!health.aiConfigured) {
                    getString(R.string.test_ai_not_configured)
                } else {
                    // اختبار حقيقي: نرسل سؤالًا فعليًا للذكاء الاصطناعي ونعرض رده
                    val reply = AiClient.chat(url, token, listOf(ChatMessage.ROLE_USER to "أجب بكلمة واحدة فقط: جاهز"))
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

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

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

    override fun onResume() {
        super.onResume()
        refreshAutoStatus()
    }

    private fun yesNo(b: Boolean) = getString(if (b) R.string.status_yes else R.string.status_no)

    /** يعرض حالة كل شرط يلزم للتشغيل في الخلفية، ليعرف المستخدم (وقارئ الشاشة) ما الناقص. */
    private fun refreshAutoStatus() {
        val last = ScreenOnService.lastEventAt
        val lastText = if (last == 0L) getString(R.string.status_none)
            else getString(R.string.status_seconds_ago, (System.currentTimeMillis() - last) / 1000)
        autoStatus.text = getString(
            R.string.status_report,
            yesNo(prefs.autoStart), yesNo(ScreenOnService.running),
            yesNo(ScreenOnService.overlayGranted(this)),
            yesNo(MosaediAccessibilityService.isEnabled(this)),
            lastText
        )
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
