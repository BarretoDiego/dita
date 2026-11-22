package dev.barreto.voicekeyboard

import android.text.InputType.*
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldSpecTest {
    private fun spec(type: Int, opts: Int = 0) = FieldSpec.from(type, opts)

    @Test fun numbers() {
        val plain = spec(TYPE_CLASS_NUMBER)
        assertEquals(FieldKind.NUMBER, plain.kind); assertEquals(Page.NUMPAD, plain.page)
        val dec = spec(TYPE_CLASS_NUMBER or TYPE_NUMBER_FLAG_DECIMAL or TYPE_NUMBER_FLAG_SIGNED)
        assertTrue(dec.decimal && dec.signed)
        // pt-BR: vírgula na tecla, ponto no segurar; "-" porque o campo tem sinal.
        val keys = KeyLayout.keys(dec.page, true, dec, ',')
        assertTrue(keys.map { it.label }.containsAll(listOf("0", "1", "9", ",", "-")))
        assertEquals(listOf("."), keys.first { it.label == "," }.variants)
        assertEquals(",", KeyLayout.keys(dec.page, true, dec, '.').first { it.label == "." }.variants.single())
        assertEquals(',', KeyLayout.localeDecimalSeparator(java.util.Locale.forLanguageTag("pt-BR")))
        // Sem sinal nem decimal: só dígitos, sem espaço.
        val plainKeys = KeyLayout.keys(plain.page, true, plain, ',')
        assertFalse(plainKeys.any { it.label == "-" || it.label == "," || it.label == "." })
        assertFalse(plainKeys.any { it.kind == KeyKind.SPACE })
        val pin = spec(TYPE_CLASS_NUMBER or TYPE_NUMBER_VARIATION_PASSWORD)
        assertEquals(FieldKind.PIN, pin.kind); assertFalse(pin.voice)
        assertFalse(KeyLayout.keys(pin.page, true, pin).any { it.label == "," || it.label == "." || it.kind == KeyKind.SPACE })
    }

    @Test fun phoneAndDates() {
        assertEquals(Page.PHONE, spec(TYPE_CLASS_PHONE).page)
        assertTrue(KeyLayout.phone.any { it.label == "+" } && KeyLayout.phone.any { it.label == "*" } && KeyLayout.phone.any { it.label == "#" })
        val date = spec(TYPE_CLASS_DATETIME or TYPE_DATETIME_VARIATION_DATE)
        assertTrue(KeyLayout.keys(date.page, true, date).any { it.label == "/" })
        val time = spec(TYPE_CLASS_DATETIME or TYPE_DATETIME_VARIATION_TIME)
        assertTrue(KeyLayout.keys(time.page, true, time).any { it.label == ":" })
        // Data e hora: sem operadores matemáticos em lugar nenhum.
        for (sp in listOf(date, time, spec(TYPE_CLASS_DATETIME))) {
            val all = KeyLayout.keys(sp.page, true, sp).flatMap { listOf(it.label) + it.variants }
            assertFalse("$sp", all.any { it in setOf("+", "*", "=", "%") })
        }
    }

    @Test fun textVariants() {
        val email = spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val ek = KeyLayout.keys(email.page, true, email)
        assertTrue(ek.any { it.label == "@" } && ek.any { it.label == ".com" })
        assertFalse(ek.any { it.kind == KeyKind.EMOJI }); assertFalse(email.learn); assertFalse(email.suggestions)
        val url = spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_URI)
        assertTrue(KeyLayout.keys(url.page, true, url).any { it.label == "/" })
        val pass = spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_PASSWORD)
        assertFalse(pass.voice); assertFalse(pass.learn); assertFalse(pass.glide)
        // Senha mostra os números mesmo com a linha desligada (letras com 5 linhas).
        assertEquals(4, KeyLayout.keys(Page.LETTERS, false, pass).maxOf { it.row })
        assertTrue(KeyLayout.keys(pass.page, false, pass).any { it.label == "1" })
        // Símbolos com o mesmo número de linhas das letras: trocar de página não muda a altura das teclas.
        for (sp in listOf(FieldSpec.DEFAULT, pass, email, url)) for (nr in listOf(true, false)) for (page in listOf(Page.SYMBOLS, Page.SYMBOLS2)) {
            assertEquals("$sp $page $nr", KeyLayout.keys(Page.LETTERS, nr, sp).maxOf { it.row }, KeyLayout.keys(page, nr, sp).maxOf { it.row })
        }
        assertTrue(KeyLayout.keys(Page.SYMBOLS, false).any { it.label == "1" })
        // Sem emoji nas páginas de símbolos: no lugar dele fica a tecla 1234.
        for (sp in listOf(FieldSpec.DEFAULT, pass, email, url, spec(TYPE_NULL))) for (page in listOf(Page.SYMBOLS, Page.SYMBOLS2)) {
            val keys = KeyLayout.keys(page, true, sp)
            assertFalse("$sp $page", keys.any { it.kind == KeyKind.EMOJI })
            assertTrue("$sp $page", keys.any { it.kind == KeyKind.TO_NUMBERS })
        }
        assertTrue(spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_VISIBLE_PASSWORD).isSecret)
        val name = spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_PERSON_NAME)
        assertTrue(name.capWords && name.suggestions)
        assertEquals(FieldKind.RAW, spec(TYPE_NULL).kind)
    }

    @Test fun incognitoAndMultiline() {
        val inc = spec(TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        assertTrue(inc.suggestions); assertFalse(inc.learn)
        assertTrue(spec(TYPE_CLASS_TEXT or TYPE_TEXT_FLAG_MULTI_LINE).multiLine)
        assertFalse(spec(TYPE_CLASS_TEXT or TYPE_TEXT_FLAG_NO_SUGGESTIONS).suggestions)
    }

    @Test fun everyLayoutFillsItsRows() {
        val specs = listOf(FieldSpec.DEFAULT, spec(TYPE_CLASS_NUMBER), spec(TYPE_CLASS_NUMBER or TYPE_NUMBER_FLAG_DECIMAL or TYPE_NUMBER_FLAG_SIGNED), spec(TYPE_CLASS_DATETIME), spec(TYPE_CLASS_PHONE), spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_EMAIL_ADDRESS), spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_URI), spec(TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_PASSWORD))
        for (sp in specs) for (page in listOf(sp.page, Page.SYMBOLS, Page.SYMBOLS2)) for (nr in listOf(true, false)) {
            val keys = KeyLayout.keys(page, nr, sp)
            for (r in 0..keys.maxOf { it.row }) {
                val row = keys.filter { it.row == r }.sortedBy { it.x }
                val width = row.sumOf { it.w.toDouble() }
                assertTrue("$sp $page nr=$nr linha $r soma $width", width <= 10.001)
                // Sem sobreposição.
                row.zipWithNext().forEach { (a, b) -> assertTrue("$sp $page linha $r sobrepõe ${a.label}/${b.label}", a.x + a.w <= b.x + 0.001f) }
            }
        }
    }
}

class PairingTest {
    @Test fun parsesPayload() {
        val fp = "ab".repeat(32)
        val p = Pairing.parse("dita://pair?v=2&name=Mac%20do%20Diego&pair=0123456789abcdef0123456789abcdef&url=https%3A%2F%2Fmac.tail1.ts.net%3A8460&url=https%3A%2F%2F192.168.0.10%3A8461&fp=$fp")!!
        assertEquals("Mac do Diego", p.name)
        assertEquals(listOf("https://mac.tail1.ts.net:8460", "https://192.168.0.10:8461"), p.urls)
        assertEquals(fp, p.fingerprint)
        assertFalse(Pairing.needsPin(p.urls[0]))
        assertTrue(Pairing.needsPin(p.urls[1]))
    }

    @Test fun routeByHost() {
        for (u in listOf("https://192.168.0.10:8461", "https://10.0.0.2", "https://172.20.1.1", "https://100.101.102.103:8461", "https://mac.local:8461", "https://[fd12::1]:8461", "https://127.0.0.1:3141"))
            assertEquals(u, Pairing.Route.LAN, Pairing.route(u))
        // Tailscale e URL própria: cadeia do sistema + nome do host, sem pino.
        for (u in listOf("https://mac.tail1.ts.net:8460", "https://dita.example.com", "https://8.8.8.8", "https://172.32.0.1"))
            assertEquals(u, Pairing.Route.PUBLIC, Pairing.route(u))
    }

    @Test fun rejectsBadPayloads() {
        assertEquals(null, Pairing.parse("https://example.com"))
        assertEquals(null, Pairing.parse("dita://pair?v=1&token=0123456789abcdef&url=https%3A%2F%2Fa"))
        // Sem HTTPS não pareia.
        assertEquals(null, Pairing.parse("dita://pair?v=2&pair=0123456789abcdef0123456789abcdef&url=http%3A%2F%2F192.168.0.10"))
    }

    @Test fun confirmationCode() {
        // HMAC-SHA256(key=00..0f x2, "nonce") conferido com a mesma conta no relay.
        val c = Pairing.code("000102030405060708090a0b0c0d0e0f", "abcdef0123456789")
        assertEquals("629768", c) // mesmo valor calculado em Python (hmac/hashlib)
        assertEquals(c, Pairing.code("000102030405060708090a0b0c0d0e0f", "abcdef0123456789"))
        assertTrue(c != Pairing.code("000102030405060708090a0b0c0d0e0f", "abcdef0123456788"))
    }
}

class ThemesParityTest {
    private fun hex(c: androidx.compose.ui.graphics.Color): String {
        val argb = (c.value shr 32).toLong()
        return String.format("#%06X", argb and 0xFFFFFF)
    }

    /** shared/themes.json (usado pelo Dita Desktop) tem que bater com Presets.all. */
    @Test fun sharedJsonMatchesKotlin() {
        val json = org.json.JSONObject(java.io.File("../../shared/themes.json").readText()).getJSONArray("presets")
        assertEquals(Presets.all.size, json.length())
        Presets.all.forEachIndexed { i, p ->
            val o = json.getJSONObject(i)
            assertEquals(p.id, o.getString("id"))
            assertEquals(p.name, o.getString("name"))
            assertEquals(p.look.mode.name, o.getString("mode"))
            assertEquals(p.look.finish.name, o.getString("finish"))
            assertEquals(p.id, hex(p.look.accentColor), o.getString("accent"))
            assertEquals(p.id, hex(p.look.baseColor), o.getString("base"))
            assertEquals(p.id, p.look.keyColor?.let(::hex), o.optString("key").ifEmpty { null })
        }
    }
}

class ProfileSyncTest {
    @Test fun themeCodeRoundTrip() {
        val look = Presets.all.first { it.id == "faixa" }.look
        val (name, back) = Appearance.fromCode(look.toCode("Faixa"))!!
        assertEquals("Faixa", name)
        assertEquals(look, back)
    }

    @Test fun profileRoundTrip() {
        val s = AppSettings(language = "en-US", glide = false, kbSize = KbSize.COMPACT, numberRow = false, toggleRight = false)
            .withAppearance(Presets.all.first { it.id == "nevasca" }.look)
        val json = org.json.JSONObject(ProfileSync.toJson(s).toString())
        assertEquals("nevasca", json.getJSONObject("theme").getString("presetId"))
        val back = ProfileSync.apply(AppSettings(), json)
        assertEquals(s.appearance, back.appearance)
        assertEquals("en-US", back.language)
        assertFalse(back.glide); assertFalse(back.numberRow); assertFalse(back.toggleRight)
        assertEquals(KbSize.COMPACT, back.kbSize)
        // Token e endereço nunca viajam no perfil.
        assertFalse(json.toString().contains("token"))
    }

    @Test fun keyFontTravels() {
        val json = ProfileSync.toJson(AppSettings(keyFont = "inter"))
        assertEquals("inter", ProfileSync.apply(AppSettings(), json).keyFont)
        assertEquals("system", ProfileSync.apply(AppSettings(), org.json.JSONObject()).keyFont)
    }

    @Test fun mergeKeepsOnlyEditedFields() {
        val base = ProfileSync.toJson(AppSettings())
        // Nada mudou: nada a enviar (ordem de chaves e presetId não contam).
        assertTrue(ProfileSync.dirtyKeys(ProfileSync.toJson(AppSettings()), base).isEmpty())
        val reordered = org.json.JSONObject(base.toString()).apply { put("theme", org.json.JSONObject(getJSONObject("theme").toString()).apply { remove("presetId"); put("key", org.json.JSONObject.NULL) }) }
        assertTrue(ProfileSync.dirtyKeys(base, reordered).isEmpty())
        // Aqui mudou o idioma; no desktop, a vibração e um campo que este app não conhece.
        val local = ProfileSync.toJson(AppSettings(language = "en-US"))
        val dirty = ProfileSync.dirtyKeys(local, base)
        assertEquals(setOf("language"), dirty)
        val remote = org.json.JSONObject(base.toString()).put("haptics", false).put("futuro", 1)
        val merged = ProfileSync.overlay(remote, local, dirty)
        assertEquals("en-US", merged.getString("language"))
        assertFalse(merged.getBoolean("haptics"))
        assertEquals(1, merged.getInt("futuro"))
        // Sem referência do servidor (aparelho recém-pareado): editado é só o que saiu do padrão.
        assertEquals(setOf("language"), ProfileSync.dirtyKeys(local, null))
        assertEquals(setOf("language"), ProfileSync.dirtyKeys(local, org.json.JSONObject()))
    }
}

class SymbolPageHintsTest {
    /** Na página de símbolos, a dica da linha de números não repete o que já está na linha de baixo. */
    @Test fun numberRowOffersNewSymbolsOnSymbolPages() {
        for (page in listOf(Page.SYMBOLS, Page.SYMBOLS2)) for (nr in listOf(true, false)) {
            val keys = KeyLayout.keys(page, nr)
            val visible = keys.filter { it.row > 0 && it.kind == KeyKind.CHAR }.map { it.label }.toSet()
            keys.filter { it.row == 0 && it.variants.isNotEmpty() }.forEach { k ->
                assertFalse("$page ${k.label}: ${k.variants.first()} já está visível", k.variants.first() in visible)
            }
        }
    }
}
