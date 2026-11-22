package dev.barreto.voicekeyboard

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private sealed interface Cell {
    data class Header(val title: String) : Cell
    data class E(val emoji: Emoji?, val char: String) : Cell
}

/** Painel de emojis e figurinhas: mesma altura das teclas, para a troca não pular. */
@Composable
fun EmojiPanel(ime: VoiceImeService, modifier: Modifier = Modifier) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val tight = LocalKbDims.current.body < 190.dp
    Column(modifier.fillMaxWidth().height(LocalKbDims.current.body)) {
        // Abas
        Row(Modifier.fillMaxWidth().height(if (tight) 32.dp else 40.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("Emojis", "Figurinhas").forEachIndexed { i, t ->
                val sel = ime.emojiTab == i
                val tabBg by androidx.compose.animation.animateColorAsState(if (sel) c.secondary else Color.Transparent, androidx.compose.animation.core.tween(200), label = "tab")
                val tabFg by androidx.compose.animation.animateColorAsState(if (sel) c.onSecondary else kc.onBoard, androidx.compose.animation.core.tween(200), label = "tabFg")
                Box(
                    Modifier
                        .height(if (tight) 28.dp else 32.dp)
                        .clip(CircleShape)
                        .background(tabBg)
                        .pressable(t, 0.94f) { ime.emojiTab = i }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) { Text(t, fontSize = 14.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium, color = tabFg) }
                Spacer(Modifier.width(4.dp))
            }
            Spacer(Modifier.weight(1f))
            if (ime.emojiTab == 0) {
                Row(
                    Modifier.height(32.dp).clip(CircleShape).background(kc.key)
                        .pressable("Buscar emoji", 0.94f, onClick = ime::startEmojiSearch)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Search, null, tint = kc.hint, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Buscar", fontSize = 14.sp, color = kc.hint)
                }
            } else {
                Row(
                    Modifier.height(32.dp).clip(CircleShape).background(kc.key)
                        .pressable("Criar ou baixar figurinhas", 0.94f, onClick = ime::openStickers)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Add, null, tint = kc.hint, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Criar", fontSize = 14.sp, color = kc.hint)
                }
            }
        }
        androidx.compose.animation.Crossfade(ime.emojiTab, Modifier.weight(1f), androidx.compose.animation.core.tween(160), label = "emojiTab") { tab ->
            if (tab == 0) EmojiGrid(ime, Modifier.fillMaxSize()) else StickerGrid(ime, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun EmojiGrid(ime: VoiceImeService, modifier: Modifier) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val data = ime.emojiData
    val state = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var tonesFor by remember { mutableStateOf<Emoji?>(null) }

    val cells = remember(data, ime.recentEmojis) {
        buildList {
            if (ime.recentEmojis.isNotEmpty()) {
                add(Cell.Header("Recentes"))
                ime.recentEmojis.forEach { add(Cell.E(data?.find(it), it)) }
            }
            data?.byGroup?.forEachIndexed { g, list ->
                add(Cell.Header(EmojiData.GROUPS[g]))
                list.forEach { add(Cell.E(it, it.char)) }
            }
        }
    }
    val headerIndex = remember(cells) { cells.withIndex().filter { it.value is Cell.Header }.map { it.index } }
    val currentHeader by remember(headerIndex) { derivedStateOf { headerIndex.indexOfLast { it <= state.firstVisibleItemIndex }.coerceAtLeast(0) } }
    val hasRecents = ime.recentEmojis.isNotEmpty()

    Column(modifier) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(44.dp),
                state = state,
                contentPadding = PaddingValues(horizontal = 6.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(cells.size, span = { i -> if (cells[i] is Cell.Header) GridItemSpan(maxLineSpan) else GridItemSpan(1) }) { i ->
                    when (val cell = cells[i]) {
                        is Cell.Header -> Text(cell.title, fontSize = 13.sp, color = kc.onBoardHint, modifier = Modifier.padding(start = 6.dp, top = 4.dp, bottom = 2.dp))
                        is Cell.E -> Box(
                            Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(Radii.control))
                                .pressable(
                                    label = cell.emoji?.name ?: cell.char,
                                    pressedScale = 0.78f,
                                    onLongClick = { cell.emoji?.takeIf { it.tones.isNotEmpty() }?.let { ime.feel(Haptic.LONG); tonesFor = it } },
                                    onClick = { ime.typeEmoji(cell.char) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(cell.char, fontSize = 27.sp)
                            if (cell.emoji?.tones?.isNotEmpty() == true) {
                                Box(Modifier.align(Alignment.BottomEnd).padding(4.dp).size(4.dp).clip(CircleShape).background(kc.onBoardHint.copy(alpha = 0.6f)))
                            }
                        }
                    }
                }
            }
            // Tons de pele (segurando): aparece por cima da grade, sem janela nova.
            // Guarda o último emoji para a saída animar com o conteúdo ainda visível.
            var lastTones by remember { mutableStateOf<Emoji?>(null) }
            if (tonesFor != null) lastTones = tonesFor
            androidx.compose.animation.AnimatedVisibility(
                visible = tonesFor != null,
                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(120)) + androidx.compose.animation.scaleIn(Motion.settle, initialScale = 0.85f),
                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(100)),
            ) {
            val e = lastTones ?: return@AnimatedVisibility
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)).combinedClickable(onClick = { tonesFor = null }), contentAlignment = Alignment.Center) {
                    Row(Modifier.clip(RoundedCornerShape(18.dp)).background(kc.key).padding(6.dp)) {
                        (listOf(e.char) + e.tones).forEach { t ->
                            Box(
                                Modifier.size(48.dp).clip(RoundedCornerShape(Radii.control)).pressable(t, 0.8f) { ime.typeEmoji(t); tonesFor = null },
                                contentAlignment = Alignment.Center,
                            ) { Text(t, fontSize = 28.sp) }
                        }
                    }
                }
            }
        }
        // Categorias + ABC + apagar
        Row(Modifier.fillMaxWidth().height(if (LocalKbDims.current.body < 190.dp) 36.dp else 44.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            BottomKey("ABC", "Voltar às letras") { ime.showKeys() }
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val icons = (if (hasRecents) listOf("🕘") else emptyList()) + EmojiData.GROUP_ICONS
                icons.forEachIndexed { i, icon ->
                    val sel = i == currentHeader
                    val catBg by androidx.compose.animation.animateColorAsState(if (sel) c.secondaryContainer else Color.Transparent, androidx.compose.animation.core.tween(200), label = "cat")
                    Box(
                        Modifier.size(32.dp).clip(CircleShape).background(catBg)
                            .pressable(if (hasRecents && i == 0) "Recentes" else EmojiData.GROUPS[i - if (hasRecents) 1 else 0], 0.85f) {
                                headerIndex.getOrNull(i)?.let { scope.launch { state.scrollToItem(it) } }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (icon == "🕘") Icon(Icons.Outlined.History, null, tint = kc.label, modifier = Modifier.size(18.dp))
                        else Text(icon, fontSize = 17.sp, modifier = Modifier.then(if (sel) Modifier else Modifier))
                    }
                }
            }
            RepeatBackspace(ime)
        }
    }
}

@Composable
private fun StickerGrid(ime: VoiceImeService, modifier: Modifier) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val tick = ime.stickerTick
    val packs = remember(tick) { ime.stickers.packs().filter { it.stickers.isNotEmpty() } }
    val recents = remember(tick) {
        ime.stickers.recents().mapNotNull { key ->
            val (pid, f) = key.split('/', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            packs.firstOrNull { it.id == pid }?.let { p -> p.stickers.firstOrNull { it.file == f }?.let { p to it } }
        }
    }
    var selected by remember(tick) { mutableStateOf(if (recents.isNotEmpty()) "recent" else packs.firstOrNull()?.id) }

    Column(modifier) {
        val items: List<Pair<StickerPack, StickerItem>> = when (selected) {
            "recent" -> recents
            null -> emptyList()
            else -> packs.firstOrNull { it.id == selected }?.let { p -> p.stickers.map { p to it } } ?: emptyList()
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (packs.isEmpty()) {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Nenhuma figurinha ainda", fontFamily = BrandFont, fontWeight = FontWeight(600), fontSize = 17.sp, color = kc.onBoard)
                    Spacer(Modifier.height(4.dp))
                    Text("Crie a partir de fotos e GIFs ou baixe pacotes prontos.", fontSize = 14.sp, color = kc.onBoardHint)
                    Spacer(Modifier.height(12.dp))
                    Box(
                        Modifier.clip(CircleShape).background(c.primary).pressable("Abrir figurinhas", 0.94f, onClick = ime::openStickers).padding(horizontal = 18.dp, vertical = 10.dp),
                    ) { Text("Abrir figurinhas", color = c.onPrimary, fontWeight = FontWeight.SemiBold) }
                }
            } else {
                LazyVerticalGrid(columns = GridCells.Fixed(4), contentPadding = PaddingValues(8.dp), modifier = Modifier.fillMaxSize()) {
                    items(items, key = { "${it.first.id}/${it.second.file}" }) { (p, s) ->
                        val img = rememberStickerThumb(ime.stickers.file(p.id, s.file))
                        Box(
                            Modifier.aspectRatio(1f).padding(4.dp).clip(RoundedCornerShape(Radii.control))
                                .pressable("Enviar figurinha ${s.emojis.firstOrNull().orEmpty()}", 0.86f) { ime.sendSticker(p, s) },
                            contentAlignment = Alignment.Center,
                        ) { if (img != null) Image(img, s.emojis.firstOrNull(), Modifier.fillMaxSize()) }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().height(if (LocalKbDims.current.body < 190.dp) 36.dp else 44.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            BottomKey("ABC", "Voltar às letras") { ime.showKeys() }
            LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(horizontal = 6.dp)) {
                if (recents.isNotEmpty()) item {
                    PackTab(selected == "recent", "Recentes", { selected = "recent" }) { Icon(Icons.Outlined.History, null, tint = kc.label, modifier = Modifier.size(20.dp)) }
                }
                items(packs, key = { it.id }) { p ->
                    PackTab(selected == p.id, p.name, { selected = p.id }) {
                        val tray = rememberStickerThumb(ime.stickers.file(p.id, "tray.png"), 96)
                        if (tray != null) Image(tray, null, Modifier.size(28.dp))
                    }
                }
            }
            RepeatBackspace(ime)
        }
    }
}

@Composable
private fun PackTab(selected: Boolean, label: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(Radii.control))
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .pressable(label, 0.88f, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun BottomKey(label: String, description: String, onClick: () -> Unit) {
    val kc = LocalKeyColors.current
    Box(
        Modifier.height(32.dp).width(50.dp).clip(RoundedCornerShape(Radii.key)).background(kc.special)
            .pressable(description, 0.92f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = kc.label, maxLines = 1, overflow = TextOverflow.Clip) }
}

@Composable
private fun RepeatBackspace(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val scope = rememberCoroutineScope()
    Box(
        Modifier.height(32.dp).width(50.dp).clip(RoundedCornerShape(Radii.key)).background(kc.special)
            .semantics { contentDescription = "Apagar" }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    var pressed = true
                    val job = scope.launch { ime.repeatBackspace { pressed } }
                    waitForUpOrCancellation()
                    pressed = false
                    job.cancel()
                }
            },
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.AutoMirrored.Outlined.Backspace, null, tint = kc.label, modifier = Modifier.size(20.dp)) }
}

/** Barra do topo durante a busca de emoji: o que você digitou + resultados para tocar. */
@Composable
fun EmojiSearchStrip(ime: VoiceImeService, modifier: Modifier = Modifier) {
    val kc = LocalKeyColors.current
    val q = ime.emojiQuery.orEmpty()
    val results = remember(q, ime.emojiData) { ime.emojiData?.search(q, 40).orEmpty() }
    Row(modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).pressable("Fechar busca", 0.86f, onClick = ime::closeEmojiSearch),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = kc.onBoardHint) }
        Row(
            Modifier.weight(1f).height(38.dp).clip(CircleShape).background(kc.key).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (q.isEmpty()) "Buscar emoji" else q, fontSize = 15.sp, color = if (q.isEmpty()) kc.hint else kc.label, maxLines = 1)
            Box(Modifier.padding(start = 1.dp).width(2.dp).height(18.dp).background(MaterialTheme.colorScheme.primary))
            Spacer(Modifier.width(8.dp))
            LazyRow(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                items(results, key = { it.char }) { e ->
                    Box(
                        Modifier.size(38.dp).clip(CircleShape).pressable(e.name, 0.8f) { ime.typeEmoji(e.char) },
                        contentAlignment = Alignment.Center,
                    ) { Text(e.char, fontSize = 24.sp) }
                }
            }
        }
    }
}
