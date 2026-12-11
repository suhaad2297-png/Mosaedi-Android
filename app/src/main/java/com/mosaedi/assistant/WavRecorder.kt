package com.mosaedi.assistant

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/**
 * يسجّل الصوت (16kHz أحادي) ويتوقف تلقائيًا بعد صمت، ثم يسلّم ملف WAV.
 * مصمم لصوت واطٍ:
 * - كشف الكلام يبدأ من ثاني مقطع (لا معايرة صامتة تبتلع «نعم» القصيرة)،
 *   والعتبة نسبية لضجيج الغرفة بحد أدنى منخفض.
 * - pre-roll: يُحتفظ بـ 400ms قبل أول كلام و300ms بعده عند قص الصمت،
 *   فلا تُقطع بداية الكلمة ولا نهايتها.
 * - كسب تطبيع بمئوي (percentile) لمستوى الصوت لا بالذروة وحدها، حتى لا
 *   تمنع نقرة واحدة رفعَ صوت خافت.
 * - مؤثرات AGC/إلغاء صدى/تقليل ضوضاء حيث يدعمها الجهاز.
 * - صمت الإنهاء قابل للضبط (Prefs.silenceStopMs، افتراضي 2.8 ثانية).
 * كل الاستدعاءات (start/stop/cancel والـ callback) على الخيط الرئيسي.
 */
class WavRecorder(private val callback: Callback) {

    interface Callback {
        fun onRecordingStarted()
        /** wav = null عند فشل التسجيل. heardSpeech = false إذا لم يُسمع شيء يُذكر. */
        fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean)
    }

    private class Capture(
        val pcm: ByteArray,
        val heard: Boolean,
        val peak: Int,
        val dead: Boolean,
        val chunkRms: List<Double>,
        val firstVoicedChunk: Int,
        val lastVoicedChunk: Int
    )

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopRequested = false
    @Volatile private var cancelled = false
    @Volatile private var generation = 0
    private var thread: Thread? = null
    @Volatile private var startNotified = false
    @Volatile private var silenceStopMs: Long = Prefs.DEFAULT_SILENCE_STOP_MS

    val isRecording: Boolean get() = thread != null

    fun start(silenceStopMs: Long = Prefs.DEFAULT_SILENCE_STOP_MS) {
        if (thread != null) return
        this.silenceStopMs = silenceStopMs.coerceIn(1_500L, 5_000L)
        stopRequested = false
        cancelled = false
        startNotified = false
        val gen = ++generation
        val t = Thread { record(gen) }
        thread = t
        t.start()
    }

    /** ينهي التسجيل ويسلّم ما سُجّل. */
    fun stop() { stopRequested = true }

    /** يلغي التسجيل دون تسليم. */
    fun cancel() {
        cancelled = true
        stopRequested = true
        generation++
    }

    private fun record(gen: Int) {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { finish(gen, null, false); return }

        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.CAMCORDER
        )
        var best: Capture? = null
        for ((index, source) in sources.withIndex()) {
            if (cancelled) break
            val cap = capture(source, minBuf) ?: continue
            best = cap
            // مصدر صامت تمامًا (يحدث على بعض الأجهزة): جرّب التالي
            if (cap.dead && index < sources.lastIndex && !stopRequested) continue
            break
        }

        if (cancelled || gen != generation) {
            main.post { if (gen == generation) thread = null }
            return
        }
        val cap = best
        if (cap == null || cap.dead || cap.pcm.isEmpty()) { finish(gen, null, false); return }
        // لم يُكتشف كلام لكن في الصوت طاقة: أرسله ودع التحويل يقرر
        val worthSending = cap.heard || cap.peak >= SEND_ANYWAY_PEAK
        val trimmed = trimSilence(cap)
        finish(gen, wrapWav(normalizeGain(trimmed)), worthSending)
    }

    /**
     * قص صمت البداية/النهاية مع pre-roll/post-roll حتى لا تُفقد «نعم» قصيرة
     * ولا يُرسل صمت طويل يربك التحويل. إن لم يُكتشف كلام يُعاد الكل كما هو.
     */
    private fun trimSilence(cap: Capture): ByteArray {
        if (!cap.heard || cap.firstVoicedChunk < 0) return cap.pcm
        val chunkBytes = RATE / 10 * 2 // 100ms من PCM16 أحادي
        val fromChunk = maxOf(0, cap.firstVoicedChunk - PRE_ROLL_CHUNKS)
        val toChunk = minOf(cap.chunkRms.size, cap.lastVoicedChunk + 1 + POST_ROLL_CHUNKS)
        val from = minOf(fromChunk * chunkBytes, cap.pcm.size)
        val to = minOf(toChunk * chunkBytes, cap.pcm.size)
        if (to <= from) return cap.pcm
        return cap.pcm.copyOfRange(from, to)
    }

    @SuppressLint("MissingPermission")
    private fun capture(source: Int, minBuf: Int): Capture? {
        val rec: AudioRecord = try {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, RATE * 2))
        } catch (e: Exception) {
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }

        // مؤثرات صوتية حيث يدعمها الجهاز: كسب تلقائي للصوت الواطي،
        // إلغاء صدى (نطق المساعد نفسه)، وتقليل ضوضاء.
        val effects = ArrayList<android.media.audiofx.AudioEffect>()
        try {
            val session = rec.audioSessionId
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(session)?.apply { enabled = true; effects.add(this) }
            }
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(session)?.apply { enabled = true; effects.add(this) }
            }
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(session)?.apply { enabled = true; effects.add(this) }
            }
        } catch (e: Exception) {
            // المؤثرات تحسين اختياري؛ غيابها لا يمنع التسجيل
        }

        val pcm = ByteArrayOutputStream()
        val buf = ShortArray(RATE / 10) // 100ms
        val chunkRms = ArrayList<Double>()
        var peak = 0
        var heard = false
        var voicedRun = 0
        var silentChunks = 0
        var chunks = 0
        var floor = -1.0
        var dead = false
        var firstVoicedChunk = -1
        var lastVoicedChunk = -1
        val silenceChunksToStop = (silenceStopMs / 100).toInt().coerceAtLeast(10)
        val startMs = System.currentTimeMillis()
        try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return null
            if (!startNotified) {
                startNotified = true
                main.post { if (!cancelled) callback.onRecordingStarted() }
            }
            while (!stopRequested) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val v = buf[i].toInt()
                    sum += (v * v).toDouble()
                    val a = if (v < 0) -v else v
                    if (a > peak) peak = a
                    pcm.write(v and 0xFF)
                    pcm.write((v shr 8) and 0xFF)
                }
                val rms = sqrt(sum / n)
                chunkRms.add(rms)
                chunks++

                // مستوى ضجيج الغرفة: أخفض مستوى في أول 300ms ثم تكيف بطيء قبل الكلام.
                // الكشف يبدأ من المقطع الثاني حتى لا تبتلع المعايرة كلمة قصيرة («نعم»).
                floor = when {
                    floor < 0 -> rms
                    chunks <= CALIBRATION_CHUNKS -> minOf(floor, rms)
                    !heard && rms < floor * 1.5 -> floor * 0.9 + rms * 0.1
                    else -> floor
                }
                val startThreshold = maxOf(MIN_START_RMS, floor * 2.6)
                val endThreshold = maxOf(MIN_END_RMS, floor * 1.6)

                if (chunks >= 2) {
                    val voiced = rms > startThreshold
                    // مقطع واحد قوي يكفي (كلمة قصيرة)، أو مقطعان متتاليان فوق العتبة
                    if (voiced) voicedRun++ else voicedRun = 0
                    if (voicedRun >= 2 || rms > startThreshold * 2.2) {
                        if (!heard) firstVoicedChunk = chunks - voicedRun.coerceAtLeast(1)
                        heard = true
                    }
                    if (heard && rms > endThreshold) {
                        lastVoicedChunk = chunks - 1
                        silentChunks = 0
                    } else if (heard) {
                        silentChunks++
                    }
                }

                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed > DEAD_CHECK_MS && peak < 3) { dead = true; break }
                if (heard && silentChunks >= silenceChunksToStop) break
                if (!heard && elapsed > NO_SPEECH_TIMEOUT_MS) break
                if (elapsed > MAX_MS) break
            }
        } catch (e: Exception) {
            return null
        } finally {
            try { rec.stop() } catch (e: Exception) { /* تجاهل */ }
            effects.forEach { try { it.release() } catch (e: Exception) { /* تجاهل */ } }
            rec.release()
        }
        if (heard && lastVoicedChunk < 0) lastVoicedChunk = chunkRms.lastIndex
        return Capture(pcm.toByteArray(), heard, peak, dead, chunkRms, firstVoicedChunk, lastVoicedChunk)
    }

    private fun finish(gen: Int, wav: ByteArray?, heard: Boolean) {
        main.post {
            if (gen == generation) thread = null
            if (!cancelled && gen == generation) callback.onRecordingFinished(wav, heard)
        }
    }

    /**
     * يرفع صوتًا خافتًا إلى مستوى مناسب للتعرف على الكلام.
     * الكسب من مئوي 99.5 لقيم العينات المطلقة (لا الذروة وحدها) حتى لا
     * تمنع نقرة/طرقة واحدة رفعَ الكلام، مع قصّ ناعم عند التجاوز.
     */
    internal fun normalizeGain(pcm: ByteArray): ByteArray {
        val samples = pcm.size / 2
        if (samples == 0) return pcm
        // هيستوغرام للقيم المطلقة لحساب المئوي دون فرز كل العينات
        val hist = IntArray(32768)
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            hist[minOf(a, 32767)]++
            i += 2
        }
        if (peak < 40) return pcm
        val targetCount = (samples * 0.995).toLong()
        var cumulative = 0L
        var percentile = peak
        for (level in hist.indices) {
            cumulative += hist[level]
            if (cumulative >= targetCount) { percentile = maxOf(level, 1); break }
        }
        val gain = minOf(TARGET_PERCENTILE.toDouble() / percentile, MAX_GAIN)
        if (gain <= 1.05) return pcm
        val out = ByteArray(pcm.size)
        i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val scaled = v * gain
            // قصّ ناعم: ما تجاوز الحد يُضغط بدل قصّه فجأة
            val s = when {
                scaled > 32767 -> (32767 - 4000.0 * kotlin.math.exp(-(scaled - 32767) / 4000.0)).toInt()
                scaled < -32768 -> (-32768 + 4000.0 * kotlin.math.exp((scaled + 32768) / 4000.0)).toInt()
                else -> scaled.toInt()
            }.coerceIn(-32768, 32767)
            out[i] = (s and 0xFF).toByte()
            out[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    private fun wrapWav(pcm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(pcm.size + 44)
        fun int32(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF); out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF) }
        fun int16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        int32(36 + pcm.size)
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        int32(16)
        int16(1)            // PCM
        int16(1)            // mono
        int32(RATE)
        int32(RATE * 2)     // byte rate
        int16(2)            // block align
        int16(16)           // bits per sample
        out.write("data".toByteArray(Charsets.US_ASCII))
        int32(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }

    private companion object {
        const val RATE = 16_000
        const val CALIBRATION_CHUNKS = 3          // أول 300ms لقياس ضجيج الغرفة (والكشف يعمل أثناءها)
        const val PRE_ROLL_CHUNKS = 4             // 400ms قبل أول كلام
        const val POST_ROLL_CHUNKS = 3            // 300ms بعد آخر كلام
        const val MIN_START_RMS = 55.0            // حساس جدًا: يلتقط الأصوات الواطية
        const val MIN_END_RMS = 40.0
        const val NO_SPEECH_TIMEOUT_MS = 15_000L
        const val MAX_MS = 30_000L
        const val DEAD_CHECK_MS = 1_800L          // ميكروفون صامت تمامًا بعد هذه المدة = مصدر لا يعمل
        const val SEND_ANYWAY_PEAK = 250
        const val TARGET_PERCENTILE = 16_000
        const val MAX_GAIN = 16.0
    }
}
