package dev.barreto.voicekeyboard

import android.text.InputType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Atalhos: o que cada campo permite, ordem e fixos, perfil sincronizado e tipos de imagem. */
class ShortcutsTest {
    private val all = ShortcutPrefs(ShortcutId.entries.map { it.wire }, emptyList())

    @Test fun secretFieldHidesCaptureHistoryCopyButKeepsPaste() {
        val pwd = FieldSpec.from(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0)
        val ctx = ShortcutContext(secret = pwd.isSecret, voice = pwd.voice, emoji = pwd.emoji, bitwardenInstalled = true)
        val panel = Shortcuts.panel(all, ctx)
        for (id in listOf(ShortcutId.CAMERA, ShortcutId.GALLERY, ShortcutId.SCAN_TEXT, ShortcutId.SCAN_QR, ShortcutId.CLIPBOARD, ShortcutId.COPY, ShortcutId.CUT, ShortcutId.DICTATION, ShortcutId.EMOJI)) {
            assertFalse("$id não pode aparecer em senha", id in panel)
        }
        for (id in listOf(ShortcutId.PASTE, ShortcutId.SELECT_ALL, ShortcutId.UNDO, ShortcutId.CURSOR, ShortcutId.BITWARDEN, ShortcutId.SETTINGS)) {
            assertTrue("$id continua em senha", id in panel)
        }
        // PIN numérico também é secreto.
        val pin = FieldSpec.from(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0)
        assertFalse(Shortcuts.available(ShortcutId.CAMERA, ShortcutContext(secret = pin.isSecret)))
    }

    @Test fun textFieldShowsEverythingExceptMissingBitwarden() {
        val panel = Shortcuts.panel(all, ShortcutContext())
        assertEquals(ShortcutId.entries.size - 1, panel.size)
        assertFalse(ShortcutId.BITWARDEN in panel)
        // E-mail: sem emoji e figurinha (o campo não aceita), o resto fica.
        val email = FieldSpec.from(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 0)
        val ctx = ShortcutContext(secret = email.isSecret, voice = email.voice, emoji = email.emoji)
        assertFalse(Shortcuts.available(ShortcutId.EMOJI, ctx))
        assertTrue(Shortcuts.available(ShortcutId.CAMERA, ctx))
    }

    @Test fun panelFollowsChosenOrder() {
        val p = ShortcutPrefs(listOf("camera", "paste", "undo"), emptyList())
        assertEquals(listOf(ShortcutId.CAMERA, ShortcutId.PASTE, ShortcutId.UNDO), Shortcuts.panel(p, ShortcutContext()))
    }

    @Test fun movingWithinFilteredGridPreservesHiddenSlotsAndPins() {
        val p = ShortcutPrefs(listOf("paste", "camera", "undo", "futureThing", "redo"), listOf("paste", "camera", "redo"), listOf("search"))
        val ctx = ShortcutContext(secret = true)
        val moved = Shortcuts.moveInPanel(p, ctx, ShortcutId.REDO, ShortcutId.PASTE)
        assertEquals(listOf("redo", "camera", "paste", "futureThing", "undo"), moved.enabled)
        assertEquals(listOf("redo", "camera", "paste"), moved.pinned)
        assertEquals(p.off, moved.off)
        assertEquals(p, Shortcuts.moveInPanel(moved, ctx, ShortcutId.REDO, ShortcutId.UNDO))
        assertEquals(p, Shortcuts.moveInPanel(p, ctx, ShortcutId.CAMERA, ShortcutId.UNDO))
        assertEquals(p, Shortcuts.moveInPanel(p, ctx, ShortcutId.UNDO, ShortcutId.SEARCH))
    }

    @Test fun normalizeDropsInvalidDuplicatesAndPinsOutsideEnabled() {
        val n = Shortcuts.normalize(
            listOf("paste", "paste", "camera", "com espaço", "x".repeat(33), "futureThing", "undo", "copy", "cut"),
            listOf("cut", "camera", "nope", "paste", "undo", "copy"),
        )
        assertEquals(listOf("paste", "camera", "futureThing", "undo", "copy", "cut"), n.enabled)
        // Fixos na ordem dos ligados, no máximo 4, e só entre os ligados.
        assertEquals(listOf("paste", "camera", "undo", "copy"), n.pinned)
    }

    @Test fun pinLimitAndPinningEnables() {
        var p = ShortcutPrefs(listOf("paste", "copy", "cut", "undo", "redo"), emptyList())
        for (id in listOf(ShortcutId.PASTE, ShortcutId.COPY, ShortcutId.CUT, ShortcutId.UNDO)) p = Shortcuts.setPinned(p, id, true)
        assertFalse(Shortcuts.canPin(p))
        val same = Shortcuts.setPinned(p, ShortcutId.REDO, true)
        assertFalse("barra cheia não aceita o 5º", same.isPinned(ShortcutId.REDO))
        p = Shortcuts.setPinned(p, ShortcutId.COPY, false)
        // Fixar um desligado liga ele também.
        p = Shortcuts.setPinned(p, ShortcutId.CAMERA, true)
        assertTrue(p.isEnabled(ShortcutId.CAMERA) && p.isPinned(ShortcutId.CAMERA))
        // Desligar solta da barra.
        p = Shortcuts.setEnabled(p, ShortcutId.CAMERA, false)
        assertFalse(p.isPinned(ShortcutId.CAMERA) || p.isEnabled(ShortcutId.CAMERA))
    }

    @Test fun stripHidesPinnedNotAllowedInField() {
        val p = ShortcutPrefs(listOf("paste", "camera", "clipboard"), listOf("paste", "camera", "clipboard"))
        assertEquals(listOf(ShortcutId.PASTE, ShortcutId.CAMERA, ShortcutId.CLIPBOARD), Shortcuts.strip(p, ShortcutContext()))
        assertEquals(listOf(ShortcutId.PASTE), Shortcuts.strip(p, ShortcutContext(secret = true)))
    }

    @Test fun moveKeepsUnknownIdsAtTheEnd() {
        val p = ShortcutPrefs(listOf("paste", "futureThing", "camera", "undo"), listOf("undo"))
        val moved = Shortcuts.move(p, 2, 0) // undo para o topo (índices só dos conhecidos)
        assertEquals(listOf("undo", "paste", "camera", "futureThing"), moved.enabled)
        assertEquals(listOf("undo"), moved.pinned)
        assertEquals("índice fora não muda nada", p.normalized().enabled, Shortcuts.move(p, 0, 9).enabled)
    }

    private fun ShortcutPrefs.normalized() = Shortcuts.normalize(enabled, pinned)

    @Test fun profileRoundTripAndInvalidProfileIgnored() {
        val on = listOf("camera", "paste", "futureThing")
        val off = ShortcutId.entries.map { it.wire }.filter { it !in on } + "futureOff"
        val s = AppSettings(shortcuts = ShortcutPrefs(on, listOf("paste", "futureThing"), off))
        val json = ProfileSync.toJson(s)
        val sc = json.getJSONObject("shortcuts")
        assertEquals("camera", sc.getJSONArray("enabled").getString(0))
        val back = ProfileSync.apply(AppSettings(), JSONObject(json.toString()))
        assertEquals(s.shortcuts, back.shortcuts)
        // Ids que este app não conhece ficam guardados (para não apagar o que outra versão ligou)…
        assertEquals(listOf("paste", "futureThing"), back.shortcuts.pinned)
        // …mas não aparecem.
        assertEquals(listOf(ShortcutId.CAMERA, ShortcutId.PASTE), back.shortcuts.enabledIds)
        // Perfil quebrado: fica o local.
        val broken = JSONObject().put("shortcuts", JSONObject().put("enabled", JSONArray().put(3)))
        assertEquals(AppSettings().shortcuts, ProfileSync.apply(AppSettings(), broken).shortcuts)
        assertNull(Shortcuts.fromJson(JSONObject().put("pinned", JSONArray())))
        // Sem o campo: nada muda.
        assertEquals(s.shortcuts, ProfileSync.apply(s, JSONObject()).shortcuts)
    }

    private fun profile(enabled: List<String>, pinned: List<String> = emptyList(), off: List<String>? = null) =
        JSONObject().put("enabled", JSONArray(enabled)).put("pinned", JSONArray(pinned))
            .apply { if (off != null) put("off", JSONArray(off)) }

    @Test fun legacyIsTheCatalogBeforeSendToComputer() {
        assertEquals(ShortcutId.entries.map { it.wire } - "sendclip" - "rewrite" - "search", Shortcuts.LEGACY)
    }

    @Test fun legacyProfileWithoutOffTurnsOnOnlyTheNewShortcutInPlace() {
        // Perfil antigo: a pessoa desligou copiar, recortar etc. Só os atalhos novos ("Enviar ao computador" e
        // "Buscar") aparecem, cada um logo depois de quem o precede no catálogo, fora da barra.
        val p = Shortcuts.fromJson(profile(listOf("camera", "paste", "clipboard", "undo"), listOf("paste", "clipboard")))!!
        assertEquals(listOf("camera", "paste", "clipboard", "sendclip", "rewrite", "search", "undo"), p.enabled)
        assertEquals(listOf("paste", "clipboard"), p.pinned)
        assertEquals(Shortcuts.LEGACY.filter { it !in listOf("camera", "paste", "clipboard", "undo") }, p.off)
        // Quem o precede desligado: vai para o fim. Todos desligados: só ele.
        assertEquals(listOf("camera", "paste", "sendclip", "rewrite", "search"), Shortcuts.fromJson(profile(listOf("camera", "paste")))!!.enabled)
        assertEquals(listOf("sendclip", "rewrite", "search"), Shortcuts.fromJson(profile(emptyList()))!!.enabled)
        // Armazenamento local antigo (sem shortcutsOff) segue a mesma regra.
        assertEquals(p, Shortcuts.restore(listOf("camera", "paste", "clipboard", "undo"), listOf("paste", "clipboard"), null))
    }

    @Test fun explicitOffKeepsItOffAndOtherNewIdsTurnOn() {
        val off = ShortcutId.entries.map { it.wire } - "paste"
        val p = Shortcuts.fromJson(profile(listOf("paste"), off = off))!!
        assertEquals(listOf("paste"), p.enabled)
        assertFalse(p.isEnabled(ShortcutId.SEND_TO_COMPUTER))
        // Off que não cita um id do catálogo: ele é novo e entra ligado.
        val q = Shortcuts.fromJson(profile(listOf("paste", "clipboard"), off = off - "sendclip" - "clipboard"))!!
        assertEquals(listOf("paste", "clipboard", "sendclip"), q.enabled)
        // off inválido: perfil ignorado.
        assertNull(Shortcuts.fromJson(profile(listOf("paste")).put("off", JSONArray().put(3))))
        assertNull(Shortcuts.fromJson(profile(listOf("paste")).put("off", "sendclip")))
    }

    @Test fun togglingMovesBetweenEnabledAndOff() {
        var p = Shortcuts.restore(listOf("paste", "camera"), listOf("paste", "camera"), ShortcutId.entries.map { it.wire } - "paste" - "camera")
        p = Shortcuts.setEnabled(p, ShortcutId.CAMERA, false)
        assertTrue("camera" in p.off)
        assertFalse(p.isEnabled(ShortcutId.CAMERA) || p.isPinned(ShortcutId.CAMERA))
        // Desligado de propósito continua desligado depois de gravar e ler.
        assertEquals(p, Shortcuts.fromJson(JSONObject(Shortcuts.toJson(p).toString())))
        p = Shortcuts.setEnabled(p, ShortcutId.CAMERA, true)
        assertFalse("camera" in p.off)
        assertEquals(listOf("paste", "camera"), p.enabled)
        // Fixar um desligado liga e tira de off.
        p = Shortcuts.setPinned(p, ShortcutId.UNDO, true)
        assertTrue(p.isEnabled(ShortcutId.UNDO) && "undo" !in p.off)
        // normalize: ligado ganha de off; off sem repetidos nem inválidos.
        assertEquals(listOf("copy"), Shortcuts.normalize(listOf("paste"), emptyList(), listOf("paste", "copy", "copy", "9x")).off)
    }

    @Test fun resetClearsOffAndKeepsUnknownEnabled() {
        val p = Shortcuts.restore(listOf("futureThing", "copy"), listOf("copy"), (ShortcutId.entries.map { it.wire } - "copy") + "futureOff")
        assertFalse(Shortcuts.isDefault(p))
        val r = Shortcuts.resetToDefault(p)
        assertEquals(Shortcuts.DEFAULT.enabled + "futureThing", r.enabled)
        assertEquals(Shortcuts.DEFAULT.pinned, r.pinned)
        assertEquals(emptyList<String>(), r.off)
        assertTrue(Shortcuts.isDefault(r))
        assertTrue(Shortcuts.isDefault(Shortcuts.DEFAULT))
    }

    @Test fun unknownIdsInOffAndEnabledArePreserved() {
        val off = ShortcutId.entries.map { it.wire } - "paste" + "futureOff"
        val p = Shortcuts.fromJson(profile(listOf("paste", "futureOn"), off = off))!!
        assertEquals(listOf("paste", "futureOn"), p.enabled)
        assertTrue("futureOff" in p.off)
        val json = Shortcuts.toJson(Shortcuts.setEnabled(p, ShortcutId.CAMERA, true))
        assertEquals(listOf("paste", "futureOn", "camera"), (0 until json.getJSONArray("enabled").length()).map { json.getJSONArray("enabled").getString(it) })
        assertTrue("futureOff" in (0 until json.getJSONArray("off").length()).map { json.getJSONArray("off").getString(it) })
    }

    @Test fun defaultsAreNotDirty() {
        // Aparelho novo não leva os atalhos padrão por cima do que o desktop já tinha.
        val local = ProfileSync.toJson(AppSettings())
        assertFalse("shortcuts" in ProfileSync.dirtyKeys(local, null))
        val edited = ProfileSync.toJson(AppSettings(shortcuts = Shortcuts.setPinned(Shortcuts.DEFAULT, ShortcutId.UNDO, true)))
        assertTrue("shortcuts" in ProfileSync.dirtyKeys(edited, null))
    }

    @Test fun prefsEncoding() {
        assertEquals(listOf("paste", "camera"), Shortcuts.decode(Shortcuts.encode(listOf("paste", "camera"))))
        assertEquals(emptyList<String>(), Shortcuts.decode(""))
    }

    @Test fun mimeMatchingForImages() {
        assertTrue(Mime.matches("image/jpeg", "image/*"))
        assertTrue(Mime.matches("image/png", "*/*"))
        assertFalse(Mime.matches("image/png", "image/gif"))
        assertEquals("image/jpeg", Mime.forImage("image/jpeg", listOf("image/*")))
        assertEquals("image/png", Mime.forImage("image/jpeg", listOf("image/png", "image/gif")))
        assertEquals("image/gif", Mime.forImage("image/gif", listOf("image/gif")))
        // Figurinha do WhatsApp não é imagem comum.
        assertNull(Mime.forImage("image/jpeg", listOf("image/webp.wasticker")))
        assertFalse(Mime.acceptsImage(emptyList()))
        assertTrue(Mime.acceptsImage(listOf("image/*", "video/*")))
    }
}

class ClipboardHistoryTest {
    private var t = 1_000_000L
    private fun history() = ClipboardHistory(now = { t })

    @Test fun privacyRule() {
        assertTrue(ClipboardHistory.shouldRecord("oi", sensitive = false, secretField = false, incognitoField = false))
        assertFalse("marcado como sensível", ClipboardHistory.shouldRecord("senha", sensitive = true, secretField = false, incognitoField = false))
        assertFalse("copiado de campo de senha", ClipboardHistory.shouldRecord("senha", sensitive = false, secretField = true, incognitoField = false))
        assertFalse("campo anônimo", ClipboardHistory.shouldRecord("x", sensitive = false, secretField = false, incognitoField = true))
        assertFalse(ClipboardHistory.shouldRecord("  ", sensitive = false, secretField = false, incognitoField = false))
        assertFalse(ClipboardHistory.shouldRecord(null, sensitive = false, secretField = false, incognitoField = false))
        assertFalse("texto enorme", ClipboardHistory.shouldRecord("a".repeat(ClipboardHistory.MAX_CHARS + 1), false, false, false))
    }

    @Test fun expiresAfterOneHourUnlessPinned() {
        val h = history()
        val a = h.add("primeiro")!!
        h.add("segundo")
        h.setPinned(a.id, true)
        t += ClipboardHistory.TTL_MS + 1
        assertEquals(listOf("primeiro"), h.items().map { it.text })
        assertTrue(h.items().single().pinned)
        // Soltar recomeça a hora a partir de agora.
        h.setPinned(a.id, false)
        t += ClipboardHistory.TTL_MS - 1
        assertEquals(1, h.items().size)
        t += 2
        assertTrue(h.items().isEmpty())
    }

    @Test fun recentChipOnlyForTwoMinutes() {
        val h = history()
        h.add("link")
        assertNotNull(h.recent())
        t += ClipboardHistory.RECENT_MS + 1
        assertNull(h.recent())
        assertEquals(1, h.items().size)
    }

    @Test fun recopyMovesToTopAndKeepsPin() {
        val h = history()
        val a = h.add("a")!!
        t += 10
        h.add("b")
        h.setPinned(a.id, true)
        t += 10
        h.add("a")
        val items = h.items()
        assertEquals(listOf("a", "b"), items.map { it.text })
        assertTrue(items[0].pinned)
        assertEquals("a", h.recent()!!.text)
    }

    @Test fun capsLooseItemsAndClearKeepsPinned() {
        val h = ClipboardHistory(now = { t }, maxItems = 3)
        val keep = h.add("fixo")!!
        h.setPinned(keep.id, true)
        repeat(5) { t += 1; h.add("item $it") }
        assertEquals(listOf("fixo", "item 4", "item 3", "item 2"), h.items().map { it.text })
        h.clear()
        assertEquals(listOf("fixo"), h.items().map { it.text })
    }

    @Test fun pinnedSurviveRestart() {
        val h = history()
        val a = h.add("guardar")!!
        h.add("esquecer")
        h.setPinned(a.id, true)
        val restored = history().apply { restorePinned(h.pinnedJson()) }
        assertEquals(listOf("guardar"), restored.items().map { it.text })
        assertTrue(restored.items().single().pinned)
        history().restorePinned("lixo") // não quebra
    }

    @Test fun pinLimit() {
        val h = history()
        val ids = (0..ClipboardHistory.MAX_PINNED).map { t += 1; h.add("c$it")!!.id }
        ids.dropLast(1).forEach { assertTrue(h.setPinned(it, true)) }
        assertFalse(h.setPinned(ids.last(), true))
    }
}
