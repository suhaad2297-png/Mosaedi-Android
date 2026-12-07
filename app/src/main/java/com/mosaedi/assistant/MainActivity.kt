package com.mosaedi.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private lateinit var status: TextView
    private lateinit var heardText: TextView
    private lateinit var listenButton: Button
    private var listening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        buildInterface()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            status.text = "التعرّف على الكلام غير متاح على هذا الجهاز"
            listenButton.isEnabled = false
        }
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 28)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val title = TextView(this).apply {
            text = "مساعدي"
            textSize = 34f
            gravity = Gravity.CENTER
            contentDescription = "مساعدي"
        }
        status = TextView(this).apply {
            text = "جاهز. اضغط زر الاستماع وتحدث."
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(8, 28, 8, 20)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        listenButton = Button(this).apply {
            text = "ابدأ الاستماع"
            textSize = 22f
            minHeight = 76
            setOnClickListener {
                if (listening) stopListening() else checkPermissionAndListen()
            }
        }
        heardText = TextView(this).apply {
            text = "سيظهر الكلام الذي أسمعه هنا."
            textSize = 21f
            gravity = Gravity.CENTER
            setPadding(8, 28, 8, 20)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val speakButton = Button(this).apply {
            text = "اقرأ الحالة"
            textSize = 20f
            minHeight = 68
            setOnClickListener { say(status.text.toString()) }
        }
        root.addView(title, matchWrap())
        root.addView(status, matchWrap())
        root.addView(listenButton, matchWrap())
        root.addView(heardText, matchWrap())
        root.addView(speakButton, matchWrap())
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = 18 }

    private fun checkPermissionAndListen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
        } else {
            startListening()
        }
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            status.text = "خدمة التعرف على الكلام غير متاحة"
            return
        }
        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer ->
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { status.text = "أستمع إليك الآن" }
                    override fun onBeginningOfSpeech() { status.text = "بدأتُ سماع صوتك" }
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { status.text = "انتهى الكلام، جارٍ المعالجة" }
                    override fun onError(error: Int) {
                        listening = false
                        listenButton.text = "ابدأ الاستماع"
                        val reason = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "مشكلة في تسجيل الصوت"
                            SpeechRecognizer.ERROR_CLIENT -> "خدمة التعرف أوقفت الطلب"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "إذن الميكروفون غير ممنوح"
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "تعذر الاتصال بخدمة التعرف. تحقق من الإنترنت."
                            SpeechRecognizer.ERROR_NO_MATCH -> "لم أفهم الكلام. اقترب من الهاتف وحاول مجددًا."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "خدمة التعرف مشغولة. انتظر قليلًا."
                            SpeechRecognizer.ERROR_SERVER -> "خدمة التعرف لا تستجيب حاليًا"
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "لم أسمع كلامًا. اضغط الاستماع ثم تحدث."
                            else -> "حدث خطأ في خدمة التعرف"
                        }
                        status.text = "$reason (رمز $error)"
                        Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val phrase = matches?.firstOrNull().orEmpty()
                        heardText.text = if (phrase.isBlank()) "لم ألتقط كلامًا واضحًا." else "سمعت: $phrase"
                        status.text = "انتهى الاستماع"
                        listening = false
                        listenButton.text = "ابدأ الاستماع"
                        if (phrase.isNotBlank()) handlePhrase(phrase)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            listening = true
            listenButton.text = "إيقاف"
            status.text = "أفتح خدمة التعرف على الكلام… تحدث بعد سماع النغمة."
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            listening = false
            listenButton.text = "ابدأ الاستماع"
            status.text = "حدث خطأ أثناء بدء الاستماع: ${e.localizedMessage ?: "غير معروف"}"
        }
    }

    private fun stopListening() {
        speechRecognizer?.cancel()
        listening = false
        listenButton.text = "ابدأ الاستماع"
        status.text = "تم إيقاف الاستماع"
    }

    private fun handlePhrase(phrase: String) {
        val normalized = phrase.lowercase(Locale.ROOT)
        when {
            normalized.contains("الوقت") || normalized.contains("الساعة") -> {
                val now = java.text.SimpleDateFormat("hh:mm a", Locale.getDefault()).format(java.util.Date())
                say("الوقت الآن $now")
            }
            normalized.contains("التاريخ") || normalized.contains("اليوم") -> {
                val today = java.text.SimpleDateFormat("EEEE، d MMMM yyyy", Locale("ar")).format(java.util.Date())
                say("اليوم $today")
            }
            normalized.contains("البطارية") -> {
                val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = battery?.getIntExtra("level", -1) ?: -1
                say(if (level >= 0) "نسبة البطارية $level بالمئة" else "لم أتمكن من معرفة نسبة البطارية")
            }
            normalized.contains("مرحبا") || normalized.contains("السلام") -> say("أهلًا بك، أنا مساعدي. كيف أساعدك؟")
            else -> say("سمعتك تقول: $phrase. ما زلت في النسخة الأولية، ولم أضف تنفيذ هذا الأمر بعد.")
        }
    }

    private fun say(message: String) {
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "mosaedi_reply")
    }

    override fun onInit(statusCode: Int) {
        if (statusCode == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale("ar"))
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                status.text = "محرك الصوت لا يدعم العربية. يمكنك تثبيت بيانات صوت عربية."
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startListening()
            } else {
                status.text = "يلزم السماح بالميكروفون لاستخدام الاستماع الصوتي."
                Toast.makeText(this, "لم يتم منح إذن الميكروفون", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    companion object { private const val REQUEST_AUDIO = 101 }
}
