package dev.barreto.voicekeyboard

import android.content.ClipDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

data class StickerItem(val file: String, val emojis: List<String>, val fitsWhatsApp: Boolean = true)

data class StickerPack(
    val id: String,
    val name: String,
    val publisher: String,
    val animated: Boolean,
    val source: String,
    val version: Int,
    val createdAt: Long,
    val stickers: List<StickerItem>,
) {
    /** WhatsApp aceita pacotes de 3 a 30 figurinhas, todas no limite de tamanho. */
    val whatsAppReady: Boolean get() = stickers.count { it.fitsWhatsApp } >= 3
}

/** Figurinhas guardadas no aparelho: filesDir/stickers/<pacote>/{pack.json, tray.png, *.webp}. */
class StickerStore(private val ctx: Context) {
    val root = File(ctx.filesDir, "stickers").apply { mkdirs() }
    private val sp = ctx.getSharedPreferences("stickers", Context.MODE_PRIVATE)

    fun dir(id: String) = File(root, id)
    fun file(packId: String, name: String) = File(dir(packId), name)

    fun packs(): List<StickerPack> =
        root.listFiles()?.mapNotNull { d -> runCatching { read(d.name) }.getOrNull() }?.sortedBy { it.createdAt } ?: emptyList()

    fun read(id: String): StickerPack {
        val o = JSONObject(File(dir(id), "pack.json").readText())
        val arr = o.getJSONArray("stickers")
        return StickerPack(
            id = id,
            name = o.optString("name"),
            publisher = o.optString("publisher"),
            animated = o.optBoolean("animated"),
            source = o.optString("source"),
            version = o.optInt("version", 1),
            createdAt = o.optLong("createdAt"),
            stickers = (0 until arr.length()).map {
                val s = arr.getJSONObject(it)
                val em = s.optJSONArray("emojis") ?: JSONArray()
                StickerItem(s.getString("file"), (0 until em.length()).map { i -> em.getString(i) }, s.optBoolean("wa", true))
            },
        )
    }

    private fun write(p: StickerPack) {
        dir(p.id).mkdirs()
        val o = JSONObject()
            .put("name", p.name).put("publisher", p.publisher).put("animated", p.animated)
            .put("source", p.source).put("version", p.version).put("createdAt", p.createdAt)
            .put("stickers", JSONArray(p.stickers.map { JSONObject().put("file", it.file).put("emojis", JSONArray(it.emojis)).put("wa", it.fitsWhatsApp) }))
        val tmp = File(dir(p.id), "pack.json.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(File(dir(p.id), "pack.json"))
    }

    fun create(name: String, publisher: String, animated: Boolean, source: String, id: String = "p" + UUID.randomUUID().toString().take(12)): StickerPack {
        val p = StickerPack(id, name, publisher, animated, source, 1, System.currentTimeMillis(), emptyList())
        write(p)
        return p
    }

    /** Pacote "Minhas figurinhas" (estáticas e animadas ficam separadas, regra do WhatsApp). */
    fun mine(animated: Boolean): StickerPack {
        val id = if (animated) "mine_anim" else "mine"
        return runCatching { read(id) }.getOrElse {
            create(if (animated) "Minhas animadas" else "Minhas figurinhas", "Dita", animated, "Criadas por você", id)
        }
    }

    fun add(packId: String, webp: ByteArray, emojis: List<String>): StickerPack {
        val p = read(packId)
        val name = "s" + UUID.randomUUID().toString().take(10) + ".webp"
        file(packId, name).writeBytes(webp)
        val limit = if (p.animated) 500_000 else 100_000
        val updated = p.copy(
            version = p.version + 1,
            stickers = p.stickers + StickerItem(name, emojis.ifEmpty { listOf("🙂") }.take(3), webp.size <= limit),
        )
        write(updated)
        if (updated.stickers.size == 1 || !File(dir(packId), "tray.png").exists()) writeTray(packId, webp)
        return updated
    }

    fun remove(packId: String, fileName: String) {
        val p = read(packId)
        file(packId, fileName).delete()
        val left = p.stickers.filter { it.file != fileName }
        write(p.copy(version = p.version + 1, stickers = left))
        left.firstOrNull()?.let { writeTray(packId, file(packId, it.file).readBytes()) }
        forgetRecent("$packId/$fileName")
    }

    fun deletePack(id: String) {
        dir(id).deleteRecursively()
        recents().filter { it.startsWith("$id/") }.forEach(::forgetRecent)
    }

    private fun writeTray(packId: String, image: ByteArray) {
        val bmp = StickerImages.decode(image, 96) ?: return
        val out = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(bmp, null, Rect(0, 0, 96, 96), Paint(Paint.FILTER_BITMAP_FLAG))
        File(dir(packId), "tray.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // ---- Recentes ----

    fun recents(): List<String> = sp.getString("recent", "")!!.split('\n').filter { it.isNotBlank() }

    fun markRecent(key: String) {
        val list = (listOf(key) + recents().filter { it != key }).take(24)
        sp.edit().putString("recent", list.joinToString("\n")).apply()
    }

    private fun forgetRecent(key: String) {
        sp.edit().putString("recent", recents().filter { it != key }.joinToString("\n")).apply()
    }
}

/** Conversões de imagem para o formato de figurinha (512x512 WebP com fundo transparente). */
object StickerImages {
    const val SIZE = 512

    fun decode(bytes: ByteArray, target: Int = SIZE): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val s = info.size
            val scale = target.toFloat() / maxOf(s.width, s.height)
            if (scale < 1f) dec.setTargetSize((s.width * scale).toInt().coerceAtLeast(1), (s.height * scale).toInt().coerceAtLeast(1))
        }
    }.getOrNull()

    /** WebP animado (VP8X com ANIM), GIF com mais de um quadro, APNG (acTL) ou vídeo. */
    fun isAnimated(b: ByteArray, mime: String?): Boolean {
        if (mime?.startsWith("video/") == true) return true
        if (b.size > 30 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 12, 4, Charsets.ISO_8859_1) == "VP8X") {
            return (b[20].toInt() and 0x02) != 0
        }
        if (b.size > 6 && String(b, 0, 3, Charsets.ISO_8859_1) == "GIF") {
            // Conta descritores de imagem (0x2C após um bloco). Aproximação suficiente: mais de um = animado.
            var frames = 0
            for (i in 0 until b.size - 1) if (b[i] == 0x00.toByte() && b[i + 1] == 0x2C.toByte()) { frames++; if (frames > 1) return true }
            return false
        }
        if (b.size > 8 && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte()) {
            return String(b, 0, minOf(b.size, 4096), Charsets.ISO_8859_1).contains("acTL")
        }
        return false
    }

    fun isStickerWebp(b: ByteArray): Boolean {
        if (b.size < 30 || String(b, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(b, 8, 4, Charsets.ISO_8859_1) != "WEBP") return false
        if (String(b, 12, 4, Charsets.ISO_8859_1) == "VP8X") {
            val w = 1 + ((b[24].toInt() and 0xff) or ((b[25].toInt() and 0xff) shl 8) or ((b[26].toInt() and 0xff) shl 16))
            val h = 1 + ((b[27].toInt() and 0xff) or ((b[28].toInt() and 0xff) shl 8) or ((b[29].toInt() and 0xff) shl 16))
            return w == SIZE && h == SIZE
        }
        return false
    }

    /** Encaixa no quadrado 512 com margem transparente; suporta borda/outline colorido e balões de texto. */
    fun compose(src: Bitmap, caption: String? = null, style: StickerStyle = StickerStyle()): Bitmap {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val hasOutline = style.outlineColor != null && style.outlineWidth > 0f
        val outlinePx = if (hasOutline) style.outlineWidth.coerceIn(4f, 28f) else 0f
        val margin = 16f + outlinePx
        val hasCaption = !caption.isNullOrBlank()
        val topExtra = if (hasCaption && style.captionStyle == CaptionStyle.BUBBLE_TOP) 104f else 0f
        val bottomExtra = if (hasCaption && (style.captionStyle == CaptionStyle.BUBBLE_BOTTOM || style.captionStyle == CaptionStyle.BUBBLE_DARK)) 92f else 0f
        val availW = (SIZE - 2f * margin).coerceAtLeast(120f)
        val availH = (SIZE - 2f * margin - topExtra - bottomExtra).coerceAtLeast(120f)
        val scale = minOf(availW / src.width, availH / src.height)
        val w = src.width * scale
        val h = src.height * scale
        val left = (SIZE - w) / 2f
        val top = margin + topExtra + (availH - h) / 2f
        val dst = RectF(left, top, left + w, top + h)

        val subject = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val sc = Canvas(subject)
        if (style.roundedCorners) {
            val clipPath = Path().apply { addRoundRect(dst, 34f, 34f, Path.Direction.CW) }
            sc.save()
            sc.clipPath(clipPath)
            sc.drawBitmap(src, null, dst, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            sc.restore()
        } else {
            sc.drawBitmap(src, null, dst, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }

        if (hasOutline) {
            val mask = subject.extractAlpha()
            val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = PorterDuffColorFilter(style.outlineColor!!, PorterDuff.Mode.SRC_IN)
            }
            val steps = 24
            for (ring in floatArrayOf(outlinePx * 0.55f, outlinePx)) {
                for (i in 0 until steps) {
                    val angle = (2.0 * Math.PI * i) / steps
                    val dx = (kotlin.math.cos(angle) * ring).toFloat()
                    val dy = (kotlin.math.sin(angle) * ring).toFloat()
                    c.drawBitmap(mask, dx, dy, outlinePaint)
                }
            }
            mask.recycle()
        }
        c.drawBitmap(subject, 0f, 0f, null)
        subject.recycle()

        if (hasCaption) {
            val clean = caption!!.trim()
            when (style.captionStyle) {
                CaptionStyle.MEME -> drawCaption(c, clean, style.captionColor)
                CaptionStyle.BUBBLE_TOP -> drawSpeechBubble(c, clean, top = true, dark = false)
                CaptionStyle.BUBBLE_BOTTOM -> drawSpeechBubble(c, clean, top = false, dark = false)
                CaptionStyle.BUBBLE_DARK -> drawSpeechBubble(c, clean, top = false, dark = true)
            }
        }
        return out
    }

    private fun drawCaption(c: Canvas, text: String, fillColor: Int = android.graphics.Color.WHITE) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, 900, false)
            textAlign = Paint.Align.CENTER
            textSize = 64f
        }
        while (p.measureText(text) > SIZE - 44 && p.textSize > 26f) p.textSize -= 2f
        val y = SIZE - 34f
        p.style = Paint.Style.STROKE
        p.strokeWidth = p.textSize / 5.5f
        p.strokeJoin = Paint.Join.ROUND
        p.color = android.graphics.Color.BLACK
        c.drawText(text, SIZE / 2f, y, p)
        p.style = Paint.Style.FILL
        p.color = fillColor
        c.drawText(text, SIZE / 2f, y, p)
    }

    private fun drawSpeechBubble(c: Canvas, text: String, top: Boolean, dark: Boolean) {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, 700, false)
            textAlign = Paint.Align.CENTER
            textSize = 44f
            color = if (dark) android.graphics.Color.WHITE else 0xFF18181B.toInt()
        }
        val maxTextW = SIZE - 96f
        while (textPaint.measureText(text) > maxTextW && textPaint.textSize > 22f) textPaint.textSize -= 2f
        val textW = textPaint.measureText(text)
        val padX = 30f
        val bubbleW = (textW + padX * 2f).coerceIn(136f, SIZE - 36f)
        val bubbleH = (textPaint.textSize * 1.85f).coerceIn(66f, 92f)
        val left = (SIZE - bubbleW) / 2f
        val yTop = if (top) 16f else (SIZE - bubbleH - 18f)
        val rect = RectF(left, yTop, left + bubbleW, yTop + bubbleH)
        val radius = bubbleH / 2f

        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (dark) 0xEE18181B.toInt() else 0xF7FFFFFF.toInt()
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeJoin = Paint.Join.ROUND
            color = if (dark) 0xCCFFFFFF.toInt() else 0xFF18181B.toInt()
        }

        val tail = Path().apply {
            val cx = SIZE / 2f
            if (top) {
                moveTo(cx - 16f, rect.bottom - 4f)
                lineTo(cx, rect.bottom + 20f)
                lineTo(cx + 16f, rect.bottom - 4f)
            } else {
                moveTo(cx - 16f, rect.top + 4f)
                lineTo(cx, rect.top - 20f)
                lineTo(cx + 16f, rect.top + 4f)
            }
            close()
        }
        c.drawPath(tail, stroke)
        c.drawRoundRect(rect, radius, radius, stroke)
        c.drawRoundRect(rect, radius, radius, fill)
        c.drawPath(tail, fill)

        val fm = textPaint.fontMetrics
        val baseline = rect.centerY() - (fm.ascent + fm.descent) / 2f
        c.drawText(text, rect.centerX(), baseline, textPaint)
    }

    /** WebP estático abaixo de 100 KB (limite do WhatsApp). */
    fun toStaticWebp(bmp: Bitmap): ByteArray {
        val lossless = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 90, it) }.toByteArray()
        if (lossless.size <= 100_000) return lossless
        var q = 90
        while (true) {
            val b = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, it) }.toByteArray()
            if (b.size <= 100_000 || q <= 20) return b
            q -= 10
        }
    }
}

enum class CaptionStyle(val label: String) {
    MEME("Contorno"),
    BUBBLE_TOP("Balão em cima"),
    BUBBLE_BOTTOM("Balão embaixo"),
    BUBBLE_DARK("Balão escuro"),
}

data class StickerStyle(
    val outlineColor: Int? = null,
    val outlineWidth: Float = 14f,
    val captionStyle: CaptionStyle = CaptionStyle.MEME,
    val captionColor: Int = android.graphics.Color.WHITE,
    val roundedCorners: Boolean = false,
)

/** Manda a figurinha para o app aberto (WhatsApp recebe como figurinha de verdade). */
object StickerSender {
    private const val WA_STICKER = "image/webp.wasticker"

    fun authority(ctx: Context) = "${ctx.packageName}.files"

    /** O campo aceita alguma imagem que o Dita sabe mandar (figurinha, GIF, WebP ou PNG)? */
    fun accepts(info: EditorInfo?): Boolean {
        if (info == null) return false
        return EditorInfoCompat.getContentMimeTypes(info).any { m ->
            m == WA_STICKER || listOf("image/gif", "image/webp", "image/png").any { ClipDescription.compareMimeTypes(it, m) }
        }
    }

    /** Devolve null se deu certo, ou a mensagem para mostrar. */
    fun send(ctx: Context, ic: InputConnection?, info: EditorInfo?, file: File): String? {
        if (ic == null || info == null) return "Abra uma conversa primeiro"
        val accepted = EditorInfoCompat.getContentMimeTypes(info)
        val isGif = file.name.endsWith(".gif")
        val mime = when {
            !isGif && accepted.any { it == WA_STICKER } -> WA_STICKER
            isGif && accepted.any { ClipDescription.compareMimeTypes("image/gif", it) } -> "image/gif"
            accepted.any { ClipDescription.compareMimeTypes("image/webp", it) } -> "image/webp"
            accepted.any { ClipDescription.compareMimeTypes("image/png", it) } -> return sendPng(ctx, ic, info, file)
            else -> return "Este app não aceita figurinhas pelo teclado"
        }
        val uri = FileProvider.getUriForFile(ctx, authority(ctx), file)
        val content = InputContentInfoCompat(uri, ClipDescription("Figurinha", arrayOf(mime)), null)
        val ok = InputConnectionCompat.commitContent(ic, info, content, InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        return if (ok) null else "O app recusou a figurinha"
    }

    /** Apps que só aceitam PNG: converte o primeiro quadro. */
    private fun sendPng(ctx: Context, ic: InputConnection, info: EditorInfo, file: File): String? {
        val bmp = StickerImages.decode(file.readBytes()) ?: return "Não deu para abrir a figurinha"
        val out = File(ctx.cacheDir, "share").apply { mkdirs() }.let { File(it, "figurinha.png") }
        out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri = FileProvider.getUriForFile(ctx, authority(ctx), out)
        val content = InputContentInfoCompat(uri, ClipDescription("Figurinha", arrayOf("image/png")), null)
        val ok = InputConnectionCompat.commitContent(ic, info, content, InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        return if (ok) null else "O app recusou a figurinha"
    }
}
