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
    fun parseGitHubReleaseJson_validRelease_extractsTagAssetAndBody() {
        val raw = """
            {
              "tag_name": "v1.0.10",
              "draft": false,
              "prerelease": false,
              "body": "تحسين صوت النطق وإصلاح التأكيد",
              "assets": [
                {
                  "name": "notes.txt",
                  "size": 100,
                  "browser_download_url": "https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.10/notes.txt"
                },
                {
                  "name": "mosaedi.apk",
                  "size": 7538788,
                  "browser_download_url": "https://github.com/suhaad2297-png/Mosaedi-Android/releases/download/v1.0.10/mosaedi.apk"
                }
              ]
            }
        """.trimIndent()
        val info = AppUpdater.parseGitHubReleaseJson(raw)
        assertNotNull(info)
        assertEquals("v1.0.10", info!!.tagName)
        assertEquals("1.0.10", info.versionName)
        assertEquals(7538788L, info.sizeBytes)
        assertEquals("تحسين صوت النطق وإصلاح التأكيد", info.notes)
        assertTrue(info.downloadUrl.endsWith("/mosaedi.apk"))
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
            val data = ByteArray(AppUpdater.MIN_APK_BYTES.toInt() + 256) { (it % 127).toByte() }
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
}
