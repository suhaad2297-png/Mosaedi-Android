package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppUpdaterTest {

    @Test
    fun parseLatestJson_validPayload_returnsUpdateInfo() {
        val sha = "a".repeat(64)
        val raw = """
            {
              "versionCode": 25,
              "versionName": "1.0.2",
              "downloadUrl": "https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.2/mosaedi.apk",
              "sizeBytes": 6441860,
              "sha256": "$sha",
              "notes": "تحسين صوت النطق وإصلاح التأكيد"
            }
        """.trimIndent()
        val info = AppUpdater.parseLatestJson(raw)
        assertNotNull(info)
        assertEquals(25, info!!.versionCode)
        assertEquals("1.0.2", info.versionName)
        assertEquals(6441860L, info.sizeBytes)
        assertEquals(sha, info.sha256)
        assertEquals("تحسين صوت النطق وإصلاح التأكيد", info.notes)
    }

    @Test
    fun parseLatestJson_withoutOptionalFields_succeeds() {
        val raw = """
            {
              "versionCode": 30,
              "versionName": "1.0.7",
              "downloadUrl": "https://github.com/suhaad2297-png/Mosaedi-Android/releases/latest/download/mosaedi.apk"
            }
        """.trimIndent()
        val info = AppUpdater.parseLatestJson(raw)
        assertNotNull(info)
        assertEquals(30, info!!.versionCode)
        assertEquals(0L, info.sizeBytes)
        assertEquals("", info.sha256)
        assertEquals("", info.notes)
    }

    @Test
    fun parseLatestJson_rejectsHttpOrForeignHostOrBadSha() {
        assertNull(
            AppUpdater.parseLatestJson(
                """{"versionCode":25,"versionName":"1.0.2","downloadUrl":"http://github.com/a/b/mosaedi.apk"}"""
            )
        )
        assertNull(
            AppUpdater.parseLatestJson(
                """{"versionCode":25,"versionName":"1.0.2","downloadUrl":"https://evil.example.com/mosaedi.apk"}"""
            )
        )
        assertNull(
            AppUpdater.parseLatestJson(
                """{"versionCode":25,"versionName":"1.0.2","downloadUrl":"https://github.com/a/b/mosaedi.apk","sha256":"not-a-hash"}"""
            )
        )
        assertNull(
            AppUpdater.parseLatestJson(
                """{"versionCode":0,"versionName":"1.0.0","downloadUrl":"https://github.com/a/b/mosaedi.apk"}"""
            )
        )
        assertNull(AppUpdater.parseLatestJson("not json at all"))
        assertNull(AppUpdater.parseLatestJson(""))
    }

    @Test
    fun isAllowedDownloadUrl_acceptsOnlyGithubHttps() {
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.1/mosaedi.apk"))
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://objects.githubusercontent.com/abc/mosaedi.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("http://objects.githubusercontent.com/abc/mosaedi.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("https://github.com.evil.test/mosaedi.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("javascript:alert(1)"))
    }

    @Test
    fun isNewerVersion_comparesVersionCodesCorrectly() {
        val info = AppUpdater.UpdateInfo(
            versionCode = 24,
            versionName = "1.0.1",
            downloadUrl = "https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.1/mosaedi.apk",
            sizeBytes = 0L,
            sha256 = "",
            notes = ""
        )
        assertTrue(AppUpdater.isNewerVersion(23, info))
        assertFalse(AppUpdater.isNewerVersion(24, info))
        assertFalse(AppUpdater.isNewerVersion(25, info))
    }

    @Test
    fun verifyApkFile_checksSizeAndSha256() {
        val tmp = File.createTempFile("mosaedi-test-", ".apk")
        try {
            val data = ByteArray(AppUpdater.MIN_APK_BYTES.toInt() + 128) { (it % 127).toByte() }
            tmp.writeBytes(data)
            val hash = AppUpdater.sha256Hex(tmp)
            assertTrue(AppUpdater.verifyApkFile(tmp, data.size.toLong(), hash))
            assertTrue(AppUpdater.verifyApkFile(tmp, 0L, ""))
            assertFalse(AppUpdater.verifyApkFile(tmp, data.size.toLong() + 1L, hash))
            assertFalse(AppUpdater.verifyApkFile(tmp, data.size.toLong(), "0".repeat(64)))

            val tiny = File.createTempFile("mosaedi-tiny-", ".apk")
            try {
                tiny.writeBytes(ByteArray(1024))
                assertFalse(AppUpdater.verifyApkFile(tiny, 1024L, ""))
            } finally {
                tiny.delete()
            }
        } finally {
            tmp.delete()
        }
    }
}
