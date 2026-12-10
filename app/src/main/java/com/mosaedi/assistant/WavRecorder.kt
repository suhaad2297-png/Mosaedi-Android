package com.mosaedi.assistant

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/**
 * يسجّل الصوت (16kHz أحادي) ويتوقف تلقائيًا بعد صمت، ثم يسلّم ملف WAV.
 * - يبدأ بالميكروفون العادي (MIC) ثم يجرّب مصادر أخرى إذا كان الأول صامتًا تمامًا.
 * - حساس للأصوات الخافتة: العتبة نسبية لضجيج الغرفة، وإن لم يُكتشف كلام لكن الصوت فيه طاقة يُرسل للتحويل على أي حال.
 * كل الاستدعاءات (start/stop/cancel والـ callback) على الخيط الرئيسي.
 */
class WavRecorder(private val callback: Callback) {

    interface Callback {
        fun onRecordingStarted()
        /** wav = null عند فشل التسجيل. heardSpeech = false إذا لم يُسمع شيء يُذكر. */
        fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean)
    }

    private class Capture(val pcm: ByteArray, val heard: Boolean, val peak: Int, val dead: Boolean)

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopRequested = false
    @Volatile private var cancelled = false
    private var thread: Thread? = null
    @Volatile private var startNotified = false

    val isRecording: Boolean get() = thread != null

    fun start() {
        if (thread != null) return
        stopRequested = false
        cancelled = false
        startNotified = false
        val t = Thread { record() }
        thread = t
        t.start()
    }

    /** ينهي التسجيل ويسلّم ما سُجّل. */
    fun stop() { stopRequested = true }

    /** يلغي التسجيل دون تسليم. */
    fun cancel() {
        cancelled = true
        stopRequested = true
    }

    private fun record() {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { finish(null, false); return }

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

        if (cancelled) {
            main.post { thread = null }
            return
        }
        val cap = best
        if (cap == null || cap.dead || cap.pcm.isEmpty()) { finish(null, false); return }
        // لم يُكتشف كلام لكن في الصوت طاقة: أرسله ودع التحويل يقرر
        val worthSending = cap.heard || cap.peak >= SEND_ANYWAY_PEAK
        finish(wrapWav(normalizeGain(cap.pcm)), worthSending)
    }

    @SuppressLint("MissingPermission")
    private fun capture(source: Int, minBuf: Int): Capture? {
        val rec: AudioRecord = try {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, RATE * 2))
        } catch (e: Exception) {
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }

        val pcm = ByteArrayOutputStream()
        val buf = ShortArray(RATE / 10) // 100ms
        var peak = 0
        var heard = false
        var voicedRun = 0
        var silentChunks = 0
        var chunks = 0
        var floor = -1.0
        var dead = false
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
                chunks++

                // مستوى ضجيج الغرفة: أخفض مستوى في أول نصف ثانية ثم يتكيف ببطء
                floor = when {
                    floor < 0 -> rms
                    chunks <= CALIBRATION_CHUNKS -> minOf(floor, rms)
                    !heard && rms < floor * 1.5 -> floor * 0.9 + rms * 0.1
                    else -> floor
                }
                val startThreshold = maxOf(MIN_START_RMS, floor * 3.0)
                val endThreshold = maxOf(MIN_END_RMS, floor * 1.8)

                if (chunks > CALIBRATION_CHUNKS) {
                    if (rms > startThreshold) voicedRun++ else voicedRun = 0
                    if (voicedRun >= 2) heard = true
                    if (heard) {
                        if (rms < endThreshold) silentChunks++ else silentChunks = 0
                    }
                }

                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed > DEAD_CHECK_MS && peak < 3) { dead = true; break }
                if (heard && silentChunks >= SILENCE_CHUNKS_TO_STOP) break
                if (!heard && elapsed > NO_SPEECH_TIMEOUT_MS) break
                if (elapsed > MAX_MS) break
            }
        } catch (e: Exception) {
            return null
        } finally {
            try { rec.stop() } catch (e: Exception) { /* تجاهل */ }
            rec.release()
        }
        return Capture(pcm.toByteArray(), heard, peak, dead)
    }

    private fun finish(wav: ByteArray?, heard: Boolean) {
        main.post {
            thread = null
            if (!cancelled) callback.onRecordingFinished(wav, heard)
        }
    }

    /** يرفع صوتًا خافتًا إلى مستوى مناسب للتعرف على الكلام. */
    private fun normalizeGain(pcm: ByteArray): ByteArray {
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            i += 2
        }
        if (peak < 40) return pcm
        val gain = minOf(TARGET_PEAK.toDouble() / peak, MAX_GAIN)
        if (gain <= 1.05) return pcm
        val out = ByteArray(pcm.size)
        i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val s = (v * gain).toInt().coerceIn(-32768, 32767)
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
        const val CALIBRATION_CHUNKS = 5          // أول نصف ثانية لقياس ضجيج الغرفة
        const val MIN_START_RMS = 70.0            // حساس جدًا: يلتقط الأصوات الواطية
        const val MIN_END_RMS = 45.0
        const val SILENCE_CHUNKS_TO_STOP = 20     // ثانيتان من الصمت بعد الكلام
        const val NO_SPEECH_TIMEOUT_MS = 12_000L
        const val MAX_MS = 25_000L
        const val DEAD_CHECK_MS = 1_800L          // ميكروفون صامت تمامًا بعد هذه المدة = مصدر لا يعمل
        const val SEND_ANYWAY_PEAK = 250
        const val TARGET_PEAK = 22_000
        const val MAX_GAIN = 12.0
    }
}
