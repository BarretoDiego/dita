package dev.barreto.voicekeyboard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sincronização do perfil: tema por propriedade, fontes locais e perfil sem referência. */
class ProfileSyncMergeTest {
    private val base = ProfileSync.toJson(AppSettings())

    @Test fun themeMergesPropertyByProperty() {
        // Aqui mudou a cor principal; no desktop, o acabamento. As duas mudanças ficam.
        val mine = AppSettings().let { it.withAppearance(it.appearance.copy(accentColor = Palette.accents[1].color)) }
        val local = ProfileSync.toJson(mine)
        val dirty = ProfileSync.dirtyKeys(local, base)
        assertEquals(setOf("theme.accent"), dirty)
        val remote = JSONObject(base.toString()).apply {
            put("theme", JSONObject(getJSONObject("theme").toString()).put("finish", "LEATHER").put("presetId", "x"))
        }
        val merged = ProfileSync.overlay(remote, local, dirty).getJSONObject("theme")
        assertEquals(Appearance.hex(Palette.accents[1].color), merged.getString("accent"))
        assertEquals("LEATHER", merged.getString("finish"))
        assertFalse("presetId derivado não sobrevive a um tema mesclado diferente", merged.has("presetId"))
        // Aplicado: os dois lados.
        val applied = ProfileSync.apply(AppSettings(), ProfileSync.overlay(remote, local, dirty))
        assertEquals(Finish.LEATHER, applied.finish)
        assertEquals(Palette.accents[1].color, applied.appearance.accentColor)
    }

    @Test fun automaticKeyColorRemovesRemoteKey() {
        // Tecla "automática" aqui (sem key) contra tecla amarela no servidor, editada aqui: some do mesclado.
        val local = ProfileSync.toJson(AppSettings())
        val seen = JSONObject(base.toString()).apply { put("theme", JSONObject(getJSONObject("theme").toString()).put("key", "#F5C518")) }
        val dirty = ProfileSync.dirtyKeys(local, seen)
        assertEquals(setOf("theme.key"), dirty)
        assertFalse(ProfileSync.overlay(seen, local, dirty).getJSONObject("theme").has("key"))
    }

    @Test fun localOnlyFontIsNeverSent() {
        val s = AppSettings(keyFont = "user-ab12c")
        assertFalse(ProfileSync.toJson(s).has("keyFont"))
        assertEquals("inter", ProfileSync.toJson(AppSettings(keyFont = "inter")).getString("keyFont"))
        // Overlay do push: a fonte do perfil (última do catálogo) continua lá.
        val remote = JSONObject(base.toString()).put("keyFont", "inter")
        val local = ProfileSync.toJson(s)
        assertEquals("inter", ProfileSync.overlay(remote, local, ProfileSync.dirtyKeys(local, remote)).getString("keyFont"))
    }

    @Test fun remoteLocalOnlyFontIgnoredUnlessInstalledHere() {
        val p = JSONObject().put("keyFont", "user-zz999")
        assertEquals(AppSettings().keyFont, ProfileSync.apply(AppSettings(), p).keyFont)
        assertEquals("user-zz999", ProfileSync.apply(AppSettings(), p) { it == "user-zz999" }.keyFont)
        assertEquals("lexend", ProfileSync.apply(AppSettings(), JSONObject().put("keyFont", "lexend")).keyFont)
    }

    @Test fun localFontSurvivesPullUnlessOtherSideChangedIt() {
        val s = AppSettings(keyFont = "user-ab12c")
        val seen = JSONObject().put("keyFont", "inter")
        // Servidor com a mesma fonte de antes: fica a instalada aqui.
        assertFalse(ProfileSync.keepLocalFont(JSONObject().put("keyFont", "inter"), s, JSONObject().put("keyFont", "inter"), seen).has("keyFont"))
        // Sem referência: também fica a daqui.
        assertFalse(ProfileSync.keepLocalFont(JSONObject().put("keyFont", "inter"), s, JSONObject().put("keyFont", "inter"), null).has("keyFont"))
        // O desktop escolheu outra fonte do catálogo: ela vale.
        val changed = JSONObject().put("keyFont", "fraunces")
        assertEquals("fraunces", ProfileSync.keepLocalFont(changed, s, changed, seen).getString("keyFont"))
        // Fonte do catálogo em uso aqui: nada muda.
        assertEquals("fraunces", ProfileSync.keepLocalFont(changed, AppSettings(keyFont = "inter"), changed, seen).getString("keyFont"))
    }

    @Test fun emptyRemoteDoesNotCountEverythingAsEdited() {
        assertTrue(ProfileSync.dirtyKeys(base, JSONObject()).isEmpty())
        assertTrue(ProfileSync.dirtyKeys(base, null).isEmpty())
        val local = ProfileSync.toJson(AppSettings(glide = !AppSettings().glide))
        assertEquals(setOf("glide"), ProfileSync.dirtyKeys(local, JSONObject()))
    }
}

/** Pareamento: quando o segredo pode ir na URL e quais endereços do QR valem. */
class PairingRound3Test {
    private val secret = "a".repeat(32)
    private val fp = "b".repeat(64)

    @Test fun legacyFallbackOnlyForProvenOldRelay() {
        // Relay antigo: 404 sem o cabeçalho de contrato e sem corpo JSON de erro.
        assertTrue(Pairing.isLegacyRelay(404, null, ""))
        assertTrue(Pairing.isLegacyRelay(404, null, "Not Found"))
        // Relay novo: o 404 é "pedido expirado/desconhecido"; o segredo nunca vai para a URL.
        assertFalse(Pairing.isLegacyRelay(404, "3", """{"error":"unknown_request"}"""))
        assertFalse(Pairing.isLegacyRelay(404, "3", ""))
        assertFalse(Pairing.isLegacyRelay(404, null, """{"error":"unknown_request","message":"Pedido não encontrado"}"""))
        // Outros códigos nunca mudam a forma de enviar.
        assertFalse(Pairing.isLegacyRelay(401, null, ""))
        assertFalse(Pairing.isLegacyRelay(500, null, ""))
        assertFalse(Pairing.isLegacyRelay(200, null, "{}"))
    }

    @Test fun lanRouteRequiresPin() {
        val lan = "https://192.168.0.10:8443"
        val ts = "https://mac.tail1234.ts.net"
        val withPin = Pairing.parse("dita://pair?v=2&name=Mac&pair=$secret&url=$ts&url=$lan&fp=$fp")
        assertNotNull(withPin)
        assertEquals(listOf(ts, lan), withPin!!.urls)
        // Sem impressão digital: a rede local sai, a Tailscale fica.
        assertEquals(listOf(ts), Pairing.parse("dita://pair?v=2&name=Mac&pair=$secret&url=$ts&url=$lan")!!.urls)
        // Só rede local e sem pino: o QR é recusado.
        assertNull(Pairing.parse("dita://pair?v=2&name=Mac&pair=$secret&url=$lan"))
        assertNull(Pairing.parse("dita://pair?v=2&name=Mac&pair=$secret&url=https://mac.local:8443"))
    }

    @Test fun unreachableHintFollowsTheRoutes() {
        assertTrue(Pairing.unreachableHint(listOf("https://mac.tail1.ts.net")).contains("Tailscale"))
        assertFalse(Pairing.unreachableHint(listOf("https://192.168.0.2")).contains("Tailscale"))
        assertTrue(Pairing.unreachableHint(listOf("https://192.168.0.2")).contains("mesma rede"))
        val custom = Pairing.unreachableHint(listOf("https://dita.example.com"))
        assertFalse(custom.contains("Tailscale") || custom.contains("Wi-Fi"))
    }
}

/** Dicas do canto: o teclado numérico não muda; couro e linha de números ganham a posição nova. */
class HintMetricsTest {
    @Test fun numpadUnchanged() {
        for (stitched in listOf(false, true)) for (faceH in listOf(40f, 56f)) {
            assertEquals(HintMetrics(12f, 5f, 6f, 16f, 16f), HintMetrics.of(big = true, digitRow = false, stitched = stitched, faceH = faceH))
        }
        // O layout do numérico em si também segue igual: 4 linhas, 0-9 com as letras do discador só no telefone.
        val pad = KeyLayout.keys(Page.NUMPAD, spec = FieldSpec.DEFAULT, decimalSep = ',')
        assertEquals(4, pad.maxOf { it.row } + 1)
        assertEquals((0..9).map { it.toString() }.toSet(), pad.filter { it.label.length == 1 && it.label[0].isDigit() }.map { it.label }.toSet())
    }

    @Test fun leatherHintsSitInsideTheSeam() {
        val plain = HintMetrics.of(big = false, digitRow = false, stitched = false, faceH = 40f)
        val leather = HintMetrics.of(big = false, digitRow = false, stitched = true, faceH = 40f)
        // Costura a 1,8 dp (± 0,6) da borda: a caixa da dica começa pelo menos 2 dp depois dela.
        assertTrue(leather.top >= 1.8f + 0.6f + 2f)
        assertTrue(leather.end >= 1.8f + 0.6f + 2f)
        assertTrue(leather.top > plain.top && leather.end > plain.end)
    }

    @Test fun numberRowHintSharesTheCorner() {
        // Mesmo canto e mesma caixa das outras teclas: as dicas formam uma coluna reta (o glifo é um pouco menor).
        for (stitched in listOf(false, true)) for (faceH in listOf(30f, 33f, 40f)) {
            val other = HintMetrics.of(big = false, digitRow = false, stitched = stitched, faceH = faceH)
            val digit = HintMetrics.of(big = false, digitRow = true, stitched = stitched, faceH = faceH)
            assertEquals(other.copy(size = digit.size), digit)
            assertTrue(digit.size <= other.size)
        }
        // Deitado (face de ~18 dp): encolhe, continua dentro da tecla e sem colar na borda.
        val low = HintMetrics.of(big = false, digitRow = true, stitched = false, faceH = 18f)
        assertTrue(low.size < 9f && low.top >= 1.5f && low.top + low.size <= 18f)
    }
}
