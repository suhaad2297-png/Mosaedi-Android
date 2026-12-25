package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppUpdaterTest {

    private val certA = "c6c318d4e2ae96d6964cfe621dad2059875cf754d117329df17c3b6dfdb263d6"
    private val certB = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

    private fun makeFakeApkBytes(seed: Int = 1): ByteArray =
        ByteArray(AppUpdater.MIN_APK_BYTES.toInt() + 256) { ((it + seed) % 127).toByte() }

    private fun makeReleaseJson(
        tag: String = "v1.0.3",
        size: Long = (AppUpdater.MIN_APK_BYTES + 256L),
        digestField: String? = null,
        sha256AssetUrl: String? = null,
        body: String = "تحسين الاستقرار"
    ): String {
        val digestJson = if (digestField != null) ""","digest":"$digestField"""" else ""
        val shaAssetJson = if (sha256AssetUrl != null) {
            """,{"name":"mosaedi.apk.sha256","size":80,"browser_download_url":"$sha256AssetUrl"}"""
        } else ""
        return """
            {
              "tag_name": "$tag",
              "draft": false,
              "prerelease": false,
              "body": "$body",
              "assets": [
                {
                  "name": "mosaedi.apk",
                  "size": $size,
                  "browser_download_url": "https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/$tag/mosaedi.apk"$digestJson
                }$shaAssetJson
              ]
            }
        """.trimIndent()
    }

    private class MemoryStore : AppUpdater.StateStore {
        var lastCheckedAt: Long = 0L
        var pending: AppUpdater.PendingUpdate? = null
        var pendingSize: Long = 0L
        var clearedCount: Int = 0

        override fun getLastCheckAt(): Long = lastCheckedAt
        override fun setLastCheckAt(timestampMs: Long) { lastCheckedAt = timestampMs }
        override fun getPendingUpdate(currentVersionName: String, currentVersionCode: Long): AppUpdater.PendingUpdate? {
            val p = pending ?: return null
            if (p.versionCode <= currentVersionCode || !AppUpdater.isNewerVersion(currentVersionName, p.versionName)) {
                return null
            }
            if (!AppUpdater.verifyApkFile(p.apkFile, pendingSize)) return null
            return p
        }
        override fun savePendingUpdate(update: AppUpdater.PendingUpdate, expectedSize: Long) {
            pending = update
            pendingSize = expectedSize
        }
        override fun clearPendingUpdate() {
            clearedCount++
            pending?.apkFile?.delete()
            pending = null
            pendingSize = 0L
        }
    }

    private class FakeVerifier(
        private val installed: AppUpdater.ApkIdentity?,
        private val archive: AppUpdater.ApkIdentity?
    ) : AppUpdater.PackageVerifier {
        var archiveCalls: Int = 0
        override fun readInstalledIdentity(): AppUpdater.ApkIdentity? = installed
        override fun readArchiveIdentity(apkFile: File): AppUpdater.ApkIdentity? {
            archiveCalls++
            return archive
        }
    }

    private class FakeTransport(
        private val online: Boolean = true,
        private val jsonResult: AppUpdater.TextFetchResult,
        private val shaAssetResult: AppUpdater.TextFetchResult =
            AppUpdater.TextFetchResult.Error(AppUpdater.FailureKind.INVALID_RELEASE),
        private val downloadHandler: (File, File, Long) -> AppUpdater.DownloadOutcome
    ) : AppUpdater.Transport {
        var downloadCalls: Int = 0
        override fun isOnline(): Boolean = online
        override fun fetchText(url: String, acceptHeader: String?, maxBytes: Int): AppUpdater.TextFetchResult {
            return if (url.endsWith(".sha256")) shaAssetResult else jsonResult
        }
        override fun downloadFile(
            url: String,
            targetTmp: File,
            etagFile: File,
            expectedSize: Long
        ): AppUpdater.DownloadOutcome {
            downloadCalls++
            return downloadHandler(targetTmp, etagFile, expectedSize)
        }
    }

    @Test
    fun compareVersions_numericOrderNotLexicographic() {
        assertTrue(AppUpdater.isNewerVersion("1.0.9", "v1.0.10"))
        assertTrue(AppUpdater.isNewerVersion("1.0.9", "1.0.10"))
        assertTrue(AppUpdater.isNewerVersion("1.9.9", "v2.0.0"))
        assertTrue(AppUpdater.isNewerVersion("0.7.10", "v1.0.1"))
        assertFalse(AppUpdater.isNewerVersion("1.0.10", "v1.0.9"))
        assertFalse(AppUpdater.isNewerVersion("1.0.5", "v1.0.5"))
        assertFalse(AppUpdater.isNewerVersion("1.0.5", "1.0.5.0"))
        assertFalse(AppUpdater.isNewerVersion("1.0.5", "not-a-version"))
        assertEquals(0, AppUpdater.compareVersions("v1.0.2", "1.0.2"))
    }

    @Test
    fun parseGitHubReleaseJson_extractsDigestShaAssetAndBodyChecksum() {
        val sampleHash = "a".repeat(64)
        val bodyHash = "b".repeat(64)
        val shaUrl = "https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.10/mosaedi.apk.sha256"
        val raw = makeReleaseJson(
            tag = "v1.0.10",
            size = 7538788L,
            digestField = "sha256:$sampleHash",
            sha256AssetUrl = shaUrl,
            body = "تحسين صوت النطق\\nSHA-256: $bodyHash"
        )
        val info = AppUpdater.parseGitHubReleaseJson(raw)
        assertNotNull(info)
        assertEquals("v1.0.10", info!!.tagName)
        assertEquals("1.0.10", info.versionName)
        assertEquals(7538788L, info.sizeBytes)
        assertEquals(sampleHash, info.digestSha256)
        assertEquals(shaUrl, info.sha256AssetUrl)
        assertEquals(bodyHash, info.bodySha256)
    }

    @Test
    fun parseGitHubReleaseJson_rejectsDraftPrereleaseMissingAssetOrBadUrl() {
        val draft = """{"tag_name":"v1.0.5","draft":true,"assets":[{"name":"mosaedi.apk","size":200000,"browser_download_url":"https://github.com/a/b/mosaedi.apk"}]}"""
        val pre = """{"tag_name":"v1.0.5","prerelease":true,"assets":[{"name":"mosaedi.apk","size":200000,"browser_download_url":"https://github.com/a/b/mosaedi.apk"}]}"""
        val noApk = """{"tag_name":"v1.0.5","assets":[{"name":"other.zip","size":200000,"browser_download_url":"https://github.com/a/b/other.zip"}]}"""
        val badHost = """{"tag_name":"v1.0.5","assets":[{"name":"mosaedi.apk","size":200000,"browser_download_url":"https://evil.example.com/mosaedi.apk"}]}"""
        val httpUrl = """{"tag_name":"v1.0.5","assets":[{"name":"mosaedi.apk","size":200000,"browser_download_url":"http://github.com/a/b/mosaedi.apk"}]}"""
        val badTag = """{"tag_name":"latest","assets":[{"name":"mosaedi.apk","size":200000,"browser_download_url":"https://github.com/a/b/mosaedi.apk"}]}"""

        assertNull(AppUpdater.parseGitHubReleaseJson(draft))
        assertNull(AppUpdater.parseGitHubReleaseJson(pre))
        assertNull(AppUpdater.parseGitHubReleaseJson(noApk))
        assertNull(AppUpdater.parseGitHubReleaseJson(badHost))
        assertNull(AppUpdater.parseGitHubReleaseJson(httpUrl))
        assertNull(AppUpdater.parseGitHubReleaseJson(badTag))
        assertNull(AppUpdater.parseGitHubReleaseJson("not json"))
        assertNull(AppUpdater.parseGitHubReleaseJson(""))
    }

    @Test
    fun parseSha256FromTextAndBody_supportsStandardFormatsAndRejectsWrongFile() {
        val h = "0123456789abcdef".repeat(4)
        assertEquals(h, AppUpdater.parseSha256FromText(h))
        assertEquals(h, AppUpdater.parseSha256FromText("$h  mosaedi.apk"))
        assertEquals(h, AppUpdater.parseSha256FromText("${h.uppercase()} *mosaedi.apk"))
        assertEquals(h, AppUpdater.parseSha256FromText("sha256:$h"))
        assertNull(AppUpdater.parseSha256FromText("$h  other.apk"))
        assertNull(AppUpdater.parseSha256FromText("not-a-hash"))

        assertEquals(h, AppUpdater.parseSha256FromBody("تحديث جديد\nSHA-256: $h"))
        assertEquals(h, AppUpdater.parseSha256FromBody("checksum=sha256:${h.uppercase()}"))
        assertNull(AppUpdater.parseSha256FromBody("تحديث بدون بصمة"))
    }

    @Test
    fun isAllowedDownloadUrl_acceptsOnlyGithubHttps() {
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.10/mosaedi.apk"))
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://objects.githubusercontent.com/abc/mosaedi.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("http://objects.githubusercontent.com/abc/mosaedi.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("https://github.com.evil.test/mosaedi.apk"))
    }

    @Test
    fun verifyApkFile_checksSizeBoundsAndExactMatch() {
        val tmp = File.createTempFile("mosaedi-test-", ".apk")
        try {
            val data = makeFakeApkBytes()
            tmp.writeBytes(data)
            assertTrue(AppUpdater.verifyApkFile(tmp, data.size.toLong()))
            assertTrue(AppUpdater.verifyApkFile(tmp, 0L))
            assertFalse(AppUpdater.verifyApkFile(tmp, data.size.toLong() + 1L))

            val tiny = File.createTempFile("mosaedi-tiny-", ".apk")
            try {
                tiny.writeBytes(ByteArray(1024))
                assertFalse(AppUpdater.verifyApkFile(tiny, 1024L))
            } finally {
                tiny.delete()
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun verifyApkIntegrity_acceptsValidAndRejectsTamperedOrMissingChecksum() {
        val tmp = File.createTempFile("mosaedi-sha-", ".apk")
        try {
            val data = makeFakeApkBytes()
            tmp.writeBytes(data)
            val expectedHash = AppUpdater.sha256Hex(data)

            assertNull(AppUpdater.verifyApkIntegrity(tmp, data.size.toLong(), expectedHash))
            assertEquals(
                AppUpdater.FailureKind.MISSING_CHECKSUM,
                AppUpdater.verifyApkIntegrity(tmp, data.size.toLong(), null)
            )
            assertEquals(
                AppUpdater.FailureKind.MISSING_CHECKSUM,
                AppUpdater.verifyApkIntegrity(tmp, data.size.toLong(), "bad-hash")
            )

            // عبث ببايت واحد داخل الملف
            val tampered = data.copyOf()
            tampered[500] = (tampered[500].toInt() xor 0xFF).toByte()
            tmp.writeBytes(tampered)
            assertEquals(
                AppUpdater.FailureKind.HASH_MISMATCH,
                AppUpdater.verifyApkIntegrity(tmp, data.size.toLong(), expectedHash)
            )
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun validateApkIdentity_enforcesPackageCertAndVersionCode() {
        val installed = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))

        // إصدار صحيح وموقّع بالشهادة نفسها
        val valid = AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA))
        assertNull(AppUpdater.validateApkIdentity(valid, installed))

        // شهادة توقيع مختلفة
        val wrongCert = AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certB))
        assertEquals(AppUpdater.FailureKind.SIGNATURE_MISMATCH, AppUpdater.validateApkIdentity(wrongCert, installed))

        // شهادة فارغة
        val emptyCert = AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, emptySet())
        assertEquals(AppUpdater.FailureKind.SIGNATURE_MISMATCH, AppUpdater.validateApkIdentity(emptyCert, installed))

        // packageName مختلف
        val wrongPkg = AppUpdater.ApkIdentity("com.evil.clone", 26L, setOf(certA))
        assertEquals(AppUpdater.FailureKind.PACKAGE_MISMATCH, AppUpdater.validateApkIdentity(wrongPkg, installed))

        // versionCode مساوٍ أو أقل
        val equalCode = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))
        val lowerCode = AppUpdater.ApkIdentity("com.mosaedi.assistant", 24L, setOf(certA))
        assertEquals(AppUpdater.FailureKind.OLDER_VERSION_CODE, AppUpdater.validateApkIdentity(equalCode, installed))
        assertEquals(AppUpdater.FailureKind.OLDER_VERSION_CODE, AppUpdater.validateApkIdentity(lowerCode, installed))

        // ملف APK غير مقروء
        assertEquals(AppUpdater.FailureKind.INVALID_APK, AppUpdater.validateApkIdentity(null, installed))
    }

    @Test
    fun checkWithDeps_rejectsMissingChecksumWithoutDownloadingOrUpdatingLastCheckAt() {
        val dir = Files.createTempDirectory("mosaedi-upd-missing").toFile()
        try {
            val store = MemoryStore()
            val transport = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(makeReleaseJson(digestField = null, body = "بلا بصمة")),
                downloadHandler = { _, _, _ -> AppUpdater.DownloadOutcome(true) }
            )
            val installed = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))
            val result = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 1_000_000L,
                store = store, transport = transport, verifier = FakeVerifier(installed, installed)
            )
            assertTrue(result is AppUpdater.CheckResult.Failed)
            assertEquals(AppUpdater.FailureKind.MISSING_CHECKSUM, (result as AppUpdater.CheckResult.Failed).kind)
            assertFalse(result.isRetryable)
            assertEquals(0, transport.downloadCalls)
            assertEquals(0L, store.lastCheckedAt)
            assertFalse(AppUpdater.shouldRescheduleJob(result))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun checkWithDeps_rejectsTamperedOrWrongSignatureAndClearsTempWithoutUpdatingLastCheckAt() {
        val dir = Files.createTempDirectory("mosaedi-upd-sec").toFile()
        try {
            val apkBytes = makeFakeApkBytes()
            val goodHash = AppUpdater.sha256Hex(apkBytes)
            val shaUrl = "https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.3/mosaedi.apk.sha256"
            val installed = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))

            // 1) بصمة غير مطابقة (استخدام ملف mosaedi.apk.sha256)
            val store1 = MemoryStore()
            val transport1 = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(size = apkBytes.size.toLong(), sha256AssetUrl = shaUrl)
                ),
                shaAssetResult = AppUpdater.TextFetchResult.Ok("$goodHash  mosaedi.apk"),
                downloadHandler = { tmp, _, _ ->
                    val tampered = apkBytes.copyOf()
                    tampered[100] = (tampered[100].toInt() xor 0x0F).toByte()
                    tmp.writeBytes(tampered)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val resHash = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 2_000_000L,
                store = store1, transport = transport1,
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA)))
            )
            assertEquals(AppUpdater.FailureKind.HASH_MISMATCH, (resHash as AppUpdater.CheckResult.Failed).kind)
            assertEquals(0L, store1.lastCheckedAt)
            assertEquals(0, dir.listFiles()?.size ?: 0)
            assertFalse(AppUpdater.shouldRescheduleJob(resHash))

            // 2) شهادة توقيع مختلفة
            val store2 = MemoryStore()
            val transport2 = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(size = apkBytes.size.toLong(), digestField = "sha256:$goodHash")
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val resSig = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 3_000_000L,
                store = store2, transport = transport2,
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certB)))
            )
            assertEquals(AppUpdater.FailureKind.SIGNATURE_MISMATCH, (resSig as AppUpdater.CheckResult.Failed).kind)
            assertEquals(0L, store2.lastCheckedAt)
            assertNull(store2.pending)
            assertEquals(0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun checkWithDeps_acceptsValidSignedUpdateAndUpdatesLastCheckAtAndRechecksBeforeInstall() {
        val dir = Files.createTempDirectory("mosaedi-upd-ok").toFile()
        try {
            val apkBytes = makeFakeApkBytes()
            val goodHash = AppUpdater.sha256Hex(apkBytes)
            val installed = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))
            val archive = AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA))
            val store = MemoryStore()
            val transport = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(size = apkBytes.size.toLong(), digestField = "sha256:$goodHash")
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val verifier = FakeVerifier(installed, archive)
            val result = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 4_000_000L,
                store = store, transport = transport, verifier = verifier
            )
            assertTrue(result is AppUpdater.CheckResult.UpdateReady)
            val update = (result as AppUpdater.CheckResult.UpdateReady).update
            assertEquals("1.0.3", update.versionName)
            assertEquals(26L, update.versionCode)
            assertEquals(goodHash, update.sha256)
            assertEquals(4_000_000L, store.lastCheckedAt)
            assertFalse(AppUpdater.shouldRescheduleJob(result))

            // إعادة التحقق قبل فتح المثبت: ينجح على الملف السليم ويفشل فور العبث به
            val okCheck = AppUpdater.verifyApkFileForInstall(update.apkFile, apkBytes.size.toLong(), update.sha256, verifier)
            assertNull(okCheck.first)
            assertEquals(26L, okCheck.second)

            val tampered = apkBytes.copyOf()
            tampered[10] = (tampered[10].toInt() xor 0xFF).toByte()
            update.apkFile.writeBytes(tampered)
            val tamperedCheck = AppUpdater.verifyApkFileForInstall(update.apkFile, apkBytes.size.toLong(), update.sha256, verifier)
            assertEquals(AppUpdater.FailureKind.HASH_MISMATCH, tamperedCheck.first)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun checkWithDeps_networkFailureDoesNotUpdateLastCheckAtAndRequestsJobReschedule() {
        val dir = Files.createTempDirectory("mosaedi-upd-net").toFile()
        try {
            val apkBytes = makeFakeApkBytes()
            val goodHash = AppUpdater.sha256Hex(apkBytes)
            val store = MemoryStore()
            val offline = FakeTransport(
                online = false,
                jsonResult = AppUpdater.TextFetchResult.Ok(makeReleaseJson()),
                downloadHandler = { _, _, _ -> AppUpdater.DownloadOutcome(true) }
            )
            val installed = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))
            val resOffline = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 5_000_000L,
                store = store, transport = offline, verifier = FakeVerifier(installed, installed)
            )
            assertEquals(AppUpdater.CheckResult.NoNetwork, resOffline)
            assertEquals(0L, store.lastCheckedAt)
            assertTrue(AppUpdater.shouldRescheduleJob(resOffline))

            val interrupted = FakeTransport(
                online = true,
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(size = apkBytes.size.toLong(), digestField = "sha256:$goodHash")
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes.copyOfRange(0, 4096))
                    AppUpdater.DownloadOutcome(false, AppUpdater.FailureKind.DOWNLOAD_INTERRUPTED)
                }
            )
            val resDl = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 6_000_000L,
                store = store, transport = interrupted, verifier = FakeVerifier(installed, installed)
            )
            assertTrue(resDl is AppUpdater.CheckResult.Failed)
            assertEquals(AppUpdater.FailureKind.DOWNLOAD_INTERRUPTED, (resDl as AppUpdater.CheckResult.Failed).kind)
            assertEquals(0L, store.lastCheckedAt)
            assertTrue(AppUpdater.shouldRescheduleJob(resDl))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parseContentRangeStart_andNotesVoiceHelpers() {
        assertEquals(4096L, AppUpdater.parseContentRangeStart("bytes 4096-8191/12000"))
        assertEquals(0L, AppUpdater.parseContentRangeStart("bytes 0-100/*"))
        assertNull(AppUpdater.parseContentRangeStart("invalid"))
        assertNull(AppUpdater.parseContentRangeStart(null))

        val pending = AppUpdater.PendingUpdate(
            versionName = "1.0.3",
            versionCode = 26L,
            sha256 = "a".repeat(64),
            notes = "إصلاح صوت النطق وتسريع الرد",
            apkFile = File("mosaedi-update.apk")
        )
        assertTrue(AppUpdater.announcementFor(pending).contains("1.0.3"))
        assertTrue(AppUpdater.notesSpeechFor(pending).contains("إصلاح صوت النطق"))
        assertTrue(AppUpdater.isNotesRequest("ملخص التحديث"))
        assertTrue(AppUpdater.isNotesRequest("ايش الجديد"))
        assertFalse(AppUpdater.isNotesRequest("نعم"))
    }

    @Test
    fun runDownloadRetries_retriesTransientAndCleansUpNonRetryable() {
        val dir = Files.createTempDirectory("mosaedi-upd-retry").toFile()
        try {
            val tmp = File(dir, "mosaedi-update.apk.tmp")
            val etag = File(dir, "mosaedi-update.apk.tmp.etag")

            // 1) خطأ شبكة عابر ثم نجاح في المحاولة الثانية مع إبقاء الملف المؤقت للاستكمال
            var calls = 0
            val ok = AppUpdater.runDownloadRetries(tmp, etag, maxAttempts = 2, retryDelayMs = 0L) { attempt ->
                calls = attempt
                if (attempt == 1) {
                    tmp.writeBytes(ByteArray(1024))
                    etag.writeText("\"etag-1\"")
                    AppUpdater.DownloadOutcome(false, AppUpdater.FailureKind.DOWNLOAD_INTERRUPTED)
                } else {
                    assertTrue(tmp.exists())
                    assertEquals("\"etag-1\"", etag.readText())
                    AppUpdater.DownloadOutcome(true)
                }
            }
            assertTrue(ok.ok)
            assertEquals(2, calls)

            // 2) خطأ أمني/غير قابل لإعادة المحاولة يوقف فورًا وينظّف الملفات المؤقتة
            var secCalls = 0
            val bad = AppUpdater.runDownloadRetries(tmp, etag, maxAttempts = 2, retryDelayMs = 0L) { attempt ->
                secCalls = attempt
                AppUpdater.DownloadOutcome(false, AppUpdater.FailureKind.HASH_MISMATCH)
            }
            assertFalse(bad.ok)
            assertEquals(1, secCalls)
            assertFalse(tmp.exists())
            assertFalse(etag.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
