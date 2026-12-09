package com.mosaedi.assistant

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale

class AiException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind {
        NOT_CONFIGURED, NO_INTERNET, TIMEOUT, UNAUTHORIZED, RATE_LIMITED, AI_UNAVAILABLE, SERVER, BAD_RESPONSE
    }
}

data class HealthStatus(val aiConfigured: Boolean, val model: String?)

/** إجراء طلبه الذكاء الاصطناعي (اتصال، رسالة، فتح تطبيق). لا يُنفَّذ قبل تأكيد المستخدم. */
data class ActionRequest(val type: String, val contact: String, val text: String, val app: String)

data class ChatResult(val reply: String, val action: ActionRequest?)

/**
 * عميل الخادم الخلفي. التطبيق لا يتصل بمزوّد الذكاء الاصطناعي مباشرة ولا يحمل أي مفتاح؛
 * يرسل الرسائل إلى خادمك (POST /v1/chat) والخادم هو من يملك المفتاح.
 */
object AiClient {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val CHAT_READ_TIMEOUT_MS = 60_000
    private const val HEALTH_READ_TIMEOUT_MS = 10_000

    /** يعيد العنوان منظفًا (بدون / في النهاية) أو null إذا لم يكن http(s) صالحًا. */
    fun normalizeBaseUrl(raw: String): String? {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) return null
        val lower = t.lowercase(Locale.ROOT)
        val ok = (lower.startsWith("http://") && lower.length > 7) || (lower.startsWith("https://") && lower.length > 8)
        return if (ok) t else null
    }

    fun buildChatBody(history: List<Pair<String, String>>, assistantName: String = ""): String {
        val arr = JSONArray()
        for ((role, content) in history) {
            arr.put(JSONObject().put("role", role).put("content", content))
        }
        val body = JSONObject().put("messages", arr).put("lang", "ar")
        if (assistantName.isNotBlank()) body.put("assistantName", assistantName.trim())
        return body.toString()
    }

    fun parseReply(body: String): String {
        val reply = try {
            JSONObject(body).optString("reply", "")
        } catch (e: JSONException) {
            throw AiException(AiException.Kind.BAD_RESPONSE, "invalid json from server")
        }
        if (reply.isBlank()) throw AiException(AiException.Kind.BAD_RESPONSE, "empty reply")
        return reply.trim()
    }

    /** يقرأ الرد مع الإجراء الاختياري (action) إن وُجد. */
    fun parseResult(body: String): ChatResult {
        val reply = parseReply(body)
        val action = try {
            val a = JSONObject(body).optJSONObject("action")
            if (a == null) null else ActionRequest(
                type = a.optString("type", "").trim(),
                contact = a.optString("contact", "").trim(),
                text = a.optString("text", "").trim(),
                app = a.optString("app", "").trim()
            ).takeIf { it.type.isNotEmpty() }
        } catch (e: JSONException) {
            null
        }
        return ChatResult(reply, action)
    }

    fun chat(baseUrl: String, token: String, history: List<Pair<String, String>>): String =
        chatResult(baseUrl, token, history).reply

    fun chatResult(baseUrl: String, token: String, history: List<Pair<String, String>>, assistantName: String = ""): ChatResult {
        val base = normalizeBaseUrl(baseUrl) ?: throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
        val (code, text) = request("POST", "$base/v1/chat", token, buildChatBody(history, assistantName), CHAT_READ_TIMEOUT_MS)
        if (code !in 200..299) throw statusError(code)
        return parseResult(text)
    }

    /** يرسل تسجيلًا صوتيًا (WAV) إلى الخادم ليحوّله إلى نص عربي. */
    fun transcribe(baseUrl: String, token: String, wav: ByteArray, hint: String = ""): String {
        val base = normalizeBaseUrl(baseUrl) ?: throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
        var conn: HttpURLConnection? = null
        try {
            val query = if (hint.isBlank()) "" else "?hint=" + java.net.URLEncoder.encode(hint.take(300), "UTF-8")
            conn = (URL("$base/v1/transcribe$query").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = CHAT_READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "audio/wav")
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
                setFixedLengthStreamingMode(wav.size)
                outputStream.use { it.write(wav) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw statusError(code)
            return try {
                JSONObject(text).optString("text", "").trim()
            } catch (e: JSONException) {
                throw AiException(AiException.Kind.BAD_RESPONSE, "invalid stt json")
            }
        } catch (e: MalformedURLException) {
            throw AiException(AiException.Kind.NOT_CONFIGURED, "malformed url")
        } catch (e: SocketTimeoutException) {
            throw AiException(AiException.Kind.TIMEOUT, "timeout")
        } catch (e: IOException) {
            throw AiException(AiException.Kind.NO_INTERNET, e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    fun health(baseUrl: String, token: String): HealthStatus {
        val base = normalizeBaseUrl(baseUrl) ?: throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
        val (code, text) = request("GET", "$base/health", token, null, HEALTH_READ_TIMEOUT_MS)
        if (code !in 200..299) throw statusError(code)
        return try {
            val o = JSONObject(text)
            HealthStatus(o.optBoolean("aiConfigured", false), o.optString("model", "").ifBlank { null })
        } catch (e: JSONException) {
            throw AiException(AiException.Kind.BAD_RESPONSE, "invalid health json")
        }
    }

    internal fun statusError(code: Int): AiException = when (code) {
        401, 403 -> AiException(AiException.Kind.UNAUTHORIZED, "http $code")
        429 -> AiException(AiException.Kind.RATE_LIMITED, "http 429")
        503 -> AiException(AiException.Kind.AI_UNAVAILABLE, "http 503")
        504 -> AiException(AiException.Kind.TIMEOUT, "http 504")
        else -> AiException(AiException.Kind.SERVER, "http $code")
    }

    private fun request(method: String, url: String, token: String, body: String?, readTimeoutMs: Int): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", "application/json")
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return code to text
        } catch (e: MalformedURLException) {
            throw AiException(AiException.Kind.NOT_CONFIGURED, "malformed url")
        } catch (e: SocketTimeoutException) {
            throw AiException(AiException.Kind.TIMEOUT, "timeout")
        } catch (e: IOException) {
            throw AiException(AiException.Kind.NO_INTERNET, e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }
}
