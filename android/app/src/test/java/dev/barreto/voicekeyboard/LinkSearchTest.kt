package dev.barreto.voicekeyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkSearchTest {
    @Test fun `links de pesquisa codificados`() {
        assertEquals("https://www.google.com/search?q=p%C3%A3o+de+queijo", LinkSearch.googleUrl(" pão de queijo "))
        assertEquals("https://open.spotify.com/search/Anitta%20Envolver", LinkSearch.spotifySearchUrl("Anitta Envolver"))
        assertEquals("https://www.youtube.com/results?search_query=a%26b", LinkSearch.youtubeSearchUrl("a&b"))
        assertEquals("https://www.deezer.com/search/a%20b", LinkSearch.deezerSearchUrl("a b"))
    }

    @Test fun `sugestões do Google com a consulta primeiro e sem repetir`() {
        val sug = LinkSearch.parseGoogleSuggest("""["como fazer",["como fazer bolo","Como fazer","como fazer pão"]]""")
        assertEquals(listOf("como fazer bolo", "Como fazer", "como fazer pão"), sug)
        val r = LinkSearch.googleResults("como fazer", sug)
        assertEquals(listOf("como fazer", "como fazer bolo", "como fazer pão"), r.map { it.title })
        assertTrue(r.all { it.url.startsWith("https://www.google.com/search?q=") })
        assertTrue(LinkSearch.googleResults("  ", sug).isEmpty())
        assertTrue(LinkSearch.parseGoogleSuggest("lixo").isEmpty())
    }

    @Test fun `iTunes vira música com link limpo, capa maior e sem repetidas`() {
        val json = """{"resultCount":3,"results":[
            {"trackName":"Envolver","artistName":"Anitta","collectionName":"Versions of Me","trackViewUrl":"https://music.apple.com/br/album/envolver/159?i=160&uo=4","artworkUrl100":"https://x/100x100bb.jpg","trackTimeMillis":193000},
            {"trackName":"Envolver","artistName":"Anitta","collectionName":"Envolver - Single","trackViewUrl":"https://music.apple.com/br/album/envolver/161?i=162&uo=4"},
            {"trackName":"","artistName":"X","trackViewUrl":"https://y"}]}"""
        val r = LinkSearch.parseItunes(json)
        assertEquals(1, r.size)
        val m = r[0]
        assertEquals("https://music.apple.com/br/album/envolver/159?i=160", m.url)
        assertEquals("https://x/200x200bb.jpg", m.thumb)
        assertEquals("Anitta · Versions of Me", m.subtitle)
        assertEquals(193, m.durationS)
        assertEquals("Anitta Envolver", LinkSearch.musicQuery(m))
        assertEquals("https://a/b", LinkSearch.cleanAppleUrl("https://a/b?uo=4"))
    }

    @Test fun `deezer e relay`() {
        assertEquals("https://www.deezer.com/track/1", LinkSearch.parseDeezerFirst("""{"data":[{"link":"https://www.deezer.com/track/1"}]}"""))
        assertNull(LinkSearch.parseDeezerFirst("""{"data":[]}"""))
        val r = LinkSearch.parseRelay("""{"results":[
            {"title":"Vídeo","subtitle":"Canal","url":"https://www.youtube.com/watch?v=a","thumb":"https://i.ytimg.com/vi/a/mqdefault.jpg","durationS":195},
            {"title":"Ruim","url":"javascript:alert(1)"}]}""")
        assertEquals(1, r.size)
        assertEquals("Canal", r[0].subtitle)
        assertEquals(195, r[0].durationS)
    }

    @Test fun `duração legível`() {
        assertEquals("3:15", LinkSearch.duration(195))
        assertEquals("1:02:03", LinkSearch.duration(3723))
        assertNull(LinkSearch.duration(0))
    }

    @Test fun `serviço da música guardado`() {
        assertEquals(MusicTarget.YT_MUSIC, MusicTarget.fromWire("ytmusic"))
        assertEquals(MusicTarget.SPOTIFY, MusicTarget.fromWire(null))
    }

    @Test fun `buscar não aparece em campo de senha`() {
        assertTrue(!Shortcuts.available(ShortcutId.SEARCH, ShortcutContext(secret = true)))
        assertTrue(Shortcuts.available(ShortcutId.SEARCH, ShortcutContext()))
    }
}
