@file:OptIn(ExperimentalMaterial3Api::class)

package dev.barreto.voicekeyboard

import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/** Emojis do teclado (nomes em português) ligados às fontes de figurinha. Carregado uma vez. */
class EmojiCatalog private constructor(val data: EmojiData, val rows: List<EmojiSourceRow>) {
    private val packs = HashMap<PackSource, List<RemotePack>>()

    fun packs(source: PackSource): List<RemotePack> =
        packs.getOrPut(source) { StickerSources.emojiPacks(rows, source, EmojiData.GROUPS) }

    /** Busca em português: um pacote com o resultado e, depois, os grupos que combinam com o texto. */
    fun search(source: PackSource, q: String): List<RemotePack> {
        if (q.isBlank()) return packs(source)
        val found = StickerSources.searchPack(rows, source, q, data.search(q, 90).map { it.char })
        val t = baseWord(q.trim())
        return listOfNotNull(found) + packs(source).filter { baseWord(it.title).contains(t) }
    }

    companion object {
        @Volatile private var cached: EmojiCatalog? = null

        suspend fun get(ctx: Context): EmojiCatalog = cached ?: withContext(Dispatchers.IO) {
            val data = ctx.assets.open("emoji.tsv").use { EmojiData.load(it) }
            val tsv = ctx.assets.open("emoji_sources.tsv").use { it.readBytes().toString(Charsets.UTF_8) }
            EmojiCatalog(data, StickerSources.parseRows(tsv) { data.find(it)?.group }).also { cached = it }
        }
    }
}

/** Miniaturas da prévia em memória (rolar para cima e para baixo não decodifica de novo). */
private object RemoteThumbs {
    private val cache = android.util.LruCache<String, ImageBitmap>(300)

    suspend fun get(p: RemotePack, item: RemoteItem, size: Int): ImageBitmap? {
        val k = "${p.id}/${item.key}:$size"
        cache.get(k)?.let { return it }
        val bytes = PackFetcher.fetch(p, item)
        val bmp = withContext(Dispatchers.Default) { StickerImages.decode(bytes, size) } ?: return null
        return bmp.asImageBitmap().also { cache.put(k, it) }
    }

    suspend fun cover(p: RemotePack, size: Int): ImageBitmap? {
        val full = PackFetcher.load(p)
        val item = full.items?.firstOrNull { it.key == full.coverKey } ?: full.items?.firstOrNull() ?: return null
        return get(full, item, size)
    }
}

@Composable
fun BrowseSheet(source: PackSource, installed: Set<String>, onDismiss: () -> Unit, onPick: (RemotePack) -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    var q by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var signal by remember { mutableStateOf<List<SignalStickers.CatalogPack>?>(null) }
    var emoji by remember { mutableStateOf<EmojiCatalog?>(null) }
    LaunchedEffect(source) {
        try {
            if (source.community) {
                val all = StickerImporter.catalog(ctx)
                signal = if (source == PackSource.BRASIL) all.filter(StickerSources::isBrazilian) else all
            } else emoji = EmojiCatalog.get(ctx)
        } catch (e: Exception) {
            error = e.message ?: "Sem conexão"
        }
    }
    val list: List<RemotePack>? = remember(q, signal, emoji) {
        if (source.community) signal?.let { all ->
            // Poucos pacotes brasileiros: mostra todos; o catálogo inteiro só os primeiros de cada busca.
            val found = if (source == PackSource.BRASIL && q.isBlank()) all else StickerImporter.searchCatalog(all, q)
            found.map(StickerSources::signalPack)
        }
        else emoji?.search(source, q)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxHeight(0.92f).padding(horizontal = 20.dp)) {
            Text(source.title, style = MaterialTheme.typography.headlineSmall)
            Text(
                if (source == PackSource.BRASIL) "Pacotes brasileiros feitos pela comunidade do Signal. Cada um tem a licença de quem fez."
                else if (source == PackSource.SIGNAL) "Pacotes feitos pela comunidade. Cada um tem a licença de quem fez."
                else "${source.author}, licença ${source.license}. Busque um tema e o Dita monta um pacote com o que achar.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                q, { q = it }, singleLine = true, shape = RoundedCornerShape(Radii.field),
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                placeholder = {
                    Text(
                        when (source) {
                            PackSource.BRASIL -> "meme, futebol, pica-pau…"
                            PackSource.SIGNAL -> "gato, meme, cachorro, anime…"
                            else -> "gato, festa, coração, comida…"
                        },
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            when {
                error != null -> Text("Não consegui abrir a lista: $error", color = c.error, modifier = Modifier.padding(vertical = 16.dp))
                list == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 16.dp))
                list.isEmpty() -> Text("Nada com “${q.trim()}”. Tente outra palavra.", color = c.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
                else -> LazyColumn(Modifier.weight(1f)) {
                    items(list, key = { it.id }) { p -> PackRow(p, p.id in installed) { onPick(p) } }
                    item { Spacer(Modifier.navigationBarsPadding().height(16.dp)) }
                }
            }
        }
    }
}

@Composable
private fun PackRow(p: RemotePack, have: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val cover by produceState<ImageBitmap?>(null, p.id) { value = runCatching { RemoteThumbs.cover(p, 128) }.getOrNull() }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Radii.control)).clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(Radii.control)).background(c.surfaceContainer), contentAlignment = Alignment.Center) {
            cover?.let { Image(it, null, Modifier.size(50.dp)) }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(p.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val detail = when {
                p.items != null -> plural(p.items.size, "figurinha", "figurinhas") + (p.items.take(6).joinToString("", prefix = "  ") { it.emoji })
                else -> listOfNotNull(p.author.takeIf { it.isNotBlank() }, p.tags.take(4).joinToString(", ").takeIf { it.isNotBlank() }).joinToString(" · ")
            }
            Text(detail, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (have) Chip("Baixado", c.secondaryContainer, c.onSecondaryContainer)
        else if (p.animated) Chip("Animado", c.primaryContainer, c.onPrimaryContainer)
    }
}

@Composable
private fun Chip(text: String, bg: androidx.compose.ui.graphics.Color, fg: androidx.compose.ui.graphics.Color) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = fg, modifier = Modifier.padding(start = 8.dp).clip(CircleShape).background(bg).padding(horizontal = 10.dp, vertical = 4.dp))
}

private fun plural(n: Int, one: String, many: String) = if (n == 1) "1 $one" else "$n $many"

/**
 * Prévia do pacote antes de baixar: todas as figurinhas, já baixadas para a tela.
 * Toque tira ou põe uma figurinha; segure para ver grande (e em movimento, se for animada).
 */
@Composable
fun PackPreviewSheet(pack: RemotePack, alreadyHave: Boolean, onDismiss: () -> Unit, onDownload: (RemotePack, List<RemoteItem>) -> Unit) {
    val c = MaterialTheme.colorScheme
    var full by remember { mutableStateOf(pack.takeIf { it.items != null }) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pack.id) {
        if (full == null) full = try { PackFetcher.load(pack) } catch (e: Exception) { error = e.message ?: "Sem conexão"; null }
    }
    val off = remember { mutableStateMapOf<String, Boolean>() }
    val failed = remember { mutableStateMapOf<String, Boolean>() }
    var big by remember { mutableStateOf<RemoteItem?>(null) }
    val p = full
    val items = p?.items.orEmpty()
    val usable = items.filter { failed[it.key] != true }
    val chosen = usable.filter { off[it.key] != true }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxHeight(0.92f).padding(horizontal = 20.dp)) {
            Text(p?.title ?: pack.title, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull((p ?: pack).author, "licença ${pack.license}", if (pack.animated) "animado" else null).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(12.dp))
            when {
                error != null -> Text("Não consegui abrir o pacote: $error", color = c.error)
                p == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 16.dp))
                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${chosen.size} de ${usable.size} escolhidas. Toque para tirar ou pôr, segure para ver grande.",
                            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.weight(1f),
                        )
                        val all = chosen.size == usable.size
                        TextButton(onClick = { if (all) usable.forEach { off[it.key] = true } else off.clear() }) { Text(if (all) "Nenhuma" else "Todas") }
                    }
                    LazyVerticalGrid(
                        GridCells.Adaptive(76.dp), Modifier.weight(1f).padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items, key = { it.key }) { item ->
                            PreviewTile(
                                p, item, chosen = off[item.key] != true, broken = failed[item.key] == true,
                                onFail = { failed[item.key] = true },
                                onToggle = { off[item.key] = off[item.key] != true },
                                onHold = { big = item },
                            )
                        }
                    }
                    if (chosen.size > StickerSources.PACK_MAX) {
                        Text(
                            "O WhatsApp aceita até ${StickerSources.PACK_MAX} por pacote. No teclado vale tudo.",
                            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
            Button(
                enabled = p != null && chosen.isNotEmpty(),
                onClick = { p?.let { onDownload(it, chosen) } },
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            ) {
                val n = plural(chosen.size, "figurinha", "figurinhas")
                Text(if (alreadyHave) "Baixar de novo ($n)" else "Baixar $n")
            }
            Spacer(Modifier.navigationBarsPadding())
        }
    }
    big?.let { item -> p?.let { BigSticker(it, item) { big = null } } }
}

@Composable
private fun PreviewTile(p: RemotePack, item: RemoteItem, chosen: Boolean, broken: Boolean, onFail: () -> Unit, onToggle: () -> Unit, onHold: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val img by produceState<ImageBitmap?>(null, p.id, item.key) {
        value = try { RemoteThumbs.get(p, item, 160) ?: run { onFail(); null } } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            onFail(); null
        }
    }
    Box(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(Radii.control))
            .background(if (chosen && !broken) c.surfaceContainerHigh else c.surfaceContainer)
            .then(if (chosen && !broken) Modifier.border(2.dp, c.primary, RoundedCornerShape(Radii.control)) else Modifier)
            .combinedClickable(enabled = !broken, onClick = onToggle, onLongClick = onHold)
            .semantics {
                role = Role.Checkbox
                selected = chosen && !broken
                contentDescription = if (broken) "Figurinha indisponível" else "Figurinha ${item.emoji}"
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            broken -> Icon(Icons.Outlined.BrokenImage, null, tint = c.onSurfaceVariant)
            img == null -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else -> Image(img!!, null, Modifier.fillMaxSize().padding(6.dp).alpha(if (chosen) 1f else 0.35f))
        }
        if (chosen && !broken && img != null) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(4.dp).size(20.dp).clip(CircleShape).background(c.primary),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.Check, null, tint = c.onPrimary, modifier = Modifier.size(14.dp)) }
        }
    }
}

/** A figurinha grande, em movimento se for animada. Toque fora para fechar. */
@Composable
private fun BigSticker(p: RemotePack, item: RemoteItem, onDismiss: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val drawable by produceState<android.graphics.drawable.Drawable?>(null, p.id, item.key) {
        value = runCatching {
            val bytes = PackFetcher.fetch(p, item)
            withContext(Dispatchers.Default) { ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) }
        }.getOrNull()
    }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.clip(RoundedCornerShape(Radii.card)).background(c.surfaceContainerHigh).clickable(onClick = onDismiss).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(260.dp), contentAlignment = Alignment.Center) {
                val d = drawable
                if (d == null) CircularProgressIndicator()
                else AndroidView(
                    factory = { ctx -> ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
                    update = { v ->
                        v.setImageDrawable(d)
                        (d as? AnimatedImageDrawable)?.start()
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (item.emoji.isNotBlank()) Text(item.emoji, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
