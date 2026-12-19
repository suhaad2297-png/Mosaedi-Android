package com.mosaedi.assistant

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * محرك كلمة تنبيه sherpa-onnx (Zipformer KWS ‏3.3M int8، Apache-2.0):
 * نموذج عصبي مدرّب على آلاف الساعات، لا بصمة MFCC/DTW بثلاث عيّنات.
 * الكشف محلي بالكامل؛ لا صوت يغادر الجهاز قبل المناداة.
 *
 * حدّ صريح: النموذج الجاهز إنجليزي (GigaSpeech)؛ لا يوجد نموذج KWS عربي
 * مفتوح بلا مفتاح. الاسم الذي يختاره الكفيف يُنقل صوتيًا إلى حروف
 * لاتينية («نوره» ← NOORA) وتُبنى منه صيغ كلمات مفتاحية متعددة.
 * الأسماء ذات الأصوات العربية الخاصة (ع/ح/خ/ق) أضعف تمثيلًا.
 */
/** واجهة الكاشف المحلي؛ تسمح بالرجوع للتحقق السحابي إن غابت ملفات النموذج. */
interface WakeDetector {
    val keywordLines: List<String>
    val engineLabel: String
    fun feed(pcm: ShortArray, count: Int = pcm.size): String
    fun reset()
    fun release()
}

/** بديل بلا نموذج محلي: لا يكتشف شيئًا، فتعتمد الحلقة على مقاطع الكلام + تحقق Whisper. */
class CloudOnlyDetector(val reason: String) : WakeDetector {
    override val keywordLines: List<String> = emptyList()
    override val engineLabel: String = "تحقق سحابي فقط (النموذج المحلي غير متوفر)"
    override fun feed(pcm: ShortArray, count: Int): String = ""
    override fun reset() {}
    override fun release() {}
}

object SherpaWakeEngine {
    const val ENGINE_NAME = "sherpa-onnx KWS Zipformer 3.3M int8 (محلي)"
    // قياس محلي 2026-12-13 بالنموذج نفسه وصوت عربي مولّد: عند 1.5/0.25
    // لم يسمع «نوره» العربية أصلًا (سمعها NO/NOAH لا NORA) ونجح 2/11،
    // وعند 3.0/0.05 مع صيغة NOAH نجح 6/11 دون تنشيط من صمت/ضجيج/نقر.
    const val THRESHOLD = 0.10f
    const val SCORE = 3.0f
    // قياس 2026-12-13 بعينات عربية مولّدة (١٢ مناداة، ٢٢ سلبية منها
    // كلام قريب الصوت وضوضاء ونقر): الصيغ الواسعة ١٢ بدفع ٣/عتبة ٠٫٠٥
    // أصابت ٤/١٢ ونشّطت كذبًا ٢/٢٢، والصيغ الضيقة الأربع بدفع ٣/عتبة
    // ٠٫١٠ أصابت ٤/١٢ بلا تنشيط كاذب. تأكيد مرحلة ثانية بإعادة تمرير
    // الصوت رفض كل المناداة الحقيقية في العينات، فلا يُستخدم.

    private val FILES = listOf(
        "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"
    )

    /** نقل صوتي عربي→لاتيني لاسم المساعد الذي يختاره الكفيف. */
    fun transliterate(name: String): String {
        val s = name.trim().lowercase()
        if (s.all { it in 'a'..'z' || it == ' ' }) return s.uppercase().replace(" ", "")
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val next = s.getOrNull(i + 1)
            when (c) {
                'ا', 'أ', 'إ', 'آ', 'ى' -> out.append('A')
                'ب' -> out.append('B')
                'ت', 'ط' -> out.append('T')
                'ث' -> out.append("TH")
                'ج' -> out.append('J')
                'ح' -> out.append('H')
                'ه' -> out.append(if (next == null) 'A' else 'H')
                'خ' -> out.append("KH")
                'د', 'ض' -> out.append('D')
                'ذ', 'ز', 'ظ' -> out.append('Z')
                'ر' -> out.append('R')
                'س', 'ص' -> out.append('S')
                'ش' -> out.append("SH")
                'ع' -> out.append('A')
                'غ' -> out.append("GH")
                'ف' -> out.append('F')
                'ق' -> out.append('K')
                'ك' -> out.append('K')
                'ل' -> out.append('L')
                'م' -> out.append('M')
                'ن' -> out.append('N')
                'و' -> out.append(if (next == null || next in "هة") "O" else "OO")
                'ي', 'ى' -> out.append("EE")
                'ة' -> out.append('A')
                'ؤ' -> out.append('O')
                'ئ' -> out.append("EE")
                'ء' -> Unit
                ' ' -> Unit
                else -> if (c in 'a'..'z') out.append(c.uppercaseChar())
            }
            i++
        }
        return out.toString().ifBlank { "NOORA" }
    }

    /**
     * صيغ نطق بديلة كما يسمعها النموذج الإنجليزي فعلًا لا كما تُكتب:
     * قياس محلي أظهر أنه يسمع «نوره» العربية NO/NOAH لا NORA، لأن
     * الراء الخفيفة بعد مدّ الواو تُبتلع ونهاية ة تُسمع AH. لذا تُبنى
     * بدائل مدروسة: قصر/مدّ الحركات، ونهاية RA←AH، و«يا» في نفَس واحد.
     */
    fun variants(name: String): List<String> = strictVariants(name)

    /**
     * صيغ المناداة الضيقة: أقرب أربع صيغ لما يسمعه النموذج، بلا الصيغ
     * الواسعة القريبة من كلام عادي (NOORAH/NOURA/YANOORA...).
     * «نوره» ← NOAH, NORAH, NOORA, YANOAH.
     */
    fun strictVariants(name: String): List<String> {
        val base = transliterate(name)
        val ah = when {
            base.endsWith("ORA") || base.endsWith("URA") -> base.dropLast(3) + "AH"
            base.endsWith("RA") -> base.dropLast(2) + "AH"
            base.endsWith("A") -> base + "H"
            else -> base
        }
        val shortH = base.replace("OO", "O").replace("EE", "E")
            .let { if (it.endsWith("A")) it + "H" else it }
        return listOf(ah, shortH, base, "YA$ah")
            .filter { it.length >= 3 }.distinct().take(4)
    }

    /** تقطيع BPE جشع بأطول تطابق من قاموس النموذج نفسه. */
    fun tokenize(word: String, tokens: Set<String>): String? {
        val out = ArrayList<String>()
        var rest = word
        var first = true
        while (rest.isNotEmpty()) {
            var matched: String? = null
            var matchedLen = 0
            for (len in rest.length downTo 1) {
                val piece = rest.substring(0, len)
                val cand = if (first) "▁$piece" else piece
                if (cand in tokens) { matched = cand; matchedLen = len; break }
            }
            if (matched == null) {
                // حرف مفرد بلا بادئة إن وجد، وإلا فشل صريح لا كلمة مشوّهة
                val single = rest.substring(0, 1)
                if (single !in tokens) return null
                matched = single; matchedLen = 1
            }
            out.add(matched)
            rest = rest.substring(matchedLen)
            first = false
        }
        return out.joinToString(" ")
    }

    fun keywordsText(name: String, tokens: Set<String>): String {
        val lines = variants(name).mapNotNull { v ->
            tokenize(v, tokens)?.let { "$it :$SCORE #$THRESHOLD @$v" }
        }
        return lines.joinToString("\n")
    }

    class Detector internal constructor(
        private val spotter: KeywordSpotter,
        override val keywordLines: List<String>,
        val latinName: String
    ) : WakeDetector {
        override val engineLabel: String = ENGINE_NAME
        private var stream: OnlineStream = spotter.createStream()
        @Volatile var lastKeyword: String = ""
            private set

        /** يغذّي مقطعًا ويعيد الكلمة المكتشفة أو فارغًا. */
        @Synchronized
        override fun feed(pcm: ShortArray, count: Int): String {
            val samples = FloatArray(count) { pcm[it] / 32768f }
            stream.acceptWaveform(samples, WakeWord.SAMPLE_RATE)
            var found = ""
            while (spotter.isReady(stream)) {
                spotter.decode(stream)
                val kw = spotter.getResult(stream).keyword
                if (kw.isNotEmpty()) found = kw
            }
            if (found.isNotEmpty()) {
                lastKeyword = found
                reset()
            }
            return found
        }

        @Synchronized
        override fun reset() {
            try { stream.release() } catch (e: Exception) { /* تجاهل */ }
            stream = spotter.createStream()
        }

        @Synchronized
        override fun release() {
            try { stream.release() } catch (e: Exception) { /* تجاهل */ }
            try { spotter.release() } catch (e: Exception) { /* تجاهل */ }
        }
    }

    @Volatile private var unavailableReason: String? = null

    /** سبب عدم توفر المحرك المحلي (ملفات نموذج أو مكتبة native ناقصة) أو null. */
    fun unavailableReason(): String? = unavailableReason

    /**
     * يبني الكاشف المحلي، وعند أي فشل (بما فيه UnsatisfiedLinkError وهو Error
     * لا Exception) يعيد كاشفًا سحابيًا فقط بدل إسقاط الحلقة كلها.
     */
    fun createOrFallback(context: Context, assistantName: String): WakeDetector {
        unavailableReason?.let { return CloudOnlyDetector(it) }
        return try {
            create(context, assistantName)
        } catch (t: Throwable) {
            val why = when (t) {
                is UnsatisfiedLinkError, is NoClassDefFoundError, is ExceptionInInitializerError ->
                    "مكتبة sherpa-onnx native غير موجودة في التطبيق"
                is java.io.FileNotFoundException -> "ملفات نموذج كلمة التنبيه غير موجودة في assets/kws"
                else -> t.message ?: t.javaClass.simpleName
            }
            // أخطاء الملفات/المكتبة دائمة؛ لا نعيد المحاولة كل دورة
            if (t is Error || t is java.io.FileNotFoundException) unavailableReason = why
            CloudOnlyDetector(why)
        }
    }

    /** ينسخ النموذج من assets مرة واحدة ويبني الكاشف؛ يرمي عند الفشل بسبب دقيق. */
    fun create(context: Context, assistantName: String): Detector {
        val dir = File(context.noBackupFilesDir, "kws")
        dir.mkdirs()
        for (f in FILES) {
            val dest = File(dir, f)
            if (!dest.exists() || dest.length() == 0L) {
                context.assets.open("kws/$f").use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
            }
            check(dest.length() > 0L) { "ملف نموذج كلمة التنبيه فارغ: $f" }
        }
        val tokens = File(dir, "tokens.txt").readLines()
            .mapNotNull { it.substringBeforeLast(' ').trim().ifBlank { null } }.toSet()
        val keywords = keywordsText(assistantName, tokens)
        check(keywords.isNotBlank()) { "تعذر بناء كلمة تنبيه من الاسم «$assistantName»" }
        val kwFile = File(dir, "keywords-${transliterate(assistantName)}.txt")
        kwFile.writeText(keywords)
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = WakeWord.SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, "encoder.int8.onnx").path,
                    decoder = File(dir, "decoder.int8.onnx").path,
                    joiner = File(dir, "joiner.int8.onnx").path
                ),
                tokens = File(dir, "tokens.txt").path,
                modelType = "zipformer2",
                numThreads = 1
            ),
            keywordsFile = kwFile.path,
            keywordsScore = SCORE,
            keywordsThreshold = THRESHOLD,
            numTrailingBlanks = 2
        )
        return Detector(KeywordSpotter(null, config), keywords.lines(), transliterate(assistantName))
    }

    /** نتيجة اختبار حاسمة: هل وصل صوت، مستواه، الصيغ المحملة، وسبب الرفض. */
    data class TestResult(
        val keyword: String,
        val durationMs: Long,
        val peak: Int,
        val rms: Double,
        val voicedRatio: Double,
        val loadedVariants: List<String>,
        val pass: String,
        val rejectReason: String
    )

    /** إحصاءات صوت الاختبار دون محرك؛ قابلة للاختبار محليًا. */
    fun audioStats(pcm: ShortArray): Triple<Int, Double, Double> {
        if (pcm.isEmpty()) return Triple(0, 0.0, 0.0)
        var peak = 0
        var sum = 0.0
        var voiced = 0
        val chunk = WakeWord.SAMPLE_RATE / 50 // 20ms
        var i = 0
        while (i < pcm.size) {
            val end = minOf(pcm.size, i + chunk)
            var s = 0.0
            for (j in i until end) {
                val v = pcm[j].toInt()
                val a = if (v < 0) -v else v
                if (a > peak) peak = a
                s += v.toDouble() * v
            }
            sum += s
            if (kotlin.math.sqrt(s / (end - i)) > 120.0) voiced += end - i
            i = end
        }
        return Triple(peak, kotlin.math.sqrt(sum / pcm.size), voiced.toDouble() / pcm.size)
    }

    private fun runPass(detector: Detector, pcm: ShortArray): String {
        detector.reset()
        // صمت قيادة 400ms كما في الحلقة الحية + مقاطع 20ms + ذيل ثانية
        // حتى يفرغ النموذج البثّي آخر رموز الكلمة قبل الحكم.
        var found = detector.feed(ShortArray(WakeWord.SAMPLE_RATE * 2 / 5))
        var i = 0
        val step = WakeWord.SAMPLE_RATE / 50
        while (i < pcm.size) {
            val end = minOf(pcm.size, i + step)
            val kw = detector.feed(pcm.copyOfRange(i, end))
            if (kw.isNotEmpty()) found = kw
            i = end
        }
        if (found.isEmpty()) found = detector.feed(ShortArray(WakeWord.SAMPLE_RATE))
        return found
    }

    /**
     * اختبار منطوق على صوت خام كما تلتقطه الحلقة الخلفية، لا بعد تطبيع
     * كسب يشوّهه. تمريرة ثانية بكسب معتدل إن كان الصوت واطيًا، ويُذكر
     * أيّ تمريرة نجحت حتى لا يُدّعى نجاح الخلفية من تمريرة الاختبار وحدها.
     */
    fun testPcm(context: Context, assistantName: String, pcm: ShortArray): TestResult {
        val (peak, rms, voiced) = audioStats(pcm)
        val durationMs = pcm.size * 1000L / WakeWord.SAMPLE_RATE
        val detector = try {
            create(context, assistantName)
        } catch (t: Throwable) {
            // النموذج المحلي غير متوفر: لا نفشل الاختبار كله، فالمرحلة السحابية مستقلة
            return TestResult(
                "", durationMs, peak, rms, voiced, emptyList(), "",
                "المحرك المحلي غير متوفر (${t.message ?: t.javaClass.simpleName}); يُعتمد التحقق السحابي"
            )
        }
        try {
            val loaded = detector.keywordLines.map { it.substringAfter('@') }
            var kw = runPass(detector, pcm)
            var pass = if (kw.isNotEmpty()) "الصوت الخام" else ""
            if (kw.isEmpty() && peak in 1 until 12000) {
                val gain = minOf(24000.0 / peak, 8.0)
                val boosted = ShortArray(pcm.size) {
                    (pcm[it] * gain).toInt().coerceIn(-32768, 32767).toShort()
                }
                kw = runPass(detector, boosted)
                if (kw.isNotEmpty()) pass = "بعد رفع كسب الصوت الواطي"
            }
            val reason = when {
                kw.isNotEmpty() -> ""
                peak < 120 -> "وصل صوت شبه صامت للاختبار (ذروة $peak)؛ الميكروفون أو المسافة هي المشكلة لا المحرك"
                voiced < 0.05 -> "وصل صوت لكن بلا كلام واضح (نسبة الكلام ${(voiced * 100).toInt()}٪)"
                else -> "وصل كلام واضح بمستوى جيد لكن المحرك لم يطابق أي صيغة محملة؛ " +
                    "النموذج إنجليزي ويسمع الاسم العربي بصيغة أخرى"
            }
            return TestResult(kw, durationMs, peak, rms, voiced, loaded, pass, reason)
        } finally {
            detector.release()
        }
    }
}
