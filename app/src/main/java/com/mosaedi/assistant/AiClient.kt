package com.mosaedi.assistant

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Base64
import java.util.Locale

class AiException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind {
        NOT_CONFIGURED, NO_INTERNET, TIMEOUT, UNAUTHORIZED, RATE_LIMITED, AI_UNAVAILABLE, SERVER, BAD_RESPONSE
    }
}

/**
 * حالة الصحة. الخادم يعيد للعامة {ok:true} فقط، والتفاصيل لمن يملك التوكن؛
 * لذلك aiConfigured قد تكون null عند غياب التوكن أو خطئه، ولا تعني أن الذكاء غير مهيأ.
 */
data class HealthStatus(val ok: Boolean, val aiConfigured: Boolean?, val model: String?)

/** إجراء طلبه الذكاء الاصطناعي (اتصال، رسالة، فتح تطبيق). لا يُنفَّذ قبل تأكيد المستخدم. */
data class ActionRequest(val type: String, val contact: String, val text: String, val app: String)

data class ChatResult(val reply: String, val action: ActionRequest?)

/**
 * عميل الخادم الخلفي. التطبيق لا يتصل بمزوّد الذكاء الاصطناعي مباشرة ولا يحمل أي مفتاح؛
 * يرسل الرسائل إلى خادمك (POST /v1/chat) والخادم هو من يملك المفتاح.
 *
 * خصوصية: تلميح التعرف على الكلام (وفيه أسماء جهات اتصال) لا يوضع في URL query
 * أبدًا (الروابط تُسجَّل في الوسطاء والخادم)؛ يُرسل في ترويسة X-Mosaedi-Hint
 * مشفرًا Base64(UTF-8) مع جسم WAV الخام كما هو.
 * نقطة ربط للخادم: قراءة الترويسة X-Mosaedi-Hint وفك Base64 بدل ?hint=.
 *
 * مهلات: بدء Render البارد قد يتجاوز 50 ثانية، لذلك يُسخَّن الخادم عند فتح
 * التطبيق/فتح القفل ([warmUp]) قبل أن يحتاجه أمر، ومهلات القراءة 75ث
 * تتسع للبدء البارد دون تعليق صامت من دقيقتين. الواجهة تعلن التقدم صوتيًا.
 */
object AiClient {
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val CHAT_READ_TIMEOUT_MS = 75_000
    private const val HEALTH_READ_TIMEOUT_MS = 75_000
    // سياق مختصر يقلل استهلاك الرموز على حدود Groq المجانية (TPM) دون التأثير على المحادثات القصيرة.
    private const val MAX_CHAT_BODY_BYTES = 6_000
    private const val MAX_CHAT_MESSAGES = 6
    private const val MAX_CHAT_MESSAGE_CHARS = 1_500
    private const val DEFAULT_RATE_LIMIT_MS = 60_000L
    private const val MIN_RATE_LIMIT_MS = 5_000L
    private const val MAX_RATE_LIMIT_MS = 180_000L

    @Volatile var rateLimitUntilMs: Long = 0L
        private set
    @Volatile var wakeRateLimitUntilMs: Long = 0L
        private set

    fun isWakeRateLimited(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < wakeRateLimitUntilMs || nowMs < rateLimitUntilMs

    fun rateLimitRemainingSec(nowMs: Long = System.currentTimeMillis()): Long {
        val remain = rateLimitUntilMs - nowMs
        return if (remain <= 0L) 0L else (remain + 999L) / 1000L
    }

    internal fun parseRetryAfterMs(header: String?, defaultMs: Long = DEFAULT_RATE_LIMIT_MS): Long {
        val secs = header?.trim()?.toLongOrNull() ?: return defaultMs
        return (secs * 1000L).coerceIn(MIN_RATE_LIMIT_MS, MAX_RATE_LIMIT_MS)
    }

    internal fun recordRateLimit(
        retryAfterHeader: String?,
        isWake: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val waitMs = parseRetryAfterMs(retryAfterHeader, DEFAULT_RATE_LIMIT_MS)
        val until = nowMs + waitMs
        if (until > wakeRateLimitUntilMs) wakeRateLimitUntilMs = until
        if (!isWake && until > rateLimitUntilMs) rateLimitUntilMs = until
    }

    internal fun resetRateLimitsForTest() {
        rateLimitUntilMs = 0L
        wakeRateLimitUntilMs = 0L
    }

    /** آخر تشخيص آمن للمحادثة: حالة وخطأ خادم وحجم فقط، بلا محتوى أو رمز. */
    @Volatile var lastChatDiagnostic: String = "لا محادثة بعد"
        private set
    const val HINT_HEADER = "X-Mosaedi-Hint"
    const val DEVICE_HEADER = "X-Mosaedi-Device"

    private val localHosts = setOf("localhost", "127.0.0.1", "10.0.2.2", "[::1]", "::1")

    /**
     * يعيد العنوان منظفًا (بدون / في النهاية) أو null.
     * HTTPS لأي خادم حقيقي؛ HTTP مسموح للمضيف المحلي/المحاكي فقط (تطوير).
     */
    fun normalizeBaseUrl(raw: String): String? {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) return null
        val url = try { URL(t) } catch (e: MalformedURLException) { return null }
        val host = url.host.lowercase(Locale.ROOT)
        if (host.isEmpty()) return null
        return when (url.protocol.lowercase(Locale.ROOT)) {
            "https" -> t
            "http" -> if (host in localHosts) t else null
            else -> null
        }
    }

    /** يحتفظ بأحدث الرسائل ضمن حد بايتات آمن، وآخر رسالة دائمًا موجودة. */
    internal fun trimHistory(history: List<Pair<String, String>>): List<Pair<String, String>> {
        val kept = ArrayDeque<Pair<String, String>>()
        var bytes = 0
        for ((role, raw) in history.asReversed()) {
            if (kept.size >= MAX_CHAT_MESSAGES) break
            if (role != "user" && role != "assistant") continue
            var content = raw.trim().take(MAX_CHAT_MESSAGE_CHARS)
            if (content.isEmpty()) continue
            var size = content.toByteArray(Charsets.UTF_8).size + 48
            if (kept.isEmpty() && size > MAX_CHAT_BODY_BYTES) {
                while (content.isNotEmpty() && size > MAX_CHAT_BODY_BYTES) {
                    content = content.dropLast(maxOf(1, content.length / 8))
                    size = content.toByteArray(Charsets.UTF_8).size + 48
                }
            }
            if (bytes + size > MAX_CHAT_BODY_BYTES) {
                if (kept.isNotEmpty()) break
            }
            kept.addFirst(role to content)
            bytes += size
        }
        return kept.toList()
    }

    fun buildChatBody(history: List<Pair<String, String>>, assistantName: String = ""): String {
        val arr = JSONArray()
        for ((role, content) in trimHistory(history)) {
            arr.put(JSONObject().put("role", role).put("content", content))
        }
        val body = JSONObject().put("messages", arr).put("lang", "ar")
        if (assistantName.isNotBlank()) body.put("assistantName", assistantName.trim())
        return body.toString()
    }

    /** قيمة ترويسة التلميح: Base64 لنص UTF-8، أو null إن لا تلميح. */
    fun hintHeaderValue(hint: String): String? {
        val clean = hint.trim().take(300)
        if (clean.isEmpty()) return null
        return Base64.getEncoder().encodeToString(clean.toByteArray(Charsets.UTF_8))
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

    fun chat(baseUrl: String, token: String, history: List<Pair<String, String>>, deviceId: String = ""): String =
        chatResult(baseUrl, token, history, deviceId = deviceId).reply

    /**
     * فشل قد يسببه التاريخ/حجم الرموز أو عطل مزوّد مؤقت يستحق محاولة أخيرة
     * واحدة برسالة المستخدم الأخيرة فقط، لا تكرار الحمولة نفسها التي فشلت.
     */
    internal fun shouldRetryChat(code: Int, attempt: Int): Boolean =
        attempt == 0 && code in setOf(400, 413)

    /** أحدث رسالة مستخدم وحدها لحمولة الإنقاذ؛ فارغة إن لا رسالة مستخدم. */
    internal fun minimalHistory(history: List<Pair<String, String>>): List<Pair<String, String>> {
        val last = history.lastOrNull { it.first == "user" && it.second.isNotBlank() } ?: return emptyList()
        return listOf("user" to last.second.trim().take(MAX_CHAT_MESSAGE_CHARS))
    }

    /** اسم خطأ الخادم الآمن من جسم JSON، من قائمة بيضاء فقط. */
    internal fun serverErrorName(body: String): String {
        val name = try { JSONObject(body).optString("error", "") } catch (e: JSONException) { "" }
        return name.takeIf { it in setOf("unauthorized", "rate_limited", "ai_not_configured", "provider_auth_error", "provider_model_unavailable", "too_large", "invalid_json", "invalid_messages", "upstream_timeout", "upstream_error", "internal_error", "not_found") } ?: "unknown"
    }

    fun chatResult(baseUrl: String, token: String, history: List<Pair<String, String>>, assistantName: String = "", deviceId: String = ""): ChatResult {
        val base = normalizeBaseUrl(baseUrl) ?: throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
        if (rateLimitRemainingSec() > 0L) {
            lastChatDiagnostic = "chat skipped cooldown remaining=${rateLimitRemainingSec()}s"
            throw AiException(AiException.Kind.RATE_LIMITED, "cooldown")
        }
        val bodies = listOf(buildChatBody(history, assistantName), buildChatBody(minimalHistory(history), assistantName))
        var attempt = 0
        while (true) {
            val body = bodies[attempt]
            val (code, text, retryAfter) = requestWithRetryAfter("POST", "$base/v1/chat", token, body, CHAT_READ_TIMEOUT_MS, deviceId)
            lastChatDiagnostic = "chat attempt=${attempt + 1} http=$code error=${serverErrorName(text)} bytes=${body.toByteArray(Charsets.UTF_8).size}"
            if (code in 200..299) {
                try { return parseResult(text) } catch (e: AiException) {
                    // رد فارغ/فاسد من نموذج استدلال: أنقذ برسالة أخيرة فقط مرة واحدة
                    if (attempt != 0 || bodies[1] == bodies[0]) throw e
                    attempt += 1
                    continue
                }
            }
            if (code == 429) recordRateLimit(retryAfter, isWake = false)
            if (!shouldRetryChat(code, attempt)) throw statusError(code, serverErrorName(text))
            attempt += 1
            // انتظار أطول من السابق: 502 قد يكون حد رموز/معدل مزوّد متنكرًا
            try { Thread.sleep(4_000L) } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw statusError(code, serverErrorName(text))
            }
        }
    }

    /** يرسل تسجيلًا صوتيًا (WAV) إلى الخادم ليحوّله إلى نص عربي. التلميح في ترويسة، لا في الرابط. */
    fun transcribe(
        baseUrl: String, token: String, wav: ByteArray, hint: String = "", deviceId: String = "",
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS, readTimeoutMs: Int = CHAT_READ_TIMEOUT_MS,
        purpose: String = ""
    ): String {
        val base = normalizeBaseUrl(baseUrl) ?: throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
        val isWake = purpose.trim().equals("wake", ignoreCase = true)
        if (if (isWake) isWakeRateLimited() else rateLimitRemainingSec() > 0L) {
            throw AiException(AiException.Kind.RATE_LIMITED, "cooldown")
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$base/v1/transcribe").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "audio/wav")
                hintHeaderValue(hint)?.let { setRequestProperty(HINT_HEADER, it) }
                if (purpose.isNotBlank()) setRequestProperty("x-mosaedi-purpose", purpose.trim())
                if (deviceId.isNotBlank()) setRequestProperty(DEVICE_HEADER, deviceId.trim())
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
                setFixedLengthStreamingMode(wav.size)
                outputStream.use { it.write(wav) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 429) {
                recordRateLimit(conn.getHeaderField("Retry-After"), isWake = isWake)
                throw statusError(code, serverErrorName(text))
            }
            if (code !in 200..299) throw statusError(code, serverErrorName(text))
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

    fun parseHealth(body: String): HealthStatus {
        return try {
            val o = JSONObject(body)
            HealthStatus(
                ok = o.optBoolean("ok", false),
                aiConfigured = if (o.has("aiConfigured")) o.optBoolean("aiConfigured") else null,
                model = o.optString("model", "").ifBlank { null }
            )
        } catch (e: JSONException) {
            throw AiException(AiException.Kind.BAD_RESPONSE, "invalid health json")
        }
    }

    @Volatile private var lastWarmAt = 0L

    /**
     * تسخين الخادم في الخلفية (بدء Render البارد) دون انتظار نتيجة.
     * يُستدعى عند فتح التطبيق وعند فتح القفل، مخنوقًا زمنيًا حتى لا
     * يتحول لطلبات متكررة. لا يرسل أي محتوى مستخدم.
     */
    fun warmUp(baseUrl: String, token: String, deviceId: String = "") {
        val base = normalizeBaseUrl(baseUrl) ?: return
        val now = System.currentTimeMillis()
        if (now < rateLimitUntilMs) return
        if (now - lastWarmAt < 4 * 60_000L) return
        lastWarmAt = now
        Thread {
            try { request("GET", "$base/health", token, null, HEALTH_READ_TIMEOUT_MS, deviceId) }
            catch (e: Exception) { /* التسخين اختياري؛ الأمر الحقيقي سيظهر الخطأ */ }
        }.apply { isDaemon = true; name = "mosaedi-warmup" }.start()
    }

    fun health(baseUrl: String, token: String, deviceId: String = ""): HealthStatus {
        val base = normalizeBaseUrl(baseUrl) ?: throw AiException(AiException.Kind.NOT_CONFIGURED, "backend url missing")
        val (code, text) = request("GET", "$base/health", token, null, HEALTH_READ_TIMEOUT_MS, deviceId)
        if (code !in 200..299) throw statusError(code)
        return parseHealth(text)
    }

    internal fun statusError(code: Int, serverError: String = "unknown"): AiException = when (code) {
        401, 403 -> AiException(AiException.Kind.UNAUTHORIZED, "http $code $serverError")
        429 -> AiException(AiException.Kind.RATE_LIMITED, "http 429 $serverError")
        503 -> AiException(AiException.Kind.AI_UNAVAILABLE, "http 503 $serverError")
        504 -> AiException(AiException.Kind.TIMEOUT, "http 504 $serverError")
        else -> AiException(AiException.Kind.SERVER, "http $code $serverError")
    }

    private fun request(method: String, url: String, token: String, body: String?, readTimeoutMs: Int, deviceId: String = ""): Pair<Int, String> {
        val (code, text, _) = requestWithRetryAfter(method, url, token, body, readTimeoutMs, deviceId)
        return code to text
    }

    private fun requestWithRetryAfter(method: String, url: String, token: String, body: String?, readTimeoutMs: Int, deviceId: String = ""): Triple<Int, String, String?> {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", "application/json")
                if (deviceId.isNotBlank()) setRequestProperty(DEVICE_HEADER, deviceId.trim())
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
            val retryAfter = if (code == 429) conn.getHeaderField("Retry-After") else null
            return Triple(code, text, retryAfter)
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
