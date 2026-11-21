package dev.barreto.voicekeyboard

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Grava PCM16 mono 16 kHz em memória (nada vai para o disco) e entrega um WAV. */
class Recorder {
    private var record: AudioRecord? = null
    private var job: Job? = null
    private val buffer = ByteArrayOutputStream()

    val isRecording: Boolean get() = record != null

    @SuppressLint("MissingPermission") // checada pelo chamador
    fun start(scope: CoroutineScope, onLevel: (Float) -> Unit) {
        if (record != null) return
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, SAMPLE_RATE), // ~0,5 s
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("Microfone indisponível")
        }
        buffer.reset()
        record = rec
        rec.startRecording()
        job = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(3200) // 100 ms
            while (isActive) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                synchronized(buffer) {
                    if (buffer.size() < MAX_BYTES) buffer.write(chunk, 0, n)
                }
                onLevel(rms(chunk, n))
            }
        }
    }

    /** Para e devolve o WAV gravado (ou null se nada foi gravado). */
    suspend fun stop(): ByteArray? {
        val rec = record ?: return null
        record = null
        job?.cancel()
        job?.join()
        job = null
        runCatching { rec.stop() }
        rec.release()
        val pcm = synchronized(buffer) { buffer.toByteArray().also { buffer.reset() } }
        return if (pcm.isEmpty()) null else wav(pcm)
    }

    fun cancel() {
        val rec = record ?: return
        record = null
        job?.cancel()
        job = null
        runCatching { rec.stop() }
        rec.release()
        synchronized(buffer) { buffer.reset() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MAX_BYTES = SAMPLE_RATE * 2 * 600 // 10 min

        fun durationMs(wav: ByteArray): Long = ((wav.size - 44).coerceAtLeast(0) / 2L) * 1000 / SAMPLE_RATE

        private fun rms(b: ByteArray, n: Int): Float {
            var sum = 0.0
            var i = 0
            while (i + 1 < n) {
                val s = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toDouble()
                sum += s * s
                i += 2
            }
            val r = sqrt(sum / (n / 2).coerceAtLeast(1)) / 32768.0
            return (r * 4).coerceIn(0.0, 1.0).toFloat()
        }

        fun wav(pcm: ByteArray): ByteArray {
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
            h.putInt(SAMPLE_RATE); h.putInt(SAMPLE_RATE * 2); h.putShort(2); h.putShort(16)
            h.put("data".toByteArray()); h.putInt(pcm.size)
            return h.array() + pcm
        }
    }
}
