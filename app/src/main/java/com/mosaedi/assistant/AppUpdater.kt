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
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * محدّث التطبيق الذاتي عبر GitHub Releases (بلا أي مكتبة إضافية).
 * - يتحقق من latest.json عند فتح التطبيق وكل 12 ساعة عبر JobScheduler.
 * - ينزّل mosaedi.apk إلى مجلد التطبيق الخاص ويتحقق من الحجم وSHA-256 (إن وُجد).
 * - يعلن التحديث صوتيًا عند الفراغ فقط، ولا يقاطع مكالمة أو جلسة استماع.
 * - يفتح نافذة التثبيت الرسمية للنظام (FileProvider + ACTION_VIEW) بعد تأكيد المستخدم.
 * - كل العمليات محمية بـ try/catch(Throwable) حتى لا ينهار التطبيق أبدًا.
 */
object AppUpdater {
    const val LATEST_JSON_URL =
        "https://github.com/suhaad2297-png/Mosaedi-Android/releases/latest/download/latest.json"
    const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
    const val JOB_ID = 4107
    const val MIN_APK_BYTES = 100_000L
    const val MAX_APK_BYTES = 150L * 1024L * 1024L
    const val ANNOUNCEMENT_TEXT = "يوجد تحديث جديد للمساعد. قل نعم لتثبيته"
    const val PERMISSION_GUIDANCE =
        "لتثبيت التحديث، اسمح لتطبيق مساعدي بتثبيت التطبيقات من هذا المصدر ثم ارجع واضغط ثبّت التحديث."
    const val PERMISSION_DENIED_TEXT =
        "لم يُمنح إذن التثبيت. تقدر تثبّت التحديث أي وقت من الإعدادات."

    private const val PREFS_NAME = "mosaedi_updater"
    private const val K_LAST_CHECK_AT = "last_check_at"
    private const val K_PENDING_CODE = "pending_version_code"
    private const val K_PENDING_NAME = "pending_version_name"
    private const val K_PENDING_NOTES = "pending_notes"
    private const val K_PENDING_PATH = "pending_apk_path"
    private const val K_PENDING_SIZE = "pending_size"
    private const val K_PENDING_SHA256 = "pending_sha256"
    private const val K_ANNOUNCED_CODE = "announced_version_code"
    private const val K_ASKED_INSTALL_PERM = "asked_install_perm"

    private const val UPDATES_DIR = "updates"
    private const val APK_FILE_NAME = "mosaedi-update.apk"
    private const val TMP_FILE_NAME = "mosaedi-update.apk.tmp"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_JSON_BYTES = 32 * 1024

    private val ALLOWED_HOSTS = setOf("github.com", "githubusercontent.com")
    private val checking = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256: String,
        val notes: String
    )

    data class PendingUpdate(
        val versionCode: Int,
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

    fun parseLatestJson(raw: String): UpdateInfo? {
        return try {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_JSON_BYTES) return null
            val obj = JSONObject(trimmed)
            val versionCode = obj.optInt("versionCode", -1)
            val versionName = obj.optString("versionName", "").trim().take(40)
            val downloadUrl = obj.optString("downloadUrl", "").trim()
            if (versionCode <= 0 || versionName.isEmpty() || !isAllowedDownloadUrl(downloadUrl)) {
                return null
            }
            val sizeBytes = when {
                obj.has("sizeBytes") -> obj.optLong("sizeBytes", 0L)
                obj.has("size") -> obj.optLong("size", 0L)
                else -> 0L
            }.coerceAtLeast(0L)
            val shaRaw = obj.optString("sha256", "").trim().lowercase()
            val sha256 = if (shaRaw.isEmpty() || shaRaw.matches(Regex("^[0-9a-f]{64}$"))) shaRaw else return null
            val notes = obj.optString("notes", "").trim().take(400)
            UpdateInfo(
                versionCode = versionCode,
                versionName = versionName,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes,
                sha256 = sha256,
                notes = notes
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun isNewerVersion(currentVersionCode: Int, info: UpdateInfo): Boolean =
        info.versionCode > currentVersionCode

    fun verifyApkFile(file: File, expectedSize: Long, expectedSha256: String): Boolean {
        return try {
            if (!file.exists() || !file.isFile) return false
            val length = file.length()
            if (length < MIN_APK_BYTES || length > MAX_APK_BYTES) return false
            if (expectedSize > 0L && length != expectedSize) return false
            if (expectedSha256.isNotEmpty()) {
                val actual = sha256Hex(file)
                if (!actual.equals(expectedSha256, ignoreCase = true)) return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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

    fun getPendingUpdate(context: Context, currentVersionCode: Int = BuildConfig.VERSION_CODE): PendingUpdate? {
        return try {
            val sp = prefs(context)
            val code = sp.getInt(K_PENDING_CODE, 0)
            val path = sp.getString(K_PENDING_PATH, null) ?: return null
            if (code <= currentVersionCode) {
                clearPendingUpdate(context)
                return null
            }
            val file = File(path)
            val expectedSize = sp.getLong(K_PENDING_SIZE, 0L)
            val expectedSha = sp.getString(K_PENDING_SHA256, "") ?: ""
            if (!verifyApkFile(file, expectedSize, expectedSha)) {
                clearPendingUpdate(context)
                return null
            }
            PendingUpdate(
                versionCode = code,
                versionName = sp.getString(K_PENDING_NAME, "1.0.$code") ?: "1.0.$code",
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
                .remove(K_PENDING_CODE)
                .remove(K_PENDING_NAME)
                .remove(K_PENDING_NOTES)
                .remove(K_PENDING_PATH)
                .remove(K_PENDING_SIZE)
                .remove(K_PENDING_SHA256)
                .apply()
            File(File(app.filesDir, UPDATES_DIR), APK_FILE_NAME).delete()
            File(File(app.filesDir, UPDATES_DIR), TMP_FILE_NAME).delete()
        } catch (_: Throwable) {
        }
    }

    fun shouldAnnounce(context: Context): Boolean {
        return try {
            val pending = getPendingUpdate(context) ?: return false
            val announced = prefs(context).getInt(K_ANNOUNCED_CODE, 0)
            pending.versionCode > announced
        } catch (_: Throwable) {
            false
        }
    }

    fun markAnnounced(context: Context, versionCode: Int) {
        try {
            prefs(context).edit().putInt(K_ANNOUNCED_CODE, versionCode).apply()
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

        val jsonText = downloadText(LATEST_JSON_URL)
            ?: return CheckResult.Failed("تعذر جلب بيانات التحديث")
        sp.edit().putLong(K_LAST_CHECK_AT, now).apply()

        val info = parseLatestJson(jsonText)
            ?: return CheckResult.Failed("ملف التحديث غير صالح")

        if (!isNewerVersion(BuildConfig.VERSION_CODE, info)) {
            clearPendingUpdate(app)
            return CheckResult.UpToDate(BuildConfig.VERSION_NAME)
        }

        // إذا نُزّل هذا الإصدار مسبقًا وسليم لا نعيد تنزيله
        val already = getPendingUpdate(app)
        if (already != null && already.versionCode == info.versionCode) {
            return CheckResult.UpdateReady(already)
        }

        val dir = File(app.filesDir, UPDATES_DIR)
        if (!dir.exists() && !dir.mkdirs()) {
            return CheckResult.Failed("تعذر تجهيز مجلد التحديث")
        }
        val tmpFile = File(dir, TMP_FILE_NAME)
        val finalFile = File(dir, APK_FILE_NAME)
        val ok = downloadApk(info.downloadUrl, tmpFile, info.sizeBytes, info.sha256)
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

        if (!verifyApkFile(finalFile, info.sizeBytes, info.sha256)) {
            try { finalFile.delete() } catch (_: Throwable) {}
            return CheckResult.Failed("ملف التحديث غير مكتمل")
        }

        sp.edit()
            .putInt(K_PENDING_CODE, info.versionCode)
            .putString(K_PENDING_NAME, info.versionName)
            .putString(K_PENDING_NOTES, info.notes)
            .putString(K_PENDING_PATH, finalFile.absolutePath)
            .putLong(K_PENDING_SIZE, info.sizeBytes)
            .putString(K_PENDING_SHA256, info.sha256)
            .apply()

        DebugLog.add(app, "update", "جاهز للتثبيت: ${info.versionName} (${info.versionCode})")
        return CheckResult.UpdateReady(
            PendingUpdate(info.versionCode, info.versionName, info.notes, finalFile)
        )
    }

    private fun openGitHubHttps(rawUrl: String): HttpURLConnection? {
        var current = rawUrl
        repeat(MAX_REDIRECTS + 1) {
            if (!isAllowedDownloadUrl(current)) return null
            val conn = (URL(current).openConnection() as? HttpURLConnection) ?: return null
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "Mosaedi-Android/${BuildConfig.VERSION_NAME}")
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
            conn = openGitHubHttps(url) ?: return null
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

    private fun downloadApk(
        url: String,
        target: File,
        expectedSize: Long,
        expectedSha256: String
    ): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            if (expectedSize > MAX_APK_BYTES) return false
            conn = openGitHubHttps(url) ?: return false
            val digest = MessageDigest.getInstance("SHA-256")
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
                        digest.update(buf, 0, n)
                    }
                    out.flush()
                }
            }
            if (total < MIN_APK_BYTES) return false
            if (expectedSize > 0L && total != expectedSize) return false
            if (expectedSha256.isNotEmpty()) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) return false
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    // ───────── إذن التثبيت وفتح مثبت النظام ─────────

    fun canRequestInstallPackages(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.packageManager.canRequestPackageInstalls()
            } else {
                true
            }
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
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                )
            } else {
                Intent(Settings.ACTION_SECURITY_SETTINGS)
            }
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

/** خدمة خلفية مدمجة (JobScheduler) تفحص التحديثات كل 12 ساعة بلا WorkManager. */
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
