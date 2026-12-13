package dev.barreto.voicekeyboard

import android.content.ClipDescription
import android.content.Context
import android.graphics.Bitmap
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class WebImage(
    val title: String,
    val host: String,
    val url: String,
    val thumb: String,
)

/**
 * Busca de imagens para a aba Figurinhas: tenta o relay (`/v1/search?source=images`, com Google CSE ->
 * Bing Imagens -> Wikimedia) e cai direto para o Bing Imagens no celular se o relay estiver fora do ar.
 */
object ImageSearch {
    private const val UA = "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024

    suspend fun search(settings: AppSettings, query: String, limit: Int = 18): List<WebImage> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        if (settings.isConfigured) {
            val fromRelay = runCatching {
                RelayClient.search(settings, "images", q, limit).mapNotNull { r ->
                    if (!r.url.startsWith("http")) null
                    else WebImage(r.title, r.subtitle, r.url, r.thumb?.takeIf { it.isNotBlank() } ?: r.url)
                }
            }.getOrNull()
            if (!fromRelay.isNullOrEmpty()) return fromRelay
        }
        return withContext(Dispatchers.IO) { searchBingDirect(q, limit) }
    }

    private fun searchBingDirect(query: String, limit: Int): List<WebImage> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val conn = (URL("https://www.bing.com/images/async?q=$enc&first=1&count=${limit.coerceIn(8, 24)}&mkt=pt-BR").openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9")
        }
        try {
            if (conn.responseCode !in 200..299) return emptyList()
            val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return parseBingHtml(html, limit)
        } finally {
            conn.disconnect()
        }
    }

    /** Extrai URLs diretas (`murl`) e miniaturas (`turl`) do retorno HTML do Bing Imagens. */
    fun parseBingHtml(html: String, limit: Int = 18): List<WebImage> {
        val out = ArrayList<WebImage>(limit)
        val seen = HashSet<String>()
        var idx = 0
        while (out.size < limit) {
            val pos = html.indexOf("class=\"iusc\"", idx)
            if (pos < 0) break
            val tagEnd = html.indexOf('>', pos + 12)
            if (tagEnd < 0) break
            val tag = html.substring(pos + 12, tagEnd)
            idx = tagEnd + 1
            val mPos = tag.indexOf(" m=\"")
            if (mPos < 0) continue
            val quoteEnd = tag.indexOf('"', mPos + 4)
            if (quoteEnd < 0) continue
            val raw = tag.substring(mPos + 4, quoteEnd)
                .replace("&quot;", "\"")
                .replace("&amp;", "&")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val murl = obj.optString("murl").trim()
            if (!murl.startsWith("http://") && !murl.startsWith("https://")) continue
            if (!seen.add(murl)) continue
            val turl = obj.optString("turl").trim().ifBlank { murl }
            val title = obj.optString("t").trim()
            val host = runCatching { URL(murl).host }.getOrDefault("")
            out.add(WebImage(title, host, murl, turl))
        }
        return out
    }

    /** Baixa a imagem completa; se o site de origem recusar hotlink/timeout, cai para a miniatura. */
    suspend fun download(img: WebImage): Pair<ByteArray, String> = withContext(Dispatchers.IO) {
        val candidates = listOf(img.url, img.thumb).filter { it.startsWith("http") }.distinct()
        var lastErr: Exception? = null
        for (url in candidates) {
            try {
                val pair = fetchBytes(url)
                if (pair.first.size >= 64) return@withContext pair
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: IllegalStateException("Não consegui baixar essa imagem")
    }

    private fun fetchBytes(url: String): Pair<ByteArray, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        }
        try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            val bytes = conn.inputStream.use { input ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(16_384)
                var total = 0
                while (true) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_IMAGE_BYTES) throw IllegalArgumentException("Imagem grande demais")
                    buf.write(chunk, 0, n)
                }
                buf.toByteArray()
            }
            val mime = detectMime(bytes, conn.contentType)
            return bytes to mime
        } finally {
            conn.disconnect()
        }
    }

    fun detectMime(bytes: ByteArray, header: String? = null): String {
        if (bytes.size >= 6 && String(bytes, 0, 6, Charsets.ISO_8859_1).startsWith("GIF8")) return "image/gif"
        if (bytes.size >= 12 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP") return "image/webp"
        if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()) return "image/png"
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "image/jpeg"
        val clean = header?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return if (clean.startsWith("image/")) clean else "image/jpeg"
    }

    /** Envia bytes de imagem diretamente ao app aberto (como imagem normal, não figurinha). */
    fun sendAsImage(ctx: Context, ic: InputConnection?, info: EditorInfo?, bytes: ByteArray, mime: String): String? {
        if (ic == null || info == null) return "Abra uma conversa primeiro"
        val accepted = EditorInfoCompat.getContentMimeTypes(info)
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val (outFile, finalMime) = when {
            accepted.any { ClipDescription.compareMimeTypes(mime, it) } -> {
                val ext = when (mime) {
                    "image/gif" -> "gif"
                    "image/webp" -> "webp"
                    "image/png" -> "png"
                    else -> "jpg"
                }
                File(dir, "web_image.$ext").apply { writeBytes(bytes) } to mime
            }
            accepted.any { ClipDescription.compareMimeTypes("image/png", it) } -> {
                val bmp = StickerImages.decode(bytes, 1600) ?: return "Não consegui abrir essa imagem"
                File(dir, "web_image.png").apply {
                    outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
                } to "image/png"
            }
            accepted.any { ClipDescription.compareMimeTypes("image/jpeg", it) } -> {
                val bmp = StickerImages.decode(bytes, 1600) ?: return "Não consegui abrir essa imagem"
                File(dir, "web_image.jpg").apply {
                    outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                } to "image/jpeg"
            }
            else -> return "Este campo não aceita imagens pelo teclado"
        }
        val uri = FileProvider.getUriForFile(ctx, StickerSender.authority(ctx), outFile)
        val content = InputContentInfoCompat(uri, ClipDescription("Imagem", arrayOf(finalMime)), null)
        val ok = InputConnectionCompat.commitContent(ic, info, content, InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        return if (ok) null else "O app recusou a imagem"
    }
}
