package com.mosaedi.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun parseResultWithoutAction() {
        val r = AiClient.parseResult("""{"reply":"مرحبا"}""")
        assertEquals("مرحبا", r.reply)
        assertNull(r.action)
    }
}
