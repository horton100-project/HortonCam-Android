package hu.horton100.cam.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** A tömörített hang fogadója (a hálózati réteg). */
interface AudioSink {
    /** AAC AudioSpecificConfig (2 bájt körül) – a gép ebből állítja be a dekódert. */
    fun onAudioConfig(asc: ByteArray)
    fun onAudioFrame(data: ByteArray, length: Int, ptsUs: Long)
}

/**
 * Mikrofon → hardveres AAC-LC enkóder (48 kHz, mono, 128 kbit/s).
 * Csak akkor fut, ha a felhasználó bekapcsolta, a gép kéri, és van mikrofon-engedély.
 */
class AudioStreamer(private val sink: AudioSink) {
    companion object {
        const val SAMPLE_RATE = 48_000
        const val BITRATE = 128_000
        private const val TAG = "HortonCam/Audio"
    }

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    val isRunning: Boolean get() = running.get()

    @SuppressLint("MissingPermission") // a hívó ellenőrzi a RECORD_AUDIO engedélyt
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { running.set(false); return false }
        val rec = try {
            // CAMCORDER: a videófelvételhez hangolt mikrofon (a kamera irányába), ha a telefon ismeri; különben MIC.
            AudioRecord(MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, 8192))
        } catch (e: Exception) {
            Log.w(TAG, "Mikrofon megnyitása sikertelen", e); running.set(false); return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); running.set(false); return false
        }
        val codec = try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "AAC enkóder nem indult", e); rec.release(); running.set(false); return false
        }
        thread = Thread({ loop(rec, codec) }, "HortonCam-audio").also { it.start() }
        Log.i(TAG, "Hang indul: AAC ${SAMPLE_RATE / 1000} kHz mono ${BITRATE / 1000} kbit/s")
        return true
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        thread?.join(1500)
        thread = null
        Log.i(TAG, "Hang leállt")
    }

    private fun loop(rec: AudioRecord, codec: MediaCodec) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val info = MediaCodec.BufferInfo()
        var out = ByteArray(4096)
        val pcm = ByteArray(2048 * 2) // 2048 minta = ~43 ms
        var samples = 0L
        var startNs = 0L
        try {
            rec.startRecording()
            startNs = System.nanoTime()
            while (running.get()) {
                // 1) PCM → enkóder
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)!!
                    buf.clear()
                    val want = minOf(pcm.size, buf.remaining())
                    val n = rec.read(pcm, 0, want)
                    if (n > 0) {
                        buf.put(pcm, 0, n)
                        // Időbélyeg a minták számából (egyenletes, nem ugrál a hálózattól/ütemezéstől)
                        val ptsUs = startNs / 1000 + samples * 1_000_000L / SAMPLE_RATE
                        samples += n / 2
                        codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                        if (n < 0) { Log.w(TAG, "Mikrofon olvasási hiba: $n"); break }
                    }
                }
                // 2) enkóder → hálózat
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(info, 0)
                    if (outIdx < 0) break
                    val bb = codec.getOutputBuffer(outIdx)
                    if (bb != null && info.size > 0) {
                        if (out.size < info.size) out = ByteArray(info.size + 1024)
                        bb.position(info.offset)
                        bb.get(out, 0, info.size)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) sink.onAudioConfig(out.copyOf(info.size))
                        else sink.onAudioFrame(out, info.size, info.presentationTimeUs)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Hang hiba", e)
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            running.set(false)
        }
    }
}
