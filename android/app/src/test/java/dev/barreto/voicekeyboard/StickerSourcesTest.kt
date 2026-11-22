package dev.barreto.voicekeyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StickerSourcesTest {
    private val data = File("src/main/assets/emoji.tsv").inputStream().use { EmojiData.load(it) }
    private val tsv = File("src/main/assets/emoji_sources.tsv").readText()
    private val rows = StickerSources.parseRows(tsv) { data.find(it)?.group }
    private val emojiSources = listOf(PackSource.NOTO, PackSource.FLUENT, PackSource.OPENMOJI)

    @Test fun `asset acompanha o emoji tsv linha a linha`() {
        val chars = File("src/main/assets/emoji.tsv").readLines().filter { it.isNotBlank() }.map { it.split('\t')[1] }
        val src = tsv.lines().filter { it.isNotBlank() }.map { it.split('\t')[0] }
        assertEquals("rode scripts/gen_emoji_sources.py depois de mudar emoji.tsv", chars, src)
        assertEquals(chars.size, rows.size)
    }

    @Test fun `cada fonte tem emojis suficientes`() {
        assertTrue(rows.count { it.noto.isNotEmpty() } > 500)
        assertTrue(rows.count { it.fluent.isNotEmpty() } > 1400)
        assertTrue(rows.count { it.openmoji.isNotEmpty() } > 1800)
    }

    @Test fun `pacotes prontos cabem no WhatsApp e não repetem id`() {
        for (s in emojiSources) {
            val packs = StickerSources.emojiPacks(rows, s, EmojiData.GROUPS)
            assertTrue(s.name, packs.isNotEmpty())
            assertEquals(s.name, packs.size, packs.map { it.id }.toSet().size)
            packs.forEach { p ->
                val items = p.items!!
                assertTrue(p.id, items.size in 1..StickerSources.PACK_MAX)
                assertTrue(p.id, items.all { it.key.isNotEmpty() })
                assertEquals(s.animated, p.animated)
            }
            // Todo emoji disponível na fonte está em algum pacote.
            assertEquals(rows.count { it.key(s).isNotEmpty() }, packs.sumOf { it.items!!.size })
        }
    }

    @Test fun `pacotes divididos ganham número, inteiros não`() {
        val titles = StickerSources.emojiPacks(rows, PackSource.OPENMOJI, EmojiData.GROUPS).map { it.title }
        assertTrue(titles.contains("Carinhas 1"))
        assertTrue(titles.contains("Carinhas 2"))
        val noto = StickerSources.emojiPacks(rows, PackSource.NOTO, EmojiData.GROUPS).map { it.title }
        assertTrue(noto.none { it == "Bandeiras 1" })
    }

    @Test fun `busca em português monta um pacote`() {
        val q = "gato"
        val p = StickerSources.searchPack(rows, PackSource.FLUENT, q, data.search(q, 90).map { it.char })
        assertNotNull(p)
        assertEquals("Gato", p!!.title)
        assertEquals("fluent_q_gato", p.id)
        assertTrue(p.items!!.any { it.emoji == "🐱" })
        assertTrue(p.items!!.size <= StickerSources.PACK_MAX)
        assertNull(StickerSources.searchPack(rows, PackSource.NOTO, "zzzz", emptyList()))
    }

    @Test fun `urls de cada fonte`() {
        val smile = rows.first { it.emoji == "😀" }
        assertEquals("https://fonts.gstatic.com/s/e/notoemoji/latest/1f600/512.webp", StickerSources.url(PackSource.NOTO, smile.noto))
        assertEquals("https://cdn.jsdelivr.net/gh/hfg-gmuend/openmoji@15.1.0/color/618x618/1F600.png", StickerSources.url(PackSource.OPENMOJI, smile.openmoji))
        assertEquals(
            "https://cdn.jsdelivr.net/gh/microsoft/fluentui-emoji@${StickerSources.FLUENT_SHA}/assets/Thumbs%20up/Default/3D/thumbs_up_3d_default.png",
            StickerSources.url(PackSource.FLUENT, "Thumbs up/Default/3D/thumbs_up_3d_default.png"),
        )
        assertEquals("https://fonts.gstatic.com/s/e/notoemoji/latest/1f600/512.gif", StickerSources.notoGif("1f600"))
    }

    @Test fun `pacote do Signal mantém o id de antes`() {
        val cat = SignalStickers.CatalogPack("a".repeat(32), "b".repeat(64), "Gatos", "", listOf("cat"), animated = true)
        val p = StickerSources.signalPack(cat)
        assertEquals("sig_" + "a".repeat(32), p.id)
        assertEquals("signalstickers.org", p.author)
        assertNull(p.items)
        assertEquals("b".repeat(64), StickerSources.signalLink("a".repeat(32), "b".repeat(64)).signalKey)
    }

    @Test fun `divide em partes parecidas de até 30`() {
        assertEquals(listOf(28, 28, 28, 27, 27, 27).sum(), 165)
        val sizes = StickerSources.balanced((1..165).toList()).map { it.size }
        assertEquals(6, sizes.size)
        assertTrue(sizes.all { it in 27..28 })
        assertEquals(listOf(30), StickerSources.balanced((1..30).toList()).map { it.size })
        assertEquals(listOf(16, 15), StickerSources.balanced((1..31).toList()).map { it.size })
        assertTrue(StickerSources.balanced(emptyList<Int>()).isEmpty())
    }

    private fun cat(title: String, vararg tags: String) = SignalStickers.CatalogPack("a".repeat(32), "b".repeat(64), title, "", tags.toList(), false)

    @Test fun `reconhece pacote brasileiro`() {
        assertTrue(StickerSources.isBrazilian(cat("Psicopato", "Brasil", "meme")))
        assertTrue(StickerSources.isBrazilian(cat("Coisas", "Português")))
        assertTrue(StickerSources.isBrazilian(cat("Os Brasileiros 🇧🇷")))
        assertTrue(StickerSources.isBrazilian(cat("zap", "BR")))
        assertTrue(!StickerSources.isBrazilian(cat("Pokémon", "anime")))
        assertTrue(!StickerSources.isBrazilian(cat("Winter", "inter", "brainrot")))
    }

    @Test fun `busca no catálogo põe título antes de tag`() {
        val list = listOf(cat("Coisas", "gato"), cat("Gatos fofos"), cat("Outro"))
        val r = StickerImporter.searchCatalog(list, "gato").map { it.title }
        assertEquals(listOf("Gatos fofos", "Coisas"), r)
    }
}
