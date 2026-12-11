package com.mosaedi.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * يحوّل طلب الذكاء الاصطناعي إلى خطة (prepare) ثم ينفذها بعد تأكيد المستخدم (execute).
 * لا يُنفَّذ اتصال ولا رسالة قبل أن يقول المستخدم «نعم».
 */
class ActionExecutor(private val context: Context) {

    data class Plan(val action: ActionRequest, val contact: ContactResolver.Contact?, val confirmText: String)

    sealed class Prepared {
        data class Ready(val plan: Plan) : Prepared()
        data class Failed(val message: String) : Prepared()
        data class NeedPermission(val permissions: List<String>) : Prepared()
    }

    data class Outcome(val message: String, val leavesApp: Boolean = true)

    /** يعمل على خيط خلفي (يقرأ جهات الاتصال). */
    fun prepare(action: ActionRequest): Prepared {
        if (action.type == TYPE_PLAY_MEDIA) {
            if (action.text.isBlank()) return Prepared.Failed(context.getString(R.string.act_no_media))
            return Prepared.Ready(Plan(action, null, ""))
        }
        if (action.type == TYPE_OPEN_APP) {
            if (action.app.isBlank()) return Prepared.Failed(context.getString(R.string.act_no_app))
            return Prepared.Ready(Plan(action, null, ""))
        }
        if (action.type !in CONTACT_TYPES) return Prepared.Failed(context.getString(R.string.act_unknown))
        if (action.contact.isBlank()) return Prepared.Failed(context.getString(R.string.act_no_contact))
        if ((action.type == TYPE_SMS || action.type == TYPE_WA_MESSAGE) && action.text.isBlank()) {
            return Prepared.Failed(context.getString(R.string.act_no_text))
        }

        val direct = ContactResolver.spokenNumber(action.contact)
        val needed = ArrayList<String>()
        if (direct == null) needed.add(Manifest.permission.READ_CONTACTS)
        if (action.type == TYPE_CALL) needed.add(Manifest.permission.CALL_PHONE)
        if (action.type == TYPE_SMS) needed.add(Manifest.permission.SEND_SMS)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) return Prepared.NeedPermission(missing)

        var maybe = false
        val contact: ContactResolver.Contact = if (direct != null) {
            ContactResolver.Contact(-1L, direct, direct)
        } else {
            when (val r = ContactResolver.find(context, action.contact)) {
                is ContactResolver.Result.Found -> r.contact
                is ContactResolver.Result.Maybe -> { maybe = true; r.contact }
                is ContactResolver.Result.Ambiguous ->
                    return Prepared.Failed(context.getString(R.string.act_ambiguous, r.names.joinToString("، ")))
                ContactResolver.Result.NotFound ->
                    return Prepared.Failed(context.getString(R.string.act_not_found, action.contact))
            }
        }

        DebugLog.add(context, "contact", "قيل='${action.contact}' ← '${contact.name}' maybe=$maybe type=${action.type}")
        val confirm = if (maybe) context.getString(R.string.confirm_maybe, action.contact, contact.name) else when (action.type) {
            TYPE_CALL -> context.getString(R.string.confirm_call, contact.name)
            TYPE_SMS -> context.getString(R.string.confirm_sms, contact.name, action.text)
            TYPE_WA_MESSAGE -> context.getString(R.string.confirm_wa_message, contact.name, action.text)
            else -> context.getString(R.string.confirm_wa_call, contact.name)
        }
        return Prepared.Ready(Plan(action, contact, confirm))
    }

    /** يعمل على الخيط الرئيسي (يفتح شاشات). */
    fun execute(plan: Plan): Outcome = try {
        when (plan.action.type) {
            TYPE_OPEN_APP -> openApp(plan.action.app)
            TYPE_PLAY_MEDIA -> playMedia(plan.action.text)
            TYPE_CALL -> call(plan.contact!!)
            TYPE_SMS -> sms(plan.contact!!, plan.action.text)
            TYPE_WA_MESSAGE -> whatsappMessage(plan.contact!!, plan.action.text)
            TYPE_WA_CALL -> whatsappCall(plan.contact!!)
            else -> Outcome(context.getString(R.string.act_unknown), false)
        }
    } catch (e: SecurityException) {
        Outcome(context.getString(R.string.act_permission_denied), false)
    } catch (e: Exception) {
        Outcome(context.getString(R.string.act_failed), false)
    }

    // ───────────── التنفيذ ─────────────

    private fun call(c: ContactResolver.Contact): Outcome {
        start(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(c.number))))
        return Outcome(context.getString(R.string.act_calling, c.name))
    }

    private fun sms(c: ContactResolver.Contact, text: String): Outcome {
        return try {
            val manager: SmsManager? = if (Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION") SmsManager.getDefault()
            }
            if (manager == null) throw IllegalStateException("no sms manager")
            val parts = manager.divideMessage(text)
            manager.sendMultipartTextMessage(c.number, null, parts, null, null)
            Outcome(context.getString(R.string.act_sms_sent, c.name), leavesApp = false)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            // احتياطي: افتح تطبيق الرسائل والنص جاهز
            val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(c.number))).putExtra("sms_body", text)
            start(i)
            Outcome(context.getString(R.string.act_sms_manual, c.name))
        }
    }

    private fun whatsappPackage(): String? {
        val pm = context.packageManager
        return listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull {
            try { pm.getPackageInfo(it, 0); true } catch (e: PackageManager.NameNotFoundException) { false }
        }
    }

    private fun whatsappChatIntent(pkg: String, c: ContactResolver.Contact, text: String?): Intent? {
        val e164 = toE164(c.number) ?: return null
        val digits = e164.filter { it.isDigit() }
        val url = "https://wa.me/$digits" + if (text.isNullOrBlank()) "" else "?text=" + Uri.encode(text)
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg)
    }

    private fun whatsappMessage(c: ContactResolver.Contact, text: String): Outcome {
        val pkg = whatsappPackage() ?: return Outcome(context.getString(R.string.act_wa_missing), false)
        val intent = whatsappChatIntent(pkg, c, text)
            ?: return Outcome(context.getString(R.string.act_bad_number, c.name), false)
        val auto = MosaediAccessibilityService.isEnabled(context)
        if (auto) MosaediAccessibilityService.expect(MosaediAccessibilityService.Task.SEND)
        start(intent)
        return Outcome(
            if (auto) context.getString(R.string.act_wa_sending, c.name)
            else context.getString(R.string.act_wa_manual, c.name)
        )
    }

    private fun whatsappCall(c: ContactResolver.Contact): Outcome {
        val pkg = whatsappPackage() ?: return Outcome(context.getString(R.string.act_wa_missing), false)
        // الطريقة الموثوقة: صف بيانات واتساب في جهة الاتصال (يبدأ المكالمة مباشرة)
        val data = ContactResolver.findWhatsAppCallData(context, c.id)
        if (data != null) {
            start(Intent(Intent.ACTION_VIEW).setDataAndType(data, ContactResolver.WHATSAPP_CALL_MIME).setPackage(pkg))
            return Outcome(context.getString(R.string.act_wa_calling, c.name))
        }
        // احتياطي: افتح المحادثة وحاول الضغط على زر الاتصال (يتطلب خدمة الوصول)
        val intent = whatsappChatIntent(pkg, c, null)
            ?: return Outcome(context.getString(R.string.act_bad_number, c.name), false)
        val auto = MosaediAccessibilityService.isEnabled(context)
        if (auto) MosaediAccessibilityService.expect(MosaediAccessibilityService.Task.CALL)
        start(intent)
        return Outcome(
            if (auto) context.getString(R.string.act_wa_calling, c.name)
            else context.getString(R.string.act_wa_call_manual, c.name)
        )
    }

    /** يشغّل أغنية/مقطعًا: تطبيق الموسيقى الافتراضي أولًا، ثم نتائج يوتيوب (تطبيق أو متصفح). */
    private fun playMedia(query: String): Outcome {
        val q = query.trim()
        armAutoPlay()
        // 1) تشغيل مباشر عبر تطبيق موسيقى يدعم البحث الصوتي
        try {
            val play = Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                .putExtra(android.app.SearchManager.QUERY, q)
                .putExtra(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            start(play)
            return Outcome(context.getString(R.string.act_playing, q))
        } catch (e: android.content.ActivityNotFoundException) {
            // ننتقل إلى يوتيوب
        }
        // 2) نتائج بحث يوتيوب في تطبيق يوتيوب إن وُجد، وإلا في المتصفح
        val url = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))
        try {
            start(Intent(Intent.ACTION_VIEW, url).setPackage("com.google.android.youtube"))
        } catch (e: android.content.ActivityNotFoundException) {
            start(Intent(Intent.ACTION_VIEW, url))
        }
        return Outcome(context.getString(R.string.act_youtube_results, q))
    }

    /** بعد فتح يوتيوب تضغط خدمة الوصول على أول نتيجة ليبدأ التشغيل فعلًا. */
    private fun armAutoPlay() {
        if (MosaediAccessibilityService.isEnabled(context)) MosaediAccessibilityService.expect(MosaediAccessibilityService.Task.PLAY, 30_000L)
    }

    private fun openApp(name: String): Outcome {
        val intent = findAppIntent(name) ?: return Outcome(context.getString(R.string.act_app_not_found, name), false)
        start(intent)
        return Outcome(context.getString(R.string.act_app_opened, name))
    }

    private fun findAppIntent(name: String): Intent? {
        val n = LocalCommands.normalize(name)
        if (n.isEmpty()) return null
        val pm = context.packageManager
        val aliasPkg = ALIASES.entries.firstOrNull { (key, _) -> n.contains(LocalCommands.normalize(key)) }?.value
        if (aliasPkg != null) pm.getLaunchIntentForPackage(aliasPkg)?.let { return it }

        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
        val match = apps.firstOrNull { ri ->
            val label = LocalCommands.normalize(ri.loadLabel(pm).toString())
            label.length >= 3 && (label.contains(n) || n.contains(label))
        } ?: return null
        return pm.getLaunchIntentForPackage(match.activityInfo.packageName)
    }

    // ───────────── مساعدات ─────────────

    private fun start(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private fun toE164(number: String): String? {
        val cleaned = number.trim()
        val e = PhoneNumberUtils.formatNumberToE164(cleaned, defaultCountryIso())
        if (e != null) return e
        val digits = cleaned.filter { it.isDigit() }
        return if (cleaned.startsWith("+") && digits.length >= 8) "+$digits" else null
    }

    private fun defaultCountryIso(): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val iso = tm?.simCountryIso?.takeIf { it.isNotBlank() }
            ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
            ?: Locale.getDefault().country.takeIf { it.isNotBlank() }
            ?: "SA"
        return iso.uppercase(Locale.ROOT)
    }

    companion object {
        const val TYPE_CALL = "call"
        const val TYPE_SMS = "sms"
        const val TYPE_WA_MESSAGE = "whatsapp_message"
        const val TYPE_WA_CALL = "whatsapp_call"
        const val TYPE_OPEN_APP = "open_app"
        const val TYPE_PLAY_MEDIA = "play_media"
        private val CONTACT_TYPES = setOf(TYPE_CALL, TYPE_SMS, TYPE_WA_MESSAGE, TYPE_WA_CALL)

        private val ALIASES = linkedMapOf(
            "واتساب" to "com.whatsapp",
            "واتس" to "com.whatsapp",
            "whatsapp" to "com.whatsapp",
            "ايمو" to "com.imo.android.imoim",
            "imo" to "com.imo.android.imoim",
            "تيليجرام" to "org.telegram.messenger",
            "تلقرام" to "org.telegram.messenger",
            "telegram" to "org.telegram.messenger",
            "سناب" to "com.snapchat.android",
            "يوتيوب" to "com.google.android.youtube",
            "youtube" to "com.google.android.youtube",
            "كروم" to "com.android.chrome"
        )
    }
}
