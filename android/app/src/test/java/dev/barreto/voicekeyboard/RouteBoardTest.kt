package dev.barreto.voicekeyboard

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** Ditado com vários computadores: ordem de preferência, troca ao falhar e castigo temporário. */
class RouteBoardTest {
    private var clock = 0L
    private fun board() = RouteBoard { clock }
    private val mac = SavedComputer("https://mac.ts.net:8460", "t1", "Mac Mini")
    private val lab = SavedComputer("https://lab.ts.net:8460", "t2", "Homelab")
    private val pi = SavedComputer("https://pi.ts.net:8460", "t3", "Raspberry")
    private val all = listOf(mac, lab, pi)

    private fun <T> run(b: RouteBoard, provider: String? = "chatgpt", block: suspend (SavedComputer) -> T) =
        runBlocking { b.run(all, provider, block) }

    @Test fun usesTheFirstComputerWhenItWorks() {
        val tried = ArrayList<String>()
        assertEquals("ok", run(board()) { tried += it.label; "ok" })
        assertEquals(listOf("Mac Mini"), tried)
    }

    @Test fun fallsBackWhenTheMacIsOfflineOrHasNoCodexLogin() {
        val tried = ArrayList<String>()
        val text = run(board()) {
            tried += it.label
            when (it) {
                mac -> throw IOException("timeout")
                lab -> throw RelayException("Codex sem login", 503)
                else -> "texto"
            }
        }
        assertEquals("texto", text)
        assertEquals(listOf("Mac Mini", "Homelab", "Raspberry"), tried)
    }

    @Test fun requestErrorsDoNotTryOtherComputers() {
        val tried = ArrayList<String>()
        try {
            run(board()) { tried += it.label; throw RelayException("Provider inválido", 400) }
            fail()
        } catch (e: RelayException) {
            assertEquals(400, e.status)
        }
        assertEquals(listOf("Mac Mini"), tried)
    }

    @Test fun failedComputerGoesLastForAWhileThenComesBack() {
        val b = board()
        run(b) { if (it == mac) throw IOException("off") else "ok" }
        val second = ArrayList<String>()
        run(b) { second += it.label; "ok" }
        assertEquals(listOf("Homelab"), second) // o Mac Mini está de castigo: o homelab responde primeiro
        clock += RouteBoard.NODE_COOL_MS + 1
        val third = ArrayList<String>()
        run(b) { third += it.label; "ok" }
        assertEquals(listOf("Mac Mini"), third)
    }

    @Test fun coolingComputersAreStillTriedLastSoDictationOnlyFailsWhenAllFail() {
        val b = board()
        b.markDown(mac, null)
        b.markDown(lab, "chatgpt")
        assertEquals(listOf(pi, mac, lab), b.order(all, "chatgpt"))
        // Outro provider não é afetado pelo castigo do chatgpt no homelab.
        assertEquals(listOf(lab, pi, mac), b.order(all, "claude"))
        assertEquals("sobrou o mac", run(b) { if (it == mac) "sobrou o mac" else throw IOException("off") })
    }

    @Test fun successClearsThePunishment() {
        val b = board()
        b.markDown(mac, null)
        b.markDown(mac, "chatgpt")
        b.markUp(mac, "chatgpt")
        assertFalse(b.isCooling(mac, "chatgpt"))
        assertEquals(all, b.order(all, "chatgpt"))
    }

    @Test fun invalidTokenSidelinesTheWholeComputer() {
        val b = board()
        run(b) { if (it == mac) throw RelayException("Token inválido", 401) else "ok" }
        assertTrue(b.isCooling(mac, "claude"))
    }

    @Test fun summaryNamesEachComputerAndWhatWentWrong() {
        val mixed = try {
            run(board()) { if (it == lab) throw RelayException("Codex sem login", 503) else throw IOException("off") }
            fail(); ""
        } catch (e: RelayException) { e.message }
        assertEquals("Mac Mini: sem conexão; Homelab: Codex sem login; Raspberry: sem conexão", mixed)
        val offline = try {
            run(board()) { throw IOException("off") }
            fail(); ""
        } catch (e: RelayException) { e.message }
        assertEquals("Nenhum computador respondeu (Mac Mini, Homelab, Raspberry)", offline)
    }

    @Test fun singleComputerKeepsItsOwnError() {
        try {
            runBlocking { board().run(listOf(mac), "chatgpt") { throw RelayException("Codex sem login", 503) } }
            fail()
        } catch (e: RelayException) {
            assertEquals("Codex sem login", e.message)
        }
    }
}
