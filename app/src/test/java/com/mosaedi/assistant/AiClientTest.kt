package com.mosaedi.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class AiClientTest {
    @Test fun normalizeBaseUrl() {
        assertEquals("https://x.example.com", AiClient.normalizeBaseUrl("  https://x.example.com/ "))
        assertEquals("http://10.0.2.2:8787", AiClient.normalizeBaseUrl("http://10.0.2.2:8787"))
        assertNull(AiClient.normalizeBaseUrl(""))
        assertNull(AiClient.normalizeBaseUrl("example.com"))
        assertNull(AiClient.normalizeBaseUrl("https://"))
        assertNull(AiClient.normalizeBaseUrl("ftp://example.com"))
        // HTTP لخادم حقيقي مرفوض؛ للمحلي/المحاكي فقط
        assertNull(AiClient.normalizeBaseUrl("http://example.com"))
        assertNull(AiClient.normalizeBaseUrl("http://192.168.1.5:8787"))
        assertEquals("http://localhost:8787", AiClient.normalizeBaseUrl("http://localhost:8787/"))
        assertEquals("http://127.0.0.1:8787", AiClient.normalizeBaseUrl("http://127.0.0.1:8787"))
    }

    @Test fun hintGoesInHeaderNotUrl() {
        val value = AiClient.hintHeaderValue("اتصل بـ، أمي، أحمد")
        assertNotNull(value)
        // Base64 لا يحتوي أسماء صريحة ولا مسافات/عربية خام تصلح لترويسة
        assertFalse(value!!.contains("أمي"))
        assertTrue(value.all { it.code < 128 })
        val decoded = String(java.util.Base64.getDecoder().decode(value), Charsets.UTF_8)
        assertEquals("اتصل بـ، أمي، أحمد", decoded)
        assertNull(AiClient.hintHeaderValue("  "))
    }

    @Test fun debugLogRedactsSecretsAndNumbers() {
        val out = DebugLog.redact("Authorization: Bearer abc123 token=xyz phone +966512345678 رمز التحقق 123456 https://x.example.com/v1?hint=secret")
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("xyz"))
        assertFalse(out.contains("512345678"))
        assertFalse(out.contains("123456"))
        assertFalse(out.contains("hint=secret"))
    }

    @Test fun wavGainUsesPercentileNotPeak() {
        // كلام خافت + نقرة واحدة عالية: الكسب يجب أن يرفع الكلام رغم النقرة
        val recorder = WavRecorder(object : WavRecorder.Callback {
            override fun onRecordingStarted() {}
            override fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean) {}
        })
        val samples = ShortArray(16000) { 300 }
        samples[0] = 30000 // نقرة
        val pcm = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, v ->
            pcm[i * 2] = (v.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
        }
        val out = recorder.normalizeGain(pcm)
        val mid = ((out[2001].toInt() shl 8) or (out[2000].toInt() and 0xFF)).toShort().toInt()
        assertTrue("expected gain despite click, got $mid", mid > 3000)
    }

    @Test fun buildChatBodyHasMessagesAndNoSecrets() {
        val body = AiClient.buildChatBody(listOf("user" to "مرحبا", "assistant" to "أهلًا", "user" to "كيف حالك؟"))
        val o = JSONObject(body)
        val arr = o.getJSONArray("messages")
        assertEquals(3, arr.length())
        assertEquals("user", arr.getJSONObject(0).getString("role"))
        assertEquals("كيف حالك؟", arr.getJSONObject(2).getString("content"))
        assertEquals("ar", o.getString("lang"))
        assertEquals(false, body.contains("key", ignoreCase = true))
    }

    @Test fun parseReplyOk() {
        assertEquals("تمام", AiClient.parseReply("""{"reply":"  تمام "}"""))
    }

    @Test fun parseReplyRejectsEmptyAndInvalid() {
        val e1 = assertThrows(AiException::class.java) { AiClient.parseReply("""{"reply":""}""") }
        assertEquals(AiException.Kind.BAD_RESPONSE, e1.kind)
        val e2 = assertThrows(AiException::class.java) { AiClient.parseReply("not json") }
        assertEquals(AiException.Kind.BAD_RESPONSE, e2.kind)
    }

    @Test fun statusMapping() {
        assertEquals(AiException.Kind.UNAUTHORIZED, AiClient.statusError(401).kind)
        assertEquals(AiException.Kind.RATE_LIMITED, AiClient.statusError(429).kind)
        assertEquals(AiException.Kind.AI_UNAVAILABLE, AiClient.statusError(503).kind)
        assertEquals(AiException.Kind.TIMEOUT, AiClient.statusError(504).kind)
        assertEquals(AiException.Kind.SERVER, AiClient.statusError(500).kind)
    }

    @Test fun parseResultWithAction() {
        val r = AiClient.parseResult("""{"reply":"سأتصل بأمي","action":{"type":"call","contact":"أمي"}}""")
        assertEquals("سأتصل بأمي", r.reply)
        assertEquals("call", r.action?.type)
        assertEquals("أمي", r.action?.contact)
    }

    @Test fun parseHealthPublicAndDetailed() {
        val publicHealth = AiClient.parseHealth("""{"ok":true}""")
        assertTrue(publicHealth.ok)
        assertNull(publicHealth.aiConfigured)
        assertNull(publicHealth.model)
        val detailed = AiClient.parseHealth("""{"ok":true,"aiConfigured":true,"model":"m"}""")
        assertEquals(true, detailed.aiConfigured)
        assertEquals("m", detailed.model)
    }

    @Test fun parseResultWithoutAction() {
        val r = AiClient.parseResult("""{"reply":"مرحبا"}""")
        assertEquals("مرحبا", r.reply)
        assertNull(r.action)
    }
}
