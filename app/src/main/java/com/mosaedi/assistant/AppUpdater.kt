package com.mosaedi.assistant

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * محدّث التطبيق الذاتي المجاني عبر GitHub Releases API (بلا Actions وبلا مكتبات خارجية).
 * - يتحقق من releases/latest عند فتح التطبيق وكل 12 ساعة عبر JobScheduler.
 * - يقرأ tag_name والأصل mosaedi.apk (browser_download_url وsize) وbody كملاحظات.
 * - يقارن الإصدارات رقميًا (1.0.10 أحدث من 1.0.9).
 * - ينزّل APK إلى مجلد التطبيق الخاص ويتحقق من الحجم، ثم يعلن صوتيًا عند الفراغ فقط.
 * - يفتح مثبت النظام الرسمي عبر FileProvider بعد تأكيد المستخدم.
 * - أي خطأ شبكة أو ملف يُتجاهل بصمت (try/catch Throwable) ولا ينهار التطبيق أبدًا.
 */
object AppUpdater {
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/suhaad2297-png/Mosaedi-Android/releases/latest"
    const val APK_ASSET_NAME = "mosaedi.apk"
    const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
    const val JOB_ID = 4107
    const val MIN_APK_BYTES = 100_000L
    const val MAX_APK_BYTES = 150L * 1024L * 1024L
    const val ANNOUNCEMENT_TEXT = "يوجد تحديث جديد للمساعد، قل نعم لتثبيته"
    const val PERMISSION_GUIDANCE =
        "لتثبيت التحديث، اسمح لتطبيق مساعدي بتثبيت التطبيقات من هذا المصدر ثم ارجع واضغط ثبّت التحديث."
    const val PERMISSION_DENIED_TEXT =
        "لم يُمنح إذن التثبيت. تقدر تثبّت التحديث أي وقت من الإعدادات."

    private const val PREFS_NAME = "mosaedi_updater"
    private const val K_LAST_CHECK_AT = "last_check_at"
    private const val K_PENDING_VERSION = "pending_version_name"
    private const val K_PENDING_NOTES = "pending_notes"
    private const val K_PENDING_PATH = "pending_apk_path"
    private const val K_PENDING_SIZE = "pending_size"
    private const val K_ANNOUNCED_VERSION = "announced_version_name"
    private const val K_ASKED_INSTALL_PERM = "asked_install_perm"

    private const val UPDATES_DIR = "updates"
    private const val APK_FILE_NAME = "mosaedi-update.apk"
    private const val TMP_FILE_NAME = "mosaedi-update.apk.tmp"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_JSON_BYTES = 512 * 1024

    private val ALLOWED_HOSTS = setOf("github.com", "githubusercontent.com")
    private val checking = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val notes: String
    )

    data class PendingUpdate(
        val versionName: String,
        val notes: String,
        val apkFile: File
    )

    sealed class CheckResult {
        data class UpdateReady(val update: PendingUpdate) : CheckResult()
        data class UpToDate(val currentVersionName: String) : CheckResult()
        data object NoNetwork : CheckResult()
        data object Skipped : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    sealed class InstallOutcome {
        data object Started : InstallOutcome()
        data object NeedsPermission : InstallOutcome()
        data object NoPendingUpdate : InstallOutcome()
        data class Failed(val reason: String) : InstallOutcome()
    }

    // ───────── دوال نقية قابلة لاختبار الوحدة على JVM ─────────

    fun isAllowedDownloadUrl(rawUrl: String): Boolean {
        return try {
            val uri = URI(rawUrl.trim())
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase() ?: return false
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
        // تجاهل أي لاحقة اختيارية مثل -beta أو +build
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
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                if (name.equals(APK_ASSET_NAME, ignoreCase = true)) {
                    val candidateUrl = asset.optString("browser_download_url", "").trim()
                    if (isAllowedDownloadUrl(candidateUrl)) {
                        downloadUrl = candidateUrl
                        sizeBytes = asset.optLong("size", 0L).coerceAtLeast(0L)
                        break
                    }
                }
            }
            if (downloadUrl.isEmpty()) return null

            val notes = obj.optString("body", "").trim().take(400)
            ReleaseInfo(
                tagName = tagName,
                versionName = versionName,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes,
                notes = notes
            )
        } catch (_: Throwable) {
            null
        }
    }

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

    fun getPendingUpdate(context: Context, currentVersion: String = BuildConfig.VERSION_NAME): PendingUpdate? {
        return try {
            val sp = prefs(context)
            val versionName = sp.getString(K_PENDING_VERSION, null) ?: return null
            val path = sp.getString(K_PENDING_PATH, null) ?: return null
            if (!isNewerVersion(currentVersion, versionName)) {
                clearPendingUpdate(context)
                return null
            }
            val file = File(path)
            val expectedSize = sp.getLong(K_PENDING_SIZE, 0L)
            if (!verifyApkFile(file, expectedSize)) {
                clearPendingUpdate(context)
                return null
            }
            PendingUpdate(
                versionName = versionName,
                notes = sp.getString(K_PENDING_NOTES, "") ?: "",
                apkFile = file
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
                .remove(K_PENDING_NOTES)
                .remove(K_PENDING_PATH)
                .remove(K_PENDING_SIZE)
                .apply()
            File(File(app.filesDir, UPDATES_DIR), APK_FILE_NAME).delete()
            File(File(app.filesDir, UPDATES_DIR), TMP_FILE_NAME).delete()
        } catch (_: Throwable) {
        }
    }

    fun shouldAnnounce(context: Context): Boolean {
        return try {
            val pending = getPendingUpdate(context) ?: return false
            val announced = prefs(context).getString(K_ANNOUNCED_VERSION, "").orEmpty()
            announced.isEmpty() || isNewerVersion(announced, pending.versionName)
        } catch (_: Throwable) {
            false
        }
    }

    fun markAnnounced(context: Context, versionName: String) {
        try {
            prefs(context).edit()
                .putString(K_ANNOUNCED_VERSION, normalizeVersionName(versionName))
                .apply()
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
                CheckResult.Failed(t.javaClass.simpleName)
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
        val sp = prefs(app)
        val now = System.currentTimeMillis()
        if (!force) {
            val last = sp.getLong(K_LAST_CHECK_AT, 0L)
            if (last > 0L && now - last < CHECK_INTERVAL_MS) {
                val existing = getPendingUpdate(app)
                return if (existing != null) CheckResult.UpdateReady(existing) else CheckResult.Skipped
            }
        }
        if (!Net.isOnline(app)) return CheckResult.NoNetwork

        val jsonText = downloadText(LATEST_RELEASE_API_URL)
            ?: return CheckResult.Failed("تعذر جلب بيانات التحديث")
        sp.edit().putLong(K_LAST_CHECK_AT, now).apply()

        val info = parseGitHubReleaseJson(jsonText)
            ?: return CheckResult.Failed("بيانات الإصدار غير مكتملة")

        if (!isNewerVersion(BuildConfig.VERSION_NAME, info.versionName)) {
            clearPendingUpdate(app)
            return CheckResult.UpToDate(BuildConfig.VERSION_NAME)
        }

        val already = getPendingUpdate(app)
        if (already != null && compareVersions(already.versionName, info.versionName) == 0) {
            return CheckResult.UpdateReady(already)
        }

        val dir = File(app.filesDir, UPDATES_DIR)
        if (!dir.exists() && !dir.mkdirs()) {
            return CheckResult.Failed("تعذر تجهيز مجلد التحديث")
        }
        val tmpFile = File(dir, TMP_FILE_NAME)
        val finalFile = File(dir, APK_FILE_NAME)
        val ok = downloadApk(info.downloadUrl, tmpFile, info.sizeBytes)
        if (!ok) {
            try { tmpFile.delete() } catch (_: Throwable) {}
            return CheckResult.Failed("تعذر تنزيل التحديث أو الملف تالف")
        }
        try {
            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (_: Throwable) {
            try { tmpFile.delete() } catch (_: Throwable) {}
            return CheckResult.Failed("تعذر حفظ ملف التحديث")
        }

        if (!verifyApkFile(finalFile, info.sizeBytes)) {
            try { finalFile.delete() } catch (_: Throwable) {}
            return CheckResult.Failed("ملف التحديث غير مكتمل")
        }

        sp.edit()
            .putString(K_PENDING_VERSION, info.versionName)
            .putString(K_PENDING_NOTES, info.notes)
            .putString(K_PENDING_PATH, finalFile.absolutePath)
            .putLong(K_PENDING_SIZE, info.sizeBytes)
            .apply()

        DebugLog.add(app, "update", "جاهز للتثبيت: ${info.versionName}")
        return CheckResult.UpdateReady(
            PendingUpdate(info.versionName, info.notes, finalFile)
        )
    }

    private fun openGitHubHttps(rawUrl: String, acceptHeader: String? = null): HttpURLConnection? {
        var current = rawUrl
        repeat(MAX_REDIRECTS + 1) {
            if (!isAllowedDownloadUrl(current)) return null
            val conn = (URL(current).openConnection() as? HttpURLConnection) ?: return null
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "Mosaedi-Android/${BuildConfig.VERSION_NAME}")
            if (acceptHeader != null) conn.setRequestProperty("Accept", acceptHeader)
            conn.connect()
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return null
                current = URI(current).resolve(loc).toString()
            } else {
                if (code !in 200..299) {
                    conn.disconnect()
                    return null
                }
                return conn
            }
        }
        return null
    }

    private fun downloadText(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openGitHubHttps(url, acceptHeader = "application/vnd.github+json") ?: return null
            conn.inputStream.buffered().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_JSON_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun downloadApk(url: String, target: File, expectedSize: Long): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            if (expectedSize > MAX_APK_BYTES) return false
            conn = openGitHubHttps(url) ?: return false
            var total = 0L
            conn.inputStream.buffered().use { input ->
                FileOutputStream(target).buffered().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_APK_BYTES) return false
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
            total >= MIN_APK_BYTES && (expectedSize <= 0L || total == expectedSize)
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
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

    fun installUpdate(context: Context): InstallOutcome {
        return try {
            val pending = getPendingUpdate(context) ?: return InstallOutcome.NoPendingUpdate
            if (!canRequestInstallPackages(context)) return InstallOutcome.NeedsPermission
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                pending.apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallOutcome.Started
        } catch (t: Throwable) {
            InstallOutcome.Failed(t.javaClass.simpleName)
        }
    }
}

/** خدمة خلفية مدمجة (JobScheduler) تفحص التحديثات كل 12 ساعة بلا مكتبات ثقيلة. */
class AppUpdateJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            AppUpdater.checkAsync(applicationContext, force = false) {
                try {
                    jobFinished(params, false)
                } catch (_: Throwable) {
                }
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
