package dev.barreto.voicekeyboard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Área de transferência compartilhada: corpo do envio, leitura do relay, filtros e o histórico. */
class ClipShareTest {
    private fun sc(text: String, at: Long, from: String = "computer", device: String = "MacBook") =
        SharedClip("id$at", text, from, device, at)

    @Test fun receivedToastOnlyDescribesClipsStoredInTheKeyboard() {
        val history = ClipboardHistory(now = { 1000L })
        assertNull(history.receive(emptyList()))
        assertNull(history.receive(listOf(sc(" ", 1))))
        assertEquals("Copiado de MacBook", history.receive(listOf(sc("segredo de teste", 2), sc(" ", 3))))
        assertEquals("segredo de teste", history.latest()?.text)
        assertEquals("2 itens recebidos em Copiados", history.receive(listOf(sc("um", 4), sc("dois", 5))))
        assertEquals("dois", history.latest()?.text)
    }

    @Test fun bodyAlwaysSaysPhoneAndTrimsDevice() {
        val o = JSONObject(ClipShare.body("olá\nmundo", "  Galaxy S24+  "))
        assertEquals("olá\nmundo", o.getString("text"))
        assertEquals("phone", o.getString("from"))
        assertEquals("Galaxy S24+", o.getString("device"))
        // Sem nome: o campo nem vai.
        assertTrue(!JSONObject(ClipShare.body("x", " ")).has("device"))
        assertEquals(ClipShare.MAX_DEVICE, JSONObject(ClipShare.body("x", "a".repeat(99))).getString("device").length)
    }

    @Test fun deviceNamePrefersTheNameTheUserGave() {
        assertEquals("Celular do Diego", ClipShare.deviceName(" Celular do Diego ", "SM-S926B"))
        assertEquals("SM-S926B", ClipShare.deviceName(null, "SM-S926B"))
        assertEquals("SM-S926B", ClipShare.deviceName("  ", "SM-S926B"))
        assertEquals("Celular", ClipShare.deviceName(null, null))
    }

    @Test fun parsesListAndSkipsBrokenItems() {
        val body = """{"clips":[
            {"id":"b","text":"novo","from":"computer","device":"MacBook","at":20},
            {"id":"a","text":"velho","from":"phone","device":"S24","at":10},
            {"id":"x","text":"","from":"computer","at":30},
            {"id":"y","text":"sem at","from":"computer"},
            {"id":"z","text":5,"from":"computer","at":40}
        ]}"""
        val list = ClipShare.parseList(body)
        assertEquals(listOf("novo", "velho"), list.map { it.text })
        assertEquals("MacBook", list[0].device)
        assertTrue(list[0].fromComputer)
        assertTrue(!list[1].fromComputer)
        assertEquals(emptyList<SharedClip>(), ClipShare.parseList("não é json"))
        assertEquals(emptyList<SharedClip>(), ClipShare.parseList("""{"error":"x"}"""))
    }

    @Test fun sseParserReadsClipEventsAndIgnoresComments() {
        val p = SseParser()
        val lines = listOf(
            ": ok", "",
            "event: clip", """data: {"id":"1","text":"oi","from":"computer","device":"Mac","at":5}""", "",
            ": ping", "",
            "event: clip\r", "data: {\"id\":\"2\",", "data: \"text\":\"a\",\"from\":\"phone\",\"at\":6}", "",
        )
        val events = lines.mapNotNull(p::line)
        assertEquals(2, events.size)
        assertEquals("clip", events[0].event)
        assertEquals("oi", ClipShare.parseEvent(events[0].data)?.text)
        // Várias linhas de data: juntas com \n (JSON continua válido).
        assertEquals("a", ClipShare.parseEvent(events[1].data)?.text)
        assertNull(ClipShare.parseEvent("lixo"))
    }

    @Test fun acceptDropsEchoAndOldAndAdvancesSince() {
        val (fresh, next) = ClipShare.accept(
            listOf(sc("c", 30), sc("eco", 40, from = "phone"), sc("b", 20), sc("velho", 5)),
            since = 10,
        )
        // Só do computador, mais novos que since, do mais velho ao mais novo.
        assertEquals(listOf("b", "c"), fresh.map { it.text })
        // O eco do próprio celular também avança o since (não volta a ser pedido).
        assertEquals(40L, next)
        // Nada novo: since fica onde estava.
        assertEquals(40L, ClipShare.accept(listOf(sc("c", 30)), 40).second)
        assertEquals(emptyList<SharedClip>(), ClipShare.accept(listOf(sc("c", 30)), 40).first)
        assertEquals(7L, ClipShare.accept(emptyList(), 7).second)
    }

    @Test fun acceptIdentifiesPeersAcrossLinkedRelaysAndDropsOwnEcho() {
        val clips = listOf(
            sc("eco", 4, from = "phone").copy(origin = "meu-celular"),
            sc("outro celular", 3, from = "phone").copy(origin = "outro-celular"),
            sc("homelab", 2).copy(origin = "linux"),
            sc("mac", 1).copy(origin = "mac"),
        )
        val (fresh, next) = ClipShare.accept(clips, since = 0, own = "meu-celular")
        assertEquals(listOf("mac", "homelab", "outro celular"), fresh.map { it.text })
        assertEquals(4L, next)
    }

    @Test fun acceptKeepsNewestCopyOfRepeatedText() {
        val (fresh, _) = ClipShare.accept(listOf(sc("x", 3), sc("y", 2), sc("x", 1)), 0)
        assertEquals(listOf("y", "x"), fresh.map { it.text })
        assertEquals(3L, fresh.last().at)
    }

    @Test fun acceptSkipsTextBiggerThanHistory() {
        val big = "a".repeat(ClipboardHistory.MAX_CHARS + 1)
        val (fresh, next) = ClipShare.accept(listOf(sc(big, 9)), 0)
        assertTrue(fresh.isEmpty())
        assertEquals(9L, next)
    }

    @Test fun pickNeverSendsSensitive() {
        val latest = Clip(1, "texto", 1)
        assertEquals(SendPick.Sensitive, ClipShare.pickToSend("hunter2", systemSensitive = true, latest = latest))
        // Marcado como sensível mesmo sem conseguir ler o texto.
        assertEquals(SendPick.Sensitive, ClipShare.pickToSend(null, systemSensitive = true, latest = latest))
    }

    @Test fun pickUsesWhatIsCopiedNowThenHistory() {
        val latest = Clip(1, "do histórico", 1)
        assertEquals(SendPick.Text("agora"), ClipShare.pickToSend("agora", false, latest))
        assertEquals(SendPick.Text("do histórico"), ClipShare.pickToSend(null, false, latest))
        assertEquals(SendPick.Text("do histórico"), ClipShare.pickToSend("   ", false, latest))
        assertEquals(SendPick.Nothing, ClipShare.pickToSend(null, false, null))
        assertEquals(SendPick.TooLong, ClipShare.pickToSend("a".repeat(ClipShare.MAX_CHARS + 1), false, null))
    }

    @Test fun pickDoesNotEchoWhatCameFromComputer() {
        val remote = Clip(1, "do mac", 1, from = "MacBook")
        assertEquals(SendPick.FromComputer, ClipShare.pickToSend(null, false, remote))
        assertEquals(SendPick.FromComputer, ClipShare.pickToSend("do mac", false, remote))
        // Outra coisa copiada no celular depois: essa vai.
        assertEquals(SendPick.Text("outra"), ClipShare.pickToSend("outra", false, remote))
    }

    @Test fun sendErrorsAreClear() {
        assertNull(ClipShare.sendError(200))
        assertTrue(ClipShare.sendError(404)!!.contains("Atualize"))
        assertTrue(ClipShare.sendError(401)!!.contains("Pareie"))
        assertTrue(ClipShare.sendError(413)!!.contains("grande"))
        assertTrue(ClipShare.sendError(502)!!.contains("problema"))
    }

    @Test fun backoffGrowsAndCaps() {
        assertEquals(2_000L, ClipShare.backoff(0))
        assertEquals(4_000L, ClipShare.backoff(1))
        assertEquals(60_000L, ClipShare.backoff(5))
        assertEquals(60_000L, ClipShare.backoff(50))
    }

    @Test fun sendShortcutIsOnByDefaultButNotPinnedAndHiddenInPasswords() {
        assertEquals("sendclip", ShortcutId.SEND_TO_COMPUTER.wire)
        assertTrue(Shortcuts.DEFAULT.isEnabled(ShortcutId.SEND_TO_COMPUTER))
        assertTrue(!Shortcuts.DEFAULT.isPinned(ShortcutId.SEND_TO_COMPUTER))
        assertTrue(!Shortcuts.available(ShortcutId.SEND_TO_COMPUTER, ShortcutContext(secret = true)))
        assertTrue(Shortcuts.available(ShortcutId.SEND_TO_COMPUTER, ShortcutContext()))
        // Quem já tinha atalhos salvos: o novo não aparece sozinho (fica desligado na lista, para ligar).
        val saved = Shortcuts.normalize(listOf("paste", "clipboard"), listOf("paste"))
        assertTrue(!saved.isEnabled(ShortcutId.SEND_TO_COMPUTER))
        assertEquals(ShortcutId.SEND_TO_COMPUTER, Shortcuts.settingsOrder(saved)[2])
    }

    // ---------- histórico ----------

    @Test fun remoteClipEntersHistoryWithOriginAndBecomesRecent() {
        var t = 1_000_000L
        val h = ClipboardHistory(now = { t })
        h.add("local")
        t += 1000
        h.addRemote("do mac", "MacBook")
        assertEquals("do mac", h.recent()?.text)
        assertEquals("MacBook", h.recent()?.from)
        assertEquals(listOf("do mac", "local"), h.items().map { it.text })
        assertEquals("do mac", h.latest()?.text)
    }

    @Test fun remoteMergeDoesNotDuplicate() {
        var t = 1_000_000L
        val h = ClipboardHistory(now = { t })
        val first = h.add("mesmo")!!
        h.setPinned(first.id, true)
        t += 1000
        h.addRemote("mesmo", "MacBook")
        h.addRemote("mesmo", "MacBook")
        val items = h.items()
        assertEquals(1, items.size)
        // Sobe, mostra a origem e continua fixado.
        assertTrue(items[0].pinned)
        assertEquals("MacBook", items[0].from)
        assertEquals(first.id, items[0].id)
        // Copiar aqui de novo: volta a ser do celular.
        h.add("mesmo")
        assertNull(h.items()[0].from)
    }

    @Test fun remoteFollowsSameExpiryAndLimit() {
        var t = 1_000_000L
        val h = ClipboardHistory(now = { t }, maxItems = 3)
        repeat(5) { i -> h.addRemote("r$i", "Mac", at = t + i) }
        assertEquals(listOf("r4", "r3", "r2"), h.items().map { it.text })
        t += ClipboardHistory.TTL_MS + 10
        assertTrue(h.items().isEmpty())
        assertNull(h.addRemote(" ", "Mac"))
        // Nome vazio do computador: mostra algo legível.
        assertEquals("computador", h.addRemote("x", " ")?.from)
    }

    @Test fun pinnedRemoteKeepsOriginAcrossRestart() {
        val h = ClipboardHistory(now = { 5L })
        val c = h.addRemote("guardar", "MacBook")!!
        h.setPinned(c.id, true)
        val again = ClipboardHistory(now = { 6L })
        again.restorePinned(h.pinnedJson())
        assertEquals("MacBook", again.items().single().from)
    }
}
