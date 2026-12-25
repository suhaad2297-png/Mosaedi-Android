package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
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
            if (p.versionCode <= currentVersionCode) {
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

    @Test
    fun versionCodeIsPrimaryForUpdateDetection_evenWhenVersionNameMatchesOrIsHigher() {
        val dir = Files.createTempDirectory("mosaedi-upd-vcode").toFile()
        try {
            val apkBytes = makeFakeApkBytes(seed = 7)
            val goodHash = AppUpdater.sha256Hex(apkBytes)
            val installed = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))

            // 1) ارتفاع versionCode مع بقاء versionName مطابقًا (1.0.2) -> يجب اكتشاف التحديث
            assertTrue(AppUpdater.isReleaseNewer(25L, "1.0.2", 26L, "1.0.2"))
            val storeHigher = MemoryStore()
            val trHigher = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(
                        tag = "v1.0.2",
                        size = apkBytes.size.toLong(),
                        digestField = "sha256:$goodHash",
                        body = "تحديث أمني\\nversionCode: 26"
                    )
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val resHigher = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 10_000L,
                store = storeHigher, transport = trHigher,
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA)))
            )
            assertTrue(resHigher is AppUpdater.CheckResult.UpdateReady)
            assertEquals(26L, (resHigher as AppUpdater.CheckResult.UpdateReady).update.versionCode)
            assertEquals(1, trHigher.downloadCalls)

            // 2) versionCode مساوٍ للإصدار المثبت رغم ارتفاع versionName -> لا يُعامل كتحديث ولا يُنزّل
            assertFalse(AppUpdater.isReleaseNewer(25L, "1.0.2", 25L, "1.0.9"))
            val storeEqual = MemoryStore()
            val trEqual = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(tag = "v1.0.9", body = "versionCode: 25")
                ),
                downloadHandler = { _, _, _ -> AppUpdater.DownloadOutcome(true) }
            )
            val resEqual = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 11_000L,
                store = storeEqual, transport = trEqual,
                verifier = FakeVerifier(installed, installed)
            )
            assertTrue(resEqual is AppUpdater.CheckResult.UpToDate)
            assertEquals(0, trEqual.downloadCalls)

            // 3) versionCode أقل من المثبت رغم ارتفاع versionName -> لا يُعامل كتحديث ولا يُنزّل
            assertFalse(AppUpdater.isReleaseNewer(25L, "1.0.2", 24L, "2.0.0"))
            val storeLower = MemoryStore()
            val trLower = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(tag = "v2.0.0", body = "versionCode=24")
                ),
                downloadHandler = { _, _, _ -> AppUpdater.DownloadOutcome(true) }
            )
            val resLower = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 12_000L,
                store = storeLower, transport = trLower,
                verifier = FakeVerifier(installed, installed)
            )
            assertTrue(resLower is AppUpdater.CheckResult.UpToDate)
            assertEquals(0, trLower.downloadCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resumeValidation_handlesMatchingEtagMismatchBadRangeHttp200AndHttp416() {
        val dir = Files.createTempDirectory("mosaedi-upd-etag").toFile()
        try {
            val fullData = makeFakeApkBytes(seed = 3)
            val splitAt = 20_000
            val part1 = fullData.copyOfRange(0, splitAt)
            val part2 = fullData.copyOfRange(splitAt, fullData.size)
            val freshData = makeFakeApkBytes(seed = 9)
            val tmp = File(dir, "mosaedi-update.apk.tmp")
            val etagFile = File(dir, "mosaedi-update.apk.tmp.etag")

            // 1) دوال القرار النقية
            assertEquals(
                AppUpdater.ResumeDecision.RESUME_APPEND,
                AppUpdater.evaluateResumeResponse(206, 20_000L, "\"v1\"", "\"v1\"", "bytes 20000-100255/100256")
            )
            assertEquals(
                AppUpdater.ResumeDecision.REJECT_AND_RESTART,
                AppUpdater.evaluateResumeResponse(206, 20_000L, "\"v1\"", "\"v2\"", "bytes 20000-100255/100256")
            )
            assertEquals(
                AppUpdater.ResumeDecision.REJECT_AND_RESTART,
                AppUpdater.evaluateResumeResponse(206, 20_000L, "W/\"v1\"", "W/\"v1\"", "bytes 20000-100255/100256")
            )
            assertEquals(
                AppUpdater.ResumeDecision.REJECT_AND_RESTART,
                AppUpdater.evaluateResumeResponse(206, 20_000L, "\"v1\"", "\"v1\"", "bytes 100-100255/100256")
            )
            assertEquals(
                AppUpdater.ResumeDecision.RESTART_FULL,
                AppUpdater.evaluateResumeResponse(200, 20_000L, "\"v1\"", "\"v2\"", null)
            )
            assertNull(AppUpdater.parseContentRangeStart("bytes 500-400/1000"))
            assertNull(AppUpdater.parseContentRangeStart("bytes 0-1000/1000"))

            // 2) استكمال صحيح عند تطابق ETag وContent-Range
            tmp.writeBytes(part1)
            etagFile.writeText("\"v1\"")
            val okRequests = mutableListOf<Pair<Long, String?>>()
            val okRes = AppUpdater.downloadApkAttemptWithOpener(tmp, etagFile, fullData.size.toLong()) { rFrom, rEtag ->
                okRequests.add(rFrom to rEtag)
                AppUpdater.OpenedStream(
                    code = HttpURLConnection.HTTP_PARTIAL,
                    etag = "\"v1\"",
                    contentRange = "bytes $splitAt-${fullData.size - 1}/${fullData.size}",
                    stream = ByteArrayInputStream(part2)
                )
            }
            assertTrue(okRes.ok)
            assertEquals(listOf(splitAt.toLong() to "\"v1\""), okRequests)
            assertTrue(fullData.contentEquals(tmp.readBytes()))

            // 3) رفض الاستكمال عند اختلاف ETag وحذف الجزئي ثم تنزيل كامل جديد بلا Range
            tmp.writeBytes(part1)
            etagFile.writeText("\"old\"")
            val mismatchRequests = mutableListOf<Pair<Long, String?>>()
            val mismatchRes = AppUpdater.downloadApkAttemptWithOpener(tmp, etagFile, freshData.size.toLong()) { rFrom, rEtag ->
                mismatchRequests.add(rFrom to rEtag)
                if (rFrom > 0L) {
                    AppUpdater.OpenedStream(
                        code = HttpURLConnection.HTTP_PARTIAL,
                        etag = "\"new\"",
                        contentRange = "bytes $splitAt-${freshData.size - 1}/${freshData.size}",
                        stream = ByteArrayInputStream(part2)
                    )
                } else {
                    AppUpdater.OpenedStream(
                        code = HttpURLConnection.HTTP_OK,
                        etag = "\"new\"",
                        contentRange = null,
                        stream = ByteArrayInputStream(freshData)
                    )
                }
            }
            assertTrue(mismatchRes.ok)
            assertEquals(listOf(splitAt.toLong() to "\"old\"", 0L to null), mismatchRequests)
            assertTrue(freshData.contentEquals(tmp.readBytes()))
            assertEquals("\"new\"", etagFile.readText())
            // SHA-256 النهائية تظل إلزامية حتى لو تطابق ETag
            assertEquals(
                AppUpdater.FailureKind.HASH_MISMATCH,
                AppUpdater.verifyApkIntegrity(tmp, freshData.size.toLong(), AppUpdater.sha256Hex(fullData))
            )

            // 4) رفض الاستكمال عند خطأ Content-Range ثم إعادة تنزيل كاملة آمنة
            tmp.writeBytes(part1)
            etagFile.writeText("\"v1\"")
            val badRangeRequests = mutableListOf<Pair<Long, String?>>()
            val badRangeRes = AppUpdater.downloadApkAttemptWithOpener(tmp, etagFile, freshData.size.toLong()) { rFrom, rEtag ->
                badRangeRequests.add(rFrom to rEtag)
                if (rFrom > 0L) {
                    AppUpdater.OpenedStream(
                        code = HttpURLConnection.HTTP_PARTIAL,
                        etag = "\"v1\"",
                        contentRange = "bytes 0-${freshData.size - 1}/${freshData.size}",
                        stream = ByteArrayInputStream(freshData)
                    )
                } else {
                    AppUpdater.OpenedStream(
                        code = HttpURLConnection.HTTP_OK,
                        etag = "\"v2\"",
                        contentRange = null,
                        stream = ByteArrayInputStream(freshData)
                    )
                }
            }
            assertTrue(badRangeRes.ok)
            assertEquals(listOf(splitAt.toLong() to "\"v1\"", 0L to null), badRangeRequests)
            assertTrue(freshData.contentEquals(tmp.readBytes()))
            assertEquals("\"v2\"", etagFile.readText())

            // 5) استجابة HTTP 200 بدل 206 أثناء محاولة الاستكمال: استبدال كامل بلا دمج
            tmp.writeBytes(part1)
            etagFile.writeText("\"v1\"")
            val full200Res = AppUpdater.downloadApkAttemptWithOpener(tmp, etagFile, freshData.size.toLong()) { _, _ ->
                AppUpdater.OpenedStream(
                    code = HttpURLConnection.HTTP_OK,
                    etag = "\"v3\"",
                    contentRange = null,
                    stream = ByteArrayInputStream(freshData)
                )
            }
            assertTrue(full200Res.ok)
            assertTrue(freshData.contentEquals(tmp.readBytes()))
            assertEquals("\"v3\"", etagFile.readText())

            // 6) استجابة HTTP 416 أثناء الاستكمال: حذف الملف الجزئي ثم تنزيل كامل جديد
            tmp.writeBytes(part1)
            etagFile.writeText("\"v1\"")
            val r416Requests = mutableListOf<Pair<Long, String?>>()
            val r416Res = AppUpdater.downloadApkAttemptWithOpener(tmp, etagFile, freshData.size.toLong()) { rFrom, rEtag ->
                r416Requests.add(rFrom to rEtag)
                if (rFrom > 0L) {
                    AppUpdater.OpenedStream(
                        code = 416,
                        etag = null,
                        contentRange = null,
                        stream = null,
                        failure = AppUpdater.FailureKind.DOWNLOAD_INTERRUPTED
                    )
                } else {
                    AppUpdater.OpenedStream(
                        code = HttpURLConnection.HTTP_OK,
                        etag = "\"v4\"",
                        contentRange = null,
                        stream = ByteArrayInputStream(freshData)
                    )
                }
            }
            assertTrue(r416Res.ok)
            assertEquals(listOf(splitAt.toLong() to "\"v1\"", 0L to null), r416Requests)
            assertTrue(freshData.contentEquals(tmp.readBytes()))
            assertEquals("\"v4\"", etagFile.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun declaredVsActualVersionCode_enforcedAfterDownloadAndBeforeInstall() {
        val dir = Files.createTempDirectory("mosaedi-upd-vc-match").toFile()
        try {
            val apkBytes = makeFakeApkBytes(seed = 11)
            val goodHash = AppUpdater.sha256Hex(apkBytes)
            val installed = AppUpdater.ApkIdentity("com.mosaedi.assistant", 25L, setOf(certA))

            // 1) قبول APK عند تطابق versionCode المعلن (26) والفعلي (26)
            val storeOk = MemoryStore()
            val trOk = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(
                        tag = "v1.0.3",
                        size = apkBytes.size.toLong(),
                        digestField = "sha256:$goodHash",
                        body = "versionCode: 26"
                    )
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val resOk = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 100_000L,
                store = storeOk, transport = trOk,
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA)))
            )
            assertTrue(resOk is AppUpdater.CheckResult.UpdateReady)
            val ready = (resOk as AppUpdater.CheckResult.UpdateReady).update
            assertEquals(26L, ready.versionCode)
            assertEquals(26L, ready.declaredVersionCode)
            assertEquals(100_000L, storeOk.lastCheckedAt)

            // 2) رفض APK عندما يكون versionCode الفعلي (27) أكبر من المعلن (26)
            val storeGreater = MemoryStore()
            val trGreater = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(
                        tag = "v1.0.3",
                        size = apkBytes.size.toLong(),
                        digestField = "sha256:$goodHash",
                        body = "versionCode: 26"
                    )
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val resGreater = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 200_000L,
                store = storeGreater, transport = trGreater,
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 27L, setOf(certA)))
            )
            assertTrue(resGreater is AppUpdater.CheckResult.Failed)
            assertEquals(AppUpdater.FailureKind.VERSION_CODE_MISMATCH, (resGreater as AppUpdater.CheckResult.Failed).kind)
            assertFalse(resGreater.isRetryable)
            assertFalse(AppUpdater.shouldRescheduleJob(resGreater))
            assertEquals(0L, storeGreater.lastCheckedAt)
            assertNull(storeGreater.pending)
            assertTrue(storeGreater.clearedCount >= 1)
            assertFalse(File(dir, "mosaedi-update.apk.tmp").exists())
            assertFalse(File(dir, "mosaedi-update.apk.tmp.etag").exists())

            // 3) رفض APK عندما يكون versionCode الفعلي (26) أقل من المعلن (28)
            val storeLesser = MemoryStore()
            val trLesser = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(
                        tag = "v1.0.3",
                        size = apkBytes.size.toLong(),
                        digestField = "sha256:$goodHash",
                        body = "versionCode: 28"
                    )
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val resLesser = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 300_000L,
                store = storeLesser, transport = trLesser,
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA)))
            )
            assertTrue(resLesser is AppUpdater.CheckResult.Failed)
            assertEquals(AppUpdater.FailureKind.VERSION_CODE_MISMATCH, (resLesser as AppUpdater.CheckResult.Failed).kind)
            assertFalse(resLesser.isRetryable)
            assertFalse(AppUpdater.shouldRescheduleJob(resLesser))
            assertEquals(0L, storeLesser.lastCheckedAt)
            assertNull(storeLesser.pending)
            assertTrue(storeLesser.clearedCount >= 1)

            // 4 & 5 & 6) عند التثبيت: رفض اختلاف pending_version_code عن الفعلي + منع فتح المثبّت + حذف الملف وتصفير Pending
            var launched = false
            var cleared = false
            val badInstall = AppUpdater.prepareInstallOutcome(
                pending = ready.copy(versionCode = 26L, declaredVersionCode = 26L),
                expectedSize = apkBytes.size.toLong(),
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 27L, setOf(certA))),
                canInstallPackages = true,
                clearPending = {
                    cleared = true
                    ready.apkFile.delete()
                },
                launchInstaller = { launched = true }
            )
            assertTrue(badInstall is AppUpdater.InstallOutcome.Failed)
            assertEquals(AppUpdater.FailureKind.VERSION_CODE_MISMATCH, (badInstall as AppUpdater.InstallOutcome.Failed).kind)
            assertFalse(launched)
            assertTrue(cleared)
            assertFalse(ready.apkFile.exists())

            // رفض أيضًا عند اختلاف declaredVersionCode المحفوظ عن الرقم الفعلي
            val apkForDeclared = File(dir, "declared-mismatch.apk").apply { writeBytes(apkBytes) }
            var launchedDeclared = false
            var clearedDeclared = false
            val badDeclared = AppUpdater.prepareInstallOutcome(
                pending = AppUpdater.PendingUpdate("1.0.3", 26L, goodHash, "notes", apkForDeclared, declaredVersionCode = 28L),
                expectedSize = apkBytes.size.toLong(),
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA))),
                canInstallPackages = true,
                clearPending = {
                    clearedDeclared = true
                    apkForDeclared.delete()
                },
                launchInstaller = { launchedDeclared = true }
            )
            assertTrue(badDeclared is AppUpdater.InstallOutcome.Failed)
            assertEquals(AppUpdater.FailureKind.VERSION_CODE_MISMATCH, (badDeclared as AppUpdater.InstallOutcome.Failed).kind)
            assertFalse(launchedDeclared)
            assertTrue(clearedDeclared)
            assertFalse(apkForDeclared.exists())

            // 8) استمرار قبول إصدار قديم لا يحتوي versionCode معلن بشرط اجتياز باقي الفحوص الأمنية
            val storeLegacy = MemoryStore()
            val trLegacy = FakeTransport(
                jsonResult = AppUpdater.TextFetchResult.Ok(
                    makeReleaseJson(
                        tag = "v1.0.3",
                        size = apkBytes.size.toLong(),
                        digestField = "sha256:$goodHash",
                        body = "تحسينات عامة بدون رقم رمز إصدار"
                    )
                ),
                downloadHandler = { tmp, _, _ ->
                    tmp.writeBytes(apkBytes)
                    AppUpdater.DownloadOutcome(true)
                }
            )
            val resLegacy = AppUpdater.checkWithDeps(
                dir, "1.0.2", 25L, force = true, nowMs = 400_000L,
                store = storeLegacy, transport = trLegacy,
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA)))
            )
            assertTrue(resLegacy is AppUpdater.CheckResult.UpdateReady)
            val legacyPending = (resLegacy as AppUpdater.CheckResult.UpdateReady).update
            assertNull(legacyPending.declaredVersionCode)
            assertEquals(26L, legacyPending.versionCode)
            assertEquals(400_000L, storeLegacy.lastCheckedAt)
            // ونجاح فتح المثبّت عند تطابق جميع الفحوص
            var legacyLaunched = false
            val okInstall = AppUpdater.prepareInstallOutcome(
                pending = legacyPending,
                expectedSize = apkBytes.size.toLong(),
                verifier = FakeVerifier(installed, AppUpdater.ApkIdentity("com.mosaedi.assistant", 26L, setOf(certA))),
                canInstallPackages = true,
                clearPending = {},
                launchInstaller = { legacyLaunched = true }
            )
            assertEquals(AppUpdater.InstallOutcome.Started, okInstall)
            assertTrue(legacyLaunched)
        } finally {
            dir.deleteRecursively()
        }
    }
}
