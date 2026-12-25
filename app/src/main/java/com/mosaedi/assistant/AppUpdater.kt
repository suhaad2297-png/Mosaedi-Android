package com.mosaedi.assistant

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * محدّث التطبيق الذاتي الآمن عبر GitHub Releases API (بلا Actions وبلا مكتبات خارجية).
 * - يتحقق من releases/latest عند فتح التطبيق وكل 12 ساعة عبر JobScheduler.
 * - يستخرج SHA-256 (حقل digest الرسمي، أو ملف mosaedi.apk.sha256، أو وصف الإصدار).
 * - Fail-Closed: يرفض أي إصدار بلا بصمة موثوقة، أو ببصمة غير مطابقة، أو بشهادة توقيع
 *   مختلفة عن التطبيق المثبت، أو بمعرّف حزمة مختلف، أو بـ versionCode غير أعلى.
 * - يعيد محاولة التنزيل حتى مرتين مع دعم HTTP Range للاستكمال، ولا يحدّث وقت آخر فحص عند الفشل.
 * - يعيد التحقق الأمني الكامل من الملف مباشرة قبل فتح مثبّت أندرويد بعد موافقة المستخدم.
 */
object AppUpdater {
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/suhaad2297-png/Mosaedi-Android/releases/latest"
    const val APK_ASSET_NAME = "mosaedi.apk"
    const val SHA256_ASSET_NAME = "mosaedi.apk.sha256"
    const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
    const val JOB_ID = 4107
    const val MIN_APK_BYTES = 100_000L
    const val MAX_APK_BYTES = 150L * 1024L * 1024L
    const val MAX_DOWNLOAD_ATTEMPTS = 2
    const val RETRY_DELAY_MS = 1_500L
    const val ANNOUNCEMENT_TEXT = "يوجد تحديث جديد للمساعد، قل نعم لتثبيته"
    const val PERMISSION_GUIDANCE =
        "لتثبيت التحديث، اسمح لتطبيق مساعدي بتثبيت التطبيقات من هذا المصدر ثم ارجع واضغط ثبّت التحديث."
    const val PERMISSION_DENIED_TEXT =
        "لم يُمنح إذن التثبيت. تقدر تثبّت التحديث أي وقت من الإعدادات."

    private const val PREFS_NAME = "mosaedi_updater"
    internal const val K_LAST_CHECK_AT = "last_check_at"
    private const val K_PENDING_VERSION = "pending_version_name"
    private const val K_PENDING_VERSION_CODE = "pending_version_code"
    private const val K_PENDING_DECLARED_VERSION_CODE = "pending_declared_version_code"
    private const val K_PENDING_SHA256 = "pending_sha256"
    private const val K_PENDING_NOTES = "pending_notes"
    private const val K_PENDING_PATH = "pending_apk_path"
    private const val K_PENDING_SIZE = "pending_size"
    private const val K_ANNOUNCED_VERSION = "announced_version_name"
    private const val K_ANNOUNCED_VERSION_CODE = "announced_version_code"
    private const val K_ASKED_INSTALL_PERM = "asked_install_perm"

    private const val UPDATES_DIR = "updates"
    private const val APK_FILE_NAME = "mosaedi-update.apk"
    private const val TMP_FILE_NAME = "mosaedi-update.apk.tmp"
    private const val TMP_ETAG_FILE_NAME = "mosaedi-update.apk.tmp.etag"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_JSON_BYTES = 512 * 1024
    private const val MAX_CHECKSUM_BYTES = 4 * 1024

    private val ALLOWED_HOSTS = setOf("github.com", "githubusercontent.com")
    private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
    private val BODY_SHA256_REGEX =
        Regex("""(?im)(?:sha-?256|checksum)\s*[:=]\s*(?:sha256:)?\s*([0-9a-fA-F]{64})\b""")
    private val BODY_VERSION_CODE_REGEX =
        Regex("""(?im)(?:version[\s_-]*code|رمز\s*الإصدار)\s*[:=]\s*(\d+)\b""")
    private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)

    private val checking = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()

    enum class FailureKind(val isRetryable: Boolean, val userMessage: String) {
        NO_NETWORK(true, "لا يوجد اتصال بالإنترنت حاليًا."),
        NETWORK_ERROR(true, "تعذّر الاتصال بخادم التحديثات. تحقّق من الإنترنت وأعد المحاولة."),
        RATE_LIMITED(true, "تم بلوغ حد طلبات GitHub مؤقتًا. حاول لاحقًا."),
        SERVER_ERROR(true, "خادم التحديثات غير متاح حاليًا. حاول لاحقًا."),
        DOWNLOAD_INTERRUPTED(true, "انقطع تنزيل التحديث. أعد المحاولة لاستكماله."),
        INVALID_RELEASE(false, "بيانات الإصدار غير مكتملة أو غير صالحة."),
        MISSING_CHECKSUM(false, "رُفض التحديث لأسباب أمنية: لا توجد بصمة SHA-256 موثوقة مرفقة بالإصدار."),
        HASH_MISMATCH(false, "رُفض التحديث لأسباب أمنية: بصمة SHA-256 للملف لا تطابق البصمة المعتمدة."),
        SIGNATURE_MISMATCH(false, "رُفض التحديث لأسباب أمنية: شهادة توقيع التحديث لا تطابق التطبيق المثبت."),
        PACKAGE_MISMATCH(false, "رُفض التحديث لأسباب أمنية: معرّف التطبيق داخل التحديث غير مطابق."),
        OLDER_VERSION_CODE(false, "رُفض التحديث: رقم رمز الإصدار (versionCode) ليس أحدث من النسخة المثبتة."),
        VERSION_CODE_MISMATCH(false, "رُفض التحديث لأسباب أمنية: رقم الإصدار داخل ملف التحديث لا يطابق بيانات الإصدار المعتمدة."),
        INVALID_APK(false, "ملف التحديث تالف أو غير مكتمل."),
        STORAGE_ERROR(false, "تعذّر حفظ ملف التحديث على الجهاز.")
    }

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val notes: String,
        val digestSha256: String? = null,
        val sha256AssetUrl: String? = null,
        val bodySha256: String? = null,
        val versionCode: Long? = null
    )

    enum class ResumeDecision {
        RESUME_APPEND,
        RESTART_FULL,
        REJECT_AND_RESTART
    }

    internal data class OpenedStream(
        val code: Int,
        val etag: String?,
        val contentRange: String?,
        val stream: InputStream?,
        val failure: FailureKind? = null,
        val close: () -> Unit = {}
    )

    data class PendingUpdate(
        val versionName: String,
        val versionCode: Long,
        val sha256: String,
        val notes: String,
        val apkFile: File,
        val declaredVersionCode: Long? = null
    )

    data class ApkIdentity(
        val packageName: String,
        val versionCode: Long,
        val certSha256s: Set<String>
    )

    sealed class CheckResult {
        data class UpdateReady(val update: PendingUpdate) : CheckResult()
        data class UpToDate(val currentVersionName: String) : CheckResult()
        data object NoNetwork : CheckResult()
        data object Skipped : CheckResult()
        data class Failed(
            val kind: FailureKind,
            val reason: String = kind.userMessage
        ) : CheckResult() {
            val isRetryable: Boolean get() = kind.isRetryable
        }
    }

    sealed class InstallOutcome {
        data object Started : InstallOutcome()
        data object NeedsPermission : InstallOutcome()
        data object NoPendingUpdate : InstallOutcome()
        data class Failed(
            val kind: FailureKind,
            val reason: String = kind.userMessage
        ) : InstallOutcome()
    }

    internal sealed class TextFetchResult {
        data class Ok(val text: String) : TextFetchResult()
        data class Error(val kind: FailureKind, val detail: String = kind.userMessage) : TextFetchResult()
    }

    internal data class DownloadOutcome(
        val ok: Boolean,
        val failure: FailureKind? = null,
        val detail: String = ""
    )

    internal interface StateStore {
        fun getLastCheckAt(): Long
        fun setLastCheckAt(timestampMs: Long)
        fun getPendingUpdate(currentVersionName: String, currentVersionCode: Long): PendingUpdate?
        fun savePendingUpdate(update: PendingUpdate, expectedSize: Long)
        fun clearPendingUpdate()
    }

    internal interface Transport {
        fun isOnline(): Boolean
        fun fetchText(url: String, acceptHeader: String?, maxBytes: Int): TextFetchResult
        fun downloadFile(
            url: String,
            targetTmp: File,
            etagFile: File,
            expectedSize: Long
        ): DownloadOutcome
    }

    internal interface PackageVerifier {
        fun readInstalledIdentity(): ApkIdentity?
        fun readArchiveIdentity(apkFile: File): ApkIdentity?
    }

    // ───────── دوال نقية قابلة لاختبار الوحدة على JVM ─────────

    fun announcementFor(update: PendingUpdate): String {
        val base = "يوجد تحديث جديد لمساعدي رقم ${update.versionName}. قل نعم لتثبيته"
        return if (update.notes.isNotBlank()) "$base، أو قل ملخص التحديث لقراءة الجديد." else "$base."
    }

    fun notesSpeechFor(update: PendingUpdate): String {
        val clean = update.notes.replace(Regex("\\s+"), " ").trim().take(350)
        return if (clean.isEmpty()) {
            "لا توجد ملاحظات تفصيلية للإصدار ${update.versionName}."
        } else {
            "ملخص التحديث رقم ${update.versionName}: $clean"
        }
    }

    fun isNotesRequest(normalizedText: String): Boolean {
        val t = normalizedText.trim()
        if (t.isEmpty()) return false
        val keywords = listOf(
            "ملخص التحديث", "ملخص", "ايش الجديد", "وش الجديد", "شنو الجديد",
            "ما الجديد", "الجديد", "التفاصيل", "ملاحظات التحديث", "ملاحظات", "اقرا الملخص"
        )
        return keywords.any { t == it || t.contains(it) }
    }

    fun shouldUpdateLastCheckAt(result: CheckResult): Boolean =
        result is CheckResult.UpToDate || result is CheckResult.UpdateReady

    fun shouldRescheduleJob(result: CheckResult): Boolean =
        result is CheckResult.NoNetwork || (result is CheckResult.Failed && result.isRetryable)

    fun isAllowedDownloadUrl(rawUrl: String): Boolean {
        return try {
            val uri = URI(rawUrl.trim())
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            ALLOWED_HOSTS.any { allowed -> host == allowed || host.endsWith(".$allowed") }
        } catch (_: Throwable) {
            false
        }
    }

    fun normalizeVersionName(tagOrVersion: String): String {
        return tagOrVersion.trim().removePrefix("v").removePrefix("V").trim()
    }

    /** يحوّل نص الإصدار (مثل "v1.0.10") إلى قائمة أرقام، أو null إن لم يكن صالحًا. */
    fun parseVersionParts(tagOrVersion: String): List<Int>? {
        val clean = normalizeVersionName(tagOrVersion)
        if (clean.isEmpty()) return null
        val core = clean.substringBefore('-').substringBefore('+').trim()
        if (core.isEmpty()) return null
        val parts = core.split('.')
        val out = ArrayList<Int>(parts.size)
        for (p in parts) {
            if (p.isEmpty() || !p.all { it in '0'..'9' }) return null
            val num = p.toIntOrNull() ?: return null
            out.add(num)
        }
        return out
    }

    /**
     * يقارن إصدارين مقارنة رقمية: يعيد > 0 إذا كان [remoteTag] أحدث من [currentVersion]،
     * و0 إذا تساويا، و< 0 إذا كان أقدم. (مثال: 1.0.10 أحدث من 1.0.9).
     */
    fun compareVersions(remoteTag: String, currentVersion: String): Int {
        val a = parseVersionParts(remoteTag) ?: return -1
        val b = parseVersionParts(currentVersion) ?: return 1
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val ai = if (i < a.size) a[i] else 0
            val bi = if (i < b.size) b[i] else 0
            if (ai != bi) return ai.compareTo(bi)
        }
        return 0
    }

    fun isNewerVersion(currentVersion: String, remoteTag: String): Boolean =
        parseVersionParts(remoteTag) != null && compareVersions(remoteTag, currentVersion) > 0

    /** يقرأ versionCode من وصف الإصدار إن وُجد (مثال: versionCode: 26). */
    fun parseVersionCodeFromBody(body: String?): Long? {
        if (body.isNullOrBlank()) return null
        val match = BODY_VERSION_CODE_REGEX.find(body) ?: return null
        return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
    }

    /**
     * يحدد توفر تحديث جديد بحيث يكون versionCode هو المرجع الأساسي متى توفر في بيانات الإصدار،
     * مع إبقاء versionName للعرض أو كبديل مؤقت للإصدارات القديمة التي لا تنشر versionCode نصيًا.
     */
    fun isReleaseNewer(
        currentVersionCode: Long,
        currentVersionName: String,
        remoteVersionCode: Long?,
        remoteVersionName: String
    ): Boolean {
        if (remoteVersionCode != null && remoteVersionCode > 0L) {
            return remoteVersionCode > currentVersionCode
        }
        return isNewerVersion(currentVersionName, remoteVersionName)
    }

    /** مقارنة ETag صارمة لاستكمال النطاقات؛ تُرفض الوسوم الضعيفة (W/). */
    fun etagsMatch(savedEtag: String?, responseEtag: String?): Boolean {
        val a = savedEtag?.trim().orEmpty()
        val b = responseEtag?.trim().orEmpty()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a.startsWith("W/") || b.startsWith("W/")) return false
        return a == b
    }

    /** يقرر كيف يتعامل التنزيل مع استجابة الخادم عند وجود ملف جزئي. */
    fun evaluateResumeResponse(
        httpCode: Int,
        resumeFrom: Long,
        savedEtag: String?,
        responseEtag: String?,
        contentRangeHeader: String?
    ): ResumeDecision {
        if (resumeFrom <= 0L) return ResumeDecision.RESTART_FULL
        if (httpCode == HttpURLConnection.HTTP_OK) return ResumeDecision.RESTART_FULL
        if (httpCode != HttpURLConnection.HTTP_PARTIAL) return ResumeDecision.REJECT_AND_RESTART
        val rangeStart = parseContentRangeStart(contentRangeHeader)
        if (rangeStart != resumeFrom) return ResumeDecision.REJECT_AND_RESTART
        val sEtag = savedEtag?.trim()?.takeIf { it.isNotEmpty() }
        val rEtag = responseEtag?.trim()?.takeIf { it.isNotEmpty() }
        if (sEtag != null && rEtag != null && !etagsMatch(sEtag, rEtag)) {
            return ResumeDecision.REJECT_AND_RESTART
        }
        return ResumeDecision.RESUME_APPEND
    }

    /** ينظف بصمة SHA-256 ويعيد 64 محرفًا سداسيًا عشريًا بحروف صغيرة أو null. */
    fun normalizeSha256(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var s = raw.trim().lowercase(Locale.ROOT)
        if (s.startsWith("sha256:")) s = s.removePrefix("sha256:").trim()
        else if (s.startsWith("sha-256:")) s = s.removePrefix("sha-256:").trim()
        if (SHA256_HEX_REGEX.matches(s)) return s
        val firstToken = s.split(Regex("\\s+")).firstOrNull()?.trim().orEmpty()
        return firstToken.takeIf { SHA256_HEX_REGEX.matches(it) }
    }

    /** يقرأ بصمة SHA-256 من محتوى ملف mosaedi.apk.sha256 (بصمة خام أو صيغة sha256sum). */
    fun parseSha256FromText(raw: String?, assetName: String = APK_ASSET_NAME): String? {
        if (raw.isNullOrBlank()) return null
        val lines = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (lines.isEmpty()) return null
        for (line in lines) {
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 2) {
                val fileName = parts[1].removePrefix("*").substringAfterLast('/').trim()
                if (fileName.equals(assetName, ignoreCase = true)) {
                    val hash = normalizeSha256(parts[0])
                    if (hash != null) return hash
                }
            }
        }
        if (lines.size == 1 && lines[0].split(Regex("\\s+")).size == 1) {
            return normalizeSha256(lines[0])
        }
        return null
    }

    /** يقرأ بصمة SHA-256 المعلنة صراحةً داخل وصف الإصدار (SHA-256: ...). */
    fun parseSha256FromBody(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val match = BODY_SHA256_REGEX.find(body) ?: return null
        return normalizeSha256(match.groupValues[1])
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun computeFileSha256(file: File): String? {
        return try {
            if (!file.exists() || !file.isFile) return null
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).buffered().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val digest = md.digest()
            val out = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                out[i * 2] = hex[v ushr 4]
                out[i * 2 + 1] = hex[v and 0x0F]
            }
            String(out)
        } catch (_: Throwable) {
            null
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun verifySha256(actualHex: String?, expectedHex: String?): Boolean {
        val a = normalizeSha256(actualHex) ?: return false
        val e = normalizeSha256(expectedHex) ?: return false
        return MessageDigest.isEqual(hexToBytes(a), hexToBytes(e))
    }

    /** يحلّل ترويسة Content-Range ويعيد بداية البايت المستكمل بعد فحص الحدود، أو null عند عدم الصلاحية. */
    fun parseContentRangeStart(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val m = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val end = m.groupValues[2].toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        val totalRaw = m.groupValues[3]
        if (totalRaw != "*") {
            val total = totalRaw.toLongOrNull() ?: return null
            if (total <= 0L || end >= total) return null
        }
        return start
    }

    /** يحلّل استجابة GitHub Releases API (/releases/latest). */
    fun parseGitHubReleaseJson(raw: String): ReleaseInfo? {
        return try {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_JSON_BYTES) return null
            val obj = JSONObject(trimmed)
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) return null
            val tagName = obj.optString("tag_name", "").trim()
            val versionName = normalizeVersionName(tagName)
            if (parseVersionParts(versionName) == null) return null

            val assets = obj.optJSONArray("assets") ?: return null
            var downloadUrl = ""
            var sizeBytes = 0L
            var digestSha256: String? = null
            var sha256AssetUrl: String? = null

            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val candidateUrl = asset.optString("browser_download_url", "").trim()
                if (!isAllowedDownloadUrl(candidateUrl)) continue
                when {
                    name.equals(APK_ASSET_NAME, ignoreCase = true) && downloadUrl.isEmpty() -> {
                        downloadUrl = candidateUrl
                        sizeBytes = asset.optLong("size", 0L).coerceAtLeast(0L)
                        digestSha256 = normalizeSha256(asset.optString("digest", ""))
                    }
                    name.equals(SHA256_ASSET_NAME, ignoreCase = true) && sha256AssetUrl == null -> {
                        sha256AssetUrl = candidateUrl
                    }
                }
            }
            if (downloadUrl.isEmpty()) return null

            val rawBody = obj.optString("body", "")
            val bodySha256 = parseSha256FromBody(rawBody)
            val bodyVersionCode = parseVersionCodeFromBody(rawBody)
            val notes = rawBody.trim().take(400)
            ReleaseInfo(
                tagName = tagName,
                versionName = versionName,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes,
                notes = notes,
                digestSha256 = digestSha256,
                sha256AssetUrl = sha256AssetUrl,
                bodySha256 = bodySha256,
                versionCode = bodyVersionCode
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** فحص حجم الملف وحدوده فقط. */
    fun verifyApkFile(file: File, expectedSize: Long): Boolean {
        return try {
            if (!file.exists() || !file.isFile) return false
            val length = file.length()
            if (length < MIN_APK_BYTES || length > MAX_APK_BYTES) return false
            if (expectedSize > 0L && length != expectedSize) return false
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** فحص سلامة الملف (Fail-Closed): يتطلب وجود بصمة SHA-256 صالحة ومطابقة + حجم سليم. */
    fun verifyApkIntegrity(file: File, expectedSize: Long, expectedSha256: String?): FailureKind? {
        val expected = normalizeSha256(expectedSha256) ?: return FailureKind.MISSING_CHECKSUM
        if (!verifyApkFile(file, expectedSize)) return FailureKind.INVALID_APK
        val actual = computeFileSha256(file) ?: return FailureKind.INVALID_APK
        return if (verifySha256(actual, expected)) null else FailureKind.HASH_MISMATCH
    }

    /** فحص هوية الـ APK (معرّف الحزمة، بصمة شهادة التوقيع الفعلية، وversionCode مع مطابقة الرقم المعلن/المحفوظ إن توفر). */
    fun validateApkIdentity(
        apk: ApkIdentity?,
        installed: ApkIdentity?,
        expectedVersionCode: Long? = null,
        declaredVersionCode: Long? = null
    ): FailureKind? {
        if (apk == null) return FailureKind.INVALID_APK
        if (installed == null) return FailureKind.SIGNATURE_MISMATCH
        if (apk.packageName != installed.packageName) return FailureKind.PACKAGE_MISMATCH
        if (apk.certSha256s.isEmpty() || installed.certSha256s.isEmpty()) {
            return FailureKind.SIGNATURE_MISMATCH
        }
        if (apk.certSha256s != installed.certSha256s) return FailureKind.SIGNATURE_MISMATCH
        if (apk.versionCode <= installed.versionCode) return FailureKind.OLDER_VERSION_CODE
        if (expectedVersionCode != null && expectedVersionCode > 0L && apk.versionCode != expectedVersionCode) {
            return FailureKind.VERSION_CODE_MISMATCH
        }
        if (declaredVersionCode != null && declaredVersionCode > 0L && apk.versionCode != declaredVersionCode) {
            return FailureKind.VERSION_CODE_MISMATCH
        }
        return null
    }

    // ───────── استخراج هوية وشهادة التوقيع عبر PackageManager (API 26–35) ─────────

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun extractVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private fun extractCertSha256s(info: PackageInfo): Set<String> {
        return try {
            val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                info.signatures
            }
            if (certs.isNullOrEmpty()) return emptySet()
            certs.map { sig -> sha256Hex(sig.toByteArray()) }.toSet()
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun readInstalledIdentity(context: Context): ApkIdentity? {
        return try {
            val pm = context.applicationContext.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(signingFlags().toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, signingFlags())
            }
            val pkg = info.packageName ?: return null
            val certs = extractCertSha256s(info)
            if (certs.isEmpty()) return null
            ApkIdentity(pkg, extractVersionCode(info), certs)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readArchiveIdentity(context: Context, apkFile: File): ApkIdentity? {
        return try {
            if (!apkFile.exists() || !apkFile.isFile) return null
            val pm = context.applicationContext.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(signingFlags().toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, signingFlags())
            } ?: return null
            val pkg = info.packageName ?: return null
            val certs = extractCertSha256s(info)
            if (certs.isEmpty()) return null
            ApkIdentity(pkg, extractVersionCode(info), certs)
        } catch (_: Throwable) {
            null
        }
    }

    private fun androidPackageVerifier(context: Context): PackageVerifier = object : PackageVerifier {
        override fun readInstalledIdentity(): ApkIdentity? = this@AppUpdater.readInstalledIdentity(context)
        override fun readArchiveIdentity(apkFile: File): ApkIdentity? =
            this@AppUpdater.readArchiveIdentity(context, apkFile)
    }

    // ───────── جدولة الفحص الدوري كل 12 ساعة ─────────

    fun schedulePeriodic(context: Context) {
        try {
            val app = context.applicationContext
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(app, AppUpdateJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(CHECK_INTERVAL_MS)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        } catch (_: Throwable) {
            // الجدولة اختيارية ولا يجوز أن توقف التطبيق
        }
    }

    // ───────── حالة التحديث المحفوظ ─────────

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun updatesDir(context: Context): File = File(context.applicationContext.filesDir, UPDATES_DIR)

    private fun cleanupTempFiles(dir: File) {
        try { File(dir, TMP_FILE_NAME).delete() } catch (_: Throwable) {}
        try { File(dir, TMP_ETAG_FILE_NAME).delete() } catch (_: Throwable) {}
    }

    fun getPendingUpdate(
        context: Context,
        currentVersion: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong()
    ): PendingUpdate? {
        return try {
            val sp = prefs(context)
            val versionName = sp.getString(K_PENDING_VERSION, null) ?: return null
            val versionCode = sp.getLong(K_PENDING_VERSION_CODE, 0L)
            val sha256 = normalizeSha256(sp.getString(K_PENDING_SHA256, null))
            val path = sp.getString(K_PENDING_PATH, null) ?: return null
            if (sha256 == null || versionCode <= currentVersionCode) {
                clearPendingUpdate(context)
                return null
            }
            val file = File(path)
            val expectedSize = sp.getLong(K_PENDING_SIZE, 0L)
            if (!verifyApkFile(file, expectedSize)) {
                clearPendingUpdate(context)
                return null
            }
            val declaredCode = sp.getLong(K_PENDING_DECLARED_VERSION_CODE, 0L).takeIf { it > 0L }
            PendingUpdate(
                versionName = versionName,
                versionCode = versionCode,
                sha256 = sha256,
                notes = sp.getString(K_PENDING_NOTES, "") ?: "",
                apkFile = file,
                declaredVersionCode = declaredCode
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun clearPendingUpdate(context: Context) {
        try {
            val app = context.applicationContext
            prefs(app).edit()
                .remove(K_PENDING_VERSION)
                .remove(K_PENDING_VERSION_CODE)
                .remove(K_PENDING_DECLARED_VERSION_CODE)
                .remove(K_PENDING_SHA256)
                .remove(K_PENDING_NOTES)
                .remove(K_PENDING_PATH)
                .remove(K_PENDING_SIZE)
                .apply()
            val dir = updatesDir(app)
            File(dir, APK_FILE_NAME).delete()
            cleanupTempFiles(dir)
        } catch (_: Throwable) {
        }
    }

    fun shouldAnnounce(context: Context): Boolean {
        return try {
            val pending = getPendingUpdate(context) ?: return false
            val sp = prefs(context)
            val announcedCode = sp.getLong(K_ANNOUNCED_VERSION_CODE, 0L)
            if (announcedCode > 0L) return pending.versionCode > announcedCode
            val announced = sp.getString(K_ANNOUNCED_VERSION, "").orEmpty()
            announced.isEmpty() || isNewerVersion(announced, pending.versionName)
        } catch (_: Throwable) {
            false
        }
    }

    fun markAnnounced(context: Context, versionName: String, versionCode: Long = 0L) {
        try {
            prefs(context).edit().apply {
                putString(K_ANNOUNCED_VERSION, normalizeVersionName(versionName))
                if (versionCode > 0L) putLong(K_ANNOUNCED_VERSION_CODE, versionCode)
            }.apply()
        } catch (_: Throwable) {
        }
    }

    // ───────── التحقق والتنزيل ─────────

    fun checkAsync(
        context: Context,
        force: Boolean = false,
        onResult: ((CheckResult) -> Unit)? = null
    ) {
        val app = context.applicationContext
        if (!checking.compareAndSet(false, true)) {
            onResult?.invoke(CheckResult.Skipped)
            return
        }
        executor.execute {
            val result = try {
                checkBlocking(app, force)
            } catch (t: Throwable) {
                CheckResult.Failed(FailureKind.NETWORK_ERROR, t.javaClass.simpleName)
            } finally {
                checking.set(false)
            }
            try {
                onResult?.invoke(result)
            } catch (_: Throwable) {
            }
        }
    }

    fun checkBlocking(context: Context, force: Boolean = false): CheckResult {
        val app = context.applicationContext
        val store = object : StateStore {
            override fun getLastCheckAt(): Long = prefs(app).getLong(K_LAST_CHECK_AT, 0L)
            override fun setLastCheckAt(timestampMs: Long) {
                prefs(app).edit().putLong(K_LAST_CHECK_AT, timestampMs).apply()
            }
            override fun getPendingUpdate(currentVersionName: String, currentVersionCode: Long): PendingUpdate? =
                this@AppUpdater.getPendingUpdate(app, currentVersionName, currentVersionCode)
            override fun savePendingUpdate(update: PendingUpdate, expectedSize: Long) {
                prefs(app).edit().apply {
                    putString(K_PENDING_VERSION, update.versionName)
                    putLong(K_PENDING_VERSION_CODE, update.versionCode)
                    if (update.declaredVersionCode != null && update.declaredVersionCode > 0L) {
                        putLong(K_PENDING_DECLARED_VERSION_CODE, update.declaredVersionCode)
                    } else {
                        remove(K_PENDING_DECLARED_VERSION_CODE)
                    }
                    putString(K_PENDING_SHA256, update.sha256)
                    putString(K_PENDING_NOTES, update.notes)
                    putString(K_PENDING_PATH, update.apkFile.absolutePath)
                    putLong(K_PENDING_SIZE, expectedSize)
                }.apply()
            }
            override fun clearPendingUpdate() {
                this@AppUpdater.clearPendingUpdate(app)
            }
        }
        val transport = object : Transport {
            override fun isOnline(): Boolean = Net.isOnline(app)
            override fun fetchText(url: String, acceptHeader: String?, maxBytes: Int): TextFetchResult =
                downloadText(url, acceptHeader, maxBytes)
            override fun downloadFile(
                url: String,
                targetTmp: File,
                etagFile: File,
                expectedSize: Long
            ): DownloadOutcome = downloadApkWithRetry(url, targetTmp, etagFile, expectedSize)
        }
        return checkWithDeps(
            updatesDir = updatesDir(app),
            currentVersionName = BuildConfig.VERSION_NAME,
            currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
            force = force,
            nowMs = System.currentTimeMillis(),
            store = store,
            transport = transport,
            verifier = androidPackageVerifier(app)
        ).also { result ->
            if (result is CheckResult.UpdateReady) {
                DebugLog.add(app, "update", "جاهز للتثبيت بعد التحقق: ${result.update.versionName} (${result.update.versionCode})")
            } else if (result is CheckResult.Failed) {
                DebugLog.add(app, "update", "فشل التحقق/التنزيل: ${result.kind}")
            }
        }
    }

    internal fun checkWithDeps(
        updatesDir: File,
        currentVersionName: String,
        currentVersionCode: Long,
        force: Boolean,
        nowMs: Long,
        store: StateStore,
        transport: Transport,
        verifier: PackageVerifier
    ): CheckResult {
        if (!force) {
            val last = store.getLastCheckAt()
            if (last > 0L && nowMs - last < CHECK_INTERVAL_MS) {
                val existing = store.getPendingUpdate(currentVersionName, currentVersionCode)
                return if (existing != null) CheckResult.UpdateReady(existing) else CheckResult.Skipped
            }
        }
        if (!transport.isOnline()) return CheckResult.NoNetwork

        val jsonFetch = transport.fetchText(
            LATEST_RELEASE_API_URL,
            acceptHeader = "application/vnd.github+json",
            maxBytes = MAX_JSON_BYTES
        )
        val jsonText = when (jsonFetch) {
            is TextFetchResult.Ok -> jsonFetch.text
            is TextFetchResult.Error -> return CheckResult.Failed(jsonFetch.kind, jsonFetch.detail)
        }

        val info = parseGitHubReleaseJson(jsonText)
            ?: return CheckResult.Failed(FailureKind.INVALID_RELEASE)

        if (!isReleaseNewer(currentVersionCode, currentVersionName, info.versionCode, info.versionName)) {
            store.clearPendingUpdate()
            store.setLastCheckAt(nowMs)
            return CheckResult.UpToDate(currentVersionName)
        }

        // استخراج بصمة SHA-256 بأولوية واضحة (Fail-Closed إن غابت)
        val expectedSha256 = resolveExpectedSha256(info, transport)
        when (expectedSha256) {
            is TextFetchResult.Error -> return CheckResult.Failed(expectedSha256.kind, expectedSha256.detail)
            is TextFetchResult.Ok -> Unit
        }
        val requiredSha256 = expectedSha256.text

        // إن كان نفس الإصدار منزّلًا بالفعل وبنفس البصمة: أعد التحقق الأمني الكامل قبل قبوله
        val already = store.getPendingUpdate(currentVersionName, currentVersionCode)
        val sameRelease = already != null && if (info.versionCode != null && info.versionCode > 0L) {
            already.versionCode == info.versionCode
        } else {
            compareVersions(already.versionName, info.versionName) == 0
        }
        if (already != null && sameRelease && verifySha256(already.sha256, requiredSha256)) {
            val recheck = verifyApkFileForInstall(
                apkFile = already.apkFile,
                expectedSize = already.apkFile.length(),
                expectedSha256 = requiredSha256,
                verifier = verifier,
                expectedVersionCode = already.versionCode,
                declaredVersionCode = info.versionCode
            )
            if (recheck.first == null) {
                store.setLastCheckAt(nowMs)
                return CheckResult.UpdateReady(already)
            }
            store.clearPendingUpdate()
        }

        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            return CheckResult.Failed(FailureKind.STORAGE_ERROR)
        }
        val tmpFile = File(updatesDir, TMP_FILE_NAME)
        val etagFile = File(updatesDir, TMP_ETAG_FILE_NAME)
        val finalFile = File(updatesDir, APK_FILE_NAME)

        val dl = transport.downloadFile(info.downloadUrl, tmpFile, etagFile, info.sizeBytes)
        if (!dl.ok) {
            val kind = dl.failure ?: FailureKind.DOWNLOAD_INTERRUPTED
            // عند فشل أمني أو غير قابل لإعادة المحاولة نحذف الملفات المؤقتة فورًا
            if (!kind.isRetryable) cleanupTempFiles(updatesDir)
            return CheckResult.Failed(kind, dl.detail.ifBlank { kind.userMessage })
        }

        // التحقق الأمني الكامل على الملف المؤقت قبل نقله لموضع التثبيت النهائي
        val integrityErr = verifyApkIntegrity(tmpFile, info.sizeBytes, requiredSha256)
        if (integrityErr != null) {
            cleanupTempFiles(updatesDir)
            store.clearPendingUpdate()
            return CheckResult.Failed(integrityErr)
        }
        val identityPair = verifyApkFileForInstall(
            apkFile = tmpFile,
            expectedSize = info.sizeBytes,
            expectedSha256 = requiredSha256,
            verifier = verifier,
            expectedVersionCode = info.versionCode,
            declaredVersionCode = info.versionCode
        )
        val securityErr = identityPair.first
        if (securityErr != null) {
            cleanupTempFiles(updatesDir)
            store.clearPendingUpdate()
            return CheckResult.Failed(securityErr)
        }

        try {
            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            etagFile.delete()
        } catch (_: Throwable) {
            cleanupTempFiles(updatesDir)
            return CheckResult.Failed(FailureKind.STORAGE_ERROR)
        }

        val pending = PendingUpdate(
            versionName = info.versionName,
            versionCode = identityPair.second,
            sha256 = requiredSha256,
            notes = info.notes,
            apkFile = finalFile,
            declaredVersionCode = info.versionCode
        )
        store.savePendingUpdate(pending, info.sizeBytes)
        store.setLastCheckAt(nowMs)
        return CheckResult.UpdateReady(pending)
    }

    private fun resolveExpectedSha256(info: ReleaseInfo, transport: Transport): TextFetchResult {
        info.digestSha256?.let { return TextFetchResult.Ok(it) }
        val assetUrl = info.sha256AssetUrl
        if (!assetUrl.isNullOrBlank()) {
            when (val fetched = transport.fetchText(assetUrl, acceptHeader = "text/plain", maxBytes = MAX_CHECKSUM_BYTES)) {
                is TextFetchResult.Ok -> {
                    val parsed = parseSha256FromText(fetched.text, APK_ASSET_NAME)
                    if (parsed != null) return TextFetchResult.Ok(parsed)
                }
                is TextFetchResult.Error -> {
                    // أخطاء الشبكة القابلة للإعادة تُرجع كما هي لتجنب وسمها كمفقودة
                    if (fetched.kind.isRetryable) return fetched
                }
            }
        }
        info.bodySha256?.let { return TextFetchResult.Ok(it) }
        return TextFetchResult.Error(FailureKind.MISSING_CHECKSUM)
    }

    internal fun verifyApkFileForInstall(
        apkFile: File,
        expectedSize: Long,
        expectedSha256: String?,
        verifier: PackageVerifier,
        expectedVersionCode: Long? = null,
        declaredVersionCode: Long? = null
    ): Pair<FailureKind?, Long> {
        val integrityErr = verifyApkIntegrity(apkFile, expectedSize, expectedSha256)
        if (integrityErr != null) return integrityErr to 0L
        val installed = verifier.readInstalledIdentity()
        val archive = verifier.readArchiveIdentity(apkFile)
        val idErr = validateApkIdentity(
            apk = archive,
            installed = installed,
            expectedVersionCode = expectedVersionCode,
            declaredVersionCode = declaredVersionCode
        )
        if (idErr != null) return idErr to 0L
        return null to (archive?.versionCode ?: 0L)
    }

    private fun openGitHubHttps(
        rawUrl: String,
        acceptHeader: String? = null,
        rangeStart: Long = 0L,
        expectedEtag: String? = null
    ): Pair<HttpURLConnection?, FailureKind?> {
        var current = rawUrl
        var sendRange = rangeStart > 0L
        repeat(MAX_REDIRECTS + 1) {
            if (!isAllowedDownloadUrl(current)) return null to FailureKind.INVALID_RELEASE
            val conn = (URL(current).openConnection() as? HttpURLConnection)
                ?: return null to FailureKind.NETWORK_ERROR
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "Mosaedi-Android/${BuildConfig.VERSION_NAME}")
            if (acceptHeader != null) conn.setRequestProperty("Accept", acceptHeader)
            if (sendRange) {
                conn.setRequestProperty("Range", "bytes=$rangeStart-")
                if (!expectedEtag.isNullOrBlank()) {
                    conn.setRequestProperty("If-Range", expectedEtag)
                }
            }
            conn.connect()
            val code = conn.responseCode
            when {
                code in 300..399 -> {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) return null to FailureKind.INVALID_RELEASE
                    current = URI(current).resolve(loc).toString()
                }
                code == HttpURLConnection.HTTP_PARTIAL || code in 200..299 -> return conn to null
                code == 429 -> {
                    conn.disconnect()
                    return null to FailureKind.RATE_LIMITED
                }
                code == 403 -> {
                    val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.trim()
                    conn.disconnect()
                    return null to (if (remaining == "0") FailureKind.RATE_LIMITED else FailureKind.SERVER_ERROR)
                }
                code == 416 -> {
                    // نطاق غير صالح: اترك المتصل ينظف الملف المؤقت ويعيد التنزيل من البداية
                    conn.disconnect()
                    return null to FailureKind.DOWNLOAD_INTERRUPTED
                }
                code in 500..599 -> {
                    conn.disconnect()
                    return null to FailureKind.SERVER_ERROR
                }
                else -> {
                    conn.disconnect()
                    return null to FailureKind.INVALID_RELEASE
                }
            }
        }
        return null to FailureKind.NETWORK_ERROR
    }

    private fun downloadText(url: String, acceptHeader: String?, maxBytes: Int): TextFetchResult {
        var conn: HttpURLConnection? = null
        return try {
            val (opened, err) = openGitHubHttps(url, acceptHeader = acceptHeader)
            if (opened == null) {
                return TextFetchResult.Error(err ?: FailureKind.NETWORK_ERROR)
            }
            conn = opened
            conn.inputStream.buffered().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        return TextFetchResult.Error(FailureKind.INVALID_RELEASE)
                    }
                    out.write(buf, 0, n)
                }
                TextFetchResult.Ok(out.toString(Charsets.UTF_8.name()))
            }
        } catch (_: Throwable) {
            TextFetchResult.Error(FailureKind.NETWORK_ERROR)
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    internal fun runDownloadRetries(
        target: File,
        etagFile: File,
        maxAttempts: Int = MAX_DOWNLOAD_ATTEMPTS,
        retryDelayMs: Long = RETRY_DELAY_MS,
        attemptFn: (Int) -> DownloadOutcome
    ): DownloadOutcome {
        var lastOutcome = DownloadOutcome(false, FailureKind.DOWNLOAD_INTERRUPTED)
        for (attempt in 1..maxAttempts) {
            lastOutcome = attemptFn(attempt)
            if (lastOutcome.ok) return lastOutcome
            val fail = lastOutcome.failure ?: FailureKind.DOWNLOAD_INTERRUPTED
            if (!fail.isRetryable) {
                try { target.delete() } catch (_: Throwable) {}
                try { etagFile.delete() } catch (_: Throwable) {}
                return lastOutcome
            }
            if (attempt < maxAttempts && retryDelayMs > 0L) {
                try { Thread.sleep(retryDelayMs) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return lastOutcome
                }
            }
        }
        return lastOutcome
    }

    private fun downloadApkWithRetry(
        url: String,
        target: File,
        etagFile: File,
        expectedSize: Long
    ): DownloadOutcome {
        if (expectedSize > MAX_APK_BYTES) {
            return DownloadOutcome(false, FailureKind.INVALID_APK)
        }
        return runDownloadRetries(target, etagFile) {
            downloadApkAttempt(url, target, etagFile, expectedSize)
        }
    }

    private fun downloadApkAttempt(
        url: String,
        target: File,
        etagFile: File,
        expectedSize: Long
    ): DownloadOutcome = downloadApkAttemptWithOpener(
        target = target,
        etagFile = etagFile,
        expectedSize = expectedSize,
        allowRestartOnReject = true
    ) { resumeFrom, expectedEtag ->
        val (opened, err) = openGitHubHttps(
            rawUrl = url,
            rangeStart = resumeFrom,
            expectedEtag = expectedEtag
        )
        if (opened == null) {
            OpenedStream(
                code = if (resumeFrom > 0L && err == FailureKind.DOWNLOAD_INTERRUPTED) 416 else 0,
                etag = null,
                contentRange = null,
                stream = null,
                failure = err ?: FailureKind.NETWORK_ERROR
            )
        } else {
            OpenedStream(
                code = opened.responseCode,
                etag = opened.getHeaderField("ETag")?.trim()?.ifEmpty { null },
                contentRange = opened.getHeaderField("Content-Range")?.trim()?.ifEmpty { null },
                stream = opened.inputStream,
                close = { try { opened.disconnect() } catch (_: Throwable) {} }
            )
        }
    }

    internal fun downloadApkAttemptWithOpener(
        target: File,
        etagFile: File,
        expectedSize: Long,
        allowRestartOnReject: Boolean = true,
        openStream: (resumeFrom: Long, expectedEtag: String?) -> OpenedStream
    ): DownloadOutcome {
        var opened: OpenedStream? = null
        return try {
            val savedEtag = try {
                if (etagFile.exists()) etagFile.readText(Charsets.UTF_8).trim().ifEmpty { null } else null
            } catch (_: Throwable) { null }
            val existingBytes = if (target.exists() && target.isFile) target.length() else 0L
            val canResume = existingBytes in 1 until MAX_APK_BYTES &&
                (expectedSize <= 0L || existingBytes < expectedSize)
            val resumeFrom = if (canResume) existingBytes else 0L
            if (existingBytes > 0L && !canResume) {
                try { target.delete() } catch (_: Throwable) {}
                try { etagFile.delete() } catch (_: Throwable) {}
            }

            opened = openStream(resumeFrom, if (resumeFrom > 0L) savedEtag else null)
            if (opened.stream == null) {
                val fail = opened.failure ?: FailureKind.NETWORK_ERROR
                if (resumeFrom > 0L && (opened.code == 416 || fail == FailureKind.DOWNLOAD_INTERRUPTED)) {
                    opened.close()
                    opened = null
                    try { target.delete() } catch (_: Throwable) {}
                    try { etagFile.delete() } catch (_: Throwable) {}
                    if (allowRestartOnReject) {
                        return downloadApkAttemptWithOpener(
                            target = target,
                            etagFile = etagFile,
                            expectedSize = expectedSize,
                            allowRestartOnReject = false,
                            openStream = openStream
                        )
                    }
                }
                return DownloadOutcome(false, fail)
            }

            val decision = evaluateResumeResponse(
                httpCode = opened.code,
                resumeFrom = resumeFrom,
                savedEtag = savedEtag,
                responseEtag = opened.etag,
                contentRangeHeader = opened.contentRange
            )
            if (decision == ResumeDecision.REJECT_AND_RESTART) {
                opened.close()
                opened = null
                try { target.delete() } catch (_: Throwable) {}
                try { etagFile.delete() } catch (_: Throwable) {}
                return if (allowRestartOnReject) {
                    downloadApkAttemptWithOpener(
                        target = target,
                        etagFile = etagFile,
                        expectedSize = expectedSize,
                        allowRestartOnReject = false,
                        openStream = openStream
                    )
                } else {
                    DownloadOutcome(false, FailureKind.DOWNLOAD_INTERRUPTED)
                }
            }

            val append = decision == ResumeDecision.RESUME_APPEND
            if (!append) {
                try { target.delete() } catch (_: Throwable) {}
                if (!opened.etag.isNullOrBlank()) {
                    try { etagFile.writeText(opened.etag, Charsets.UTF_8) } catch (_: Throwable) {}
                } else {
                    try { etagFile.delete() } catch (_: Throwable) {}
                }
            } else if (savedEtag == null && !opened.etag.isNullOrBlank()) {
                try { etagFile.writeText(opened.etag, Charsets.UTF_8) } catch (_: Throwable) {}
            }

            var total = if (append) resumeFrom else 0L
            opened.stream.buffered().use { input ->
                FileOutputStream(target, append).buffered().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_APK_BYTES) {
                            return DownloadOutcome(false, FailureKind.INVALID_APK)
                        }
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
            if (total < MIN_APK_BYTES) {
                return DownloadOutcome(false, FailureKind.INVALID_APK)
            }
            if (expectedSize > 0L && total != expectedSize) {
                return DownloadOutcome(false, FailureKind.DOWNLOAD_INTERRUPTED)
            }
            DownloadOutcome(true)
        } catch (_: Throwable) {
            DownloadOutcome(false, FailureKind.DOWNLOAD_INTERRUPTED)
        } finally {
            try { opened?.close?.invoke() } catch (_: Throwable) {}
        }
    }

    // ───────── إذن التثبيت وفتح مثبت النظام ─────────

    fun canRequestInstallPackages(context: Context): Boolean {
        return try {
            context.packageManager.canRequestPackageInstalls()
        } catch (_: Throwable) {
            false
        }
    }

    fun shouldAskInstallPermission(context: Context): Boolean {
        return !canRequestInstallPackages(context) &&
            !prefs(context).getBoolean(K_ASKED_INSTALL_PERM, false)
    }

    fun markInstallPermissionAsked(context: Context) {
        try {
            prefs(context).edit().putBoolean(K_ASKED_INSTALL_PERM, true).apply()
        } catch (_: Throwable) {
        }
    }

    fun openInstallPermissionSettings(context: Context): Boolean {
        return try {
            markInstallPermissionAsked(context)
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    internal fun prepareInstallOutcome(
        pending: PendingUpdate?,
        expectedSize: Long,
        verifier: PackageVerifier,
        canInstallPackages: Boolean,
        clearPending: () -> Unit,
        onSecurityRejected: (FailureKind) -> Unit = {},
        launchInstaller: (PendingUpdate) -> Unit
    ): InstallOutcome {
        if (pending == null) return InstallOutcome.NoPendingUpdate
        val (securityErr, _) = verifyApkFileForInstall(
            apkFile = pending.apkFile,
            expectedSize = expectedSize,
            expectedSha256 = pending.sha256,
            verifier = verifier,
            expectedVersionCode = pending.versionCode,
            declaredVersionCode = pending.declaredVersionCode
        )
        if (securityErr != null) {
            clearPending()
            onSecurityRejected(securityErr)
            return InstallOutcome.Failed(securityErr)
        }
        if (!canInstallPackages) return InstallOutcome.NeedsPermission
        launchInstaller(pending)
        return InstallOutcome.Started
    }

    /** يعيد التحقق الكامل (SHA-256 + معرّف الحزمة + شهادة التوقيع + تطابق versionCode) مباشرة قبل التثبيت. */
    fun installUpdate(context: Context): InstallOutcome {
        return try {
            val pending = getPendingUpdate(context)
            val expectedSize = prefs(context).getLong(K_PENDING_SIZE, 0L)
            prepareInstallOutcome(
                pending = pending,
                expectedSize = expectedSize,
                verifier = androidPackageVerifier(context),
                canInstallPackages = canRequestInstallPackages(context),
                clearPending = { clearPendingUpdate(context) },
                onSecurityRejected = { err ->
                    DebugLog.add(context, "update", "رُفض التثبيت قبل فتح المثبت: $err")
                },
                launchInstaller = { validPending ->
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        validPending.apkFile
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                }
            )
        } catch (t: Throwable) {
            InstallOutcome.Failed(FailureKind.INVALID_APK, t.javaClass.simpleName)
        }
    }
}

/** خدمة خلفية مدمجة (JobScheduler) تفحص التحديثات كل 12 ساعة وتعيد الجدولة فقط لأخطاء الشبكة. */
class AppUpdateJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            AppUpdater.checkAsync(applicationContext, force = false) { result ->
                try {
                    jobFinished(params, AppUpdater.shouldRescheduleJob(result))
                } catch (_: Throwable) {
                }
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
