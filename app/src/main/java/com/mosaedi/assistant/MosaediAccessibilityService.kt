package com.mosaedi.assistant

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.Locale

/**
 * خدمة وصول تعطي المساعد قدرة التحكم بالجهاز لمستخدم كفيف، بطلب صريح مؤكَّد منه فقط:
 *  1) محوّلات WhatsApp/imo/BOTIM: بحث عن المحادثة، تحقق من عنوانها (عربي أو لاتيني)
 *     ومن نص حقل الكتابة قبل نقر «إرسال»، ونقر زر المكالمة الصوتية داخل المحادثة
 *     لا مجرد فتح التطبيق. أي فشل يُعلَن صوتيًا بسبب واضح ولا يُنفَّذ شيء بصمت.
 *  2) YouTube: اختيار نتيجة مطابقة لعنوان الطلب (لا أول نتيجة)، تجنّب الإعلانات
 *     الموسومة، نقر «تخطي الإعلان» عند ظهوره، والتحقق من العنوان بعد الفتح.
 *  3) أوامر جهاز: رجوع، رئيسية، أخيرة، فتح ستارة الإشعارات (دون قراءتها كمصدر
 *     إشعارات؛ المصدر هو MosaediNotificationListenerService)، قراءة شاشة، نقر، كتابة، تمرير.
 *  4) أمان: حظر حزم البنوك/المحافظ/المصادقة، رفض حقول كلمة المرور وشاشات OTP،
 *     ورفض النقرات الخطرة (دفع/تحويل/حذف حساب/موافق) دون تأكيد إضافي عبر
 *     [dangerousActionConfirmer] الذي يربطه MainActivity.
 * لا يُرسَل أي محتوى شاشة إلى خادم، ولا يُسجَّل في سجل التشخيص.
 */

/** تطبيق مراسلة مدعوم صراحة. لا تحويل لتطبيق آخر عند غيابه أو فشله. */
enum class MessengerApp(val displayName: String, val packages: Set<String>) {
    WHATSAPP("واتساب", setOf("com.whatsapp", "com.whatsapp.w4b")),
    // imo الأساسي com.imo.android.imoim (موجود أصلًا في الكود/Manifest) ونسخة Lite إن وُجدت.
    IMO("إيمو", setOf("com.imo.android.imoim", "com.imo.android.imoimlite")),
    // BOTIM: الحزمة المعروفة im.thebot.messenger — غير مؤكدة من هذا الجهاز؛
    // إن اختلفت على جهاز المستخدم سيفشل الفتح صراحة ولن يُفتح تطبيق آخر بدلًا منه.
    BOTIM("بوتيم", setOf("im.thebot.messenger"))
}

enum class A11yTaskKind { SEND_MESSAGE, VOICE_CALL, VIDEO_CALL, PLAY_YOUTUBE, OPEN_CHAT }

/**
 * مهمة واحدة مؤكَّدة من المستخدم تنفذها خدمة الوصول داخل تطبيق آخر.
 * [expectedNames] أسماء مقبولة لعنوان المحادثة (اسم جهة الاتصال كما هو محفوظ،
 * عربيًا كان أو لاتينيًا)، و[expectedNumber] رقم بديل إن ظهر العنوان رقمًا.
 */
data class A11yTaskSpec(
    val kind: A11yTaskKind,
    val app: MessengerApp? = null,
    val expectedNames: List<String> = emptyList(),
    val expectedNumber: String = "",
    val expectedText: String = "",
    val query: String = "",
    val timeoutMs: Long = 15_000L
)

/** قواعد أمان نقية قابلة للاختبار: حزم محظورة، مؤشرات OTP، نقرات خطرة. */
object A11ySafety {

    private val BLOCKED_EXACT = setOf(
        "com.google.android.apps.walletnfcrel", // Google Wallet
        "com.samsung.android.spay", // Samsung Pay
        "com.google.android.apps.authenticator2", // Google Authenticator
        "com.azure.authenticator",
        "com.authy.authy",
        "com.lastpass.lpandroid",
        "com.onepassword.android",
        "com.dashlane"
    )

    // كلمات في اسم الحزمة تدل على بنك/محفظة/مصادقة. قائمة غير شاملة بطبيعتها؛
    // الحماية الأساسية أننا لا ننفذ إلا مهام مؤكدة داخل تطبيقات معروفة،
    // وأن أوامر الجهاز العامة تُرفض في أي حزمة تبدو مالية.
    private val BLOCKED_PACKAGE_KEYWORDS = listOf(
        "bank", "banking", "wallet", "authenticator", "otp", "finance", "fintech"
    )

    fun isBlockedPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        val p = pkg.lowercase(Locale.ROOT)
        if (p in BLOCKED_EXACT) return true
        return BLOCKED_PACKAGE_KEYWORDS.any { p.contains(it) }
    }

    private val OTP_CUES = listOf(
        "رمز التحقق", "كود التحقق", "رمز التاكيد", "رمز الدخول", "رمز لمرة واحدة",
        "كلمة مرور لمرة واحدة", "verification code", "one-time code", "one time code",
        "otp", "passcode"
    ).map { LocalCommands.normalize(it) }

    fun containsOtpCue(text: String): Boolean {
        val n = LocalCommands.normalize(text)
        if (n.isEmpty()) return false
        val tokens = n.split(" ").toSet()
        return OTP_CUES.any { cue -> if (cue.contains(" ")) n.contains(cue) else cue in tokens }
    }

    private val DANGEROUS_PHRASES = listOf(
        "تاكيد الدفع", "ادفع الان", "ادفع", "تحويل", "حوالة", "حذف الحساب",
        "موافق", "اوافق", "تاكيد العملية", "confirm payment", "pay now",
        "transfer", "delete account", "approve", "confirm transfer"
    ).map { LocalCommands.normalize(it) }

    /** نقرة لا تُنفَّذ بأمر عام واحد؛ تحتاج تأكيدًا إضافيًا عبر الواجهة. */
    fun isDangerousLabel(label: String): Boolean {
        val n = LocalCommands.normalize(label)
        if (n.isEmpty()) return false
        if (n == "ok") return true
        val tokens = n.split(" ").toSet()
        return DANGEROUS_PHRASES.any { phrase ->
            if (phrase.contains(" ")) n.contains(phrase) else phrase in tokens
        }
    }

    /** شاشة لا تُقرأ ولا يُنقر/يُكتب فيها بأوامر عامة. */
    fun isSensitiveScreen(pkg: String?, labels: List<String>, hasPasswordField: Boolean): Boolean {
        if (pkg == "com.android.systemui") return true // ستارة الإشعارات/قفل الشاشة
        if (isBlockedPackage(pkg)) return true
        if (hasPasswordField) return true
        return labels.any { containsOtpCue(it) }
    }
}

/** مطابقة أسماء/عناوين نقية: تقبل العربي واللاتيني مع التطبيع وهيكل الحروف الساكنة. */
object TitleMatching {

    fun normalizeName(input: String): String {
        // إزالة علامات اللاتيني (é -> e) قبل التطبيع العربي
        val stripped = Normalizer.normalize(input, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        return LocalCommands.normalize(stripped)
            .filter { it.isLetterOrDigit() || it == ' ' }
            .replace(Regex("\\s+"), " ").trim()
    }

    private fun tokens(s: String): List<String> =
        normalizeName(s).split(" ").filter { it.isNotEmpty() }

    private fun stripAl(t: String): String =
        if (t.length > 3 && t.startsWith("ال")) t.substring(2) else t

    private fun skeletonVariants(word: String): Set<String> {
        val s = ContactResolver.skeletonWord(word)
        val noTrailingH = if (s.length > 2 && s.endsWith("h")) s.dropLast(1) else s
        return setOf(s, noTrailingH).filter { it.length >= 2 }.toSet()
    }

    private fun tokenMatches(a: String, b: String): Boolean = tokenMatchScore(a, b) > 0.0

    /**
     * قوة مطابقة كلمة: 1 تامة/هيكلية، 0.8 خطأ حرف واحد (تعرف صوتي:
     * «العمر» بدل «عمرو»، «شغف» بدل «شغل»)، 0 لا مطابقة.
     */
    fun tokenMatchScore(a: String, b: String): Double {
        val x = stripAl(a); val y = stripAl(b)
        if (x == y) return 1.0
        if (skeletonVariants(x).intersect(skeletonVariants(y)).isNotEmpty()) return 1.0
        if (x.length >= 3 && y.length >= 3 && editDistanceAtMostOne(x, y)) return 0.8
        return 0.0
    }

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0; var j = 0; var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++ } else {
                if (++edits > 1) return false
                if (a.length > b.length) i++ else if (b.length > a.length) j++ else { i++; j++ }
            }
        }
        if (i < a.length || j < b.length) edits++
        return edits <= 1
    }

    /**
     * قوة مطابقة عنوان محادثة لاسم متوقع:
     * 2 = تطابق تام/مجموعة كلمات متساوية (عربي أو لاتيني، مثل «أحمد محمد» و«Ahmed Mohamed»)،
     * 1 = بادئة كلمات (مثل «Ahmed» لاسم «أحمد محمد»)، 0 = لا مطابقة.
     */
    fun nameMatchStrength(title: String, expected: String): Int {
        val t = tokens(title)
        val e = tokens(expected)
        if (t.isEmpty() || e.isEmpty()) return 0
        if (t.size == e.size && t.indices.all { tokenMatches(t[it], e[it]) }) return 2
        if (t.toSet().size == e.toSet().size &&
            e.all { et -> t.any { tokenMatches(it, et) } }
        ) return 2
        val shorter = minOf(t.size, e.size)
        if ((0 until shorter).all { tokenMatches(t[it], e[it]) }) return 1
        return 0
    }

    /** هل يطابق العنوان أي اسم متوقع أو الرقم المتوقع (إن ظهر العنوان رقم هاتف)؟ */
    fun titleMatches(title: String, expectedNames: List<String>, expectedNumber: String = ""): Boolean {
        if (expectedNames.any { nameMatchStrength(title, it) >= 1 }) return true
        val titleDigits = title.filter { it.isDigit() }
        val expectedDigits = expectedNumber.filter { it.isDigit() }
        if (titleDigits.length >= 7 && expectedDigits.length >= 7) {
            val tail = minOf(9, titleDigits.length, expectedDigits.length)
            return titleDigits.takeLast(tail) == expectedDigits.takeLast(tail)
        }
        return false
    }

    private val HINT_TEXTS = setOf(
        "اكتب رسالة", "اكتب رساله", "رسالة", "message", "type a message",
        "اكتب هنا", "اكتب", "chat", "مراسلة"
    ).map { normalizeName(it) }.toSet()

    fun isHintOrEmpty(fieldText: String?): Boolean {
        val n = normalizeName(fieldText.orEmpty())
        return n.isEmpty() || n in HINT_TEXTS
    }

    /** نص الحقل هو النص المطلوب إرساله بالضبط (بعد تطبيع المسافات فقط). */
    fun textMatches(fieldText: String?, expected: String): Boolean {
        fun clean(s: String) = s.trim().replace(Regex("\\s+"), " ")
        return clean(fieldText.orEmpty()) == clean(expected) && expected.isNotBlank()
    }

    /** نسبة كلمات الطلب الموجودة في عنوان مرشح (0..1)، مع مطابقة عربي/لاتيني. */
    fun queryScore(query: String, candidate: String): Double {
        val q = tokens(query).filter { it.length >= 2 }
        if (q.isEmpty()) return 0.0
        val c = tokens(candidate)
        if (c.isEmpty()) return 0.0
        val score = q.sumOf { qt -> c.maxOfOrNull { tokenMatchScore(it, qt) } ?: 0.0 }
        return score / q.size
    }

    fun queryMatches(query: String, candidate: String): Boolean {
        val q = tokens(query).filter { it.length >= 2 }
        if (q.isEmpty()) return false
        val score = queryScore(query, candidate)
        // كلمة أو كلمتان: يلزم تطابق شبه كامل؛ ثلاث فأكثر: يجوز غياب كلمة واحدة
        return if (q.size <= 2) score >= 0.99 else score >= (q.size - 1).toDouble() / q.size
    }
}

/** اختيار نتيجة YouTube نقية: مطابقة للعنوان، لا أول نتيجة، وتجنّب الإعلان الموسوم. */
object YoutubePick {

    data class Candidate(val label: String, val isAd: Boolean, val top: Int)

    private val AD_WORDS = setOf("اعلان", "اعلانات", "ad", "ads", "sponsored", "ممول")
    private val AD_SPLIT = Regex("[^\\p{L}\\p{N}]+")

    fun isAdLabel(label: String): Boolean =
        TitleMatching.normalizeName(label).split(AD_SPLIT).any { it in AD_WORDS }

    /**
     * فهرس أفضل نتيجة مطابقة لعنوان الطلب وليست إعلانًا، أو -1 إن لم توجد.
     * عند التعادل تُختار الأعلى على الشاشة. طلب فارغ (مسار قديم فقط) يختار أول غير إعلان.
     */
    /** اقتراح تصحيح البحث («هل تقصد…») ليس نتيجة؛ نقره يعيد تحميل النتائج ويعلق المهمة. */
    fun isSuggestionLabel(label: String): Boolean {
        val n = TitleMatching.normalizeName(label)
        return n.contains("هل تقصد") || n.contains("did you mean") || n.startsWith("نتائج البحث عن")
    }

    fun pickIndex(query: String, candidates: List<Candidate>): Int {
        val usable = candidates.withIndex().filter {
            !it.value.isAd && !isAdLabel(it.value.label) && !isSuggestionLabel(it.value.label)
        }
        if (usable.isEmpty()) return -1
        if (query.isBlank()) return usable.minByOrNull { it.value.top }?.index ?: -1
        val matching = usable.filter { TitleMatching.queryMatches(query, it.value.label) }
        if (matching.isEmpty()) return -1
        return matching.maxWithOrNull(
            compareBy<IndexedValue<Candidate>> { TitleMatching.queryScore(query, it.value.label) }
                .thenBy { -it.value.top }
        )?.index ?: -1
    }

    /**
     * فهرس أقرب نتيجة غير إعلانية بتشابه جزئي >= 50٪ لاقتراحها صوتيًا فقط
     * (لا تُشغَّل تلقائيًا بدون تأكيد المستخدم)، أو -1 إن لم توجد.
     */
    fun nearMatchIndex(query: String, candidates: List<Candidate>): Int {
        if (query.isBlank()) return -1
        val usable = candidates.withIndex().filter {
            !it.value.isAd && !isAdLabel(it.value.label) && !isSuggestionLabel(it.value.label)
        }
        return usable
            .map { it to TitleMatching.queryScore(query, it.value.label) }
            .filter { it.second >= 0.5 }
            .maxWithOrNull(
                compareBy<Pair<IndexedValue<Candidate>, Double>> { it.second }
                    .thenBy { -it.first.value.top }
            )?.first?.index ?: -1
    }
}

class MosaediAccessibilityService : AccessibilityService() {

    /** واجهة قديمة؛ المفضّل [expect] مع [A11yTaskSpec] للتحقق من الاسم والنص. */
    enum class Task { SEND, CALL, PLAY }

    private enum class Stage {
        NAVIGATE, SEARCH_FIELD, SEARCH_RESULTS, COMPOSE, VERIFY_SENT,
        CALL_BUTTON, CALL_CHOOSE, YT_RESULTS, YT_WATCH
    }

    private val main = Handler(Looper.getMainLooper())
    private var unlockReceiver: BroadcastReceiver? = null

    private var spec: A11yTaskSpec? = null
    private var stage: Stage = Stage.NAVIGATE
    private var deadline = 0L
    private var stageAt = 0L
    private var lastAttempt = 0L
    private var searchClicked = false
    private var rowClicked = false
    private var menuClicked = false
    private var sendClickedAt = 0L
    private var callClickedAt = 0L
    private var ytScrolls = 0
    private var ytStartedAt = 0L
    private var ytLastScrollAt = 0L
    private val ytBlacklist = HashSet<String>()
    private val ytSeenCandidates = LinkedHashMap<String, YoutubePick.Candidate>()
    private var adAnnounced = false
    private var clickedVideoLabel = ""

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: Pair<String, (() -> Unit)?>? = null
    private var onSpeechDone: (() -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerUnlockReceiver()
        pendingSpec?.let { p ->
            if (SystemClock.elapsedRealtime() <= p.second) begin(p.first)
            pendingSpec = null
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        unregisterUnlockReceiver()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unregisterUnlockReceiver()
        try { tts?.shutdown() } catch (e: Exception) { /* تجاهل */ }
        tts = null
        super.onDestroy()
    }

    private fun registerUnlockReceiver() {
        if (unlockReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                ScreenOnService.handleScreenEvent(context, intent.action)
            }
        }
        unlockReceiver = r
        try {
            ContextCompat.registerReceiver(this, r, ScreenOnService.screenFilter(), ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            unlockReceiver = null
        }
    }

    private fun unregisterUnlockReceiver() {
        unlockReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { /* تجاهل */ } }
        unlockReceiver = null
    }

    // ───────────── محرك المهام ─────────────

    private val poller = object : Runnable {
        override fun run() {
            if (spec == null) return
            attempt()
            if (spec != null) main.postDelayed(this, 500)
        }
    }

    fun begin(taskSpec: A11yTaskSpec) {
        spec = taskSpec
        stage = if (taskSpec.kind == A11yTaskKind.PLAY_YOUTUBE) Stage.YT_RESULTS else Stage.NAVIGATE
        // مهمة جديدة تلغي أي مهمة سابقة؛ لا نقر متأخر من طلب قديم داخل محادثة جديدة
        deadline = SystemClock.elapsedRealtime() + taskSpec.timeoutMs.coerceIn(5_000L, 60_000L)
        stageAt = SystemClock.elapsedRealtime()
        ytStartedAt = stageAt
        searchClicked = false
        rowClicked = false
        menuClicked = false
        sendClickedAt = 0L
        callClickedAt = 0L
        ytScrolls = 0
        ytLastScrollAt = 0L
        ytBlacklist.clear()
        ytSeenCandidates.clear()
        adAnnounced = false
        clickedVideoLabel = ""
        main.removeCallbacks(poller)
        main.postDelayed(poller, 700)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // لا نقرأ أي محتوى من الحدث نفسه؛ الفحص يتم من الشجرة عند وجود مهمة مؤكدة فقط
        if (spec != null) attempt()
    }

    override fun onInterrupt() {}

    // ───────────── استدعاء المساعد بزري الصوت ─────────────

    private var volUpDown = false
    private var volDownDown = false
    private var comboRunnable: Runnable? = null

    /** اضغط زري الصوت معًا نحو ثانية لاستدعاء المساعد من أي تطبيق. لا نستهلك الحدث فيبقى الصوت يعمل. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpDown = down else volDownDown = down
        if (volUpDown && volDownDown) {
            if (comboRunnable == null) {
                val r = Runnable {
                    comboRunnable = null
                    if (volUpDown && volDownDown) ScreenOnService.trigger(this, force = true, source = "volume-buttons")
                }
                comboRunnable = r
                main.postDelayed(r, 700)
            }
        } else {
            comboRunnable?.let { main.removeCallbacks(it) }
            comboRunnable = null
        }
        return false
    }

    private fun attempt() {
        val s = spec ?: return
        val now = SystemClock.elapsedRealtime()
        if (now > deadline) {
            if (trySuggestYoutubeNearMatch(s)) return
            fail(timeoutMessage(s))
            return
        }
        if (now - lastAttempt < 300) return
        lastAttempt = now
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        if (A11ySafety.isBlockedPackage(pkg) && pkg != packageName) {
            fail("توقفت لأن الشاشة الحالية تطبيق بنك أو محفظة أو تحقق. لن أقرأها ولن أنفذ فيها شيئًا.")
            return
        }
        when (s.kind) {
            A11yTaskKind.PLAY_YOUTUBE -> attemptYoutube(s, root, pkg, now)
            else -> attemptMessenger(s, root, pkg, now)
        }
    }

    private fun timeoutMessage(s: A11yTaskSpec): String = when {
        s.kind == A11yTaskKind.PLAY_YOUTUBE && stage == Stage.YT_WATCH ->
            "فتحت يوتيوب لكن لم أتأكد أن المقطع المطلوب يعمل: ${s.query}."
        s.kind == A11yTaskKind.PLAY_YOUTUBE ->
            "لم أجد في يوتيوب نتيجة مطابقة لطلبك: ${s.query}. لم أشغّل شيئًا."
        stage == Stage.VERIFY_SENT ->
            "ضغطت زر الإرسال في ${s.app?.displayName} لكن لم أتأكد أن الرسالة وصلت. تحقق بنفسك أو حاول مرة أخرى."
        stage == Stage.CALL_CHOOSE ->
            "فتحت محادثة ${displayContact(s)} في ${s.app?.displayName} وضغطت زر الاتصال، لكن لم أتأكد أن المكالمة بدأت."
        s.kind == A11yTaskKind.VOICE_CALL || s.kind == A11yTaskKind.VIDEO_CALL ->
            "ما قدرت أتصل بـ ${displayContact(s)}، افتح ${s.app?.displayName} وجرّب."
        s.kind == A11yTaskKind.OPEN_CHAT ->
            "لم أجد محادثة ${displayContact(s)} في ${s.app?.displayName} أو لم أتأكد من عنوانها. لم أفتح محادثة أحد."
        else ->
            "لم أستطع إرسال الرسالة إلى ${displayContact(s)} في ${s.app?.displayName}. لم تُرسل الرسالة."
    }

    private fun displayContact(s: A11yTaskSpec): String =
        s.expectedNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: "الشخص المطلوب"

    private fun clearTask() {
        spec = null
        main.removeCallbacks(poller)
    }

    /** فشل صريح منطوق + عودة للمساعد برسالة؛ لا فشل صامت أبدًا. */
    private fun fail(message: String) {
        val s = spec
        clearTask()
        DebugLog.add(this, "a11y", "فشل task=${s?.kind} app=${s?.app} stage=$stage")
        speakThen(message) { returnToApp(RESULT_FAILED, message) }
    }

    private fun succeedSend(s: A11yTaskSpec) {
        clearTask()
        val message = "تم إرسال الرسالة إلى ${displayContact(s)} عبر ${s.app?.displayName}."
        DebugLog.add(this, "a11y", "أُرسلت رسالة app=${s.app}")
        speakThen(message) { returnToApp(RESULT_SENT, message) }
    }

    // ───────────── محوّلات المراسلة ─────────────

    private fun attemptMessenger(s: A11yTaskSpec, root: AccessibilityNodeInfo, pkg: String, now: Long) {
        val app = s.app ?: run { fail("لم يُحدَّد تطبيق المراسلة."); return }
        if (pkg !in app.packages) return // التطبيق ما زال يُفتح، أو شاشة نظام؛ المهلة تحسم
        if (hasLabel(root, NOT_REGISTERED_HINTS)) {
            fail("يبدو أن ${displayContact(s)} غير مسجّل في ${app.displayName} بهذا الرقم. لم أرسل ولم أتصل.")
            return
        }
        when (stage) {
            Stage.NAVIGATE -> navigate(s, root, now)
            Stage.SEARCH_FIELD -> searchField(s, root)
            Stage.SEARCH_RESULTS -> searchResults(s, root)
            Stage.COMPOSE -> compose(s, root, pkg)
            Stage.VERIFY_SENT -> verifySent(s, root, now)
            Stage.CALL_BUTTON -> callButton(s, root)
            Stage.CALL_CHOOSE -> callChoose(s, root, now)
            else -> Unit
        }
    }

    private fun navigate(s: A11yTaskSpec, root: AccessibilityNodeInfo, now: Long) {
        if (titleVerified(s, root)) {
            if (s.kind == A11yTaskKind.OPEN_CHAT) { succeedOpenChat(s); return }
            stage = if (s.kind == A11yTaskKind.SEND_MESSAGE) Stage.COMPOSE else Stage.CALL_BUTTON
            stageAt = now
            return
        }
        if (rowClicked) {
            // نقرنا صف محادثة لكن العنوان لا يطابق: لا نكمل في محادثة شخص آخر
            if (now - stageAt > 4_000) {
                fail("فتحت محادثة لا يطابق عنوانها ${displayContact(s)}، فتوقفت ولم أنفذ شيئًا.")
            }
            return
        }
        if (s.expectedNames.isEmpty()) {
            // مسار قديم بلا اسم متوقع: نثق أن الرابط فتح المحادثة الصحيحة
            stage = if (s.kind == A11yTaskKind.SEND_MESSAGE) Stage.COMPOSE else Stage.CALL_BUTTON
            stageAt = now
            return
        }
        // لسنا داخل المحادثة بعد (قائمة محادثات imo/BOTIM مثلًا): ابحث عن الشخص
        if (!searchClicked) {
            val searchBtn = findByHints(root, SEARCH_HINTS, emptyList())
            if (searchBtn != null && click(searchBtn)) {
                searchClicked = true
                stage = Stage.SEARCH_FIELD
                stageAt = now
                return
            }
            // أو صف محادثة ظاهر أصلًا يطابق الاسم بقوة
            if (clickMatchingRow(s, root)) return
        }
    }

    private fun searchField(s: A11yTaskSpec, root: AccessibilityNodeInfo) {
        val name = s.expectedNames.firstOrNull() ?: run { fail("لا يوجد اسم للبحث عنه."); return }
        val field = findEditable(root) ?: return
        if (field.isPassword) { fail("حقل البحث حقل كلمة مرور، توقفت."); return }
        val current = field.text?.toString().orEmpty()
        if (TitleMatching.normalizeName(current) == TitleMatching.normalizeName(name)) {
            stage = Stage.SEARCH_RESULTS
            stageAt = SystemClock.elapsedRealtime()
            return
        }
        if (setFieldText(field, name)) {
            stage = Stage.SEARCH_RESULTS
            stageAt = SystemClock.elapsedRealtime()
        }
    }

    private fun searchResults(s: A11yTaskSpec, root: AccessibilityNodeInfo) {
        if (titleVerified(s, root)) {
            if (s.kind == A11yTaskKind.OPEN_CHAT) { succeedOpenChat(s); return }
            stage = if (s.kind == A11yTaskKind.SEND_MESSAGE) Stage.COMPOSE else Stage.CALL_BUTTON
            stageAt = SystemClock.elapsedRealtime()
            return
        }
        clickMatchingRow(s, root)
    }

    /**
     * ينقر صف محادثة/جهة يطابق الاسم بقوة. عند تعدد مطابقات قوية مختلفة يفشل
     * صراحة بدل التخمين. يعيد true إن نقر أو فشل نهائيًا.
     */
    private fun clickMatchingRow(s: A11yTaskSpec, root: AccessibilityNodeInfo): Boolean {
        val strong = LinkedHashMap<String, AccessibilityNodeInfo>()
        val prefix = LinkedHashMap<String, AccessibilityNodeInfo>()
        for (node in collectNodes(root)) {
            if (!node.isVisibleToUser || node.isEditable) continue
            for (label in rawLabels(node)) {
                // تجاهل تسميات الحاويات الطويلة؛ صف المحادثة يحمل الاسم وحده تقريبًا
                val maxExpectedTokens = s.expectedNames.maxOfOrNull {
                    TitleMatching.normalizeName(it).split(" ").size
                } ?: 1
                if (TitleMatching.normalizeName(label).split(" ").size > maxExpectedTokens + 2) continue
                val strength = s.expectedNames.maxOfOrNull { TitleMatching.nameMatchStrength(label, it) } ?: 0
                val key = TitleMatching.normalizeName(label)
                if (strength >= 2) strong.putIfAbsent(key, node)
                else if (strength == 1) prefix.putIfAbsent(key, node)
            }
        }
        val candidates = if (strong.isNotEmpty()) strong else prefix
        if (candidates.isEmpty()) return false
        if (candidates.size > 1) {
            fail("وجدت أكثر من محادثة باسم مشابه لـ ${displayContact(s)} في ${s.app?.displayName}، فلم أختر أيًّا منها. قل الاسم كاملًا.")
            return true
        }
        val node = candidates.values.first()
        if (click(node)) {
            rowClicked = true
            stage = Stage.NAVIGATE
            stageAt = SystemClock.elapsedRealtime()
            return true
        }
        return false
    }

    private fun succeedOpenChat(s: A11yTaskSpec) {
        clearTask()
        val message = "فتحت محادثة ${displayContact(s)} في ${s.app?.displayName} وتأكدت من عنوانها."
        DebugLog.add(this, "a11y", "فُتحت محادثة app=${s.app}")
        speakThen(message) { returnToApp(RESULT_SENT, message) }
    }

    private fun compose(s: A11yTaskSpec, root: AccessibilityNodeInfo, pkg: String) {
        if (!titleVerified(s, root)) {
            fail("عنوان المحادثة لا يطابق ${displayContact(s)}، فلم أرسل الرسالة.")
            return
        }
        val field = findEditable(root) ?: return
        if (field.isPassword) { fail("حقل الكتابة حقل كلمة مرور، توقفت ولم أرسل."); return }
        if (s.expectedText.isNotBlank() && !TitleMatching.textMatches(field.text?.toString(), s.expectedText)) {
            // اكتب النص المؤكد ثم تحقق منه في الجولة التالية قبل أي نقر إرسال
            setFieldText(field, s.expectedText)
            return
        }
        if (s.expectedText.isBlank() && TitleMatching.isHintOrEmpty(field.text?.toString())) return
        // تحقق أخير من العنوان والنص معًا قبل النقر مباشرة
        if (!titleVerified(s, root)) {
            fail("تغيّر عنوان المحادثة قبل الإرسال، فتوقفت ولم أرسل.")
            return
        }
        val sendBtn = findById(root, "$pkg:id/send")
            ?: findByHints(root, SEND_HINTS, emptyList(), exactOnly = true)
            ?: return
        if (click(sendBtn)) {
            sendClickedAt = SystemClock.elapsedRealtime()
            stage = Stage.VERIFY_SENT
            deadline = maxOf(deadline, sendClickedAt + 5_000L)
        }
    }

    private fun verifySent(s: A11yTaskSpec, root: AccessibilityNodeInfo, now: Long) {
        val field = findEditable(root)
        val fieldCleared = field == null || TitleMatching.isHintOrEmpty(field.text?.toString())
        val bubbleVisible = s.expectedText.isNotBlank() &&
            collectNodes(root).any { node ->
                !node.isEditable && rawLabels(node).any { it.trim() == s.expectedText.trim() }
            }
        if (fieldCleared && (bubbleVisible || now - sendClickedAt > 1_500)) {
            succeedSend(s)
            return
        }
        if (now - sendClickedAt > 5_000) fail(timeoutMessage(s))
    }

    private fun callButton(s: A11yTaskSpec, root: AccessibilityNodeInfo) {
        if (!titleVerified(s, root)) {
            fail("عنوان المحادثة لا يطابق ${displayContact(s)}، فلم أتصل.")
            return
        }
        val isVideo = s.kind == A11yTaskKind.VIDEO_CALL
        val btn = if (isVideo) {
            findByHints(root, VIDEO_CALL_HINTS, VOICE_ONLY_WORDS)
                ?: findByViewId(root, VIDEO_CALL_VIEW_IDS)
        } else {
            findByHints(root, VOICE_CALL_HINTS, VIDEO_WORDS)
                ?: findByHints(root, CALL_HINTS, VIDEO_WORDS, exactOnly = true)
                ?: findByViewId(root, VOICE_CALL_VIEW_IDS)
        }
        if (btn != null && click(btn)) {
            callClickedAt = SystemClock.elapsedRealtime()
            stage = Stage.CALL_CHOOSE
            deadline = maxOf(deadline, callClickedAt + 10_000L)
            return
        }
        if (!menuClicked) {
            val menu = findByHints(root, MENU_HINTS, emptyList(), exactOnly = true)
            if (menu != null && click(menu)) {
                menuClicked = true
                return
            }
        }
        // لا زر معروف: ننتظر حتى المهلة ثم نفشل صراحة؛ لا نقر أعمى بإحداثيات ثابتة
    }

    private fun callChoose(s: A11yTaskSpec, root: AccessibilityNodeInfo, now: Long) {
        val isVideo = s.kind == A11yTaskKind.VIDEO_CALL
        if (hasLabel(root, CALL_ACTIVE_HINTS)) {
            clearTask()
            DebugLog.add(this, "a11y", "بدأت مكالمة app=${s.app} video=$isVideo")
            val kindLabel = if (isVideo) "مكالمة الفيديو" else "الاتصال"
            speakThen("بدأ $kindLabel بـ ${displayContact(s)} عبر ${s.app?.displayName}.", null)
            return
        }
        val option = if (isVideo) {
            findByHints(root, VIDEO_CALL_HINTS, VOICE_ONLY_WORDS)
                ?: findByViewId(root, VIDEO_CALL_VIEW_IDS)
        } else {
            // قائمة اختيار: صوتي لا فيديو أبدًا
            findByHints(root, VOICE_CALL_HINTS, VIDEO_WORDS)
                ?: findByViewId(root, VOICE_CALL_VIEW_IDS)
        }
        if (option != null && click(option)) {
            callClickedAt = now
            return
        }
        // نافذة تأكيد مكالمة: «اتصال/Call» فقط، ولا ننقر «موافق/OK» أبدًا
        val confirm = if (isVideo) {
            findByHints(root, CALL_HINTS, VOICE_ONLY_WORDS, exactOnly = true)
        } else {
            findByHints(root, CALL_HINTS, VIDEO_WORDS, exactOnly = true)
        }
        if (confirm != null && now - callClickedAt > 600 && click(confirm)) {
            callClickedAt = now
            return
        }
        if (now - callClickedAt > 10_000) fail(timeoutMessage(s))
    }

    /**
     * عنوان المحادثة في أعلى الشاشة يطابق الاسم المتوقع (عربي/لاتيني) أو الرقم.
     * بلا اسم متوقع (مسار قديم) يُعدّ متحققًا.
     */
    private fun titleVerified(s: A11yTaskSpec, root: AccessibilityNodeInfo): Boolean {
        if (s.expectedNames.isEmpty() && s.expectedNumber.isBlank()) return true
        val screenH = resources.displayMetrics.heightPixels
        val limit = (screenH * 0.25f).toInt()
        for (node in collectNodes(root)) {
            if (!node.isVisibleToUser || node.isEditable) continue
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.top > limit || r.height() > screenH / 6) continue
            for (label in rawLabels(node)) {
                if (TitleMatching.titleMatches(label, s.expectedNames, s.expectedNumber)) return true
                // وصف رأس المحادثة قد يجمع الاسم والحالة: «أحمد، متصل الآن»
                val head = label.split(',', '،', '\n').firstOrNull().orEmpty()
                if (head.isNotBlank() && TitleMatching.titleMatches(head, s.expectedNames, s.expectedNumber)) return true
            }
        }
        return false
    }

    // ───────────── YouTube ─────────────

    private fun attemptYoutube(s: A11yTaskSpec, root: AccessibilityNodeInfo, pkg: String, now: Long) {
        if (!pkg.contains("youtube")) return
        when (stage) {
            Stage.YT_RESULTS -> youtubeResults(s, root, now)
            Stage.YT_WATCH -> youtubeWatch(s, root, now)
            else -> Unit
        }
    }

    /**
     * استخراج بطاقات نتائج يوتيوب من الشجرة كما تظهر فعلًا في الواجهة العربية:
     * الصورة المصغرة قابلة للنقر وبلا عنوان، والعنوان نص غير قابل للنقر أسفلها،
     * ووسم «إعلان» في سطر البيانات. لذلك نجمع تسميات كل عقدة داخل حدود
     * البطاقة القابلة للنقر، ونستبعد شريط البحث واقتراح «هل تقصد…» (نقره
     * سابقًا أعاد تحميل النتائج وعلّق المهمة حتى المهلة).
     */
    private fun youtubeCards(root: AccessibilityNodeInfo): List<Pair<AccessibilityNodeInfo, YoutubePick.Candidate>> {
        val screenH = resources.displayMetrics.heightPixels
        val minTop = (screenH * 0.13f).toInt()
        val minHeight = (screenH * 0.07f).toInt()
        val all = collectNodes(root).filter { it.isVisibleToUser }
        fun boundsOf(node: AccessibilityNodeInfo): Rect {
            val r = Rect(); node.getBoundsInScreen(r); return r
        }
        val adRects = all.filter { node ->
            rawLabels(node).any { YoutubePick.isAdLabel(it) }
        }.map { boundsOf(it) }

        val cards = ArrayList<Pair<AccessibilityNodeInfo, YoutubePick.Candidate>>()
        val cardRects = ArrayList<Rect>()
        val clickables = all.filter { it.isClickable }
            .map { it to boundsOf(it) }
            .filter { (_, r) -> r.top >= minTop && r.height() >= minHeight && r.width() > 200 }
            .sortedByDescending { (_, r) -> r.height() * r.width() }
        for ((node, r) in clickables) {
            // بطاقة مكررة متداخلة (حاوية + صورة مصغرة): أبقِ الأكبر فقط
            val duplicate = cardRects.any { existing ->
                val overlap = Rect()
                overlap.setIntersect(existing, r) &&
                    overlap.height() > minOf(existing.height(), r.height()) * 0.8 &&
                    overlap.width() > minOf(existing.width(), r.width()) * 0.8
            }
            if (duplicate) continue
            val labels = LinkedHashSet<String>()
            for (child in all) {
                val cr = boundsOf(child)
                if (cr.centerY() in r.top..r.bottom && cr.centerX() in r.left..r.right) {
                    labels.addAll(rawLabels(child))
                }
            }
            val label = labels.joinToString(" | ")
            if (label.length < 3 || YoutubePick.isSuggestionLabel(label)) continue
            val isAd = YoutubePick.isAdLabel(label) ||
                adRects.any { it.centerY() in r.top..r.bottom && it.centerX() in r.left..r.right }
            cardRects.add(r)
            cards.add(node to YoutubePick.Candidate(label, isAd, r.top))
        }
        if (cards.isNotEmpty()) return cards.sortedBy { it.second.top }

        // احتياط: عناوين نصية غير قابلة للنقر؛ النقر يصعد لجدّ قابل للنقر
        val titles = ArrayList<Pair<AccessibilityNodeInfo, YoutubePick.Candidate>>()
        for (node in all) {
            if (node.isClickable || node.isEditable) continue
            val r = boundsOf(node)
            if (r.top < minTop || r.height() < 36) continue
            val label = rawLabels(node).maxByOrNull { it.length }.orEmpty()
            if (label.length < 4 || YoutubePick.isSuggestionLabel(label)) continue
            val isAd = YoutubePick.isAdLabel(label) ||
                adRects.any { it.centerY() in (r.top - 40)..(r.bottom + 320) }
            titles.add(node to YoutubePick.Candidate(label, isAd, r.top))
        }
        return titles.sortedBy { it.second.top }
    }

    /** أزرار مشغّل الفيديو بمطابقة تامة (لا «تشغيل» داخل عنوان نتيجة) = صفحة مشاهدة قديمة. */
    private fun looksLikeWatchScreen(root: AccessibilityNodeInfo): Boolean {
        val exact = setOf(
            "ايقاف مؤقت", "pause", "تصغير", "minimize", "الشاشه الكامله", "full screen",
            "enter full screen", "تشغيل تلقائي", "autoplay"
        )
        return collectNodes(root).any { node ->
            node.isVisibleToUser && rawLabels(node).any { raw -> LocalCommands.normalize(raw) in exact }
        }
    }

    private fun youtubeResults(s: A11yTaskSpec, root: AccessibilityNodeInfo, now: Long) {
        // صفحة النتائج الجديدة لم تُحمَّل بعد؛ نقر أي شيء الآن يعيد تشغيل المقطع السابق
        if (now - ytStartedAt < 1_800L) return
        if (now - ytStartedAt < 9_000L && looksLikeWatchScreen(root)) return
        val cards = youtubeCards(root)
            .filter { TitleMatching.normalizeName(it.second.label) !in ytBlacklist }
        val candidates = cards.map { it.second }
        for (c in candidates) {
            val key = TitleMatching.normalizeName(c.label)
            if (key.isNotBlank() && key !in ytSeenCandidates) ytSeenCandidates[key] = c
        }
        val pick = YoutubePick.pickIndex(s.query, candidates)
        if (pick >= 0) {
            val (node, candidate) = cards[pick]
            if (click(node)) {
                clickedVideoLabel = candidate.label
                stage = Stage.YT_WATCH
                stageAt = now
                deadline = maxOf(deadline, now + 45_000L)
                DebugLog.add(this, "a11y", "اخترت نتيجة يوتيوب مطابقة للطلب")
                return
            }
            // نقرة فاشلة: لا تعيد محاولة البطاقة نفسها بلا نهاية
            ytBlacklist.add(TitleMatching.normalizeName(candidate.label))
            return
        }
        // لا مطابقة ظاهرة: مرّر بحثًا عنها (حتى 6 مرات) بدل نقر نتيجة خاطئة
        if (ytScrolls < 6 && now - ytStartedAt > 2_500L && now - ytLastScrollAt > 1_800L) {
            if (scrollForward(root)) {
                ytScrolls++
                ytLastScrollAt = now
            }
        }
    }

    /** إن لم يوجد تطابق صارم لكن وُجدت نتيجة قريبة >= 50٪، نسأل المستخدم ولا نشغّلها تلقائيًا. */
    private fun trySuggestYoutubeNearMatch(s: A11yTaskSpec): Boolean {
        if (s.kind != A11yTaskKind.PLAY_YOUTUBE || stage != Stage.YT_RESULTS) return false
        val seen = ytSeenCandidates.values.toList()
        val nearIdx = YoutubePick.nearMatchIndex(s.query, seen)
        if (nearIdx < 0) return false
        val rawTitle = seen[nearIdx].label
        val title = rawTitle.split(" | ", " - ", " — ").firstOrNull()?.trim()?.take(80)
            ?.takeIf { it.isNotBlank() } ?: rawTitle.take(80)
        clearTask()
        DebugLog.add(this, "a11y", "اقتراح نتيجة يوتيوب قريبة دون تشغيل تلقائي")
        val listener = youtubeSuggestionListener
        if (listener != null) {
            listener.invoke(title)
        } else {
            val prompt = "لقيت $title، أشغّله؟ قل أيوه أو لا."
            speakThen(prompt) { returnToApp(RESULT_FAILED, prompt) }
        }
        return true
    }

    /** زر تخطي حقيقي، لا نص عدّاد «سيتم التخطي بعد…». */
    private fun findSkipAd(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val matches = collectNodes(root).filter { node ->
            node.isVisibleToUser && !node.isEditable && rawLabels(node).any { raw ->
                val n = LocalCommands.normalize(raw)
                (n.contains("تخطي") || n.contains("skip")) &&
                    !n.contains("سيتم") && !n.contains("بعد") && n.length <= 30
            }
        }
        return matches.minWithOrNull(
            compareBy<AccessibilityNodeInfo> { if (hasClickableAncestor(it)) 0 else 1 }
                .thenBy { boundsHeight(it) }
        )
    }

    private fun youtubeWatch(s: A11yTaskSpec, root: AccessibilityNodeInfo, now: Long) {
        val skip = findSkipAd(root)
        if (skip != null && click(skip)) {
            DebugLog.add(this, "a11y", "تخطيت إعلان يوتيوب")
            adAnnounced = false
            stageAt = now
            return
        }
        val screenH = resources.displayMetrics.heightPixels
        // إعلان المشغّل قرب أعلى الشاشة فقط؛ وسم إعلان في قائمة النتائج
        // أسفل الشاشة لا يعني أننا في صفحة مشاهدة أصلًا.
        val adPresent = collectNodes(root).any { node ->
            if (!node.isVisibleToUser) return@any false
            val r = Rect(); node.getBoundsInScreen(r)
            r.top < screenH * 0.4 && rawLabels(node).any { YoutubePick.isAdLabel(it) }
        }
        val watchHints = listOf("اشتراك", "subscribe", "أعجبني", "like", "مشاركة", "share", "حفظ", "save")
        val onWatchPage = hasLabel(root, PLAYER_HINTS) || hasLabel(root, watchHints)

        // ما زلنا في النتائج بعد نقرة (اقتراح/بطاقة لم تفتح): عد للبحث ومرّر
        if (!onWatchPage && !adPresent && now - stageAt > 4_000L) {
            ytBlacklist.add(TitleMatching.normalizeName(clickedVideoLabel))
            stage = Stage.YT_RESULTS
            ytStartedAt = now
            deadline = maxOf(deadline, now + 30_000L)
            DebugLog.add(this, "a11y", "لم تُفتح صفحة المشاهدة؛ عودة لنتائج يوتيوب")
            return
        }
        if (adPresent && !adAnnounced && now - stageAt > 3_000) {
            adAnnounced = true
            speakThen("يوجد إعلان في يوتيوب لا يمكن تخطيه الآن. سيبدأ المقطع بعده، وسأضغط تخطي إن ظهر الزر.", null)
            return
        }
        if (adPresent) return
        val titleOk = s.query.isBlank() ||
            TitleMatching.queryMatches(s.query, clickedVideoLabel) ||
            collectNodes(root).any { node ->
                node.isVisibleToUser && rawLabels(node).any { TitleMatching.queryMatches(s.query, it) }
            }
        if (onWatchPage && titleOk) {
            clearTask()
            speakThen("بدأ تشغيل: ${s.query.ifBlank { clickedVideoLabel }}", null)
            return
        }
        if (now - stageAt > 45_000) {
            fail("فتحت يوتيوب لكن لم أتأكد أن المقطع المطلوب يعمل: ${s.query}.")
        }
    }

    private fun scrollForward(root: AccessibilityNodeInfo): Boolean {
        val node = findScrollable(root) ?: return false
        return node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    // ───────────── التحكم بالجهاز ─────────────

    /** ينفذ أمرًا على الشاشة الحالية بطلب صريح، ثم ينطق النتيجة ويعيد المساعد للاستماع. */
    fun runDevice(kind: CommandParser.Device, arg: String) {
        // نقرة خطرة: لا تنفيذ دون تأكيد إضافي عبر واجهة يربطها MainActivity
        if (kind == CommandParser.Device.CLICK && A11ySafety.isDangerousLabel(arg)) {
            val confirmer = dangerousActionConfirmer
            if (confirmer == null) {
                speakThen("لن أضغط «$arg» دون تأكيد إضافي، لأنه قد يكون دفعًا أو تحويلًا أو حذفًا.") {
                    returnToApp(RESULT_LISTEN)
                }
                return
            }
            confirmer(arg) { approved ->
                if (!approved) {
                    speakThen("تم الإلغاء، لم أضغط «$arg».") { returnToApp(RESULT_LISTEN) }
                } else {
                    val ack = try { clickLabel(arg, allowDangerous = true) }
                    catch (e: Exception) { getString(R.string.dev_failed) }
                    speakThen(ack) { returnToApp(RESULT_LISTEN) }
                }
            }
            return
        }
        val ack = try { performDevice(kind, arg) } catch (e: Exception) { getString(R.string.dev_failed) }
        // فتح ستارة الإشعارات لا يعني قراءتها؛ الإشعارات تُقرأ من خدمة الإشعارات فقط
        val describeAfter = when (kind) {
            CommandParser.Device.BACK, CommandParser.Device.HOME, CommandParser.Device.RECENTS,
            CommandParser.Device.CLICK,
            CommandParser.Device.SCROLL_DOWN, CommandParser.Device.SCROLL_UP -> true
            else -> false
        }
        if (!describeAfter) {
            speakThen(ack) { returnToApp(RESULT_LISTEN) }
            return
        }
        main.postDelayed({
            val screen = readScreen(SHORT_READ_ITEMS)
            speakThen(if (screen.isEmpty()) ack else ack + " " + getString(R.string.dev_screen_prefix) + " " + screen) {
                returnToApp(RESULT_LISTEN)
            }
        }, 900)
    }

    private fun performDevice(kind: CommandParser.Device, arg: String): String {
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()
        val sensitive = root != null && isSensitive(root, pkg)
        val guarded = kind in setOf(
            CommandParser.Device.READ, CommandParser.Device.CLICK, CommandParser.Device.TYPE,
            CommandParser.Device.SCROLL_DOWN, CommandParser.Device.SCROLL_UP
        )
        if (guarded && sensitive) {
            return "هذه شاشة حساسة (بنك أو محفظة أو رمز تحقق أو كلمة مرور)، لن أقرأها ولن أنفذ فيها شيئًا."
        }
        return when (kind) {
            CommandParser.Device.BACK -> global(GLOBAL_ACTION_BACK, R.string.dev_back)
            CommandParser.Device.HOME -> global(GLOBAL_ACTION_HOME, R.string.dev_home)
            CommandParser.Device.RECENTS -> global(GLOBAL_ACTION_RECENTS, R.string.dev_recents)
            CommandParser.Device.NOTIFICATIONS -> global(GLOBAL_ACTION_NOTIFICATIONS, R.string.dev_notifications)
            CommandParser.Device.LOCK ->
                if (Build.VERSION.SDK_INT >= 28) global(GLOBAL_ACTION_LOCK_SCREEN, R.string.dev_lock)
                else getString(R.string.dev_lock_unsupported)
            CommandParser.Device.READ -> {
                val text = readScreen(LONG_READ_ITEMS)
                if (text.isEmpty()) getString(R.string.dev_screen_empty)
                else getString(R.string.dev_screen_prefix) + " " + text
            }
            CommandParser.Device.SCROLL_DOWN -> scroll(true)
            CommandParser.Device.SCROLL_UP -> scroll(false)
            CommandParser.Device.CLICK -> clickLabel(arg, allowDangerous = false)
            CommandParser.Device.TYPE -> typeText(arg)
        }
    }

    private fun isSensitive(root: AccessibilityNodeInfo, pkg: String?): Boolean {
        val nodes = collectNodes(root)
        val hasPassword = nodes.any { it.isPassword && it.isVisibleToUser }
        val labels = nodes.flatMap { rawLabels(it) }
        return A11ySafety.isSensitiveScreen(pkg, labels, hasPassword)
    }

    private fun global(action: Int, doneRes: Int): String =
        if (performGlobalAction(action)) getString(doneRes) else getString(R.string.dev_failed)

    private fun readScreen(limit: Int): String {
        val root = rootInActiveWindow ?: return ""
        if (isSensitive(root, root.packageName?.toString())) return ""
        val items = ArrayList<String>()
        collect(root, items, limit, 0)
        return items.joinToString("، ")
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<String>, limit: Int, depth: Int) {
        if (node == null || out.size >= limit || depth > 30) return
        if (node.isVisibleToUser && !node.isPassword) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val s = if (text.isNotEmpty()) text else desc
            if (s.isNotEmpty() && s !in out && !A11ySafety.containsOtpCue(s)) out.add(s.take(120))
        }
        for (i in 0 until node.childCount) collect(node.getChild(i), out, limit, depth + 1)
    }

    private fun clickLabel(label: String, allowDangerous: Boolean): String {
        val target = LocalCommands.normalize(label)
        if (target.isEmpty()) return getString(R.string.dev_failed)
        if (!allowDangerous && A11ySafety.isDangerousLabel(label)) {
            return "لن أضغط «$label» دون تأكيد إضافي."
        }
        val root = rootInActiveWindow ?: return getString(R.string.dev_failed)
        if (isSensitive(root, root.packageName?.toString())) {
            return "هذه شاشة حساسة، لن أنفذ فيها شيئًا."
        }
        val node = findLabel(root, target, true) ?: findLabel(root, target, false)
            ?: return getString(R.string.dev_not_found, label)
        if (node.isPassword) return "لن أنفذ شيئًا في حقل كلمة مرور."
        return if (click(node)) getString(R.string.dev_clicked, label)
        else getString(R.string.dev_not_found, label)
    }

    private fun scroll(forward: Boolean): String {
        val node = findScrollable(rootInActiveWindow) ?: return getString(R.string.dev_cannot_scroll)
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return if (node.performAction(action)) getString(R.string.dev_scrolled)
        else getString(R.string.dev_cannot_scroll)
    }

    private fun typeText(text: String): String {
        if (text.isBlank()) return getString(R.string.dev_failed)
        val root = rootInActiveWindow ?: return getString(R.string.dev_failed)
        if (isSensitive(root, root.packageName?.toString())) {
            return "هذه شاشة حساسة، لن أكتب فيها شيئًا."
        }
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(root)
            ?: return getString(R.string.dev_no_field)
        if (field.isPassword) return "لن أكتب في حقل كلمة مرور."
        if (A11ySafety.containsOtpCue(text)) return "لن أكتب رموز تحقق."
        return if (setFieldText(field, text)) getString(R.string.dev_typed)
        else getString(R.string.dev_no_field)
    }

    // ───────────── النطق من الخلفية ─────────────

    private val speechListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) { finishSpeech() }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { finishSpeech() }
    }

    private fun finishSpeech() {
        SpeechGuard.markDone()
        main.post {
            val cb = onSpeechDone
            onSpeechDone = null
            cb?.invoke()
        }
    }

    private fun speakThen(text: String, then: (() -> Unit)?) {
        val engine = tts
        if (engine == null) {
            pendingSpeech = Pair(text, then)
            tts = TextToSpeech(applicationContext) { status ->
                val e = tts
                if (status == TextToSpeech.SUCCESS && e != null) {
                    ttsReady = true
                    e.language = Locale("ar", "SA")
                    try {
                        val voice = e.voices?.filter { it.locale.language == "ar" }
                            ?.maxByOrNull { v ->
                                v.quality * 10 - v.latency +
                                    (if (v.isNetworkConnectionRequired) 0 else 400) +
                                    (if ("female" in v.name.lowercase()) 120 else 0)
                            }
                        if (voice != null) e.voice = voice
                    } catch (ex: Exception) { /* اللغة تكفي */ }
                    e.setOnUtteranceProgressListener(speechListener)
                    val p = pendingSpeech
                    pendingSpeech = null
                    if (p != null) doSpeak(e, p.first, p.second)
                } else {
                    val p = pendingSpeech
                    pendingSpeech = null
                    p?.second?.invoke()
                }
            }
            return
        }
        if (!ttsReady) { pendingSpeech = Pair(text, then); return }
        doSpeak(engine, text, then)
    }

    private fun doSpeak(engine: TextToSpeech, text: String, then: (() -> Unit)?) {
        val prefs = Prefs(this)
        onSpeechDone = then
        engine.setSpeechRate(prefs.speechRate)
        engine.setPitch(prefs.pitch)
        // تركيز صوتي يخفض المقطع مؤقتًا أثناء الإعلان ثم يعيده،
        // ولهجة بيضاء لكل إعلان
        try {
            val am = getSystemService(android.media.AudioManager::class.java)
            am?.requestAudioFocus(
                android.media.AudioFocusRequest.Builder(
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                ).setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                ).build()
            )
        } catch (e: Exception) { /* النطق يعمل بدونه */ }
        SpeechGuard.markSpeaking(text.length, prefs.speechRate)
        val r = engine.speak(
            WhiteDialect.polish(text), TextToSpeech.QUEUE_FLUSH, null, "mosaedi-device"
        )
        if (r != TextToSpeech.SUCCESS) finishSpeech()
        // مراقب: إعلان عالق لا يجمّد خطوات الجهاز
        main.postDelayed({
            if (onSpeechDone === then) finishSpeech()
        }, (text.length * 160L).coerceIn(5_000L, 40_000L))
    }

    // ───────────── مساعدات الشجرة ─────────────

    private fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 30 || out.size > 2000) return
            out.add(node)
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun rawLabels(node: AccessibilityNodeInfo): List<String> =
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            .map { it.trim() }.filter { it.isNotEmpty() }

    private fun normalizedLabels(node: AccessibilityNodeInfo): List<String> =
        rawLabels(node).map { LocalCommands.normalize(it) }.filter { it.isNotEmpty() }

    private fun hasLabel(root: AccessibilityNodeInfo, hints: List<String>): Boolean {
        val normalizedHints = hints.map { LocalCommands.normalize(it) }
        return collectNodes(root).any { node ->
            node.isVisibleToUser && normalizedLabels(node).any { label ->
                normalizedHints.any { label.contains(it) }
            }
        }
    }

    /**
     * أول عنصر ظاهر تسميته تحوي أحد التلميحات ولا تحوي مستبعدًا.
     * [exactOnly] للمطابقة التامة (أزرار إرسال/اتصال) حتى لا ننقر عنصرًا عابرًا.
     */
    private fun findByHints(
        root: AccessibilityNodeInfo,
        include: List<String>,
        exclude: List<String>,
        exactOnly: Boolean = false
    ): AccessibilityNodeInfo? {
        val inc = include.map { LocalCommands.normalize(it) }
        val exc = exclude.map { LocalCommands.normalize(it) }
        val matches = collectNodes(root).filter { node ->
            node.isVisibleToUser && !node.isEditable && !node.isPassword &&
                normalizedLabels(node).any { label ->
                    val included = if (exactOnly) label in inc else inc.any { label.contains(it) }
                    included && exc.none { label.contains(it) }
                }
        }
        return matches.minWithOrNull(
            compareBy<AccessibilityNodeInfo> { if (hasClickableAncestor(it)) 0 else 1 }
                .thenBy { boundsHeight(it) }
        )
    }

    /** بحث احتياطي بمعرّف العنصر (viewIdResourceName) عندما تتغير أوصاف TalkBack في واتساب/إيمو/بوتيم. */
    private fun findByViewId(
        root: AccessibilityNodeInfo,
        idSuffixes: List<String>
    ): AccessibilityNodeInfo? {
        val matches = collectNodes(root).filter { node ->
            if (!node.isVisibleToUser || node.isEditable || node.isPassword) return@filter false
            val id = node.viewIdResourceName?.lowercase() ?: return@filter false
            val name = id.substringAfter(":id/", id)
            idSuffixes.any { suf -> name == suf || name.contains(suf) }
        }
        return matches.minWithOrNull(
            compareBy<AccessibilityNodeInfo> { if (hasClickableAncestor(it)) 0 else 1 }
                .thenBy { boundsHeight(it) }
        )
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable) return true
            n = n.parent
        }
        return false
    }

    private fun boundsHeight(node: AccessibilityNodeInfo): Int {
        val r = Rect()
        node.getBoundsInScreen(r)
        return r.height()
    }

    private fun findLabel(node: AccessibilityNodeInfo?, target: String, exact: Boolean, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isVisibleToUser && !node.isPassword) {
            val hit = normalizedLabels(node).any { if (exact) it == target else it.contains(target) }
            if (hit) return node
        }
        for (i in 0 until node.childCount) {
            val found = findLabel(node.getChild(i), target, exact, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isVisibleToUser }

    private fun findScrollable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findScrollable(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        collectNodes(root).firstOrNull { it.isEditable && it.isVisibleToUser && !it.isPassword }

    private fun setFieldText(field: AccessibilityNodeInfo, text: String): Boolean {
        if (field.isPassword) return false
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** نقر عبر ACTION_CLICK فقط؛ لا إحداثيات بكسل ثابتة ولا نقر أعمى. */
    private fun click(node: AccessibilityNodeInfo?): Boolean {
        var n = node
        while (n != null && !n.isClickable) n = n.parent
        if (n == null || !n.isEnabled || !n.isVisibleToUser || n.isPassword) return false
        return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun returnToApp(result: String, message: String = "") {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_RESULT, result)
                    .putExtra(EXTRA_RESULT_MESSAGE, message)
            )
        } catch (e: Exception) {
            // قد يمنع النظام فتح التطبيق من الخلفية؛ النتيجة نُطقت أصلًا
        }
    }

    companion object {
        const val EXTRA_RESULT = "mosaedi_result"
        /** رسالة عربية جاهزة للنطق/العرض مع [RESULT_FAILED] و[RESULT_SENT]. */
        const val EXTRA_RESULT_MESSAGE = "mosaedi_result_message"
        const val RESULT_SENT = "wa_sent"
        const val RESULT_FAILED = "action_failed"
        const val RESULT_LISTEN = "listen_again"
        private const val SHORT_READ_ITEMS = 12
        private const val LONG_READ_ITEMS = 40

        @Volatile var instance: MosaediAccessibilityService? = null
            private set

        /** هل مهمة أتمتة (واتساب/يوتيوب) جارية؟ يستعمله المساعد لتأخير الأمر التالي في سلسلة. */
        fun hasActiveTask(): Boolean = instance?.spec != null || pendingSpec != null
        @Volatile private var pendingSpec: Pair<A11yTaskSpec, Long>? = null

        /**
         * تأكيد إضافي للنقرات الخطرة. على MainActivity تعيينه ليَسأل المستخدم
         * «هل أنت متأكد؟» ثم يستدعي الرد مرة واحدة. إن بقي null تُرفض النقرة.
         */
        @Volatile var dangerousActionConfirmer: ((label: String, proceed: (Boolean) -> Unit) -> Unit)? = null

        /** يُبلَّغ المساعد عندما يجد يوتيوب نتيجة قريبة (>= 50٪) لسؤال المستخدم قبل التشغيل. */
        @Volatile var youtubeSuggestionListener: ((title: String) -> Unit)? = null

        private val SEARCH_HINTS = listOf("بحث", "ابحث", "search")
        private val SEND_HINTS = listOf("إرسال", "ارسال", "send")
        private val CALL_HINTS = listOf("اتصال", "اتصل", "مكالمة", "call")
        private val VOICE_CALL_HINTS = listOf(
            "اتصال صوتي", "مكالمة صوتية", "مكالمه صوتيه", "voice call", "audio call"
        )
        private val VIDEO_CALL_HINTS = listOf(
            "اتصال فيديو", "مكالمة فيديو", "مكالمه فيديو", "video call", "فيديو"
        )
        private val VOICE_ONLY_WORDS = listOf("صوتي", "صوتية", "صوتيه", "voice", "audio")
        private val VIDEO_WORDS = listOf("فيديو", "video")
        private val VOICE_CALL_VIEW_IDS = listOf(
            "voice_call", "audio_call", "menuitem_conversations_voice_call", "call_btn", "action_voice_call"
        )
        private val VIDEO_CALL_VIEW_IDS = listOf(
            "video_call", "menuitem_conversations_video_call", "action_video_call", "btn_video_call"
        )
        private val MENU_HINTS = listOf("المزيد من الخيارات", "more options", "خيارات إضافية")
        private val SKIP_HINTS = listOf("تخطي الإعلان", "تخطي الاعلان", "skip ad", "skip ads", "تخطي", "skip")
        private val CALL_ACTIVE_HINTS = listOf(
            "إنهاء المكالمة", "انهاء المكالمه", "end call", "جارٍ الاتصال", "جار الاتصال",
            "calling", "ringing", "يرن", "مكالمة جارية", "مكالمه جاريه"
        )
        private val PLAYER_HINTS = listOf("إيقاف مؤقت", "ايقاف مؤقت", "pause", "تشغيل", "play")
        private val NOT_REGISTERED_HINTS = listOf(
            "غير موجود على واتساب", "ليس على واتساب", "not on whatsapp",
            "الرقم غير مسجل", "not registered", "غير مسجل في"
        )

        /** يطلب تنفيذ مهمة مؤكدة داخل تطبيق آخر خلال مهلتها (افتراضيًا 15 ثانية). */
        fun expect(taskSpec: A11yTaskSpec) {
            val inst = instance
            if (inst != null) inst.begin(taskSpec)
            else pendingSpec = Pair(
                taskSpec,
                SystemClock.elapsedRealtime() + taskSpec.timeoutMs.coerceIn(5_000L, 20_000L)
            )
        }

        /** واجهة قديمة بلا تحقق من اسم/نص؛ لا تستخدمها لمسارات جديدة. */
        fun expect(t: Task, timeoutMs: Long = 15_000L) {
            val taskSpec = when (t) {
                Task.SEND -> A11yTaskSpec(A11yTaskKind.SEND_MESSAGE, MessengerApp.WHATSAPP, timeoutMs = timeoutMs)
                Task.CALL -> A11yTaskSpec(A11yTaskKind.VOICE_CALL, MessengerApp.WHATSAPP, timeoutMs = timeoutMs)
                Task.PLAY -> A11yTaskSpec(A11yTaskKind.PLAY_YOUTUBE, timeoutMs = timeoutMs)
            }
            expect(taskSpec)
        }

        fun isConnected(): Boolean = instance != null

        fun isEnabled(context: Context): Boolean {
            val setting = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val me = ComponentName(context, MosaediAccessibilityService::class.java)
            return setting.split(':').any { entry ->
                val c = ComponentName.unflattenFromString(entry.trim())
                c != null && c == me
            } || isConnected()
        }
    }
}
