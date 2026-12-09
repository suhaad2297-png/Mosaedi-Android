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
 * يسجّل الصوت (16kHz أحادي) ويتوقف تلقائيًا بعد صمت قصير، ثم يسلّم ملف WAV.
 * يعمل على أي جهاز حتى لو لم تتوفر خدمة التعرف على الكلام من Google.
 * كل الاستدعاءات (start/stop/cancel والـ callback) على الخيط الرئيسي.
 */
class WavRecorder(private val callback: Callback) {

    interface Callback {
        fun onRecordingStarted()
        /** wav = null عند فشل التسجيل. heardSpeech = false إذا لم يُسمع كلام. */
        fun onRecordingFinished(wav: ByteArray?, heardSpeech: Boolean)
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopRequested = false
    @Volatile private var cancelled = false
    private var thread: Thread? = null

    val isRecording: Boolean get() = thread != null

    fun start() {
        if (thread != null) return
        stopRequested = false
        cancelled = false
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

    @SuppressLint("MissingPermission")
    private fun record() {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { finish(null, false); return }
        // VOICE_RECOGNITION يعطي صوتًا أنسب للتعرف على الكلام من MIC العادي؛ ونرجع إلى MIC إن لم يتوفر
        var rec: AudioRecord? = null
        for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val candidate: AudioRecord? = try {
                AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, RATE * 2))
            } catch (e: Exception) {
                null
            }
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) { rec = candidate; break }
            candidate?.release()
        }
        if (rec == null) {
            finish(null, false)
            return
        }

        val pcm = ByteArrayOutputStream()
        val buf = ShortArray(RATE / 10) // 100ms
        var heard = false
        var silentChunks = 0
        var chunks = 0
        var noise = 0.0
        var ok = true
        val startMs = System.currentTimeMillis()
        try {
            rec.startRecording()
            main.post { if (!cancelled) callback.onRecordingStarted() }
            while (!stopRequested) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) { ok = false; break }
                if (n == 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val v = buf[i].toInt()
                    sum += (v * v).toDouble()
                    pcm.write(v and 0xFF)
                    pcm.write((v shr 8) and 0xFF)
                }
                val rms = sqrt(sum / n)
                chunks++
                if (chunks <= CALIBRATION_CHUNKS) {
                    noise = maxOf(noise, rms)
                } else {
                    val threshold = maxOf(MIN_THRESHOLD, noise * 2.2)
                    if (rms > threshold) {
                        heard = true
                        silentChunks = 0
                    } else if (heard) {
                        silentChunks++
                    }
                }
                val elapsed = System.currentTimeMillis() - startMs
                if (heard && silentChunks >= SILENCE_CHUNKS_TO_STOP) break
                if (!heard && elapsed > NO_SPEECH_TIMEOUT_MS) break
                if (elapsed > MAX_MS) break
            }
        } catch (e: Exception) {
            ok = false
        } finally {
            try { rec.stop() } catch (e: Exception) { /* تجاهل */ }
            rec.release()
        }

        val elapsedMs = System.currentTimeMillis() - startMs
        val manualStopWithAudio = stopRequested && elapsedMs > 1200 && !cancelled
        if (cancelled) {
            main.post { thread = null }
            return
        }
        if (!ok || pcm.size() == 0) { finish(null, false); return }
        finish(wrapWav(normalizeGain(pcm.toByteArray())), heard || manualStopWithAudio)
    }

    private fun finish(wav: ByteArray?, heard: Boolean) {
        main.post {
            thread = null
            if (!cancelled) callback.onRecordingFinished(wav, heard)
        }
    }

    /** يرفع صوتًا خافتًا (ميكروفون تابلت بعيد مثلًا) إلى مستوى مناسب للتعرف على الكلام. */
    private fun normalizeGain(pcm: ByteArray): ByteArray {
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            i += 2
        }
        if (peak < 200) return pcm // ضجيج فقط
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
        const val CALIBRATION_CHUNKS = 3          // أول 300ms لقياس ضجيج الغرفة
        const val MIN_THRESHOLD = 300.0
        const val TARGET_PEAK = 22_000
        const val MAX_GAIN = 8.0
        const val SILENCE_CHUNKS_TO_STOP = 20     // ثانيتان من الصمت بعد الكلام
        const val NO_SPEECH_TIMEOUT_MS = 10_000L
        const val MAX_MS = 25_000L
    }
}
