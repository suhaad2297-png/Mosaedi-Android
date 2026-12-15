package com.mosaedi.assistant

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import java.util.Locale

/**
 * كاشف كلمة تنبيه محلي بالكامل: بصمة MFCC + مطابقة DTW ضد عيّنات
 * يسجّلها المستخدم نفسه وهو يقول «مساعدي» (تسجيل صوتي من ٣ عيّنات).
 *
 * لماذا هذا وليس نموذجًا جاهزًا؟ لا يوجد نموذج كلمة تنبيه عربي مفتوح
 * بلا مفتاح/اشتراك يعمل فورًا (Porcupine بمفتاح سري، Vosk العربي
 * ١٠٤MB وبطارية ثقيلة، openWakeWord يحتاج تدريب مصنّف عربي وبيانات).
 * البصمة الصوتية الشخصية تعمل على الجهاز دون أي رفع صوت قبل التنبيه،
 * وتناسب صوت صاحبها الواطي لأنه هو من سجّل العيّنات بمستواه الطبيعي.
 *
 * الحدود بصراحة: معتمد على المتحدث (من سجّل العيّنات)، وأقل دقة من
 * Siri/Google، وقد يخطئ في الضجيج أو مع أصوات أخرى. لذلك تبقى طرق
 * المناداة البديلة (فتح القفل، زرا الصوت، البلاطة، الإشعار) عاملة.
 */
object WakeWord {

    const val SAMPLE_RATE = 16_000
    private const val FRAME = 400          // 25ms
    private const val HOP = 160            // 10ms
    private const val FFT_SIZE = 512
    private const val MEL_FILTERS = 26
    private const val CEPSTRA = 13

    /** عتبة مسافة DTW المطبّعة: أقل منها = كلمة التنبيه. */
    const val DEFAULT_THRESHOLD = 3.6

    /** نتيجة تقييم مرشح كلمة تنبيه، لعرضها في التشخيص الذاتي بدل صمت. */
    data class Evaluation(
        val distance: Double,
        val threshold: Double,
        val accepted: Boolean,
        val reason: String,
        val candidateFrames: Int,
        val agreeingTemplates: Int = 0
    )

    /** بصمة صوتية: سلسلة إطارات MFCC (كل إطار 13 قيمة). */
    class Template(val frames: Array<FloatArray>) {
        val size: Int get() = frames.size

        /** تسلسل نصي مضغوط للحفظ المشفر محليًا. */
        fun serialize(): String =
            // Locale.ROOT إجباري: بلغة جهاز عربية يخرج %.3f بأرقام عربية
            // وفاصلة عشرية عربية (٫) فلا يقرأها deserialize، فتبقى العيّنات
            // «محفوظة لكن لا تُقرأ» وحلقة الكشف متوقفة. هذا كان سبب فشل سها.
            frames.joinToString(";") { f ->
                f.joinToString(",") { String.format(Locale.ROOT, "%.3f", it) }
            }

        companion object {
            fun deserialize(raw: String): Template? {
                if (raw.isBlank()) return null
                return try {
                    // ترحيل عيّنات قديمة كُتبت بلغة الجهاز: أرقام عربية
                    // (٠١٢٣ / ۰۱۲۳)، فاصلة عشرية عربية ٫، فاصل آلاف ٬، ناقص −.
                    val normalized = normalizeStoredNumbers(raw)
                    val frames = normalized.split(";").map { part ->
                        part.split(",").map { it.trim().toFloat() }.toFloatArray()
                    }.filter { it.size == CEPSTRA * 2 }
                    if (frames.size < 8) null else Template(frames.toTypedArray())
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    /** يطبع أرقامًا مخزنة بأي لغة جهاز إلى صيغة يقرأها toFloat. */
    internal fun normalizeStoredNumbers(raw: String): String {
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            out.append(
                when (ch) {
                    in '٠'..'٩' -> '0' + (ch - '٠')
                    in '۰'..'۹' -> '0' + (ch - '۰')
                    '٫' -> '.'
                    '٬' -> continue
                    '−', '–' -> '-'
                    else -> ch
                }
            )
        }
        return out.toString()
    }

    /** بوابة صدى/تداخل: لا تنشيط أثناء نطق البرنامج أو حمايته أو جلسة جارية. */
    fun shouldSuppressCandidate(
        nowMs: Long,
        echoGuardUntilMs: Long,
        ttsSpeaking: Boolean,
        sessionBusy: Boolean
    ): Boolean = ttsSpeaking || sessionBusy || nowMs < echoGuardUntilMs

    /** العيّنات صالحة فقط للاسم الذي سُجلت به؛ تغيير الاسم يلزم إعادة تسجيل. */
    fun templatesMatchName(storedName: String, currentName: String): Boolean =
        storedName.trim().equals(currentName.trim(), ignoreCase = true)

    /**
     * يستخرج بصمة MFCC من PCM16 أحادي 16kHz. يعيد null إن كان المقطع
     * قصيرًا جدًا أو صامتًا. تطبيع CMVN يجعل البصمة أقل حساسية لمستوى
     * الصوت (مهم للصوت الواطي) ولمسافة الهاتف.
     */
    fun extractTemplate(pcm: ShortArray): Template? {
        val trimmed = trimSilence(pcm) ?: return null
        if (trimmed.size < SAMPLE_RATE / 4) return null // أقل من 250ms
        val frames = mfcc(trimmed)
        if (frames.size < 8) return null
        return Template(frames)
    }

    /** قصّ الصمت من الطرفين بعتبة نسبية لذروة المقطع. */
    internal fun trimSilence(pcm: ShortArray): ShortArray? {
        if (pcm.isEmpty()) return null
        var peak = 0
        for (v in pcm) { val a = if (v < 0) -v.toInt() else v.toInt(); if (a > peak) peak = a }
        if (peak < 70) return null
        val threshold = max(35.0, peak * 0.04)
        val chunk = SAMPLE_RATE / 50 // 20ms
        var first = -1
        var last = -1
        var i = 0
        while (i < pcm.size) {
            var sum = 0.0
            val end = min(pcm.size, i + chunk)
            for (j in i until end) sum += pcm[j].toDouble() * pcm[j]
            val rms = sqrt(sum / max(1, end - i))
            if (rms > threshold) {
                if (first < 0) first = i
                last = end
            }
            i += chunk
        }
        if (first < 0) return null
        val pad = SAMPLE_RATE / 20 // 50ms
        val from = max(0, first - pad)
        val to = min(pcm.size, last + pad)
        return pcm.copyOfRange(from, to)
    }

    internal fun mfcc(pcm: ShortArray): Array<FloatArray> {
        // Pre-emphasis
        val signal = DoubleArray(pcm.size)
        var prev = 0.0
        for (i in pcm.indices) {
            val v = pcm[i] / 32768.0
            signal[i] = v - 0.97 * prev
            prev = v
        }
        val frameCount = if (signal.size <= FRAME) 1 else 1 + (signal.size - FRAME) / HOP
        val filters = melFilterbank()
        val out = ArrayList<FloatArray>(frameCount)
        val window = DoubleArray(FRAME) { 0.54 - 0.46 * cos(2 * PI * it / (FRAME - 1)) }
        for (f in 0 until frameCount) {
            val start = f * HOP
            val re = DoubleArray(FFT_SIZE)
            val im = DoubleArray(FFT_SIZE)
            for (i in 0 until FRAME) {
                val idx = start + i
                re[i] = if (idx < signal.size) signal[idx] * window[i] else 0.0
            }
            fft(re, im)
            val power = DoubleArray(FFT_SIZE / 2 + 1) { k ->
                (re[k] * re[k] + im[k] * im[k]) / FFT_SIZE
            }
            val melEnergies = DoubleArray(MEL_FILTERS) { m ->
                var sum = 0.0
                val filter = filters[m]
                for (k in power.indices) sum += power[k] * filter[k]
                ln(max(sum, 1e-10))
            }
            val cep = FloatArray(CEPSTRA)
            for (c in 0 until CEPSTRA) {
                var sum = 0.0
                for (m in 0 until MEL_FILTERS) {
                    sum += melEnergies[m] * cos(PI * c * (m + 0.5) / MEL_FILTERS)
                }
                cep[c] = sum.toFloat()
            }
            out.add(cep)
        }
        // معاملات دلتا (تغيّر الإطارات) تميّز ترتيب المقاطع: «مساعدي»
        // ليست عكسها ولا كلمة بنفس الحروف بترتيب آخر
        val withDelta = out.mapIndexed { idx, frame ->
            val prev = out[max(0, idx - 2)]
            val next = out[min(out.size - 1, idx + 2)]
            FloatArray(CEPSTRA * 2) { d ->
                if (d < CEPSTRA) frame[d] else (next[d - CEPSTRA] - prev[d - CEPSTRA]) / 4f
            }
        }
        out.clear()
        out.addAll(withDelta)
        // تطبيع جزئي: نطرح نصف متوسط المقطع فقط، حتى يبقى فرق طيف
        // الكلمات المختلفة ظاهرًا، ونقسم على انحراف بحد أدنى واسع حتى
        // لا يتضخم ضجيج مقطع هادئ. الصوت الواطي يبقى قريبًا لأن c0
        // (الطاقة) مستبعد من المسافة أصلًا.
        if (out.isNotEmpty()) {
            for (c in 0 until CEPSTRA * 2) {
                var mean = 0.0
                for (f in out) mean += f[c]
                mean /= out.size
                var variance = 0.0
                for (f in out) { val d = f[c] - mean; variance += d * d }
                val std = sqrt(variance / out.size).coerceAtLeast(1.2)
                for (f in out) f[c] = ((f[c] - mean * 0.5) / std).toFloat()
            }
        }
        return out.toTypedArray()
    }

    private fun melFilterbank(): Array<DoubleArray> {
        fun hzToMel(hz: Double) = 2595.0 * kotlin.math.log10(1.0 + hz / 700.0)
        fun melToHz(mel: Double) = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)
        val lowMel = hzToMel(80.0)
        val highMel = hzToMel(7600.0)
        val points = DoubleArray(MEL_FILTERS + 2) { i ->
            melToHz(lowMel + (highMel - lowMel) * i / (MEL_FILTERS + 1))
        }
        val bins = IntArray(points.size) { i ->
            ((FFT_SIZE + 1) * points[i] / SAMPLE_RATE).toInt().coerceIn(0, FFT_SIZE / 2)
        }
        return Array(MEL_FILTERS) { m ->
            val filter = DoubleArray(FFT_SIZE / 2 + 1)
            val left = bins[m]; val center = bins[m + 1]; val right = bins[m + 2]
            for (k in left until center) {
                if (center > left) filter[k] = (k - left).toDouble() / (center - left)
            }
            for (k in center until right) {
                if (right > center) filter[k] = (right - k).toDouble() / (right - center)
            }
            filter
        }
    }

    /** FFT تكراري Cooley-Tukey (الحجم قوة للعدد 2). */
    internal fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cwr = 1.0; var cwi = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cwr - im[i + k + len / 2] * cwi
                    val vi = re[i + k + len / 2] * cwi + im[i + k + len / 2] * cwr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val nextWr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr
                    cwr = nextWr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun frameDistance(a: FloatArray, b: FloatArray): Double {
        var sum = 0.0
        // نتجاهل c0 (الطاقة) لأنه حساس لمستوى الصوت أكثر من الكلمة نفسها
        for (i in 1 until min(a.size, b.size)) {
            val d = (a[i] - b[i]).toDouble()
            sum += d * d
        }
        return sqrt(sum)
    }

    /**
     * مسافة DTW مطبّعة بطول المسار بين بصمتين، مع نافذة Sakoe-Chiba
     * تمنع محاذاة مشوّهة وتسرّع الحساب. أصغر = أشبه.
     */
    fun distance(a: Template, b: Template): Double {
        val n = a.size; val m = b.size
        if (n == 0 || m == 0) return Double.MAX_VALUE
        val band = max(10, (max(n, m) * 0.45).toInt())
        val inf = Double.MAX_VALUE / 4
        var prev = DoubleArray(m) { inf }
        var curr = DoubleArray(m) { inf }
        for (i in 0 until n) {
            val jFrom = max(0, i * m / n - band)
            val jTo = min(m - 1, i * m / n + band)
            for (j in 0 until m) curr[j] = inf
            for (j in jFrom..jTo) {
                val cost = frameDistance(a.frames[i], b.frames[j])
                curr[j] = cost + when {
                    i == 0 && j == 0 -> 0.0
                    i == 0 -> curr[j - 1]
                    j == 0 -> prev[j]
                    else -> minOf(prev[j], curr[j - 1], prev[j - 1])
                }
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        val total = prev[m - 1]
        if (total >= inf) return Double.MAX_VALUE
        return total / (n + m)
    }

    /**
     * هل المقطع كلمة التنبيه؟ يقارن بأقرب عيّنة مسجلة، ويشترط طولًا
     * قريبًا من طول العيّنات حتى لا تُقبل كلمة أطول فيها مقطع مشابه.
     */
    fun isWakeWord(
        pcm: ShortArray,
        templates: List<Template>,
        threshold: Double = DEFAULT_THRESHOLD
    ): Boolean = evaluate(pcm, templates, threshold).accepted

    /** تقييم كامل مع الدرجة وسبب الرفض، لزر «اختبر كلمة التنبيه الآن». */
    fun evaluate(
        pcm: ShortArray,
        templates: List<Template>,
        threshold: Double = calibratedThreshold(templates)
    ): Evaluation {
        if (templates.isEmpty()) {
            return Evaluation(Double.MAX_VALUE, threshold, false, "لا عيّنات مسجلة", 0)
        }
        // بوابة طاقة قبل البصمة: الصمت والضجيج الخافت لا يصلان للمطابقة أصلًا
        var peak = 0; var sum = 0.0; var crossings = 0; var prev = 0
        for (v in pcm) {
            val a = if (v < 0) -v.toInt() else v.toInt()
            if (a > peak) peak = a
            sum += v.toDouble() * v
            val sign = if (v > 0) 1 else if (v < 0) -1 else 0
            if (sign != 0 && prev != 0 && sign != prev) crossings++
            if (sign != 0) prev = sign
        }
        val rms = if (pcm.isEmpty()) 0.0 else sqrt(sum / pcm.size)
        val zcr = if (pcm.isEmpty()) 0.0 else crossings.toDouble() / pcm.size
        if (peak < 90 || rms < 22.0) {
            return Evaluation(Double.MAX_VALUE, threshold, false,
                "الصوت أخفت من أن يكون مناداة واضحة", 0)
        }
        if (zcr > 0.42) {
            return Evaluation(Double.MAX_VALUE, threshold, false,
                "الصوت ضجيج عالي التردد لا كلام واضح", 0)
        }
        // بوابة كتابة/لمس: نقرات لوحة المفاتيح نبضات قصيرة حادة بينها
        // صمت؛ الكلام الحقيقي طاقة موزعة. عامل قمة عالٍ أو نشاط متقطع
        // جدًا = نقر/ضجيج لا مناداة، مهما اقتربت البصمة صدفة.
        val crest = if (rms > 0) peak / rms else Double.MAX_VALUE
        val chunk = SAMPLE_RATE / 50
        var activeChunks = 0; var totalChunks = 0; var i = 0
        while (i < pcm.size) {
            var cs = 0.0; val end = min(pcm.size, i + chunk)
            for (j in i until end) cs += pcm[j].toDouble() * pcm[j]
            if (sqrt(cs / max(1, end - i)) > max(60.0, rms * 0.45)) activeChunks++
            totalChunks++; i += chunk
        }
        val activeRatio = if (totalChunks == 0) 0.0 else activeChunks.toDouble() / totalChunks
        if (crest > 14.0 || activeRatio < 0.28) {
            return Evaluation(Double.MAX_VALUE, threshold, false,
                "الصوت نقر كتابة أو لمس متقطع لا مناداة", 0)
        }
        val candidate = extractTemplate(pcm)
            ?: return Evaluation(
                Double.MAX_VALUE, threshold, false,
                "الصوت قصير جدًا أو صامت فلم تُستخرج بصمة", 0
            )
        // تحقق متعدد المراحل ضد التنشيط الكاذب: أقرب عيّنة تحت العتبة،
        // واتفاق عيّنتين على الأقل، ووسيط المسافات قريب — مقطع تلفاز أو
        // ضجيج قد يقترب من عيّنة واحدة صدفة، لا من بصمة الصوت كلها.
        val perTemplate = templates.map { bestDistance(candidate, listOf(it)) }.sorted()
        val distance = perTemplate.first()
        val agreeing = perTemplate.count { it < threshold * 1.12 }
        val median = perTemplate[perTemplate.size / 2]
        val requiredAgree = if (templates.size >= 3) 2 else templates.size
        val accepted = distance < threshold && agreeing >= requiredAgree &&
            median < threshold * 1.18
        val reason = when {
            accepted -> "قُبلت كلمة التنبيه باتفاق $agreeing عيّنات"
            distance == Double.MAX_VALUE -> "طول المقطع بعيد جدًا عن طول العيّنات"
            distance >= threshold -> "المسافة أعلى من عتبة القبول"
            agreeing < requiredAgree -> "اقترب من عيّنة واحدة فقط؛ رُفض منعًا للتنشيط الكاذب"
            else -> "وسيط المسافات بعيد؛ رُفض منعًا للتنشيط الكاذب"
        }
        return Evaluation(distance, threshold, accepted, reason, candidate.size, agreeing)
    }

    /**
     * عتبة معايرة من عيّنات التسجيل نفسها: تباين صوت المستخدم بين
     * عيّناته يحدد الهامش، بدل رقم ثابت قد يرفض صوتًا واطيًا متغيرًا
     * أو يقبل كلامًا آخر. محصورة بين حدّين آمنين.
     */
    fun calibratedThreshold(templates: List<Template>): Double {
        if (templates.size < 2) return DEFAULT_THRESHOLD
        var maxPair = 0.0
        for (i in templates.indices) {
            for (j in i + 1 until templates.size) {
                maxPair = max(maxPair, distance(templates[i], templates[j]))
            }
        }
        // عتبة مشددة بعد تنشيطات كاذبة عند سها وهي ساكتة: السقف 4.0
        // لا 4.7، ويعوّض الصوت الواطي اتفاق العيّنات لا رخاوة العتبة.
        return (maxPair * 1.25 + 1.0).coerceIn(3.35, 4.0)
    }

    fun bestDistance(candidate: Template, templates: List<Template>): Double {
        var best = Double.MAX_VALUE
        for (t in templates) {
            val ratio = candidate.size.toDouble() / t.size
            if (ratio < 0.55 || ratio > 1.9) continue
            // عقوبة خفيفة لاختلاف الطول بدل رفض فوري
            val penalty = 1.0 + 0.18 * kotlin.math.abs(kotlin.math.ln(ratio))
            best = min(best, distance(candidate, t) * penalty)
            // نافذة منزلقة: «يا مساعدي» أو «مساعدي اسمع» في نفَس واحد يجعل
            // المقطع أطول من العيّنة؛ ابحث عن الكلمة داخل المقطع نفسه.
            if (candidate.size > t.size * 1.15) {
                for (scale in doubleArrayOf(0.85, 1.0, 1.2)) {
                    val win = (t.size * scale).toInt().coerceAtLeast(8)
                    if (win >= candidate.size) continue
                    // نوافذ الطرفين فقط («يا نوره» / «نوره اسمع»)؛ نافذة
                    // وسطى تفتح باب كلام تلفاز طويل فيه مقطع مشابه صدفة.
                    for (start in intArrayOf(0, candidate.size - win)) {
                        val sub = Template(candidate.frames.copyOfRange(start, start + win))
                        best = min(best, distance(sub, t) * 1.08)
                    }
                }
            }
        }
        return best
    }

    /** PCM من بايتات WAV (16-bit أحادي) كما ينتجها WavRecorder. */
    fun pcmFromWav(wav: ByteArray): ShortArray? {
        if (wav.size < 44) return null
        var offset = 12
        while (offset + 8 <= wav.size) {
            val id = String(wav, offset, 4, Charsets.US_ASCII)
            val size = (wav[offset + 4].toInt() and 0xFF) or
                ((wav[offset + 5].toInt() and 0xFF) shl 8) or
                ((wav[offset + 6].toInt() and 0xFF) shl 16) or
                ((wav[offset + 7].toInt() and 0xFF) shl 24)
            if (id == "data") {
                val from = offset + 8
                val count = min(size, wav.size - from) / 2
                if (count <= 0) return null
                return ShortArray(count) { i ->
                    ((wav[from + i * 2 + 1].toInt() shl 8) or (wav[from + i * 2].toInt() and 0xFF)).toShort()
                }
            }
            offset += 8 + size + (size % 2)
        }
        return null
    }
}

/**
 * حماية صدى عالمية عبر كل محركات نطق التطبيق (الخلفية/الواجهة/الوصول):
 * أثناء نطق البرنامج نفسه و١٫٦ ثانية بعده لا يُقبل أي مرشح كلمة تنبيه،
 * حتى لا يسمع صوته فينشّط نفسه.
 */
object SpeechGuard {
    @Volatile var guardUntilMs: Long = 0L
        private set
    val speaking: Boolean get() = System.currentTimeMillis() < guardUntilMs

    /** كتم بمهلة مقدرة فقط؛ فشل تحرير لا يعلّق المناداة للأبد. */
    fun markSpeaking(textLength: Int = 80, rate: Float = 1f) {
        val estimated = (1_500L + textLength * 170L / rate.coerceIn(0.5f, 2f)).toLong()
        guardUntilMs = System.currentTimeMillis() + estimated.coerceIn(3_000L, 65_000L)
    }

    fun markDone() {
        guardUntilMs = System.currentTimeMillis() + 700L
    }

    fun suppressed(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < guardUntilMs
}
