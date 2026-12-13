package dev.barreto.voicekeyboard

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Traz figurinhas de fotos, GIFs e vídeos para o [StickerStore]. Pacotes prontos: [RemoteImport]. */
object StickerImporter {
    data class Converted(val webp: ByteArray, val animated: Boolean)

    /** Foto (ou primeiro quadro) -> figurinha estática com borda/balão/legenda opcionais. */
    fun fromBitmap(src: Bitmap, caption: String?, style: StickerStyle = StickerStyle()): ByteArray =
        StickerImages.toStaticWebp(StickerImages.compose(src, caption, style))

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

    fun markNotWhatsApp(store: StickerStore, p: StickerPack) {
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
        if (t.isEmpty()) return all.take(100)
        // Título primeiro, depois as tags (a lista é preguiçosa: dá para mostrar bastante).
        val byTitle = all.filter { baseWord(it.title).contains(t) }
        val byTag = all.filter { p -> p !in byTitle && p.tags.any { baseWord(it).contains(t) } }
        return (byTitle + byTag).take(200)
    }
}
