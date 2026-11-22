package dev.barreto.voicekeyboard

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pacotes de figurinhas no formato aberto do Signal (https://signalstickers.org).
 * Cada pacote fica cifrado na CDN; a chave vem no próprio link
 * (signal.art/addstickers/#pack_id=...&pack_key=...). Kotlin puro: testado na JVM.
 */
object SignalStickers {
    data class Manifest(val title: String, val author: String, val stickers: List<Item>, val coverId: Int?)
    data class Item(val id: Int, val emoji: String)
    data class CatalogPack(val id: String, val key: String, val title: String, val author: String, val tags: List<String>, val animated: Boolean)

    private const val CDN = "https://cdn-ca.signal.org/stickers"
    const val CATALOG_URL = "https://api.signalstickers.org/v1/packs/"

    /** Aceita o link do Signal ou "id chave". */
    fun parseLink(link: String): Pair<String, String>? {
        val id = Regex("pack_id=([0-9a-fA-F]{32})").find(link)?.groupValues?.get(1)
        val key = Regex("pack_key=([0-9a-fA-F]{64})").find(link)?.groupValues?.get(1)
        if (id != null && key != null) return id.lowercase() to key.lowercase()
        val parts = link.trim().split(Regex("\\s+"))
        if (parts.size == 2 && parts[0].matches(Regex("[0-9a-fA-F]{32}")) && parts[1].matches(Regex("[0-9a-fA-F]{64}"))) {
            return parts[0].lowercase() to parts[1].lowercase()
        }
        return null
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** HKDF-SHA256(chave, sal zerado, "Sticker Pack") -> 32 bytes AES + 32 bytes HMAC. */
    private fun keys(packKeyHex: String): Pair<ByteArray, ByteArray> {
        val ikm = hex(packKeyHex)
        val prk = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(ByteArray(32), "HmacSHA256")); doFinal(ikm) }
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < 64) {
            t = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(prk, "HmacSHA256"))
                update(t); update("Sticker Pack".toByteArray()); update(byteArrayOf(i.toByte()))
                doFinal()
            }
            out.write(t)
            i++
        }
        val k = out.toByteArray()
        return k.copyOfRange(0, 32) to k.copyOfRange(32, 64)
    }

    /** Blob = IV(16) || AES-256-CBC || HMAC-SHA256(32) sobre IV||cifra. */
    fun decrypt(blob: ByteArray, packKeyHex: String): ByteArray {
        require(blob.size > 48) { "Arquivo do pacote incompleto" }
        val (aes, macKey) = keys(packKeyHex)
        val body = blob.copyOfRange(0, blob.size - 32)
        val mac = blob.copyOfRange(blob.size - 32, blob.size)
        val expect = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(macKey, "HmacSHA256")); doFinal(body) }
        require(MessageDigest.isEqual(mac, expect)) { "Chave do pacote não confere" }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(aes, "AES"), IvParameterSpec(body.copyOfRange(0, 16)))
        return c.doFinal(body, 16, body.size - 16)
    }

    // ---- Protobuf mínimo: Pack { title=1, author=2, cover=3, stickers=4 } / Sticker { id=1, emoji=2 } ----

    private class Reader(val b: ByteArray, var p: Int = 0, val end: Int = b.size) {
        fun more() = p < end
        fun varint(): Long {
            var r = 0L; var s = 0
            while (true) {
                val x = b[p++].toInt() and 0xff
                r = r or ((x and 0x7f).toLong() shl s)
                if (x < 0x80) return r
                s += 7
            }
        }
        fun bytes(): ByteArray { val n = varint().toInt(); val o = b.copyOfRange(p, p + n); p += n; return o }
        fun skip(wire: Int) { when (wire) { 0 -> varint(); 1 -> p += 8; 2 -> p += varint().toInt(); 5 -> p += 4 } }
    }

    private fun parseSticker(b: ByteArray): Item {
        val r = Reader(b)
        var id = 0; var emoji = ""
        while (r.more()) {
            val tag = r.varint().toInt()
            when (tag ushr 3) {
                1 -> id = r.varint().toInt()
                2 -> emoji = String(r.bytes(), Charsets.UTF_8)
                else -> r.skip(tag and 7)
            }
        }
        return Item(id, emoji)
    }

    fun parseManifest(b: ByteArray): Manifest {
        val r = Reader(b)
        var title = ""; var author = ""; var cover: Int? = null
        val items = ArrayList<Item>()
        while (r.more()) {
            val tag = r.varint().toInt()
            when (tag ushr 3) {
                1 -> title = String(r.bytes(), Charsets.UTF_8)
                2 -> author = String(r.bytes(), Charsets.UTF_8)
                3 -> cover = parseSticker(r.bytes()).id
                4 -> items.add(parseSticker(r.bytes()))
                else -> r.skip(tag and 7)
            }
        }
        return Manifest(title, author, items, cover)
    }

    fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        c.setRequestProperty("User-Agent", "Dita-Keyboard")
        try {
            if (c.responseCode !in 200..299) throw java.io.IOException("HTTP ${c.responseCode} em $url")
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    fun manifest(id: String, key: String): Manifest = parseManifest(decrypt(fetch("$CDN/$id/manifest.proto"), key))

    fun sticker(id: String, key: String, stickerId: Int): ByteArray = decrypt(fetch("$CDN/$id/full/$stickerId"), key)

    /** Catálogo inteiro (~3 MB, cerca de 8 mil pacotes). O filtro é feito no aparelho. */
    fun parseCatalog(json: String): List<CatalogPack> {
        val arr = org.json.JSONArray(json)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val meta = o.optJSONObject("meta") ?: return@mapNotNull null
            val man = o.optJSONObject("manifest")
            val tags = meta.optJSONArray("tags")
            CatalogPack(
                id = meta.optString("id"),
                key = meta.optString("key"),
                title = man?.optString("title").orEmpty().trim(),
                author = man?.optString("author").orEmpty().trim(),
                tags = if (tags == null) emptyList() else (0 until tags.length()).map { tags.optString(it) },
                animated = meta.optBoolean("animated", false),
            )
        }.filter { it.id.length == 32 && it.key.length == 64 && it.title.isNotEmpty() }
    }
}
