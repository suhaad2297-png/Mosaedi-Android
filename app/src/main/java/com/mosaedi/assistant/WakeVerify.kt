package com.mosaedi.assistant

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * بوابة تحقق صامتة بعد مرشح كلمة التنبيه.
 *
 * تضييق صيغ sherpa الإنجليزي لم يكفِ على هاتف سها: أي صوت قريب يرشّحه
 * المحرك. لذلك المرشح وحده لا ينطق ولا يهتز ولا يبدأ جلسة. يُحتفظ بمخزن
 * دائري قصير قبل المرشح وبعده، ويُحوَّل أقصر مقطع ممكن نصًا عبر Whisper،
 * ولا يُقبل إلا إن طابق النص الاسم المسجل الذي اختاره الكفيف. الرفض صامت
 * تمامًا والعودة لانتظار المناداة.
 *
 * مفاضلة خصوصية صريحة: عند مرشح فقط قد يغادر مقطع قصير (نحو ١٫٥ ثانية)
 * الجهاز للتحقق قبل تأكيد الاسم. لا حفظ للمقطع، ولا إرسال عند صمت/نقر/
 * ضوضاء ترفضها البوابة المحلية، ولا تلميح فيه الاسم حتى لا يتحيّز Whisper
 * لاختلاقه من ضوضاء.
 */
object WakeVerify {
    const val PRE_SAMPLES = WakeWord.SAMPLE_RATE * 6 / 5        // 1.2s قبل المرشح
    const val POST_SAMPLES = WakeWord.SAMPLE_RATE * 7 / 20      // 0.35s بعده
    const val MIN_CANDIDATE_INTERVAL_MS = 2_500L
    const val MAX_CONSECUTIVE_REJECTS = 6
    const val COOLDOWN_MS = 15_000L
    const val VERIFY_CONNECT_TIMEOUT_MS = 5_000
    const val VERIFY_READ_TIMEOUT_MS = 9_000

    /** مخزن دائري لآخر ثوانٍ من الميكروفون، في الذاكرة فقط ولا يُحفظ. */
    class RingBuffer(private val capacity: Int) {
        private val buf = ShortArray(capacity)
        private var writePos = 0
        private var filled = 0

        @Synchronized
        fun add(chunk: ShortArray, count: Int = chunk.size) {
            for (i in 0 until count) {
                buf[writePos] = chunk[i]
                writePos = (writePos + 1) % capacity
                if (filled < capacity) filled++
            }
        }

        /** آخر [samples] عيّنة بترتيبها الزمني، أو كل المتاح إن أقل. */
        @Synchronized
        fun snapshot(samples: Int): ShortArray {
            val n = min(samples, filled)
            val out = ShortArray(n)
            var pos = (writePos - n + capacity) % capacity
            for (i in 0 until n) {
                out[i] = buf[pos]
                pos = (pos + 1) % capacity
            }
            return out
        }

        @Synchronized
        fun clear() {
            filled = 0
            writePos = 0
            buf.fill(0)
        }
    }

    data class GateResult(val pass: Boolean, val reason: String)

    /**
     * بوابة محلية قبل أي إرسال: صمت ونقر وضوضاء عالية التردد تُرفض على
     * الجهاز فلا تغادره. العتبات واطية عمدًا حتى لا ترفض صوتًا حقيقيًا
     * واطيًا كما حدث مع بوابات سابقة؛ الحكم النهائي لمطابقة النص.
     */
    fun localGate(pcm: ShortArray): GateResult {
        if (pcm.size < WakeWord.SAMPLE_RATE / 4) {
            return GateResult(false, "مقطع التحقق قصير جدًا")
        }
        var peak = 0
        var sum = 0.0
        var crossings = 0
        var prevSign = 0
        for (v in pcm) {
            val a = if (v < 0) -v.toInt() else v.toInt()
            if (a > peak) peak = a
            sum += v.toDouble() * v
            val sign = if (v > 0) 1 else if (v < 0) -1 else 0
            if (sign != 0 && prevSign != 0 && sign != prevSign) crossings++
            if (sign != 0) prevSign = sign
        }
        val rms = sqrt(sum / pcm.size)
        if (peak < 90 || rms < 18.0) {
            return GateResult(false, "صمت أو صوت شبه صامت؛ رُفض محليًا دون إرسال")
        }
        val zcr = crossings.toDouble() / pcm.size
        if (zcr > 0.45) {
            return GateResult(false, "ضوضاء عالية التردد؛ رُفضت محليًا دون إرسال")
        }
        // نقر كتابة/لمس: نبضات حادة متقطعة، عامل قمة عالٍ ونشاط متقطع
        val crest = peak / max(rms, 1.0)
        val chunk = WakeWord.SAMPLE_RATE / 50
        var active = 0
        var total = 0
        var i = 0
        while (i < pcm.size) {
            var cs = 0.0
            val end = min(pcm.size, i + chunk)
            for (j in i until end) cs += pcm[j].toDouble() * pcm[j]
            if (sqrt(cs / max(1, end - i)) > max(50.0, rms * 0.4)) active++
            total++
            i += chunk
        }
        val activeRatio = if (total == 0) 0.0 else active.toDouble() / total
        if (crest > 6.5 && activeRatio < 0.22) {
            return GateResult(false, "نقر أو لمس متقطع؛ رُفض محليًا دون إرسال")
        }
        return GateResult(true, "")
    }

    data class MatchResult(val accepted: Boolean, val reason: String)

    private val exactHallucinations = listOf(
        "شكرا", "شكرا لك", "شكرا لكم", "شكرا جزيلا", "موسيقى", "تابعونا"
    ).map { LocalCommands.normalize(it) }.toSet()

    private val phraseHallucinations = listOf(
        "اشتركوا في القناة", "اشترك في القناة", "شكرا للمشاهدة",
        "لا تنسوا الاشتراك", "ترجمة نانسي قنقر", "اهلا وسهلا بكم", "الى اللقاء"
    ).map { LocalCommands.normalize(it) }

    /** هل النص من هلوسات Whisper الشائعة عند الصمت أو الصوت الضعيف؟ */
    fun isHallucination(transcript: String): Boolean {
        val n = LocalCommands.normalize(transcript)
        if (n.isEmpty()) return false
        return n in exactHallucinations || phraseHallucinations.any { n == it || n.contains(it) }
    }

    /** هيكل حروف ساكنة: حذف حروف المد والهاء الأخيرة. */
    fun skeleton(word: String): String {
        val n = LocalCommands.normalize(word).replace(" ", "")
        val trimmed = if (n.endsWith("ه")) n.dropLast(1) else n
        return trimmed.filter { it !in "اويى" }
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                curr[j] = minOf(
                    prev[j] + 1,
                    curr[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                )
            }
            val t = prev; prev = curr; curr = t
        }
        return prev[b.length]
    }

    /**
     * صيغ الاسم كما قد يكتبها Whisper: الاسم نفسه، ونهاية ه/ة قد تُسمع
     * ا أو ي أو تُحذف («نوره» ← نورا/نوري/نور). الصيغة المحذوفة النهاية
     * لا تُقبل إلا إن كانت النص كله، حتى لا ينشّط «نور الشمس» المساعد.
     */
    fun nameVariants(name: String): Pair<Set<String>, Set<String>> {
        val n = LocalCommands.normalize(name).replace(" ", "")
        val full = mutableSetOf(n)
        val truncated = mutableSetOf<String>()
        if (n.endsWith("ه") && n.length >= 3) {
            full.add(n.dropLast(1) + "ا")
            full.add(n.dropLast(1) + "اه")
            full.add(n.dropLast(1) + "ي")
            truncated.add(n.dropLast(1))
        }
        if (n.endsWith("ي") && n.length >= 5) {
            full.add(n.dropLast(1))
            if (n.startsWith("م") && n.length >= 6) {
                // «مساعدي» قد يكتبها Whisper «ساعدي» عند ضعف بداية الصوت
                truncated.add(n.drop(1))
            }
        }
        // صيغ لاتينية إن كتب Whisper الاسم بحروف إنجليزية
        val latin = SherpaWakeEngine.transliterate(name).lowercase()
        if (latin.length >= 3) {
            full.add(latin)
            SherpaWakeEngine.strictVariants(name).forEach { full.add(it.lowercase()) }
        }
        return full to truncated
    }

    /**
     * هل نص التحقق مناداة بالاسم المسجل؟ الاسم في أول الكلام (مع «يا»
     * اختيارية ملتصقة أو منفصلة) أو النص كله قصيرًا. كلام عادي فيه كلمة
     * قريبة الصوت في وسط جملة طويلة لا يكفي.
     */
    fun matchesName(transcript: String, assistantName: String): MatchResult {
        val n = LocalCommands.normalize(transcript)
        if (n.isEmpty()) return MatchResult(false, "نص التحقق فارغ")
        if (isHallucination(transcript)) {
            return MatchResult(false, "نص التحقق هلوسة صمت أو ضوضاء معروفة: «$transcript»")
        }
        val nameNorm = LocalCommands.normalize(assistantName).replace(" ", "")
        if (nameNorm.isEmpty()) return MatchResult(false, "لا اسم مسجل للمقارنة")
        val (full, truncated) = nameVariants(assistantName)
        val tokens = n.split(" ").filter { it.isNotBlank() }
        if (tokens.isEmpty()) return MatchResult(false, "نص التحقق فارغ")

        // «يا» منفصلة أو ملتصقة بالاسم في نفَس واحد
        val effective = tokens.mapIndexed { idx, tok ->
            when {
                idx == 0 && tok == "يا" -> ""
                tok.startsWith("يا") && tok.length > 2 &&
                    (tok.drop(2) in full || tok.drop(2) in truncated) -> tok.drop(2)
                else -> tok
            }
        }.filter { it.isNotBlank() }
        if (effective.isEmpty()) return MatchResult(false, "نص التحقق «يا» فقط")

        val singleToken = effective.size == 1
        // الاسم أول الكلام فقط، أو بعد «اسمعي»؛ اسم في وسط جملة عادية
        // («قالت نوره أمس...») ليس مناداة ولا ينشّط المساعد.
        val searchUpTo = when {
            effective.size == 1 -> 1
            effective[0] in setOf("اسمع", "اسمعي", "هيه", "هاي") -> min(2, effective.size)
            else -> 1
        }
        for (idx in 0 until searchUpTo) {
            val tok = effective[idx]
            when {
                tok in full ->
                    return MatchResult(true, "طابق النص الاسم «$assistantName» (كلمة «$tok»)")
                singleToken && tok in truncated ->
                    return MatchResult(true, "طابق النص الاسم «$assistantName» بصيغة محذوفة النهاية «$tok»")
                tok.length >= nameNorm.length && tok.first() == nameNorm.first() &&
                    editDistance(tok, nameNorm) <= 1 ->
                    return MatchResult(true, "طابق النص الاسم «$assistantName» تقريبيًا (كلمة «$tok»)")
                // هيكل حروف ساكنة للأسماء الأطول فقط؛ للأسماء القصيرة
                // يلتبس («سالم»/«سلام») فلا يكفي وحده.
                nameNorm.length >= 5 && tok.length >= 4 &&
                    tok.first() == nameNorm.first() &&
                    skeleton(tok) == skeleton(nameNorm) &&
                    editDistance(tok, nameNorm) <= 2 ->
                    return MatchResult(true, "طابق هيكل حروف «$tok» الاسم «$assistantName»")
            }
        }
        return MatchResult(
            false,
            "نص التحقق «$transcript» لا يطابق الاسم «$assistantName»؛ رُفض بصمت"
        )
    }

    /** WAV ‏16-bit أحادي 16kHz من PCM، أقصر مقطع تحقق ممكن. */
    fun wavFromPcm(pcm: ShortArray): ByteArray {
        val dataSize = pcm.size * 2
        val out = ByteArray(44 + dataSize)
        fun putInt(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
            out[offset + 2] = ((value shr 16) and 0xFF).toByte()
            out[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun putShort(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putInt(4, 36 + dataSize)
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        putInt(16, 16)
        putShort(20, 1)                       // PCM
        putShort(22, 1)                       // أحادي
        putInt(24, WakeWord.SAMPLE_RATE)
        putInt(28, WakeWord.SAMPLE_RATE * 2)  // بايت/ثانية
        putShort(32, 2)                       // محاذاة كتلة
        putShort(34, 16)                      // بت/عيّنة
        "data".toByteArray(Charsets.US_ASCII).copyInto(out, 36)
        putInt(40, dataSize)
        for (i in pcm.indices) putShort(44 + i * 2, pcm[i].toInt())
        return out
    }


    /** أسباب فتح ميكروفون الأوامر المسموحة فقط؛ أي سبب آخر يُرفض ويُسجل. */
    enum class ListenReason(val label: String) {
        WAKE_CONFIRMED("كلمة تنبيه مؤكدة بمرحلتين"),
        MANUAL("إشارة يدوية صريحة"),
        FOLLOW_UP("متابعة بعد سؤال")
    }

    const val FOLLOW_UP_WINDOW_MS = 6_000L
    const val COMMAND_MAX_MS = 20_000L

    fun listenAllowed(reason: ListenReason?, nowMs: Long, followUpUntilMs: Long): Boolean =
        when (reason) {
            ListenReason.WAKE_CONFIRMED, ListenReason.MANUAL -> true
            ListenReason.FOLLOW_UP -> nowMs <= followUpUntilMs
            null -> false
        }

    /**
     * خنق المرشحات: فاصل أدنى بين تحققين، وتهدئة قصيرة بعد رفض متتالٍ
     * حتى لا تغرق ضوضاء مستمرة الخادم. كلمة التنبيه لا تُطفأ أبدًا بهذا.
     */
    /**
     * مولّد مرشح صامت من كلام واضح قصير، لا حكم مناداة.
     * محرك sherpa الإنجليزي قد لا يرشّح الاسم العربي أصلًا رغم حلقة حية،
     * فلا يصح أن يكون الباب الوحيد. مقطع كلام بعد صمت ومدته معقولة يرشّح
     * بصمت، والحكم الوحيد مطابقة نص التحقق للاسم؛ كلام عادي يُرفض صامتًا.
     */
    class SpeechSegmentCandidate {
        private var noiseFloor = 35.0
        private var silenceChunks = 100
        private var voicedChunks = 0
        private var segmentChunks = 0
        private var trailingSilence = 0
        private var inSegment = false
        private var precededBySilence = false
        private var emittedForSegment = false

        fun reset() {
            silenceChunks = 100; voicedChunks = 0; segmentChunks = 0
            trailingSilence = 0; inSegment = false; emittedForSegment = false
        }

        /** chunk=20ms. يعيد طول المقطع بالمقاطع مرة واحدة عند الترشيح، وإلا صفرًا. */
        fun feed(rms: Double, peak: Int): Int {
            val threshold = maxOf(85.0, noiseFloor * 2.8)
            val voiced = rms >= threshold && peak >= 220
            if (!voiced && !inSegment) {
                noiseFloor = (noiseFloor * 0.97 + rms.coerceAtMost(180.0) * 0.03)
                silenceChunks++
                return 0
            }
            if (!inSegment) {
                inSegment = true
                precededBySilence = silenceChunks >= 25 // 500ms
                voicedChunks = 0; segmentChunks = 0; trailingSilence = 0
                emittedForSegment = false
            }
            segmentChunks++
            if (voiced) { voicedChunks++; trailingSilence = 0 } else trailingSilence++

            val enoughSpeech = voicedChunks >= 12 // 240ms كلام فعلي
            val ended = trailingSilence >= 16 // 320ms صمت بعد الكلام
            val longEnough = segmentChunks >= 90 // 1.8s: اسم+أمر في نفس واحد
            // مقطع انتهى بعد أكثر من ٣ ثوانٍ كلام محادثة/تلفاز لا مناداة قصيرة
            val plausibleLength = !ended || segmentChunks <= 150
            if (!emittedForSegment && precededBySilence && enoughSpeech && plausibleLength &&
                (ended || longEnough)
            ) {
                emittedForSegment = true
                val length = segmentChunks
                if (ended) finishSegment()
                return length
            }
            if (ended || segmentChunks >= 175) finishSegment()
            return 0
        }

        private fun finishSegment() {
            inSegment = false; voicedChunks = 0; segmentChunks = 0
            trailingSilence = 0; silenceChunks = 16; emittedForSegment = false
        }
    }

    const val MAX_VERIFICATIONS_PER_MINUTE = 3

    class CandidateThrottle {
        private var lastVerifyAt = 0L
        private var consecutiveRejects = 0
        private var cooldownUntil = 0L
        private val recent = ArrayDeque<Long>()

        @Synchronized
        fun shouldVerify(nowMs: Long): Boolean {
            if (nowMs < cooldownUntil) return false
            if (nowMs - lastVerifyAt < MIN_CANDIDATE_INTERVAL_MS) return false
            // سقف منزلق: غرفة فيها كلام متواصل لا ترسل كل مقطع للسحابة
            while (recent.isNotEmpty() && nowMs - recent.first() > 60_000L) recent.removeFirst()
            if (recent.size >= MAX_VERIFICATIONS_PER_MINUTE) return false
            lastVerifyAt = nowMs
            recent.addLast(nowMs)
            return true
        }

        @Synchronized
        fun onAccepted() {
            consecutiveRejects = 0
            cooldownUntil = 0L
        }

        @Synchronized
        fun onRejected(nowMs: Long) {
            consecutiveRejects++
            if (consecutiveRejects >= MAX_CONSECUTIVE_REJECTS) {
                cooldownUntil = nowMs + COOLDOWN_MS
                consecutiveRejects = 0
            }
        }

        @Synchronized
        fun inCooldown(nowMs: Long): Boolean = nowMs < cooldownUntil
    }
}


/** حكم جاهزية واحد للمحرك والحلقة؛ لا نجاح بعدّ صيغ وحدها. */
object WakeLoopHealth {
    fun ready(
        stateRunning: Boolean,
        engineLoaded: Boolean,
        templatesInLoop: Int,
        loopRunning: Boolean,
        lastHeartbeatAt: Long,
        nowMs: Long
    ): Boolean = stateRunning && engineLoaded && templatesInLoop > 0 && loopRunning &&
        lastHeartbeatAt > 0 && nowMs - lastHeartbeatAt <= 15_000L

    data class TestOutcome(val success: Boolean, val reason: String)

    /**
     * حكم اختبار مرحلتين: sherpa مرشح فقط، والتحقق النصي هو الحكم.
     * نجاح التحقق يكفي ولو لم يطابق sherpa، ورفضه يفشل ولو رشّح sherpa.
     */
    fun testOutcome(
        stage1Keyword: String,
        stage2Available: Boolean,
        stage2Accepted: Boolean,
        stage2Reason: String
    ): TestOutcome = when {
        stage2Available && stage2Accepted ->
            TestOutcome(true, "نجحت المرحلة الثانية: $stage2Reason")
        stage2Available ->
            TestOutcome(false, "رفضت المرحلة الثانية: $stage2Reason")
        stage1Keyword.isNotEmpty() ->
            TestOutcome(false, "رشّحت المرحلة الأولى بصيغة $stage1Keyword لكن المرحلة الثانية غير متاحة؛ لا نجاح كامل")
        else ->
            TestOutcome(false, "لم ترشّح المرحلة الأولى والمرحلة الثانية غير متاحة: $stage2Reason")
    }
}


/** سياسة نهاية كلام لا تقاطع وقفات طبيعية داخل الجملة. */
object SpeechEndpoint {
    const val MIN_SILENCE_MS = 2_400L
    const val MAX_RECORDING_MS = 20_000L
    const val NO_SPEECH_MS = 7_000L

    fun requiredSilenceMs(configuredMs: Long): Long =
        maxOf(MIN_SILENCE_MS, configuredMs).coerceAtMost(5_000L)

    /**
     * مخزن قبل الكلام مفيد فقط إن كان الكلام مستمرًا قرب نهايته (أمر في
     * نفس النفس بعد الاسم). إن انتهى الاسم وسكتت منتظرة الرد، يُرمى
     * المخزن حتى لا يُحسب صمت الانتظار نهايةً ويقطعها قبل أن تبدأ.
     */
    fun preRollUseful(pcm: ShortArray?, sampleRate: Int = 16_000): Boolean {
        if (pcm == null || pcm.isEmpty()) return false
        val chunk = sampleRate / 50
        var lastVoiced = -1
        var i = 0
        var index = 0
        while (i < pcm.size) {
            val end = minOf(pcm.size, i + chunk)
            var sum = 0.0
            for (j in i until end) sum += pcm[j].toDouble() * pcm[j]
            val rms = kotlin.math.sqrt(sum / (end - i))
            if (rms > 55.0) lastVoiced = index
            index++
            i = end
        }
        if (lastVoiced < 0) return false
        val trailingChunks = index - 1 - lastVoiced
        return trailingChunks * 20L < 600L
    }

    fun shouldStop(
        heardSpeech: Boolean,
        continuousSilenceMs: Long,
        elapsedMs: Long,
        configuredSilenceMs: Long,
        maxMs: Long = MAX_RECORDING_MS
    ): Boolean = when {
        elapsedMs >= minOf(maxMs, MAX_RECORDING_MS) -> true
        heardSpeech -> continuousSilenceMs >= requiredSilenceMs(configuredSilenceMs)
        else -> elapsedMs >= minOf(NO_SPEECH_MS, maxMs)
    }
}
