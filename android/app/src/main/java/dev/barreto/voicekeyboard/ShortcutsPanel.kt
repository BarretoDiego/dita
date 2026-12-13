package dev.barreto.voicekeyboard

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.ScreenShare
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.ContentPasteGo
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.FirstPage
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.HighlightAlt
import androidx.compose.material.icons.outlined.Interests
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LastPage
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.OpenWith
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Um ícone por atalho, no mesmo traço (Outlined) do resto do teclado. */
fun shortcutIcon(id: ShortcutId): ImageVector = when (id) {
    ShortcutId.PASTE -> Icons.Outlined.ContentPasteGo
    ShortcutId.CLIPBOARD -> Icons.Outlined.ContentPaste
    ShortcutId.SEND_TO_COMPUTER -> Icons.AutoMirrored.Outlined.ScreenShare
    ShortcutId.REWRITE -> Icons.Outlined.AutoFixHigh
    ShortcutId.SEARCH -> Icons.Outlined.TravelExplore
    ShortcutId.COPY -> Icons.Outlined.ContentCopy
    ShortcutId.CUT -> Icons.Outlined.ContentCut
    ShortcutId.SELECT_ALL -> Icons.Outlined.SelectAll
    ShortcutId.UNDO -> Icons.AutoMirrored.Outlined.Undo
    ShortcutId.REDO -> Icons.AutoMirrored.Outlined.Redo
    ShortcutId.CURSOR -> Icons.Outlined.OpenWith
    ShortcutId.CAMERA -> Icons.Outlined.PhotoCamera
    ShortcutId.GALLERY -> Icons.Outlined.PhotoLibrary
    ShortcutId.SCAN_TEXT -> Icons.Outlined.DocumentScanner
    ShortcutId.SCAN_QR -> Icons.Outlined.QrCodeScanner
    ShortcutId.DICTATION -> Icons.Outlined.Mic
    ShortcutId.EMOJI -> Icons.Outlined.EmojiEmotions
    ShortcutId.STICKERS -> Icons.Outlined.Interests
    ShortcutId.BITWARDEN -> Icons.Outlined.Key
    ShortcutId.SWITCH_KEYBOARD -> Icons.Outlined.Language
    ShortcutId.SETTINGS -> Icons.Outlined.Settings
}

// ---------------- Faixa de cima ----------------

/** Botão da faixa: abre os atalhos; com um painel aberto, vira "voltar às teclas". */
@Composable
fun ShortcutsButton(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val open = ime.panel != KbPanel.NONE
    val label = if (open) "Fechar atalhos" else "Atalhos"
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .pressable(label, Motion.ICON, onClick = ime::togglePanel)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            open,
            transitionSpec = { (scaleIn(Motion.settle, initialScale = 0.6f) + fadeIn(Motion.quick(120))) togetherWith (scaleOut(Motion.quick(100), targetScale = 0.6f) + fadeOut(Motion.quick(90))) },
            label = "shortcutsBtn",
        ) { o ->
            Icon(if (o) Icons.Outlined.Keyboard else Icons.Outlined.GridView, null, tint = kc.onBoardHint, modifier = Modifier.size(22.dp))
        }
    }
}

/**
 * Faixa sem palavras sugeridas: o chip "Colar" com o que acabou de ser copiado (2 minutos) e os
 * atalhos fixados. Num campo de senha, nada de prévia do que foi copiado.
 */
@Composable
fun IdleStrip(ime: VoiceImeService, modifier: Modifier) {
    val kc = LocalKeyColors.current
    val ctx = ime.shortcutContext
    val clip = ime.recentClip?.takeIf { !ctx.secret }
    // Com o chip de colar na faixa, o ícone "Colar" fixado seria repetido: o chip faz o mesmo.
    val pinned = Shortcuts.strip(ime.settings.shortcuts, ctx).let { all ->
        if (clip != null) all.filter { it != ShortcutId.PASTE } else all
    }
    BoxWithConstraints(modifier.fillMaxHeight()) {
        if (clip == null) {
            val scroll = rememberScrollState()
            Row(
                Modifier
                    .fillMaxSize()
                    .horizontalFadingEdges(scroll, kc.board)
                    .horizontalScroll(scroll)
                    .widthIn(min = maxWidth),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                pinned.forEach { id ->
                    androidx.compose.runtime.key(id) { PinnedIcon(ime, id) }
                }
            }
        } else {
            val chipMax = if (pinned.isEmpty()) maxWidth else (maxWidth * 0.62f).coerceAtLeast(112.dp).coerceAtMost(maxWidth)
            val scroll = rememberScrollState()
            Row(
                Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PasteChip(clip, Modifier.widthIn(max = chipMax)) { ime.pasteClip(clip) }
                if (pinned.isNotEmpty()) {
                    Row(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(start = 4.dp)
                            .horizontalFadingEdges(scroll, kc.board)
                            .horizontalScroll(scroll),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.End,
                    ) {
                        pinned.forEach { id ->
                            androidx.compose.runtime.key(id) { PinnedIcon(ime, id) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PasteChip(clip: Clip, modifier: Modifier, onClick: () -> Unit) {
    val kc = LocalKeyColors.current
    val chipH = LocalKbDims.current.strip - 12.dp
    var shown by remember(clip.id, clip.at) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(clip.id, clip.at) { shown = true }
    AnimatedVisibility(
        visible = shown,
        modifier = modifier,
        enter = fadeIn(Motion.quick(160)) + slideInHorizontally(Motion.nav) { -it / 5 },
    ) {
        Row(
            Modifier
                .padding(start = 4.dp)
                .height(chipH)
                .clip(RoundedCornerShape(Radii.key))
                .background(kc.key)
                .pressable("Colar", Motion.PILL, onClick = onClick)
                .semantics { contentDescription = (clip.from?.let { "Colar, do $it: " } ?: "Colar: ") + clip.preview.take(80) }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Veio do computador: o ícone do computador no lugar da prancheta (o texto continua o mesmo).
            Icon(if (clip.fromComputer) Icons.Outlined.Computer else Icons.Outlined.ContentPasteGo, null, tint = kc.label, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                clip.preview, fontSize = 14.sp, fontFamily = LocalKeyFont.current, color = kc.label,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PinnedIcon(ime: VoiceImeService, id: ShortcutId) {
    val kc = LocalKeyColors.current
    // Apagado (câmera num app sem imagem, enviar sem computador ou sem nada copiado): tocar explica.
    val dimReason = ime.shortcutDimReason(id)
    val dim = dimReason != null
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .pressable(id.title, Motion.ICON) { ime.runShortcut(id) }
            .semantics {
                contentDescription = id.title
                if (dimReason != null) stateDescription = dimReason
            },
        contentAlignment = Alignment.Center,
    ) { Icon(shortcutIcon(id), null, tint = kc.onBoardHint, modifier = Modifier.size(22.dp).alpha(if (dim) 0.5f else 1f)) }
}

/** Meio da faixa com um painel aberto: o título (e voltar aos atalhos nos subpainéis) e a ação do painel. */
@Composable
fun PanelTitle(ime: VoiceImeService, moving: ShortcutId?, modifier: Modifier) {
    val kc = LocalKeyColors.current
    val panel = ime.panel
    Row(modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
        if (panel == KbPanel.CLIPBOARD || panel == KbPanel.CURSOR || panel == KbPanel.REWRITE) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).pressable("Voltar aos atalhos", Motion.ICON) { ime.runPanel(KbPanel.SHORTCUTS) }
                    .semantics { contentDescription = "Voltar aos atalhos" },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, tint = kc.onBoardHint, modifier = Modifier.size(20.dp)) }
        } else {
            Spacer(Modifier.width(8.dp))
        }
        Text(
            when (panel) {
                KbPanel.REWRITE -> "Reescrever"
                KbPanel.CLIPBOARD -> "Copiados"
                KbPanel.CURSOR -> "Cursor e seleção"
                KbPanel.ORDER -> if (moving == null) "Escolha o atalho" else "Escolha a posição"
                else -> "Atalhos"
            },
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold, fontFamily = LocalKeyFont.current, color = kc.onBoard,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (panel == KbPanel.SHORTCUTS && Shortcuts.panel(ime.settings.shortcuts, ime.shortcutContext).size > 1) {
            StripPill("Organizar", "Organizar atalhos") { ime.runPanel(KbPanel.ORDER) }
        }
        if (panel == KbPanel.ORDER) {
            StripPill("Pronto", "Concluir organização") { ime.runPanel(KbPanel.SHORTCUTS) }
        }
        if (panel == KbPanel.CLIPBOARD && ime.clips.any { !it.pinned }) {
            StripPill("Limpar", "Apagar os não fixados", onClick = ime::clearClips)
        }
    }
}

@Composable
private fun StripPill(text: String, label: String, onClick: () -> Unit) {
    val kc = LocalKeyColors.current
    Box(Modifier.height(44.dp).pressable(label, Motion.PILL, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.height(32.dp).clip(CircleShape).background(kc.key).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
            Text(text, fontSize = 14.sp, color = kc.label, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

// ---------------- Painéis (mesma altura das teclas) ----------------

@Composable
fun ShortcutsGrid(ime: VoiceImeService, organizing: Boolean, moving: ShortcutId?, select: (ShortcutId?) -> Unit) {
    val dims = LocalKbDims.current
    val list = Shortcuts.panel(ime.settings.shortcuts, ime.shortcutContext)
    val pad = 8.dp
    val gap = 8.dp
    val rows = if (dims.body < 190.dp) 2 else 3
    val tileH = ((dims.body - pad * 2 - gap * (rows - 1)) / rows).coerceIn(52.dp, 76.dp)
    if (list.isEmpty()) {
        EmptyPanel(Icons.Outlined.GridView, "Nenhum atalho ligado", "Escolha os seus em Configurações > Atalhos.")
        return
    }
    val grid = rememberLazyGridState()
    var over by remember { mutableStateOf<ShortcutId?>(null) }
    val reorder = if (!organizing) Modifier else Modifier.pointerInput(grid, list) {
        fun tileAt(point: Offset): ShortcutId? {
            val item = grid.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                val x = point.x - item.offset.x
                val y = point.y - item.offset.y
                x >= 0 && x < item.size.width && y >= 0 && y < item.size.height
            }
            return item?.key?.let { ShortcutId.fromWire(it as String) }
        }
        var source: ShortcutId? = null
        detectDragGesturesAfterLongPress(
            onDragStart = { point ->
                source = tileAt(point)
                select(source)
                over = source
                if (source != null) ime.feel(Haptic.LONG)
            },
            onDrag = { change, _ ->
                change.consume()
                over = tileAt(change.position)
            },
            onDragEnd = {
                val from = source
                val to = over
                if (from != null && to != null && from != to) {
                    ime.moveShortcut(from, to)
                    select(null)
                }
                over = null
            },
            onDragCancel = { select(null); over = null },
        )
    }
    LazyVerticalGrid(
        state = grid,
        columns = GridCells.Adaptive(minSize = 80.dp),
        modifier = Modifier.fillMaxWidth().height(dims.body).padding(pad).then(reorder),
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        items(list, key = { it.wire }) { id ->
            ShortcutTile(id, tileH, if (organizing) null else ime.shortcutDimReason(id),
                highlighted = organizing && (moving == id || over == id),
                action = when {
                    !organizing -> id.title
                    moving == null -> "Selecionar para mover"
                    moving == id -> "Cancelar seleção"
                    else -> "Mover ${moving.label} para esta posição"
                },
            ) {
                when {
                    !organizing -> ime.runShortcut(id)
                    moving == null -> select(id)
                    else -> { ime.moveShortcut(moving, id); select(null) }
                }
            }
        }
    }
}

@Composable
private fun ShortcutTile(id: ShortcutId, height: Dp, dimReason: String?, highlighted: Boolean, action: String, onClick: () -> Unit) {
    val kc = LocalKeyColors.current
    val dim = dimReason != null
    Column(
        Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(Radii.tile))
            .material(LocalAppearance.current.finish, kc.key, LocalDark.current, isKey = true, radius = Radii.tile)
            .then(if (highlighted) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(Radii.tile)) else Modifier)
            .pressable(action, Motion.PILL, onClick = onClick)
            .semantics {
                contentDescription = id.title
                if (highlighted) selected = true
                if (dimReason != null) stateDescription = dimReason
            }
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val a = if (dim) 0.45f else 1f
        Icon(shortcutIcon(id), null, tint = kc.label, modifier = Modifier.size(24.dp).alpha(a))
        Spacer(Modifier.height(4.dp))
        Text(
            id.label, fontSize = 12.sp, lineHeight = 14.sp, color = kc.label, textAlign = TextAlign.Center,
            fontFamily = LocalKeyFont.current, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.alpha(a),
        )
    }
}

@Composable
private fun EmptyPanel(icon: ImageVector, title: String, detail: String) {
    val kc = LocalKeyColors.current
    Column(
        Modifier.fillMaxWidth().height(LocalKbDims.current.body).padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = kc.onBoardHint, modifier = Modifier.size(28.dp))
        Spacer(Modifier.height(8.dp))
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = kc.onBoard, textAlign = TextAlign.Center)
        Text(detail, fontSize = 13.sp, color = kc.onBoardHint, textAlign = TextAlign.Center, lineHeight = 18.sp)
    }
}

/** O que foi copiado na última hora (e os fixados). Tocar insere; o alfinete fixa; a seta envia ao computador; segurar apaga. */
@Composable
fun ClipboardPanel(ime: VoiceImeService) {
    val dims = LocalKbDims.current
    val clips = ime.clips
    if (clips.isEmpty()) {
        EmptyPanel(Icons.Outlined.ContentPaste, "Nada copiado na última hora", "O que você copiar aparece aqui por 1 hora. Fixe o que quiser guardar.")
        return
    }
    val cardH = if (dims.body < 190.dp) 56.dp else 68.dp
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 150.dp),
        modifier = Modifier.fillMaxWidth().height(dims.body),
        contentPadding = PaddingValues(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(clips, key = { it.id }) { c -> ClipCard(ime, c, cardH) }
    }
}

@Composable
private fun ClipCard(ime: VoiceImeService, clip: Clip, height: Dp) {
    val kc = LocalKeyColors.current
    // Só o que foi copiado aqui, com um computador pareado (sensível nunca entra no histórico).
    val canSend = !clip.fromComputer && ime.settings.clipConnection()?.isConfigured == true
    val view = androidx.compose.ui.platform.LocalView.current
    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(Radii.tile))
            .material(LocalAppearance.current.finish, kc.key, LocalDark.current, isKey = true, radius = Radii.tile)
            .pressable("Inserir", Motion.PILL, onLongClick = { ime.removeClip(clip); view.haptic(Haptic.LONG) }) { ime.pasteClip(clip) }
            .semantics {
                contentDescription = (clip.from?.let { "Do $it: " } ?: "") + clip.preview.take(200)
                if (clip.pinned) stateDescription = "Fixado"
                customActions = listOfNotNull(
                    CustomAccessibilityAction(if (clip.pinned) "Soltar" else "Fixar") { ime.pinClip(clip, !clip.pinned); true },
                    // O que veio do computador não volta para ele.
                    if (canSend) CustomAccessibilityAction("Enviar ao computador") { ime.sendClip(clip); true } else null,
                    CustomAccessibilityAction("Apagar") { ime.removeClip(clip); true },
                )
            },
    ) {
        Column(Modifier.padding(start = 12.dp, top = 8.dp, end = 36.dp, bottom = 6.dp)) {
            Text(
                clip.preview, fontSize = 13.sp, lineHeight = 17.sp, color = kc.label, fontFamily = LocalKeyFont.current,
                maxLines = (if (height < 60.dp) 2 else 3) - (if (clip.fromComputer) 1 else 0), overflow = TextOverflow.Ellipsis,
            )
            clip.from?.let { from ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Computer, null, tint = kc.hint, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("do $from", fontSize = 11.sp, lineHeight = 13.sp, color = kc.hint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // Coluna do canto: alfinete em cima e enviar embaixo (o resto do cartão é o toque de inserir).
        Column(Modifier.align(Alignment.TopEnd).width(36.dp).fillMaxHeight()) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .pressable(if (clip.pinned) "Soltar" else "Fixar", Motion.ICON) { ime.pinClip(clip, !clip.pinned) }
                    .semantics { contentDescription = if (clip.pinned) "Soltar" else "Fixar" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (clip.pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin, null,
                    tint = if (clip.pinned) ensureContrast(MaterialTheme.colorScheme.primary, kc.key, 3f, kc.label) else kc.hint,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (canSend) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .pressable("Enviar ao computador", Motion.ICON) { ime.sendClip(clip) }
                        .semantics { contentDescription = "Enviar ao computador" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Outlined.ScreenShare, null, tint = kc.hint, modifier = Modifier.size(16.dp))
                }
            } else {
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Setas, início/fim, seleção e copiar/recortar/colar, como um teclado físico. */
@Composable
fun CursorPanel(ime: VoiceImeService) {
    val dims = LocalKbDims.current
    val secret = ime.field.isSecret
    val gap = 6.dp
    Row(
        Modifier.fillMaxWidth().height(dims.body).padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        Column(Modifier.weight(3f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                EditKey(Icons.Outlined.FirstPage, "Início da linha", repeatCode = null) { ime.cursorKey(android.view.KeyEvent.KEYCODE_MOVE_HOME) }
                EditKey(Icons.Outlined.KeyboardArrowUp, "Para cima", repeatCode = android.view.KeyEvent.KEYCODE_DPAD_UP, ime = ime)
                EditKey(Icons.Outlined.LastPage, "Fim da linha", repeatCode = null) { ime.cursorKey(android.view.KeyEvent.KEYCODE_MOVE_END) }
            }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                EditKey(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Para a esquerda", repeatCode = android.view.KeyEvent.KEYCODE_DPAD_LEFT, ime = ime)
                SelectKey(ime.selecting, onClick = ime::toggleSelecting)
                EditKey(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Para a direita", repeatCode = android.view.KeyEvent.KEYCODE_DPAD_RIGHT, ime = ime)
            }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                EditKey(Icons.Outlined.SelectAll, "Selecionar tudo", repeatCode = null) { ime.runShortcut(ShortcutId.SELECT_ALL) }
                EditKey(Icons.Outlined.KeyboardArrowDown, "Para baixo", repeatCode = android.view.KeyEvent.KEYCODE_DPAD_DOWN, ime = ime)
                EditKey(Icons.AutoMirrored.Outlined.Backspace, "Apagar", repeatCode = android.view.KeyEvent.KEYCODE_DEL, ime = ime, backspace = true)
            }
        }
        Column(Modifier.weight(1.4f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
            WideKey(Icons.Outlined.ContentCopy, "Copiar", enabled = !secret && ime.hasSelection) { ime.runShortcut(ShortcutId.COPY) }
            WideKey(Icons.Outlined.ContentCut, "Recortar", enabled = !secret && ime.hasSelection) { ime.runShortcut(ShortcutId.CUT) }
            WideKey(Icons.Outlined.ContentPasteGo, "Colar", enabled = true) { ime.runShortcut(ShortcutId.PASTE) }
        }
    }
}

/** Tecla do painel do cursor; com [repeatCode], repete enquanto segura (setas e apagar). */
@Composable
private fun RowScope.EditKey(
    icon: ImageVector, label: String, repeatCode: Int?, ime: VoiceImeService? = null, backspace: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val kc = LocalKeyColors.current
    val scope = rememberCoroutineScope()
    var held by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (held) Motion.ICON else 1f, Motion.press, label = "editKey")
    val base = Modifier
        .weight(1f)
        .fillMaxHeight()
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(RoundedCornerShape(Radii.tile))
        .material(LocalAppearance.current.finish, if (held) kc.keyPressed else kc.key, LocalDark.current, isKey = true, radius = Radii.tile)
    val interaction = if (repeatCode != null && ime != null) {
        base
            .semantics {
                contentDescription = label
                role = Role.Button
                onClick { if (backspace) ime.backspace() else ime.cursorKey(repeatCode); true }
            }
            .pointerInput(repeatCode) {
                awaitEachGesture {
                    awaitFirstDown()
                    held = true
                    var pressed = true
                    val job = scope.launch {
                        if (backspace) ime.repeatBackspace { pressed } else ime.repeatCursor(repeatCode) { pressed }
                    }
                    waitForUpOrCancellation()
                    pressed = false
                    held = false
                    job.cancel()
                }
            }
    } else {
        base.pressable(label, Motion.ICON) { onClick?.invoke() }.semantics { contentDescription = label }
    }
    Box(interaction, contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = kc.label, modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun RowScope.SelectKey(on: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val kc = LocalKeyColors.current
    val bg by animateColorAsState(if (on) c.secondary else kc.key, androidx.compose.animation.core.tween(160), label = "selBg")
    val fg by animateColorAsState(if (on) c.onSecondary else kc.label, androidx.compose.animation.core.tween(160), label = "selFg")
    Column(
        Modifier
            .weight(1f)
            .fillMaxHeight()
            .clip(RoundedCornerShape(Radii.tile))
            .then(if (on) Modifier.background(bg) else Modifier.material(LocalAppearance.current.finish, kc.key, LocalDark.current, isKey = true, radius = Radii.tile))
            .pressable("Selecionar com as setas", Motion.PILL, role = Role.Switch, onClick = onClick)
            .semantics {
                contentDescription = "Selecionar com as setas"
                selected = on
                stateDescription = if (on) "Ligado" else "Desligado"
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Outlined.HighlightAlt, null, tint = fg, modifier = Modifier.size(22.dp))
        Text("Selecionar", fontSize = 11.sp, color = fg, maxLines = 1, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.WideKey(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    val kc = LocalKeyColors.current
    val a by animateFloatAsState(if (enabled) 1f else 0.38f, Motion.quick(160), label = "wideKey")
    Row(
        Modifier
            .weight(1f)
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radii.tile))
            .material(LocalAppearance.current.finish, kc.key, LocalDark.current, isKey = true, radius = Radii.tile)
            .then(
                if (enabled) Modifier.pressable(label, Motion.PILL, onClick = onClick)
                else Modifier.semantics { disabled(); role = Role.Button },
            )
            .semantics { contentDescription = label }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = kc.label, modifier = Modifier.size(20.dp).alpha(a))
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 14.sp, color = kc.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.alpha(a))
    }
}
