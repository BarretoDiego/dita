package dev.barreto.voicekeyboard

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Traz figurinhas de fotos, GIFs, vídeos e pacotes abertos para o [StickerStore]. */
object StickerImporter {
    data class Converted(val webp: ByteArray, val animated: Boolean)

    /** Pacote pronto de emojis animados do Google (Noto Animated Emoji, CC BY 4.0). */
    val NOTO = listOf(
        "1f602" to "😂", "1f923" to "🤣", "1f60d" to "😍", "1f62d" to "😭", "1f605" to "😅", "1f60e" to "😎",
        "1f914" to "🤔", "1f644" to "🙄", "1f621" to "😡", "1f973" to "🥳", "1f631" to "😱", "1f92f" to "🤯",
        "1f634" to "😴", "1f62c" to "😬", "1fae1" to "🫡", "1f44d" to "👍", "1f44f" to "👏", "1f64f" to "🙏",
        "1f4aa" to "💪", "1f525" to "🔥", "2764_fe0f" to "❤️", "1f4af" to "💯", "1f389" to "🎉", "1f680" to "🚀",
        "2728" to "✨", "1f440" to "👀", "1f91d" to "🤝", "1f90c" to "🤌", "1f970" to "🥰", "1f609" to "😉",
    )

    /** Foto (ou primeiro quadro) -> figurinha estática. [cutout] já vem com o fundo removido, se pedido. */
    fun fromBitmap(src: Bitmap, caption: String?): ByteArray = StickerImages.toStaticWebp(StickerImages.compose(src, caption))

    /** Qualquer arquivo -> figurinha. Animado passa pelo relay (ffmpeg no homelab). */
    suspend fun convert(settings: AppSettings, bytes: ByteArray, mime: String?): Converted = withContext(Dispatchers.Default) {
        val animated = StickerImages.isAnimated(bytes, mime)
        when {
            animated && StickerImages.isStickerWebp(bytes) && bytes.size <= 500_000 -> Converted(bytes, true)
            animated -> Converted(RelayClient.sticker(settings, bytes, mime ?: "application/octet-stream"), true)
            StickerImages.isStickerWebp(bytes) && bytes.size <= 100_000 -> Converted(bytes, false)
            else -> {
                val bmp = StickerImages.decode(bytes) ?: throw IllegalArgumentException("Formato de imagem não suportado")
                Converted(fromBitmap(bmp, null), false)
            }
        }
    }

    suspend fun importNoto(ctx: Context, settings: AppSettings, progress: (Int, Int) -> Unit): StickerPack = withContext(Dispatchers.IO) {
        val store = StickerStore(ctx)
        runCatching { store.deletePack("noto") }
        val pack = store.create("Emojis animados", "Google Noto (CC BY 4.0)", animated = true, source = "Noto Animated Emoji", id = "noto")
        NOTO.forEachIndexed { i, (cp, emoji) ->
            progress(i, NOTO.size)
            runCatching {
                val base = "https://fonts.gstatic.com/s/e/notoemoji/latest/$cp"
                var webp = SignalStickers.fetch("$base/512.webp")
                // Acima de 500 KB o WhatsApp recusa: tenta reduzir pelo relay a partir do GIF.
                if (webp.size > 500_000) {
                    webp = runCatching { RelayClient.sticker(settings, SignalStickers.fetch("$base/512.gif"), "image/gif") }.getOrDefault(webp)
                }
                store.add(pack.id, webp, listOf(emoji))
            }
        }
        progress(NOTO.size, NOTO.size)
        store.read(pack.id)
    }

    /** Pacote do Signal (link signal.art ou do catálogo signalstickers.org). */
    suspend fun importSignal(ctx: Context, settings: AppSettings, id: String, key: String, progress: (Int, Int) -> Unit): StickerPack = withContext(Dispatchers.IO) {
        val store = StickerStore(ctx)
        val m = SignalStickers.manifest(id, key)
        if (m.stickers.isEmpty()) throw IllegalStateException("Pacote vazio")
        // Baixa tudo primeiro para decidir se o pacote é animado (o WhatsApp não mistura).
        val raw = m.stickers.mapIndexed { i, s ->
            progress(i, m.stickers.size * 2)
            s to runCatching { SignalStickers.sticker(id, key, s.id) }.getOrNull()
        }.filter { it.second != null }
        val animatedCount = raw.count { StickerImages.isAnimated(it.second!!, null) }
        val animated = animatedCount * 2 > raw.size
        runCatching { store.deletePack("sig_$id") }
        val pack = store.create(m.title.ifBlank { "Pacote do Signal" }, m.author.ifBlank { "signalstickers.org" }, animated, "Signal", id = "sig_$id")
        raw.forEachIndexed { i, (s, bytes) ->
            progress(m.stickers.size + i, m.stickers.size * 2)
            runCatching {
                val c = convert(settings, bytes!!, null)
                // Figurinha do tipo errado para o pacote: fica no teclado, mas não vai para o WhatsApp.
                store.add(pack.id, c.webp, s.emoji.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList())
                    .let { p -> if (c.animated != animated) markNotWhatsApp(store, p) }
            }
        }
        progress(1, 1)
        store.read(pack.id)
    }

    private fun markNotWhatsApp(store: StickerStore, p: StickerPack) {
        // O último adicionado é o diferente; a próxima leitura reflete a marca.
        val last = p.stickers.lastOrNull() ?: return
        val f = store.file(p.id, last.file)
        val json = java.io.File(store.dir(p.id), "pack.json")
        val o = org.json.JSONObject(json.readText())
        val arr = o.getJSONArray("stickers")
        for (i in 0 until arr.length()) if (arr.getJSONObject(i).getString("file") == f.name) arr.getJSONObject(i).put("wa", false)
        json.writeText(o.toString())
    }

    private var catalogCache: List<SignalStickers.CatalogPack>? = null

    suspend fun catalog(ctx: Context): List<SignalStickers.CatalogPack> = withContext(Dispatchers.IO) {
        catalogCache?.let { return@withContext it }
        val cache = java.io.File(ctx.cacheDir, "signal_catalog.json")
        val fresh = cache.exists() && System.currentTimeMillis() - cache.lastModified() < 24 * 3600_000L
        val json = if (fresh) cache.readText() else {
            String(SignalStickers.fetch(SignalStickers.CATALOG_URL), Charsets.UTF_8).also { cache.writeText(it) }
        }
        SignalStickers.parseCatalog(json).also { catalogCache = it }
    }

    fun searchCatalog(all: List<SignalStickers.CatalogPack>, q: String): List<SignalStickers.CatalogPack> {
        val t = baseWord(q.trim())
        if (t.isEmpty()) return all.take(60)
        return all.filter { p -> baseWord(p.title).contains(t) || p.tags.any { baseWord(it).contains(t) } }.take(80)
    }
}
