package dev.barreto.voicekeyboard

import org.junit.Assert.*
import org.junit.Test

class ServerChoiceTest {
    @Test fun ditadoECopiadosPodemTrocarDeFormaIndependente() {
        val mac = SavedComputer("https://mac", "mac-token", "Mac", "https://mac-lan", "mac-pin")
        val linux = SavedComputer("https://linux", "linux-token", "Homelab")
        val s = mac.applyTo(AppSettings()).useComputer(linux).copy(clipServer = mac.url)
        assertEquals(linux, s.computer)
        assertEquals(mac, s.clipConnection()!!.computer)
        assertEquals(linux, s.copy(clipServer = "").clipConnection()!!.computer)
        assertNull(s.copy(clipServer = "https://removido").clipConnection())
        val back = s.useComputer(mac)
        assertEquals(mac, back.computer)
        assertTrue(linux in SavedComputer.decode(SavedComputer.encode(back.availableComputers)))
    }

    @Test fun aceitaOutroCelularComMesmoNomeESemEco() {
        val remote = SharedClip("a", "oi", "phone", "Galaxy", 1, "outro")
        val local = remote.copy(id = "b", text = "eco", at = 2, origin = "eu")
        assertEquals(listOf(remote) to 2L, ClipShare.accept(listOf(local, remote), 0, "eu"))
    }
}
