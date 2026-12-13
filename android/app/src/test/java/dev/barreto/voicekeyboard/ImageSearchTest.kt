package dev.barreto.voicekeyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageSearchTest {
    @Test fun parsesBingImageResultsAndDetectsMime() {
        val html = """
            <a class="iusc" m="{&quot;t&quot;:&quot;Gato meme&quot;,&quot;murl&quot;:&quot;https://example.com/cat.jpg&quot;,&quot;turl&quot;:&quot;https://tse1.mm.bing.net/th?id=OIP.1&amp;pid=15.1&quot;}"></a>
            <a class="iusc" m="{&quot;t&quot;:&quot;Outro&quot;,&quot;murl&quot;:&quot;https://example.com/dog.png&quot;}"></a>
        """.trimIndent()
        val parsed = ImageSearch.parseBingHtml(html, 10)
        assertEquals(2, parsed.size)
        assertEquals("Gato meme", parsed[0].title)
        assertEquals("https://example.com/cat.jpg", parsed[0].url)
        assertEquals("https://tse1.mm.bing.net/th?id=OIP.1&pid=15.1", parsed[0].thumb)
        assertEquals("https://example.com/dog.png", parsed[1].thumb)

        assertEquals("image/gif", ImageSearch.detectMime("GIF89a123".toByteArray()))
        assertEquals("image/webp", ImageSearch.detectMime("RIFF0000WEBP".toByteArray()))
        assertEquals("image/png", ImageSearch.detectMime(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())))
        assertEquals("image/jpeg", ImageSearch.detectMime(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
    }
}
