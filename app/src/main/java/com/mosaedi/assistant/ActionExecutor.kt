package com.mosaedi.assistant

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * يحوّل طلبًا إلى خطة (prepare) ثم ينفذها بعد تأكيد المستخدم (execute).
 * لا يُنفَّذ اتصال ولا رسالة قبل أن يقول المستخدم «نعم».
 *
 * WhatsApp/imo/BOTIM إجراءات صريحة لكل تطبيق: فتحًا واتصالًا وإرسالًا.
 * عند غياب التطبيق أو فشل خطوة لا يُحوَّل الطلب إلى تطبيق آخر أبدًا،
 * وتكون النتيجة المنطوقة صريحة بما حدث وما لم يحدث.
 */
class ActionExecutor(private val context: Context, private val aliasStore: ContactAliasStore? = null) {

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
        if (action.type.endsWith("_open_chat") && action.app.isBlank()) {
            return Prepared.Failed("ما عرفت التطبيق. قول واتس ولا بوتيم ولا إيمو.")
        }
        if ((action.type == TYPE_SMS || action.type.endsWith("_message")) && action.text.isBlank()) {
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
            when (val r = ContactResolver.findDetailed(context, action.contact, aliasStore).let { detailed ->
                when (detailed) {
                    is ContactResolver.Resolution.Unique -> ContactResolver.Result.Found(
                        ContactResolver.Contact(detailed.contact.id, detailed.contact.displayName,
                            detailed.contact.numbers.firstOrNull()?.number.orEmpty()))
                    is ContactResolver.Resolution.Maybe -> ContactResolver.Result.Maybe(
                        ContactResolver.Contact(detailed.candidate.contact.id, detailed.candidate.contact.displayName,
                            detailed.candidate.contact.numbers.firstOrNull()?.number.orEmpty()))
                    is ContactResolver.Resolution.MultipleNumbers -> ContactResolver.Result.Ambiguous(
                        detailed.contact.numbers.map { "${detailed.contact.displayName} – آخره ${it.lastDigits}" })
                    is ContactResolver.Resolution.Ambiguous -> ContactResolver.Result.Ambiguous(
                        detailed.candidates.map { it.contact.displayName })
                    ContactResolver.Resolution.NotFound -> ContactResolver.Result.NotFound
                }
            }) {
                is ContactResolver.Result.Found -> r.contact
                is ContactResolver.Result.Maybe -> { maybe = true; r.contact }
                is ContactResolver.Result.Ambiguous ->
                    return Prepared.Failed(context.getString(R.string.act_ambiguous, r.names.joinToString("، ")))
                ContactResolver.Result.NotFound ->
                    return Prepared.Failed(context.getString(R.string.act_not_found, action.contact))
            }
        }

        DebugLog.add(context, "contact", "نوع=${action.type} maybe=$maybe")
        val app = messengerAppFor(action.type)
        val spokenWho = if (direct != null) "الرقم ${Confirmation.spokenDigits(contact.name)}" else contact.name
        val confirm = if (maybe) {
            context.getString(R.string.confirm_maybe, action.contact, spokenWho)
        } else when (action.type) {
            TYPE_CALL -> context.getString(R.string.confirm_call, spokenWho)
            TYPE_SMS -> context.getString(R.string.confirm_sms, spokenWho, action.text)
            TYPE_WA_MESSAGE -> context.getString(R.string.confirm_wa_message, spokenWho, action.text)
            TYPE_WA_CALL -> context.getString(R.string.confirm_wa_call, spokenWho)
            TYPE_WA_OPEN_CHAT, TYPE_IMO_OPEN_CHAT, TYPE_BOTIM_OPEN_CHAT ->
                "أفتح محادثة $spokenWho عبر ${app?.displayName}؟ قل أيوه أو لا."
            TYPE_WA_VIDEO_CALL, TYPE_IMO_VIDEO_CALL, TYPE_BOTIM_VIDEO_CALL ->
                "أتصل بـ $spokenWho فيديو عبر ${app?.displayName}؟ قل أيوه أو لا."
            else -> if (action.type.endsWith("_message")) {
                "أرسل لـ $spokenWho عبر ${app?.displayName}: «${action.text}»؟ قل أيوه أو لا."
            } else {
                "أتصل بـ $spokenWho عبر ${app?.displayName}؟ قل أيوه أو لا."
            }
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
            TYPE_WA_MESSAGE -> messengerMessage(MessengerApp.WHATSAPP, plan.contact!!, plan.action.text)
            TYPE_WA_CALL -> messengerCall(MessengerApp.WHATSAPP, plan.contact!!, video = false)
            TYPE_WA_VIDEO_CALL -> messengerCall(MessengerApp.WHATSAPP, plan.contact!!, video = true)
            TYPE_IMO_MESSAGE -> messengerMessage(MessengerApp.IMO, plan.contact!!, plan.action.text)
            TYPE_IMO_CALL -> messengerCall(MessengerApp.IMO, plan.contact!!, video = false)
            TYPE_IMO_VIDEO_CALL -> messengerCall(MessengerApp.IMO, plan.contact!!, video = true)
            TYPE_BOTIM_MESSAGE -> messengerMessage(MessengerApp.BOTIM, plan.contact!!, plan.action.text)
            TYPE_BOTIM_CALL -> messengerCall(MessengerApp.BOTIM, plan.contact!!, video = false)
            TYPE_BOTIM_VIDEO_CALL -> messengerCall(MessengerApp.BOTIM, plan.contact!!, video = true)
            TYPE_WA_OPEN_CHAT -> messengerOpenChat(MessengerApp.WHATSAPP, plan.contact!!)
            TYPE_IMO_OPEN_CHAT -> messengerOpenChat(MessengerApp.IMO, plan.contact!!)
            TYPE_BOTIM_OPEN_CHAT -> messengerOpenChat(MessengerApp.BOTIM, plan.contact!!)
            else -> Outcome(context.getString(R.string.act_unknown), false)
        }
    } catch (e: SecurityException) {
        Outcome(context.getString(R.string.act_permission_denied), false)
    } catch (e: Exception) {
        Outcome(context.getString(R.string.act_failed), false)
    }

    // ───────────── هاتف وSMS ─────────────

    private fun call(c: ContactResolver.Contact): Outcome {
        start(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(c.number))))
        return Outcome(context.getString(R.string.act_calling, c.name))
    }

    /**
     * إرسال SMS مع نتيجة فعلية من النظام (sentIntent)، لا ادعاء نجاح فوري.
     * النتيجة تصل عبر [smsResultListener] وبث داخلي [ACTION_SMS_RESULT]
     * لينطقها MainActivity؛ success=null يعني لم تصل نتيجة خلال المهلة.
     */
    private fun sms(c: ContactResolver.Contact, text: String): Outcome {
        return try {
            val manager: SmsManager? = if (Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION") SmsManager.getDefault()
            }
            if (manager == null) throw IllegalStateException("no sms manager")
            val parts = manager.divideMessage(text)
            val sentIntents = registerSmsResult(c, parts.size)
            manager.sendMultipartTextMessage(c.number, null, parts, sentIntents, null)
            Outcome("أرسل الرسالة النصية إلى ${c.name} الآن، وسأخبرك إن تم إرسالها.", leavesApp = false)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(c.number)))
                .putExtra("sms_body", text)
            start(i)
            Outcome(
                "تعذر الإرسال التلقائي، ففتحت تطبيق الرسائل والنص جاهز لـ ${c.name}. لم تُرسل الرسالة بعد، اضغط إرسال."
            )
        }
    }

    private fun registerSmsResult(c: ContactResolver.Contact, partCount: Int): ArrayList<PendingIntent> {
        val appContext = context.applicationContext
        val action = ACTION_SMS_SENT_PREFIX + SystemClock.elapsedRealtime()
        val remaining = AtomicInteger(partCount)
        val anyFailure = AtomicInteger(0)
        val handler = Handler(Looper.getMainLooper())
        lateinit var receiver: BroadcastReceiver
        val finished = AtomicBoolean(false)
        fun finish(success: Boolean?) {
            if (!finished.compareAndSet(false, true)) return
            try { appContext.unregisterReceiver(receiver) } catch (e: Exception) { /* تجاهل */ }
            smsResultListener?.invoke(success, c.name)
            appContext.sendBroadcast(
                Intent(ACTION_SMS_RESULT)
                    .setPackage(appContext.packageName)
                    .putExtra(EXTRA_SMS_CONTACT, c.name)
                    .putExtra(EXTRA_SMS_HAS_RESULT, success != null)
                    .putExtra(EXTRA_SMS_SUCCESS, success == true)
            )
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (resultCode != Activity.RESULT_OK) anyFailure.incrementAndGet()
                if (remaining.decrementAndGet() <= 0) {
                    handler.removeCallbacksAndMessages(null)
                    finish(anyFailure.get() == 0)
                }
            }
        }
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
        handler.postDelayed({ finish(null) }, 60_000L)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        return ArrayList((0 until partCount).map { i ->
            PendingIntent.getBroadcast(
                appContext,
                (SystemClock.elapsedRealtime() % Int.MAX_VALUE).toInt() + i,
                Intent(action).setPackage(appContext.packageName),
                flags
            )
        })
    }

    // ───────────── WhatsApp / imo / BOTIM ─────────────

    private fun installedPackage(app: MessengerApp): String? {
        val pm = context.packageManager
        return app.packages.firstOrNull {
            try { pm.getPackageInfo(it, 0); true }
            catch (e: PackageManager.NameNotFoundException) { false }
        }
    }

    private fun missingOutcome(app: MessengerApp): Outcome = Outcome(
        "${app.displayName} غير مثبّت على هذا الجهاز، ولن أستخدم تطبيقًا آخر بدلًا منه.",
        leavesApp = false
    )

    private fun whatsappChatIntent(pkg: String, c: ContactResolver.Contact, text: String?): Intent? {
        val e164 = toE164(c.number) ?: return null
        val digits = e164.filter { it.isDigit() }
        val url = "https://wa.me/$digits" + if (text.isNullOrBlank()) "" else "?text=" + Uri.encode(text)
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg)
    }

    private fun messengerMessage(app: MessengerApp, c: ContactResolver.Contact, text: String): Outcome {
        val pkg = installedPackage(app) ?: return missingOutcome(app)
        val auto = MosaediAccessibilityService.isEnabled(context)
        val launch: Intent = if (app == MessengerApp.WHATSAPP) {
            whatsappChatIntent(pkg, c, text)
                ?: return Outcome(context.getString(R.string.act_bad_number, c.name), false)
        } else {
            // لا رابط عميق موثوق لمحادثة imo/BOTIM برقم؛ نفتح التطبيق نفسه
            // وتتولى خدمة الوصول البحث عن المحادثة والتحقق منها قبل الإرسال
            context.packageManager.getLaunchIntentForPackage(pkg)
                ?: return Outcome("تعذر فتح ${app.displayName}. لم تُرسل الرسالة.", false)
        }
        if (auto) {
            MosaediAccessibilityService.expect(
                A11yTaskSpec(
                    kind = A11yTaskKind.SEND_MESSAGE,
                    app = app,
                    expectedNames = listOf(c.name) + ContactResolver.transliterationVariants(c.name),
                    expectedNumber = c.number,
                    expectedText = text,
                    timeoutMs = 15_000L
                )
            )
        }
        start(launch)
        return Outcome(
            if (auto) {
                "فتحت ${app.displayName} وسأتحقق من محادثة ${c.name} ونص الرسالة قبل الإرسال."
            } else {
                "فتحت ${app.displayName} فقط. بدون خدمة الوصول لا أستطيع إرسال الرسالة تلقائيًا، ولم تُرسل بعد."
            }
        )
    }

    private fun messengerCall(app: MessengerApp, c: ContactResolver.Contact, video: Boolean = false): Outcome {
        val pkg = installedPackage(app) ?: return missingOutcome(app)
        val auto = MosaediAccessibilityService.isEnabled(context)
        val callLabel = if (video) "مكالمة فيديو" else "المكالمة الصوتية"
        if (app == MessengerApp.WHATSAPP && !auto) {
            // بلا خدمة وصول: صف بيانات واتساب قد يبدأ المكالمة في بعض الأجهزة
            // وقد يفتح المحادثة فقط في أخرى، فلا ندّعي أن الاتصال بدأ
            val mime = if (video) ContactResolver.WHATSAPP_VIDEO_CALL_MIME else ContactResolver.WHATSAPP_CALL_MIME
            val data = if (video) ContactResolver.findWhatsAppVideoCallData(context, c.id)
                else ContactResolver.findWhatsAppCallData(context, c.id)
            if (data != null) {
                start(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(data, mime)
                        .setPackage(pkg)
                )
                return Outcome(
                    "فتحت واتساب ل$callLabel مع ${c.name}، لكن بدون خدمة الوصول ما أقدر أتأكد إن المكالمة بدأت."
                )
            }
            val intent = whatsappChatIntent(pkg, c, null)
                ?: return Outcome(context.getString(R.string.act_bad_number, c.name), false)
            start(intent)
            return Outcome(context.getString(R.string.act_wa_call_manual, c.name))
        }
        val launch: Intent = if (app == MessengerApp.WHATSAPP) {
            // المسار الأساسي: محادثة الشخص برقمه، ثم زر المكالمة الصوتية/الفيديو داخلها
            // عبر خدمة الوصول بعد التحقق من عنوان المحادثة (لا فتح التطبيق فقط)
            whatsappChatIntent(pkg, c, null)
                ?: return Outcome(context.getString(R.string.act_bad_number, c.name), false)
        } else {
            context.packageManager.getLaunchIntentForPackage(pkg)
                ?: return Outcome("تعذر فتح ${app.displayName}. لم أتصل بأحد.", false)
        }
        if (auto) {
            MosaediAccessibilityService.expect(
                A11yTaskSpec(
                    kind = if (video) A11yTaskKind.VIDEO_CALL else A11yTaskKind.VOICE_CALL,
                    app = app,
                    expectedNames = listOf(c.name) + ContactResolver.transliterationVariants(c.name),
                    expectedNumber = c.number,
                    timeoutMs = 15_000L
                )
            )
        }
        start(launch)
        return Outcome(
            if (auto) {
                "فتحت ${app.displayName} وراح أتصل بـ ${c.name} $callLabel."
            } else {
                "فتحت ${app.displayName} فقط. بدون خدمة الوصول ما أقدر أتصل بـ ${c.name} تلقائيًا."
            }
        )
    }

    /** بحث وفتح محادثة فقط؛ خدمة الوصول تتحقق من العنوان قبل إعلان الفتح. */
    private fun messengerOpenChat(app: MessengerApp, c: ContactResolver.Contact): Outcome {
        val pkg = installedPackage(app) ?: return missingOutcome(app)
        val auto = MosaediAccessibilityService.isEnabled(context)
        val launch: Intent = if (app == MessengerApp.WHATSAPP) {
            whatsappChatIntent(pkg, c, null)
                ?: return Outcome(context.getString(R.string.act_bad_number, c.name), false)
        } else {
            context.packageManager.getLaunchIntentForPackage(pkg)
                ?: return Outcome("تعذر فتح ${app.displayName}. لم أفتح محادثة أحد.", false)
        }
        if (auto) {
            MosaediAccessibilityService.expect(
                A11yTaskSpec(
                    kind = A11yTaskKind.OPEN_CHAT,
                    app = app,
                    expectedNames = listOf(c.name) + ContactResolver.transliterationVariants(c.name),
                    expectedNumber = c.number,
                    timeoutMs = 15_000L
                )
            )
        }
        start(launch)
        return Outcome(
            if (auto) "أبحث عن محادثة ${c.name} في ${app.displayName} وأتحقق من عنوانها قبل إعلان فتحها."
            else "فتحت ${app.displayName} فقط. بدون خدمة الوصول لا أستطيع التأكد أن محادثة ${c.name} هي المفتوحة."
        )
    }

    // ───────────── YouTube وفتح التطبيقات ─────────────

    /**
     * بحث YouTube ثم اختيار نتيجة مطابقة للعنوان عبر خدمة الوصول.
     * لا تشغيل عبر تطبيق موسيقى آخر ولا نقر أول نتيجة.
     */
    private fun playMedia(query: String): Outcome {
        // تصحيح أخطاء تعرف متوقعة حتى لو جاء الطلب من الذكاء الاصطناعي
        val q = CommandParser.correctMediaQuery(query.trim())
        val url = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))
        val youtubeInstalled = try {
            context.packageManager.getPackageInfo(YOUTUBE_PACKAGE, 0); true
        } catch (e: PackageManager.NameNotFoundException) { false }
        if (!youtubeInstalled) {
            start(Intent(Intent.ACTION_VIEW, url))
            return Outcome("يوتيوب غير مثبّت، ففتحت نتائج البحث في المتصفح. لن يبدأ التشغيل تلقائيًا.")
        }
        val auto = MosaediAccessibilityService.isEnabled(context)
        if (auto) {
            MosaediAccessibilityService.expect(
                A11yTaskSpec(
                    kind = A11yTaskKind.PLAY_YOUTUBE,
                    query = q,
                    timeoutMs = 45_000L
                )
            )
        }
        // CLEAR_TASK: مهمة يوتيوب جديدة نظيفة؛ لا تبقى صفحة المقطع السابق فتُنقر وتعاد
        start(
            Intent(Intent.ACTION_VIEW, url).setPackage(YOUTUBE_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        return Outcome(
            if (auto) "أبحث في يوتيوب عن $q وسأختار نتيجة مطابقة للعنوان، لا أول نتيجة."
            else "فتحت نتائج $q في يوتيوب. بدون خدمة الوصول لن أختار مقطعًا تلقائيًا."
        )
    }

    private fun openApp(name: String): Outcome {
        val n = LocalCommands.normalize(name)
        val alias = ALIASES.entries.firstOrNull { (key, _) -> n.contains(LocalCommands.normalize(key)) }
        if (alias != null) {
            // تطبيق معروف بالاسم: إن غاب نفشل صراحة ولا نفتح تطبيقًا مشابهًا
            val launch = context.packageManager.getLaunchIntentForPackage(alias.value)
                ?: return Outcome("تطبيق $name غير مثبّت على هذا الجهاز، ولن أفتح تطبيقًا آخر بدلًا منه.", false)
            start(launch)
            return Outcome("فتحت $name.")
        }
        val intent = findAppIntent(name)
            ?: return Outcome(context.getString(R.string.act_app_not_found, name), false)
        start(intent)
        return Outcome(context.getString(R.string.act_app_opened, name))
    }

    private fun findAppIntent(name: String): Intent? {
        val n = LocalCommands.normalize(name)
        if (n.isEmpty()) return null
        val pm = context.packageManager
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
        const val TYPE_WA_VIDEO_CALL = "whatsapp_video_call"
        const val TYPE_IMO_MESSAGE = "imo_message"
        const val TYPE_IMO_CALL = "imo_call"
        const val TYPE_IMO_VIDEO_CALL = "imo_video_call"
        const val TYPE_BOTIM_MESSAGE = "botim_message"
        const val TYPE_BOTIM_CALL = "botim_call"
        const val TYPE_BOTIM_VIDEO_CALL = "botim_video_call"
        const val TYPE_WA_OPEN_CHAT = "whatsapp_open_chat"
        const val TYPE_IMO_OPEN_CHAT = "imo_open_chat"
        const val TYPE_BOTIM_OPEN_CHAT = "botim_open_chat"
        const val TYPE_OPEN_APP = "open_app"
        const val TYPE_PLAY_MEDIA = "play_media"
        const val YOUTUBE_PACKAGE = "com.google.android.youtube"

        const val ACTION_SMS_RESULT = "com.mosaedi.assistant.action.SMS_RESULT"
        const val EXTRA_SMS_CONTACT = "sms_contact"
        const val EXTRA_SMS_HAS_RESULT = "sms_has_result"
        const val EXTRA_SMS_SUCCESS = "sms_success"
        private const val ACTION_SMS_SENT_PREFIX = "com.mosaedi.assistant.action.SMS_SENT_"

        /**
         * نتيجة SMS الفعلية: true أُرسلت، false فشلت، null لا نتيجة خلال 60 ثانية.
         * على MainActivity تعيينه (أو الاستماع لبث [ACTION_SMS_RESULT]) لنطق النتيجة.
         */
        @Volatile var smsResultListener: ((success: Boolean?, contactName: String) -> Unit)? = null

        private val CONTACT_TYPES = setOf(
            TYPE_CALL, TYPE_SMS, TYPE_WA_MESSAGE, TYPE_WA_CALL, TYPE_WA_VIDEO_CALL,
            TYPE_IMO_MESSAGE, TYPE_IMO_CALL, TYPE_IMO_VIDEO_CALL,
            TYPE_BOTIM_MESSAGE, TYPE_BOTIM_CALL, TYPE_BOTIM_VIDEO_CALL,
            TYPE_WA_OPEN_CHAT, TYPE_IMO_OPEN_CHAT, TYPE_BOTIM_OPEN_CHAT
        )

        fun messengerAppFor(type: String): MessengerApp? = when (type) {
            TYPE_WA_MESSAGE, TYPE_WA_CALL, TYPE_WA_VIDEO_CALL, TYPE_WA_OPEN_CHAT -> MessengerApp.WHATSAPP
            TYPE_IMO_MESSAGE, TYPE_IMO_CALL, TYPE_IMO_VIDEO_CALL, TYPE_IMO_OPEN_CHAT -> MessengerApp.IMO
            TYPE_BOTIM_MESSAGE, TYPE_BOTIM_CALL, TYPE_BOTIM_VIDEO_CALL, TYPE_BOTIM_OPEN_CHAT -> MessengerApp.BOTIM
            else -> null
        }

        // أسماء معروفة بحزمها؛ BOTIM im.thebot.messenger غير مؤكدة من جهاز حقيقي بعد
        private val ALIASES = linkedMapOf(
            "واتساب بزنس" to "com.whatsapp.w4b",
            "واتساب اعمال" to "com.whatsapp.w4b",
            "واتساب أعمال" to "com.whatsapp.w4b",
            "whatsapp business" to "com.whatsapp.w4b",
            "wa business" to "com.whatsapp.w4b",
            "واتساب" to "com.whatsapp",
            "الواتساب" to "com.whatsapp",
            "واتس" to "com.whatsapp",
            "whatsapp" to "com.whatsapp",
            "ايمو" to "com.imo.android.imoim",
            "الإيمو" to "com.imo.android.imoim",
            "الايمو" to "com.imo.android.imoim",
            "imo" to "com.imo.android.imoim",
            "بوتيم" to "im.thebot.messenger",
            "البوتيم" to "im.thebot.messenger",
            "botim" to "im.thebot.messenger",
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
