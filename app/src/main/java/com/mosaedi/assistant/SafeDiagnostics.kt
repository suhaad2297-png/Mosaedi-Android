package com.mosaedi.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import androidx.core.content.ContextCompat

/**
 * فحص أمان شامل لا ينهار أبدًا (كل فحص محاط بـ try/catch Throwable).
 * يوضّح بالعربية أي حلقة مقطوعة: الميكروفون، الخدمة الخلفية، الخادم،
 * Whisper، اسم المناداة، إتاحة الوصول، TTS، إعفاء البطارية.
 */
object SafeDiagnostics {

    data class Check(
        val id: String,
        val label: String,
        val ok: Boolean,
        val reason: String,
        val fix: String = ""
    )

    data class Report(val checks: List<Check>) {
        val allOk: Boolean get() = checks.all { it.ok }
        val failed: List<Check> get() = checks.filter { !it.ok }

        fun spokenSummary(): String {
            if (allOk) return "كل شيء شغال تمام وجاهز."
            val firstThree = failed.take(3)
            val details = firstThree.joinToString(". ") { c ->
                if (c.fix.isNotBlank()) "${c.label}: ${c.reason}. ${c.fix}"
                else "${c.label}: ${c.reason}"
            }
            val extra = if (failed.size > 3) " وفيه ${failed.size - 3} أشياء أخرى ناقصة." else ""
            return "فيه ${failed.size} مشكلة: $details$extra"
        }

        fun detailText(): String = checks.joinToString("\n\n") { c ->
            val mark = if (c.ok) "✓" else "✗"
            buildString {
                append("$mark ${c.label}: ${c.reason}")
                if (!c.ok && c.fix.isNotBlank()) append("\n   الحل: ${c.fix}")
            }
        }
    }

    /** فحص سريع بدون شبكة (آمن على الخيط الرئيسي، كل خطوة معزولة). */
    fun runLocal(context: Context, prefs: Prefs, ttsReady: Boolean? = null, ttsArabic: Boolean? = null): Report {
        val checks = ArrayList<Check>()
        checks.add(checkMic(context))
        checks.add(checkService(context, prefs))
        checks.add(checkBackendUrl(prefs))
        checks.add(checkWakeName(prefs))
        checks.add(checkWakeEngine(context, prefs))
        checks.add(checkAccessibility(context))
        checks.add(checkBattery(context))
        checks.add(checkNotifications(context))
        checks.add(checkContacts(context))
        checks.add(checkPhone(context))
        checks.add(checkTts(context, ttsReady, ttsArabic))
        return Report(checks)
    }

    /** فحص كامل مع فحص الخادم عبر الإنترنت (يُستدعى من خيط خلفي). */
    fun runWithNetwork(context: Context, prefs: Prefs, ttsReady: Boolean? = null, ttsArabic: Boolean? = null): Report {
        val checks = ArrayList<Check>()
        checks.add(checkMic(context))
        checks.add(checkService(context, prefs))
        val backend = checkServerHealth(context, prefs)
        checks.add(backend.first)
        checks.add(backend.second)
        checks.add(checkWakeName(prefs))
        checks.add(checkWakeEngine(context, prefs))
        checks.add(checkAccessibility(context))
        checks.add(checkBattery(context))
        checks.add(checkNotifications(context))
        checks.add(checkContacts(context))
        checks.add(checkPhone(context))
        checks.add(checkTts(context, ttsReady, ttsArabic))
        return Report(checks)
    }

    /** خطوات الإعداد الصوتي للمستخدم الكفيف بالترتيب. */
    fun spokenOnboardingSteps(context: Context, prefs: Prefs): String {
        val missing = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add("إذن الميكروفون، حتى أسمع أوامرك")
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add("إذن الإشعارات، حتى تشتغل الخدمة بالخلفية")
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            missing.add("إذن جهات الاتصال، حتى ألقى الأسماء")
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            missing.add("إذن الهاتف، حتى أتصل مباشرة")
        }
        if (!ScreenOnService.accessibilityEnabled(context)) {
            missing.add("خدمة إتاحة الوصول، حتى أضغط أزرار واتساب ويوتيوب")
        }
        if (!isBatteryExempt(context)) {
            missing.add("إعفاء البطارية، حتى ما يوقف النظام الاستماع في الخلفية")
        }
        return if (missing.isEmpty()) {
            "كل الأذونات الأساسية مكتملة. تقدر تناديني باسم ${prefs.assistantName} في أي وقت."
        } else {
            "باقي ${missing.size} خطوات إعداد: " +
                missing.mapIndexed { i, s -> "${i + 1}: $s" }.joinToString(". ") +
                ". اضغط على معالج إعداد الخلفية لإكمالها."
        }
    }

    private fun checkMic(context: Context): Check = safe("mic", "الميكروفون") {
        val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        Check(
            "mic", "الميكروفون", ok,
            if (ok) "الإذن ممنوح" else "إذن الميكروفون غير ممنوح",
            "افتح أذونات التطبيق وفعّل الميكروفون."
        )
    }

    private fun checkService(context: Context, prefs: Prefs): Check = safe("service", "الخدمة الخلفية") {
        val alive = try { ScreenOnService.running } catch (_: Throwable) { false }
        when {
            !prefs.autoStart -> Check(
                "service", "الخدمة الخلفية", false,
                "تشغيل الخلفية موقوف",
                "فعّل خدمة الخلفية من الإعدادات."
            )
            !alive -> Check(
                "service", "الخدمة الخلفية", false,
                "الخدمة متوقفة حاليًا",
                "أعد تشغيل التطبيق أو فعّل إعفاء البطارية."
            )
            else -> Check("service", "الخدمة الخلفية", true, "تعمل في الخلفية")
        }
    }

    private fun checkBackendUrl(prefs: Prefs): Check = safe("server", "الخادم") {
        val url = AiClient.normalizeBaseUrl(prefs.backendUrl)
        if (url == null) Check(
            "server", "الخادم", false,
            "رابط الخادم غير مضبوط",
            "تأكد من عنوان الخادم في الإعدادات."
        ) else Check("server", "الخادم", true, "الرابط مضبوط")
    }

    private fun checkServerHealth(context: Context, prefs: Prefs): Pair<Check, Check> {
        val url = try { AiClient.normalizeBaseUrl(prefs.backendUrl) } catch (_: Throwable) { null }
        if (url == null) {
            return Check("server", "الخادم", false, "رابط الخادم غير مضبوط", "تأكد من عنوان الخادم في الإعدادات.") to
                Check("whisper", "تحويل الكلام", false, "غير متاح بدون رابط الخادم", "اضبط رابط الخادم أولًا.")
        }
        val online = try { Net.isOnline(context) } catch (_: Throwable) { false }
        if (!online) {
            return Check("server", "الخادم", false, "ما في إنترنت الحين", "شغّل الواي فاي أو البيانات. الأوامر المحلية تشتغل بدون نت.") to
                Check("whisper", "تحويل الكلام", false, "يحتاج إنترنت", "الأوامر المحلية تشتغل بدون نت.")
        }
        return try {
            val h = AiClient.health(url, prefs.appToken, prefs.deviceId)
            val serverOk = h.ok
            val serverCheck = Check(
                "server", "الخادم", serverOk,
                if (serverOk) "متصل ويستجيب" else "الخادم ما رد",
                "انتظر شوي وجرّب مرة ثانية."
            )
            val sttCheck = when {
                !serverOk -> Check("whisper", "تحويل الكلام", false, "الخادم غير متصل", "تأكد من الإنترنت ثم أعد الفحص.")
                h.aiConfigured == false -> Check("whisper", "تحويل الكلام", false, "الخدمة غير مفعّلة على الخادم", "راجع إعدادات الخادم.")
                else -> Check("whisper", "تحويل الكلام", true, "جاهز عبر الخادم")
            }
            serverCheck to sttCheck
        } catch (t: Throwable) {
            Check("server", "الخادم", false, "تعذّر الاتصال بالخادم", "جرّب مرة ثانية بعد قليل.") to
                Check("whisper", "تحويل الكلام", false, "تعذّر فحص تحويل الكلام", "تأكد من الاتصال بالخادم.")
        }
    }

    private fun checkWakeName(prefs: Prefs): Check = safe("name", "اسم المناداة") {
        val name = prefs.assistantName.trim()
        val ok = name.length >= 2
        Check(
            "name", "اسم المناداة", ok,
            if (ok) "مضبوط على «$name»" else "الاسم قصير أو فارغ",
            "اكتب اسمًا واضحًا من حرفين على الأقل."
        )
    }

    private fun checkWakeEngine(context: Context, prefs: Prefs): Check = safe("wake", "مناداة الاسم") {
        if (!prefs.wakeWordEnabled) {
            return@safe Check(
                "wake", "مناداة الاسم", false,
                "ميزة المناداة موقوفة",
                "فعّل مناداة الاسم من الإعدادات."
            )
        }
        val engine = try { BackgroundAssistant.Diagnostics.engineState } catch (_: Throwable) {
            BackgroundAssistant.Diagnostics.EngineState.STOPPED
        }
        val bundled = try { SherpaWakeEngine.unavailableReason() == null } catch (_: Throwable) { false }
        when {
            (engine == BackgroundAssistant.Diagnostics.EngineState.RUNNING ||
                engine == BackgroundAssistant.Diagnostics.EngineState.SESSION) && bundled ->
                Check("wake", "مناداة الاسم", true, "تعمل بالنموذج المحلي والتحقق السحابي")
            engine == BackgroundAssistant.Diagnostics.EngineState.RUNNING ||
                engine == BackgroundAssistant.Diagnostics.EngineState.SESSION ->
                Check("wake", "مناداة الاسم", true, "تعمل بوضع الكشف السحابي (بدون نموذج محلي مدمج)")
            engine == BackgroundAssistant.Diagnostics.EngineState.ERROR ->
                Check(
                    "wake", "مناداة الاسم", false,
                    BackgroundAssistant.Diagnostics.lastError.ifBlank { "تعذّر تشغيل كاشف المناداة" },
                    "تأكد من إذن الميكروفون ثم أعد التفعيل."
                )
            else ->
                Check(
                    "wake", "مناداة الاسم", false,
                    "كاشف المناداة متوقف أو ينتظر البدء",
                    "تأكد من تشغيل الخدمة الخلفية وإذن الميكروفون."
                )
        }
    }

    private fun checkAccessibility(context: Context): Check = safe("a11y", "إتاحة الوصول") {
        val ok = try { ScreenOnService.accessibilityEnabled(context) } catch (_: Throwable) { false }
        Check(
            "a11y", "إتاحة الوصول", ok,
            if (ok) "مفعّلة" else "غير مفعّلة",
            "فعّل خدمة ${context.getString(R.string.app_name)} من إعدادات إتاحة الوصول."
        )
    }

    private fun checkBattery(context: Context): Check = safe("battery", "إعفاء البطارية") {
        val ok = isBatteryExempt(context)
        Check(
            "battery", "إعفاء البطارية", ok,
            if (ok) "معفى من الإيقاف" else "النظام قد يوقف التطبيق بالخلفية",
            "اسمح للتطبيق بالعمل بلا قيود للبطارية."
        )
    }

    private fun checkNotifications(context: Context): Check = safe("notif", "الإشعارات") {
        val ok = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        Check(
            "notif", "الإشعارات", ok,
            if (ok) "مسموح بها" else "إذن الإشعارات غير ممنوح",
            "اسمح بالإشعارات لتستمر الخدمة بالعمل."
        )
    }

    private fun checkContacts(context: Context): Check = safe("contacts", "جهات الاتصال") {
        val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
        Check(
            "contacts", "جهات الاتصال", ok,
            if (ok) "الإذن ممنوح" else "غير ممنوح",
            "اسمح بقراءة جهات الاتصال للاتصال بالاسم."
        )
    }

    private fun checkPhone(context: Context): Check = safe("phone", "الاتصال الهاتفي") {
        val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        Check(
            "phone", "الاتصال الهاتفي", ok,
            if (ok) "الإذن ممنوح" else "غير ممنوح",
            "اسمح بإجراء المكالمات."
        )
    }

    private fun checkTts(context: Context, ready: Boolean?, arabic: Boolean?): Check = safe("tts", "النطق الصوتي") {
        when {
            ready == false -> Check(
                "tts", "النطق الصوتي", false,
                "محرك النطق غير جاهز",
                "تحقق من إعدادات تحويل النص إلى كلام في الهاتف."
            )
            arabic == false -> Check(
                "tts", "النطق الصوتي", false,
                "الصوت العربي غير مثبّت",
                "نزّل حزمة اللغة العربية في إعدادات النطق."
            )
            else -> {
                val hasEngine = try {
                    val intent = android.content.Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
                    context.packageManager.queryIntentServices(intent, 0).isNotEmpty()
                } catch (_: Throwable) { true }
                Check(
                    "tts", "النطق الصوتي", hasEngine,
                    if (hasEngine) "محرك النطق موجود على الجهاز" else "لا يوجد محرك نطق متاح",
                    "ثبّت محرك Google للنطق الصوتي وحزمة اللغة العربية."
                )
            }
        }
    }

    private fun isBatteryExempt(context: Context): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    } catch (_: Throwable) { false }

    private inline fun safe(id: String, label: String, block: () -> Check): Check = try {
        block()
    } catch (t: Throwable) {
        Check(id, label, false, "تعذّر الفحص (${t.javaClass.simpleName})", "أعد المحاولة.")
    }
}
