package dev.barreto.voicekeyboard

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Áudios ditados que ainda não viraram texto, guardados no armazenamento privado do app.
 *
 * Cada gravação é escrita em disco enquanto o usuário fala (WAV PCM16 mono 16 kHz) e só é apagada
 * depois que o texto foi inserido no campo, ou quando o usuário descarta. Assim falha de rede,
 * Tailscale desconectado, troca de app ou de teclado nunca perdem o que foi dito.
 *
 * O cabeçalho WAV é escrito vazio ao começar e corrigido ao parar. Se o processo morrer no meio, o
 * arquivo fica com o cabeçalho zerado e [list] o conserta pelo tamanho real.
 */
class PendingAudio(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    data class Entry(val file: File, val createdAt: Long, val durationMs: Long)

    /** Novo arquivo de gravação; o nome em ordem cronológica mantém "mais antigo primeiro". */
    fun newFile(): File {
        dir.mkdirs()
        var stamp = now()
        var f = File(dir, "%013d.wav".format(stamp))
        while (f.exists()) f = File(dir, "%013d.wav".format(++stamp))
        return f
    }

    fun entry(file: File): Entry = Entry(file, file.nameWithoutExtension.toLongOrNull() ?: file.lastModified(), durationMs(file))

    /**
     * Áudios guardados, do mais antigo para o mais novo. [active] é a gravação em andamento (ainda
     * sem cabeçalho final): fica de fora. Sobras vazias ou curtas demais são apagadas; excesso e velhice, podados.
     */
    fun list(active: File? = null): List<Entry> {
        val files = dir.listFiles { f -> f.isFile && f.extension == "wav" && f != active }?.sortedBy { it.name }.orEmpty()
        val kept = ArrayList<Entry>(files.size)
        for (f in files) {
            patchHeader(f)
            val e = entry(f)
            if (e.durationMs < MIN_KEEP_MS || now() - e.createdAt > MAX_AGE_MS) f.delete() else kept += e
        }
        while (kept.size > MAX_KEPT) kept.removeAt(0).file.delete()
        return kept
    }

    fun delete(file: File) { file.delete() }

    fun deleteAll(entries: List<Entry>) { entries.forEach { it.file.delete() } }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val HEADER = 44
        const val MAX_KEPT = 30
        const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
        /** Abaixo disso não há fala (toque sem querer); não vale guardar. */
        const val MIN_KEEP_MS = 300L

        fun header(dataSize: Int): ByteArray {
            val h = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt(36 + dataSize); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
            h.putInt(SAMPLE_RATE); h.putInt(SAMPLE_RATE * 2); h.putShort(2); h.putShort(16)
            h.put("data".toByteArray()); h.putInt(dataSize)
            return h.array()
        }

        fun wav(pcm: ByteArray): ByteArray = header(pcm.size) + pcm

        fun durationMs(file: File): Long = ((file.length() - HEADER).coerceAtLeast(0) / 2L) * 1000 / SAMPLE_RATE

        /** Acerta o cabeçalho pelo tamanho real do arquivo. Não faz nada se já estiver certo. */
        fun patchHeader(file: File) {
            val data = (file.length() - HEADER).coerceAtLeast(0).toInt()
            RandomAccessFile(file, "rw").use { f ->
                if (f.length() < HEADER) return
                f.seek(40)
                val b = ByteArray(4)
                f.readFully(b)
                if (ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int == data) return
                f.seek(0)
                f.write(header(data))
            }
        }
    }
}
