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
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.sqrt

/**
 * Grava PCM16 mono 16 kHz direto em um arquivo WAV (ver [PendingAudio]): o áudio já está salvo
 * enquanto o usuário fala, então nada se perde se o app, o teclado ou a rede falharem depois.
 */
class Recorder {
    private class Session(val rec: AudioRecord, val file: File, val out: FileOutputStream) {
        var job: Job? = null
        var bytes = 0L
    }

    @Volatile private var session: Session? = null

    val isRecording: Boolean get() = session != null

    /** Arquivo da gravação em andamento (ainda com cabeçalho provisório). */
    val activeFile: File? get() = session?.file

    @SuppressLint("MissingPermission") // checada pelo chamador
    fun start(scope: CoroutineScope, file: File, onLevel: (Float) -> Unit) {
        if (session != null) return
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
        val out = try {
            FileOutputStream(file).also { it.write(PendingAudio.header(0)) }
        } catch (e: IOException) {
            rec.release()
            file.delete()
            throw IllegalStateException("Sem espaço para guardar o áudio")
        }
        val s = Session(rec, file, out)
        session = s
        rec.startRecording()
        s.job = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(3200) // 100 ms
            while (isActive) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                if (s.bytes < MAX_BYTES) {
                    try {
                        out.write(chunk, 0, n)
                        s.bytes += n
                    } catch (_: IOException) {
                        break // disco cheio: o que já foi gravado fica
                    }
                }
                onLevel(rms(chunk, n))
            }
        }
    }

    /** Para e devolve o arquivo WAV gravado (ou null se nada foi gravado). O arquivo continua no disco. */
    suspend fun stop(): File? {
        val s = session ?: return null
        session = null
        s.job?.cancel()
        s.job?.join()
        return finish(s)
    }

    /** Descarta a gravação e apaga o arquivo (o usuário cancelou de propósito). */
    fun cancel() {
        val s = session ?: return
        session = null
        s.job?.cancel()
        runCatching { s.rec.stop() }
        s.rec.release()
        runCatching { s.out.close() }
        s.file.delete()
    }

    /** O serviço está acabando: solta o microfone e mantém o que já foi gravado (o cabeçalho é refeito depois). */
    fun abandon() {
        val s = session ?: return
        session = null
        s.job?.cancel()
        runCatching { s.rec.stop() }
        s.rec.release()
        runCatching { s.out.close() }
        runCatching { PendingAudio.patchHeader(s.file) }
    }

    private fun finish(s: Session): File? {
        runCatching { s.rec.stop() }
        s.rec.release()
        runCatching { s.out.close() }
        if (s.bytes == 0L) {
            s.file.delete()
            return null
        }
        PendingAudio.patchHeader(s.file)
        return s.file
    }

    companion object {
        const val SAMPLE_RATE = PendingAudio.SAMPLE_RATE
        private const val MAX_BYTES = SAMPLE_RATE * 2 * 600 // 10 min

        fun durationMs(file: File): Long = PendingAudio.durationMs(file)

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
    }
}
