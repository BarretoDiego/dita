package dev.barreto.voicekeyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

class LexiconTest {
    private val lex = File("src/main/assets/lexicon.txt").inputStream().use { Lexicon.load(it, listOf("tailscale")) }
    private val aspect = 1.25f
    private val centers = KeyLayout.letterCenters(aspect)

    /** Traço "humano": passa perto de cada tecla, com ruído e pontos intermediários. */
    private fun gesture(word: String, rnd: Random, noise: Float = 0.35f): List<P> {
        val keys = baseWord(word).map { centers.getValue(it) }
        val jittered = keys.map { P(it.x + (rnd.nextFloat() - .5f) * 2 * noise, it.y + (rnd.nextFloat() - .5f) * 2 * noise) }
        val out = ArrayList<P>()
        for (i in 0 until jittered.size - 1) {
            val a = jittered[i]; val b = jittered[i + 1]
            for (s in 0 until 6) out.add(P(a.x + (b.x - a.x) * s / 6f, a.y + (b.y - a.y) * s / 6f))
        }
        out.add(jittered.last())
        return out
    }

    @Test fun completesWithAccents() {
        assertEquals("não", lex.complete("nao", 3).first())
        assertTrue(lex.complete("obrig").contains("obrigado"))
        assertTrue(lex.contains("tailscale"))
    }

    @Test fun correctsAccentsShortWordsAndQwertyTypos() {
        assertEquals("código", lex.correction("codigo"))
        assertEquals("horário", lex.correction("horario"))
        assertEquals("próximo", lex.correction("proximo"))
        assertEquals("já", lex.correction("ja"))
        assertEquals("só", lex.correction("so"))
        assertEquals("é", lex.correction("eh"))
        assertEquals("que", lex.correction("qeu"))
        assertEquals("com", lex.correction("cmo"))
        assertEquals("como", lex.correction("comoo"))
        assertEquals("problema", lex.correction("problmea"))
        assertEquals("trabalhando", lex.correction("trabalhndo"))
        // Ambiguous without context stays untouched, with verb context corrects to "está"
        assertEquals(null, lex.correction("esta"))
        assertEquals("está", lex.correction("esta", prevWord = "ele"))
        assertEquals("está", lex.correction("esta", prevWord = "tudo"))
    }

    @Test fun suggestsNextWordsAndFuzzyPrefixes() {
        val afterBom = lex.suggest("", prevWord = "bom", limit = 3)
        assertTrue("afterBom=$afterBom", afterBom.firstOrNull() == "dia")
        val afterAGente = lex.suggest("", prevWord = "gente", prev2Word = "a", limit = 3)
        assertTrue("afterAGente=$afterAGente", "pode" in afterAGente && "vai" in afterAGente)
        val fuzzyPrefix = lex.suggest("obrg", limit = 3)
        assertTrue("fuzzyPrefix=$fuzzyPrefix", "obrigado" in fuzzyPrefix)
        val slang = lex.suggest("vc", limit = 3)
        assertEquals("você", slang.firstOrNull())
    }

    @Test fun learnsAndPersistsBigrams() {
        val l = File("src/main/assets/lexicon.txt").inputStream().use { Lexicon.load(it) }
        repeat(4) { l.learnPair("subir", "homelab") }
        val exported = l.exportLearned()
        val l2 = File("src/main/assets/lexicon.txt").inputStream().use { Lexicon.load(it) }
        l2.importLearned(exported)
        assertTrue("next=${l2.nextWords("subir")}", "homelab" in l2.nextWords("subir"))
    }

    @Test fun decodesCommonWords() {
        val words = listOf(
            "você", "obrigado", "hoje", "trabalho", "teclado", "amanhã", "projeto", "fazer", "tudo", "bem",
            "casa", "quando", "depois", "pessoa", "agora", "muito", "porque", "deploy", "merge", "branch",
            "commit", "teste", "nunca", "sempre", "cidade", "mensagem", "reunião", "ontem", "começar", "falar",
        )
        val rnd = Random(42)
        var top1 = 0; var top3 = 0
        val misses = mutableListOf<String>()
        for (w in words) {
            val r = lex.decodeGesture(gesture(w, rnd), centers, 1f)
            if (r.firstOrNull() == w) top1++ else misses += "$w -> $r"
            if (w in r.take(3)) top3++
        }
        println("top1=$top1 top3=$top3 / ${words.size}\n" + misses.joinToString("\n"))
        val t0 = System.nanoTime()
        repeat(50) { lex.decodeGesture(gesture("trabalho", rnd), centers, 1f) }
        println("ms/gesto=" + (System.nanoTime() - t0) / 50 / 1e6)
        assertTrue("top1 $top1", top1 >= words.size * 0.75)
        assertTrue("top3 $top3", top3 >= words.size * 0.9)
    }
}

class LearningTest {
    private fun lex() = File("src/main/assets/lexicon.txt").inputStream().use { Lexicon.load(it) }

    @Test fun newWordNeedsTwoUsesThenSuggestsWithCase() {
        val l = lex()
        assertTrue(l.complete("superbase").isEmpty())
        l.learn("Superbase")
        assertTrue(l.complete("superb").none { it == "superbase" })
        l.learn("SuperBase"); l.learn("SuperBase")
        assertEquals("superbase", l.complete("superb").first())
        assertEquals("SuperBase", l.display("superbase"))
    }

    @Test fun usedWordRisesInSuggestions() {
        val l = lex()
        val before = l.complete("pro", 3)
        repeat(6) { l.learn("protótipo") }
        assertTrue("antes=$before depois=${l.complete("pro", 3)}", l.complete("pro", 3).first() == "protótipo")
    }

    @Test fun learnedWordIsGlideable() {
        val l = lex()
        repeat(3) { l.learn("tailnet") }
        val c = KeyLayout.letterCenters(1.25f)
        val pts = "tailnet".map { c.getValue(it) }
        assertEquals("tailnet", l.decodeGesture(pts, c, 1f).first())
    }

    @Test fun exportImportRoundTrip() {
        val a = lex(); repeat(2) { a.learn("Kubectl") }
        val b = lex(); b.importLearned(a.exportLearned())
        assertEquals("kubectl", b.complete("kubec").first())
    }
}

class EmojiDataTest {
    private val data = File("src/main/assets/emoji.tsv").inputStream().use { EmojiData.load(it) }

    @Test fun searchesInPortuguese() {
        assertTrue(data.search("kkk").take(3).any { it.char == "😂" })
        assertTrue(data.search("pizza").any { it.char == "🍕" })
        assertTrue(data.search("coracao").any { it.char == "❤️" })
    }

    @Test fun suggestsForTypedWord() {
        assertTrue(data.forWord("valeu").any { it.char == "👍" })
        assertTrue(data.find("👍")!!.tones.size == 5)
    }
}

class SignalStickersTest {
    @Test fun parsesLink() {
        val (id, key) = SignalStickers.parseLink("https://signal.art/addstickers/#pack_id=35b0ad20d53211846d13b64495ba0c4c&pack_key=73c85a3c4784403e0f6a16ca2e76e4163680c19c84c9bf6f52f5ad8f1e2446e1")!!
        assertEquals("35b0ad20d53211846d13b64495ba0c4c", id)
        assertEquals(64, key.length)
    }

    /** Rede: baixa e decifra um pacote real. Pula se offline. */
    @Test fun decryptsRealPack() {
        val m = try {
            SignalStickers.manifest("35b0ad20d53211846d13b64495ba0c4c", "73c85a3c4784403e0f6a16ca2e76e4163680c19c84c9bf6f52f5ad8f1e2446e1")
        } catch (e: java.io.IOException) { println("offline: $e"); return }
        println("pack=${m.title} stickers=${m.stickers.size}")
        assertEquals("Ragey", m.title)
        val first = SignalStickers.sticker("35b0ad20d53211846d13b64495ba0c4c", "73c85a3c4784403e0f6a16ca2e76e4163680c19c84c9bf6f52f5ad8f1e2446e1", m.stickers.first().id)
        val magic = String(first, 0, 4, Charsets.ISO_8859_1)
        assertTrue(magic, magic == "RIFF" || magic == "\u0089PNG")
    }
}
