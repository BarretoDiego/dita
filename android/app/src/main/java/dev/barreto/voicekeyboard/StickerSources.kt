package dev.barreto.voicekeyboard

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.URLEncoder

/**
 * De onde vêm os pacotes para baixar. Tudo aqui é aberto e dispensa conta ou chave de API.
 * Os pacotes de emoji são montados no aparelho a partir de `emoji_sources.tsv` (gerado por
 * scripts/gen_emoji_sources.py): cada fonte tem os mesmos emojis, com a mesma busca em português.
 */
enum class PackSource(val title: String, val detail: String, val author: String, val license: String, val animated: Boolean, val slug: String) {
    SIGNAL("Comunidade do Signal", "Mais de 8 mil pacotes feitos por pessoas, de memes a gatos.", "signalstickers.org", "de quem fez cada pacote", false, "sig"),
    BRASIL("Brasileiras", "Memes, desenhos, futebol e política: os pacotes brasileiros da comunidade do Signal.", "signalstickers.org", "de quem fez cada pacote", false, "sig"),
    NOTO("Emojis animados do Google", "Mais de 600 emojis em movimento.", "Google Noto", "CC BY 4.0", true, "noto"),
    FLUENT("Emojis 3D da Microsoft", "Mais de 1.500 emojis com volume e sombra.", "Microsoft Fluent Emoji", "MIT", false, "fluent"),
    OPENMOJI("OpenMoji", "Quase 1.900 emojis em traço de desenho.", "OpenMoji", "CC BY-SA 4.0", false, "om");

    /** Vem do catálogo do Signal (lista de pacotes prontos), não dos emojis. */
    val community: Boolean get() = this == SIGNAL || this == BRASIL
}

/** Uma figurinha de um pacote remoto. [key] é o endereço na fonte (id do Signal, código ou caminho). */
data class RemoteItem(val key: String, val emoji: String)

/**
 * Pacote que ainda não foi baixado. [items] é null quando só o manifesto diz o que há dentro (Signal).
 * [id] é o mesmo que o pacote terá no [StickerStore]: baixar de novo substitui.
 */
data class RemotePack(
    val id: String,
    val title: String,
    val author: String,
    val source: PackSource,
    val animated: Boolean,
    val tags: List<String> = emptyList(),
    val items: List<RemoteItem>? = null,
    val signalKey: String? = null,
    val coverKey: String? = null,
) {
    val license: String get() = source.license
}

/** Uma linha de emoji_sources.tsv, com o grupo e o nome em português vindos do [EmojiData]. */
data class EmojiSourceRow(val emoji: String, val group: Int, val openmoji: String, val noto: String, val fluent: String) {
    fun key(s: PackSource): String = when (s) {
        PackSource.NOTO -> noto
        PackSource.FLUENT -> fluent
        PackSource.OPENMOJI -> openmoji
        PackSource.SIGNAL, PackSource.BRASIL -> ""
    }
}

object StickerSources {
    /** Até 30 figurinhas por pacote: o limite do WhatsApp. */
    const val PACK_MAX = 30
    /** Commit fixado do Fluent Emoji (os caminhos em emoji_sources.tsv são deste commit). */
    const val FLUENT_SHA = "1ffb34c752ecf5d402f04cfb4b392c77f57c54bc"
    private const val OPENMOJI_VERSION = "15.1.0"
    private const val NOTO = "https://fonts.gstatic.com/s/e/notoemoji/latest"

    /** emoji \t nome em inglês \t OpenMoji \t Noto \t Fluent. O grupo vem do emoji.tsv (mesma ordem de emojis). */
    fun parseRows(tsv: String, groupOf: (String) -> Int?): List<EmojiSourceRow> =
        tsv.lineSequence().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 5 || p[0].isEmpty()) return@mapNotNull null
            val g = groupOf(p[0]) ?: return@mapNotNull null
            EmojiSourceRow(p[0], g, p[2], p[3], p[4])
        }.toList()

    /** Pacotes prontos de uma fonte de emoji: um por grupo do teclado, cortado em partes de 30. */
    fun emojiPacks(rows: List<EmojiSourceRow>, source: PackSource, groupNames: List<String>): List<RemotePack> =
        rows.filter { it.key(source).isNotEmpty() }
            .groupBy { it.group }
            .toSortedMap()
            .flatMap { (g, list) ->
                val parts = balanced(list)
                parts.mapIndexed { i, part ->
                    val name = groupNames.getOrElse(g) { "Emojis" }
                    RemotePack(
                        id = "${source.slug}_g${g}_${i + 1}",
                        title = if (parts.size == 1) name else "$name ${i + 1}",
                        author = source.author,
                        source = source,
                        animated = source.animated,
                        items = part.map { RemoteItem(it.key(source), it.emoji) },
                    )
                }
            }

    /** Partes de até 30 com tamanhos parecidos (165 vira 6 de 27-28, não 5 de 30 e uma de 15). */
    fun <T> balanced(list: List<T>): List<List<T>> {
        if (list.isEmpty()) return emptyList()
        val n = (list.size + PACK_MAX - 1) / PACK_MAX
        val base = list.size / n
        val extra = list.size % n
        var from = 0
        return List(n) { i ->
            val size = base + if (i < extra) 1 else 0
            list.subList(from, from + size).also { from += size }
        }
    }

    private val BR_TAGS = setOf("brasil", "brazil", "brasileiro", "brasileira", "brasileiros", "brazilian", "portugues", "portuguese", "pt-br", "ptbr", "br", "memes br", "meme br", "zueira")

    /** Pacote brasileiro: marcado assim no catálogo ou com a bandeira do Brasil no título. */
    fun isBrazilian(p: SignalStickers.CatalogPack): Boolean =
        "🇧🇷" in p.title || p.tags.any { baseWord(it.trim()) in BR_TAGS }

    /** Pacote montado com o resultado de uma busca ("gato" vira um pacote de gatos). */
    fun searchPack(rows: List<EmojiSourceRow>, source: PackSource, query: String, matches: List<String>): RemotePack? {
        val byEmoji = rows.associateBy { it.emoji }
        val items = matches.mapNotNull { byEmoji[it] }.filter { it.key(source).isNotEmpty() }
            .distinctBy { it.emoji }.take(PACK_MAX).map { RemoteItem(it.key(source), it.emoji) }
        if (items.isEmpty()) return null
        val q = query.trim()
        val slug = baseWord(q).filter { it.isLetterOrDigit() }.take(24).ifEmpty { "busca" }
        return RemotePack("${source.slug}_q_$slug", q.replaceFirstChar { it.uppercase() }, source.author, source, source.animated, items = items)
    }

    fun signalPack(p: SignalStickers.CatalogPack): RemotePack =
        RemotePack("sig_${p.id}", p.title, p.author.ifBlank { "signalstickers.org" }, PackSource.SIGNAL, p.animated, p.tags, signalKey = p.key)

    fun signalLink(id: String, key: String): RemotePack =
        RemotePack("sig_$id", "Pacote do Signal", "signalstickers.org", PackSource.SIGNAL, false, signalKey = key)

    private fun enc(path: String) = path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /** Onde baixar cada figurinha (Signal tem outro caminho: cifrado na CDN). */
    fun url(source: PackSource, key: String): String = when (source) {
        PackSource.NOTO -> "$NOTO/$key/512.webp"
        PackSource.FLUENT -> "https://cdn.jsdelivr.net/gh/microsoft/fluentui-emoji@$FLUENT_SHA/assets/${enc(key)}"
        PackSource.OPENMOJI -> "https://cdn.jsdelivr.net/gh/hfg-gmuend/openmoji@$OPENMOJI_VERSION/color/618x618/$key.png"
        PackSource.SIGNAL, PackSource.BRASIL -> error("Signal usa SignalStickers.sticker")
    }

    /** O mesmo emoji animado em GIF: o relay reduz para caber no limite do WhatsApp (500 KB). */
    fun notoGif(key: String) = "$NOTO/$key/512.gif"
}

/**
 * Baixa o que a prévia mostra e guarda em memória: ao confirmar, a importação reaproveita os mesmos
 * bytes (nada é baixado duas vezes). Até 6 downloads ao mesmo tempo.
 */
object PackFetcher {
    private val gate = Semaphore(6)
    private val bytes = object : android.util.LruCache<String, ByteArray>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    private val manifests = HashMap<String, SignalStickers.Manifest>()

    /** Preenche o que falta (manifesto do Signal: título, autor, figurinhas e capa). */
    suspend fun load(p: RemotePack): RemotePack {
        if (p.source != PackSource.SIGNAL || p.items != null) return p
        val sigId = p.id.removePrefix("sig_")
        val key = p.signalKey ?: error("Pacote sem chave")
        val m = synchronized(manifests) { manifests[sigId] } ?: gate.withPermit {
            withContext(Dispatchers.IO) { SignalStickers.manifest(sigId, key) }
        }.also { synchronized(manifests) { manifests[sigId] = it } }
        if (m.stickers.isEmpty()) throw IllegalStateException("Pacote vazio")
        return p.copy(
            title = m.title.ifBlank { p.title },
            author = m.author.ifBlank { p.author },
            items = m.stickers.map { RemoteItem(it.id.toString(), it.emoji) },
            coverKey = (m.coverId ?: m.stickers.first().id).toString(),
        )
    }

    suspend fun fetch(p: RemotePack, item: RemoteItem): ByteArray {
        val k = "${p.id}/${item.key}"
        bytes.get(k)?.let { return it }
        val b = gate.withPermit {
            withContext(Dispatchers.IO) {
                if (p.source == PackSource.SIGNAL) SignalStickers.sticker(p.id.removePrefix("sig_"), p.signalKey!!, item.key.toInt())
                else SignalStickers.fetch(StickerSources.url(p.source, item.key))
            }
        }
        bytes.put(k, b)
        return b
    }
}

object RemoteImport {
    /**
     * Grava no aparelho as figurinhas escolhidas na prévia. Substitui o pacote se já existir.
     * Estáticas e animadas não se misturam no WhatsApp: o tipo do pacote é o da maioria, e a
     * figurinha do outro tipo fica só no teclado.
     */
    suspend fun import(ctx: Context, settings: AppSettings, pack: RemotePack, chosen: List<RemoteItem>, progress: (Int, Int) -> Unit): StickerPack = withContext(Dispatchers.IO) {
        require(chosen.isNotEmpty()) { "Escolha pelo menos uma figurinha" }
        val total = chosen.size * 2
        var done = 0
        val raw = chosen.mapNotNull { item ->
            val b = runCatching { PackFetcher.fetch(pack, item) }.getOrNull()
            progress(++done, total)
            b?.let { item to it }
        }
        if (raw.isEmpty()) throw IllegalStateException("Não consegui baixar as figurinhas. Confira a internet.")
        val animatedCount = raw.count { StickerImages.isAnimated(it.second, null) }
        val animated = animatedCount * 2 > raw.size
        val store = StickerStore(ctx)
        runCatching { store.deletePack(pack.id) }
        val publisher = if (pack.source == PackSource.SIGNAL) pack.author else "${pack.source.author} (${pack.license})"
        val created = store.create(pack.title, publisher, animated, pack.source.title, id = pack.id)
        raw.forEach { (item, b) ->
            runCatching {
                val c = convert(settings, pack, item, b)
                val p = store.add(created.id, c.webp, item.emoji.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList())
                if (c.animated != animated) StickerImporter.markNotWhatsApp(store, p)
            }
            progress(++done, total)
        }
        store.read(created.id).also { if (it.stickers.isEmpty()) { store.deletePack(it.id); throw IllegalStateException("Nenhuma figurinha deu certo") } }
    }

    private suspend fun convert(settings: AppSettings, pack: RemotePack, item: RemoteItem, b: ByteArray): StickerImporter.Converted {
        // Emoji animado do Google acima de 500 KB: o relay reduz a partir do GIF.
        if (pack.source == PackSource.NOTO && b.size > 500_000) {
            runCatching {
                val gif = withContext(Dispatchers.IO) { SignalStickers.fetch(StickerSources.notoGif(item.key)) }
                return StickerImporter.Converted(RelayClient.sticker(settings, gif, "image/gif"), true)
            }
            return StickerImporter.Converted(b, true)
        }
        return StickerImporter.convert(settings, b, null)
    }
}
