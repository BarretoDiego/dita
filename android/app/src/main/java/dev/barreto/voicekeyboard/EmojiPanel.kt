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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.EmojiEvents
import androidx.compose.material.icons.outlined.EmojiFlags
import androidx.compose.material.icons.outlined.EmojiFoodBeverage
import androidx.compose.material.icons.outlined.EmojiNature
import androidx.compose.material.icons.outlined.EmojiObjects
import androidx.compose.material.icons.outlined.EmojiPeople
import androidx.compose.material.icons.outlined.EmojiSymbols
import androidx.compose.material.icons.outlined.EmojiTransportation
import androidx.compose.material.icons.outlined.Info
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private sealed interface Cell {
    data class Header(val title: String) : Cell
    data class E(val emoji: Emoji?, val char: String) : Cell
}

/** Painel de emojis e figurinhas: mesma altura das teclas, para a troca não pular. As abas ficam na faixa de cima. */
@Composable
fun EmojiPanel(ime: VoiceImeService, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().height(LocalKbDims.current.body)) {
        androidx.compose.animation.Crossfade(ime.emojiTab, Modifier.weight(1f), androidx.compose.animation.core.tween(160), label = "emojiTab") { tab ->
            if (tab == 0) EmojiGrid(ime, Modifier.fillMaxSize()) else StickerGrid(ime, Modifier.fillMaxSize())
        }
    }
}

/** Abas "Emojis | Figurinhas" e a ação da aba (buscar ou criar), na faixa de cima do teclado. */
@Composable
fun EmojiTabs(ime: VoiceImeService, modifier: Modifier = Modifier) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    BoxWithConstraints(modifier.fillMaxHeight().horizontalFadingEdges(scroll, kc.board)) {
        Row(
            Modifier
                .fillMaxHeight()
                .horizontalScroll(scroll)
                .widthIn(min = maxWidth)
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.padding(end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                listOf("Emojis", "Figurinhas").forEachIndexed { i, t ->
                    val sel = ime.emojiTab == i
                    val tabBg by androidx.compose.animation.animateColorAsState(if (sel) c.secondary else Color.Transparent, androidx.compose.animation.core.tween(200), label = "tab")
                    val tabFg by androidx.compose.animation.animateColorAsState(if (sel) c.onSecondary else kc.onBoard, androidx.compose.animation.core.tween(200), label = "tabFg")
                    // Alvo de 44 dp de altura; a pílula visível tem 32.
                    Box(
                        Modifier
                            .height(44.dp)
                            .pressable(t, Motion.PILL, role = Role.Tab) { ime.emojiTab = i }
                            .semantics { selected = sel },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.height(32.dp).clip(CircleShape).background(tabBg).padding(horizontal = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) { Text(t, fontSize = 14.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium, color = tabFg, maxLines = 1, softWrap = false) }
                    }
                }
            }
            val search = ime.emojiTab == 0
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(
                    Modifier.height(44.dp).pressable(
                        if (search) "Buscar emoji" else "Buscar imagens na web",
                        Motion.PILL,
                        onClick = if (search) ime::startEmojiSearch else ime::startImageSearch,
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.height(32.dp).clip(CircleShape).background(kc.key).padding(start = 9.dp, end = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Outlined.Search, null, tint = kc.hint, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Buscar", fontSize = 14.sp, color = kc.hint, maxLines = 1, softWrap = false)
                    }
                }
                if (!search) {
                    Box(
                        Modifier.height(44.dp).pressable("Criar ou baixar figurinhas", Motion.PILL, onClick = ime::openStickers),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            Modifier.height(32.dp).clip(CircleShape).background(kc.key).padding(start = 9.dp, end = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Outlined.Add, null, tint = kc.hint, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Criar", fontSize = 14.sp, color = kc.hint, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

/** Ícones das categorias: todos do mesmo desenho (contorno), na cor do texto; a ativa na cor principal. */
private val groupIcons: List<ImageVector> = listOf(
    Icons.Outlined.EmojiEmotions,
    Icons.Outlined.EmojiPeople,
    Icons.Outlined.EmojiNature,
    Icons.Outlined.EmojiFoodBeverage,
    Icons.Outlined.EmojiTransportation,
    Icons.Outlined.EmojiEvents,
    Icons.Outlined.EmojiObjects,
    Icons.Outlined.EmojiSymbols,
    Icons.Outlined.EmojiFlags,
)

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
                                    pressedScale = Motion.ICON,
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
                    // Cantos concêntricos: célula (control) + margem 6.
                    Row(Modifier.clip(RoundedCornerShape(Radii.control + 6.dp)).background(kc.key).padding(6.dp)) {
                        (listOf(e.char) + e.tones).forEach { t ->
                            Box(
                                Modifier.size(48.dp).clip(RoundedCornerShape(Radii.control)).pressable(t, Motion.ICON) { ime.typeEmoji(t); tonesFor = null },
                                contentAlignment = Alignment.Center,
                            ) { Text(t, fontSize = 28.sp) }
                        }
                    }
                }
            }
        }
        // Categorias + ABC + apagar
        FooterDivider()
        Row(Modifier.fillMaxWidth().height(footerHeight()).padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            BottomKey("ABC", "Voltar às letras") { ime.showKeys() }
            val catScroll = rememberScrollState()
            Row(
                Modifier.weight(1f).fillMaxHeight().horizontalFadingEdges(catScroll, kc.board).horizontalScroll(catScroll),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val icons: List<ImageVector> = (if (hasRecents) listOf(Icons.Outlined.History) else emptyList()) + groupIcons
                icons.forEachIndexed { i, icon ->
                    val sel = i == currentHeader
                    val catBg by androidx.compose.animation.animateColorAsState(if (sel) c.primary.copy(alpha = 0.16f) else Color.Transparent, androidx.compose.animation.core.tween(200), label = "cat")
                    val catFg by androidx.compose.animation.animateColorAsState(if (sel) ensureContrast(c.primary, kc.board, 3f, kc.onBoard) else kc.onBoardHint, androidx.compose.animation.core.tween(200), label = "catFg")
                    val name = if (hasRecents && i == 0) "Recentes" else EmojiData.GROUPS[i - if (hasRecents) 1 else 0]
                    // Alvo de 44×44 (também deitado); o círculo visível tem 32.
                    Box(
                        Modifier.width(44.dp).fillMaxHeight()
                            .pressable(name, Motion.ICON, role = Role.Tab) { headerIndex.getOrNull(i)?.let { scope.launch { state.scrollToItem(it) } } }
                            .semantics { contentDescription = name; selected = sel },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(32.dp).clip(CircleShape).background(catBg), contentAlignment = Alignment.Center) {
                            Icon(icon, null, tint = catFg, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
            RepeatBackspace(ime)
        }
    }
}

@Composable
private fun footerHeight() = 44.dp

@Composable
private fun FooterDivider() {
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(1.dp).background(LocalKeyColors.current.onBoardHint.copy(alpha = 0.18f)))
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
    // Avisa antes do toque: este campo não recebe imagem (o envio só ia falhar).
    val accepts = remember(tick, ime.currentInputEditorInfo) { StickerSender.accepts(ime.currentInputEditorInfo) }

    Column(modifier) {
        if (!accepts && packs.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).clip(RoundedCornerShape(Radii.control))
                    .background(kc.key.copy(alpha = 0.7f)).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Info, null, tint = kc.hint, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("Este campo não aceita figurinhas. Use em conversas que aceitam imagens.", fontSize = 13.sp, color = kc.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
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
                    Text("Crie a partir de fotos e GIFs ou baixe pacotes prontos.", fontSize = 14.sp, color = kc.onBoardHint, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier.clip(CircleShape).background(c.primary).pressable("Buscar imagens na web", 0.94f, onClick = ime::startImageSearch).padding(horizontal = 16.dp, vertical = 10.dp),
                        ) { Text("Buscar imagens", color = c.onPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
                        Box(
                            Modifier.clip(CircleShape).background(kc.key).pressable("Abrir figurinhas", 0.94f, onClick = ime::openStickers).padding(horizontal = 16.dp, vertical = 10.dp),
                        ) { Text("Criar / baixar", color = kc.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
                    }
                }
            } else {
                LazyVerticalGrid(columns = GridCells.Fixed(4), contentPadding = PaddingValues(8.dp), modifier = Modifier.fillMaxSize()) {
                    items(items, key = { "${it.first.id}/${it.second.file}" }) { (p, s) ->
                        val img = rememberStickerThumb(ime.stickers.file(p.id, s.file))
                        Box(
                            Modifier.aspectRatio(1f).padding(4.dp).clip(RoundedCornerShape(Radii.control))
                                // Campo que não aceita imagem: desligada também para o TalkBack (o aviso acima explica).
                                .pressable("Enviar figurinha ${s.emojis.firstOrNull().orEmpty()}", Motion.ICON, enabled = accepts) { ime.sendSticker(p, s) },
                            contentAlignment = Alignment.Center,
                        ) { if (img != null) Image(img, s.emojis.firstOrNull(), Modifier.fillMaxSize().alpha(if (accepts) 1f else 0.45f)) }
                    }
                }
            }
        }
        FooterDivider()
        Row(Modifier.fillMaxWidth().height(footerHeight()).padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            BottomKey("ABC", "Voltar às letras") { ime.showKeys() }
            LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(horizontal = 6.dp)) {
                if (recents.isNotEmpty()) item {
                    PackTab(selected == "recent", "Recentes", { selected = "recent" }) { Icon(Icons.Outlined.History, null, tint = if (selected == "recent") ensureContrast(c.primary, kc.board, 3f, kc.onBoard) else kc.onBoardHint, modifier = Modifier.size(20.dp)) }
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
    val bg by androidx.compose.animation.animateColorAsState(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent, androidx.compose.animation.core.tween(200), label = "pack")
    Box(
        Modifier.size(44.dp).pressable(label, Motion.ICON, role = Role.Tab, onClick = onClick).semantics { contentDescription = label; this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(Radii.control)).background(bg), contentAlignment = Alignment.Center) { content() }
    }
}

/** Tecla especial do rodapé: alvo de 52×44, visual de 48×32 igual às especiais do teclado. */
@Composable
private fun BottomKey(label: String, description: String, onClick: () -> Unit) {
    val kc = LocalKeyColors.current
    Box(
        Modifier.width(52.dp).fillMaxHeight().pressable(description, Motion.PILL, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.height(32.dp).width(48.dp).clip(RoundedCornerShape(Radii.key)).background(kc.special),
            contentAlignment = Alignment.Center,
        ) { Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium, fontFamily = LocalKeyFont.current, color = kc.specialLabel, maxLines = 1, overflow = TextOverflow.Clip) }
    }
}

@Composable
private fun RepeatBackspace(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val scope = rememberCoroutineScope()
    var held by remember { mutableStateOf(false) }
    val scale by androidx.compose.animation.core.animateFloatAsState(if (held) Motion.ICON else 1f, Motion.press, label = "delScale")
    val bg by androidx.compose.animation.animateColorAsState(
        if (held) androidx.compose.ui.graphics.lerp(kc.special, kc.specialLabel, 0.12f) else kc.special,
        androidx.compose.animation.core.tween(if (held) 30 else 180), label = "delBg",
    )
    Box(
        Modifier.width(52.dp).fillMaxHeight()
            .semantics {
                contentDescription = "Apagar"
                role = Role.Button
                onClick { ime.backspace(); true }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    held = true
                    var pressed = true
                    val job = scope.launch { ime.repeatBackspace { pressed } }
                    waitForUpOrCancellation()
                    pressed = false
                    held = false
                    job.cancel()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.height(32.dp).width(48.dp).graphicsLayer { scaleX = scale; scaleY = scale }.clip(RoundedCornerShape(Radii.key)).background(bg),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Outlined.Backspace, null, tint = kc.specialLabel, modifier = Modifier.size(20.dp)) }
    }
}

/** Barra do topo durante a busca de emoji: o que você digitou + resultados para tocar. */
@Composable
fun EmojiSearchStrip(ime: VoiceImeService, modifier: Modifier = Modifier) {
    val kc = LocalKeyColors.current
    val q = ime.emojiQuery.orEmpty()
    val results = remember(q, ime.emojiData) { ime.emojiData?.search(q, 40).orEmpty() }
    Row(modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).pressable("Fechar busca", Motion.ICON, onClick = ime::closeEmojiSearch),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = kc.onBoardHint) }
        // A pílula visível tem 38 dp; os resultados e o limpar ocupam a altura inteira da faixa (alvo de 44).
        Row(
            Modifier.weight(1f).fillMaxHeight().drawBehind {
                val h = 38.dp.toPx().coerceAtMost(size.height)
                drawRoundRect(kc.key, androidx.compose.ui.geometry.Offset(0f, (size.height - h) / 2), androidx.compose.ui.geometry.Size(size.width, h), androidx.compose.ui.geometry.CornerRadius(h / 2))
            }.padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (q.isEmpty()) "Buscar emoji" else q, fontSize = 15.sp, fontFamily = LocalKeyFont.current,
                color = if (q.isEmpty()) kc.hint else kc.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 120.dp),
            )
            Box(Modifier.padding(start = 1.dp).width(2.dp).height(18.dp).background(MaterialTheme.colorScheme.primary))
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                if (q.isNotBlank() && results.isEmpty()) {
                    Text("Nenhum emoji encontrado", fontSize = 13.sp, color = kc.hint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    LazyRow(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                        items(results, key = { it.char }) { e ->
                            Box(
                                Modifier.width(44.dp).fillMaxHeight().clip(CircleShape).pressable(e.name, Motion.ICON) { ime.typeEmoji(e.char) },
                                contentAlignment = Alignment.Center,
                            ) { Text(e.char, fontSize = 24.sp) }
                        }
                    }
                }
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = q.isNotEmpty(),
                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(120)) + androidx.compose.animation.scaleIn(Motion.settle, initialScale = 0.6f),
                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(100)),
            ) {
                // Limpa tudo de uma vez (cada apagar da busca tira um caractere).
                Box(
                    Modifier.width(44.dp).fillMaxHeight().clip(CircleShape).pressable("Limpar busca", Motion.ICON) { repeat(q.length) { ime.backspace() } },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Close, null, tint = kc.hint, modifier = Modifier.size(18.dp)) }
            }
        }
    }
}
