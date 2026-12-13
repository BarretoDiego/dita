package dev.barreto.voicekeyboard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Ditados guardados no disco: nome em ordem, cabeçalho refeito depois de um corte, poda e descarte. */
class PendingAudioTest {
    @get:Rule val tmp = TemporaryFolder()

    private var clock = 1_000_000_000_000L
    private fun store() = PendingAudio(File(tmp.root, "pending-audio"), now = { clock })

    /** WAV de [ms] ms de silêncio; [broken] deixa o cabeçalho zerado como numa gravação interrompida. */
    private fun write(file: File, ms: Long, broken: Boolean = false) {
        val pcm = ByteArray((ms * PendingAudio.SAMPLE_RATE / 1000 * 2).toInt())
        file.parentFile.mkdirs()
        file.writeBytes(PendingAudio.header(if (broken) 0 else pcm.size) + pcm)
    }

    private fun dataSize(file: File) = ByteBuffer.wrap(file.readBytes(), 40, 4).order(ByteOrder.LITTLE_ENDIAN).int

    @Test fun newFilesSortOldestFirstAndNeverCollide() {
        val s = store()
        val a = s.newFile().also { write(it, 1000) }
        val b = s.newFile().also { write(it, 1000) } // mesmo instante: ganha outro nome
        clock += 5
        val c = s.newFile().also { write(it, 1000) }
        assertEquals(listOf(a, b, c), s.list().map { it.file })
    }

    @Test fun interruptedRecordingGetsItsHeaderRepairedFromTheRealSize() {
        val s = store()
        val f = s.newFile()
        write(f, 2000, broken = true)
        assertEquals(0, dataSize(f))
        val e = s.list().single()
        assertEquals(2000L, e.durationMs)
        assertEquals(64_000, dataSize(f))
        // Mesmo conteúdo que um WAV completo, pronto para o relay.
        assertArrayEquals(PendingAudio.header(64_000), f.readBytes().copyOf(PendingAudio.HEADER))
    }

    @Test fun activeRecordingIsLeftAloneAndTooShortOnesAreDropped() {
        val s = store()
        val live = s.newFile().also { write(it, 5000, broken = true) }
        clock += 1
        val tap = s.newFile().also { write(it, 100) }
        clock += 1
        val empty = s.newFile().also { it.writeBytes(ByteArray(10)) }
        clock += 1
        val keep = s.newFile().also { write(it, 1500) }
        assertEquals(listOf(keep), s.list(active = live).map { it.file })
        assertTrue(live.exists())
        assertFalse(tap.exists())
        assertFalse(empty.exists())
        assertEquals(0, dataSize(live)) // a gravação em andamento não é mexida
    }

    @Test fun oldAndExcessAudiosArePrunedButRecentOnesStay() {
        val s = store()
        val old = s.newFile().also { write(it, 1000) }
        clock += PendingAudio.MAX_AGE_MS + 1
        val files = (0 until PendingAudio.MAX_KEPT + 3).map { clock += 10; s.newFile().also { f -> write(f, 1000) } }
        val kept = s.list().map { it.file }
        assertFalse(old.exists())
        assertEquals(files.takeLast(PendingAudio.MAX_KEPT), kept)
        assertFalse(files.first().exists())
    }

    @Test fun deleteRemovesOnlyThatAudio() {
        val s = store()
        val a = s.newFile().also { write(it, 1000) }
        clock += 1
        val b = s.newFile().also { write(it, 1000) }
        s.delete(a)
        assertEquals(listOf(b), s.list().map { it.file })
        s.deleteAll(s.list())
        assertTrue(s.list().isEmpty())
    }
}
