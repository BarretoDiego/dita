package dev.barreto.voicekeyboard

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

internal fun shortcutsSummary(s: AppSettings): String {
    val on = s.shortcuts.enabledIds.size
    val bar = s.shortcuts.pinnedIds.size
    if (on == 0) return "Nenhum ligado"
    return "$on ligados, ${if (bar == 0) "nenhum" else bar.toString()} na barra"
}

/**
 * Configurações > Atalhos: a prévia da faixa, os ligados (arrastar para reordenar, alfinete para fixar
 * na barra) e os desligados. TalkBack: cada linha tem "Mover para cima/baixo" e "Fixar/Tirar da barra".
 */
@Composable
internal fun ShortcutsPane(s: AppSettings, onChange: (AppSettings) -> Unit, onBack: () -> Unit) {
    val p = s.shortcuts
    val set = { np: ShortcutPrefs -> onChange(s.copy(shortcuts = np)) }
    val ctx = LocalContext.current
    val bitwarden = remember { Bitwarden.installedPackage(ctx) != null }
    PaneScaffold("Atalhos", onBack, pinned = { StripPreview(s, Modifier.padding(horizontal = Gap.gutter)) }) {
        Footnote(
            "Toque em ${"▦"} no teclado para abrir todos. Os fixados aparecem na barra quando não há palavras sugeridas (até ${Shortcuts.MAX_PINNED}).",
        )
        val enabled = p.enabledIds
        val full = !Shortcuts.canPin(p)
        Group("Ligados", top = Gap.label) {
            if (enabled.isEmpty()) {
                Text(
                    "Nenhum atalho ligado. Ligue abaixo os que quiser usar.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(Gap.gutter),
                )
            } else {
                ReorderableList(
                    items = enabled,
                    onMove = { from, to -> set(Shortcuts.move(p, from, to)) },
                ) { id, index, dragging, handle ->
                    ShortcutRow(
                        id = id,
                        on = true,
                        pinned = p.isPinned(id),
                        canPin = !full || p.isPinned(id),
                        dragging = dragging,
                        handle = handle,
                        note = if (id == ShortcutId.BITWARDEN && !bitwarden) "Aparece quando o Bitwarden estiver instalado" else null,
                        onToggle = { set(Shortcuts.setEnabled(p, id, it)) },
                        onPin = { set(Shortcuts.setPinned(p, id, it)) },
                        actions = buildList {
                            if (index > 0) add(CustomAccessibilityAction("Mover para cima") { set(Shortcuts.move(p, index, index - 1)); true })
                            if (index < enabled.lastIndex) add(CustomAccessibilityAction("Mover para baixo") { set(Shortcuts.move(p, index, index + 1)); true })
                        },
                        divider = index > 0,
                    )
                }
            }
        }
        if (full) Footnote("Barra cheia: tire um da barra para fixar outro.")
        val off = ShortcutId.entries.filter { !p.isEnabled(it) }
        if (off.isNotEmpty()) {
            Group("Desligados", top = Gap.section) {
                off.forEachIndexed { i, id ->
                    key(id) {
                        ShortcutRow(
                            id = id, on = false, pinned = false, canPin = !full, dragging = false, handle = null,
                            note = null,
                            onToggle = { set(Shortcuts.setEnabled(p, id, it)) },
                            onPin = { set(Shortcuts.setPinned(p, id, it)) },
                            actions = emptyList(),
                            divider = i > 0,
                        )
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = Gap.gutter, vertical = Gap.label), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { set(Shortcuts.resetToDefault(p)) }, enabled = !Shortcuts.isDefault(p), colors = readableTextButton()) { Text("Voltar ao padrão") }
        }
        Footnote("Câmera, galeria e leitores não aparecem em campos de senha. O que você copia fica só neste celular, por 1 hora.")
    }
}

/**
 * Lista que reordena arrastando a alça. Linhas de alturas diferentes: troca de lugar quando o centro
 * da linha arrastada passa do meio da vizinha.
 */
@Composable
private fun ReorderableList(
    items: List<ShortcutId>,
    onMove: (Int, Int) -> Unit,
    row: @Composable (id: ShortcutId, index: Int, dragging: Boolean, handle: Modifier) -> Unit,
) {
    val heights = remember { mutableStateMapOf<ShortcutId, Int>() }
    var dragged by remember { androidx.compose.runtime.mutableStateOf<ShortcutId?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    val current by rememberUpdatedState(items)
    val move by rememberUpdatedState(onMove)
    val view = LocalView.current
    Column {
        items.forEachIndexed { index, id ->
            key(id) {
                val isDragged = dragged == id
                val handle = Modifier.pointerInput(id) {
                    detectDragGestures(
                        onDragStart = { dragged = id; offset = 0f; view.haptic(Haptic.GESTURE_START) },
                        onDragEnd = { dragged = null; offset = 0f; view.haptic(Haptic.GESTURE_END) },
                        onDragCancel = { dragged = null; offset = 0f },
                    ) { change, amount ->
                        change.consume()
                        offset += amount.y
                        val list = current
                        val i = list.indexOf(id)
                        if (i < 0) return@detectDragGestures
                        val h = heights[id] ?: 0
                        if (offset > 0 && i < list.lastIndex) {
                            val next = heights[list[i + 1]] ?: h
                            if (offset > next / 2f) { offset -= next; move(i, i + 1); view.haptic(Haptic.TICK) }
                        } else if (offset < 0 && i > 0) {
                            val prev = heights[list[i - 1]] ?: h
                            if (-offset > prev / 2f) { offset += prev; move(i, i - 1); view.haptic(Haptic.TICK) }
                        }
                    }
                }
                Box(
                    Modifier
                        .onSizeChanged { heights[id] = it.height }
                        .zIndex(if (isDragged) 1f else 0f)
                        .graphicsLayer { translationY = if (isDragged) offset else 0f },
                ) { row(id, index, isDragged, handle) }
            }
        }
    }
}

// [handle] é a alça de arrastar (gesto da lista), não o modificador da linha.
@android.annotation.SuppressLint("ModifierParameter")
@Composable
private fun ShortcutRow(
    id: ShortcutId,
    on: Boolean,
    pinned: Boolean,
    canPin: Boolean,
    dragging: Boolean,
    handle: Modifier?,
    note: String?,
    onToggle: (Boolean) -> Unit,
    onPin: (Boolean) -> Unit,
    actions: List<CustomAccessibilityAction>,
    divider: Boolean,
) {
    val c = MaterialTheme.colorScheme
    val lift by animateDpAsState(if (dragging) 6.dp else 0.dp, label = "lift")
    val bg by animateColorAsState(if (dragging) c.surfaceContainerHigh else c.surfaceContainerLowest, label = "rowBg")
    val pinAction = CustomAccessibilityAction(if (pinned) "Tirar da barra" else "Fixar na barra") { if (pinned || canPin) { onPin(!pinned); true } else false }
    Surface(color = bg, shadowElevation = lift, shape = RoundedCornerShape(if (dragging) Radii.control else 0.dp)) {
        Column {
            if (divider && !dragging) RowDivider()
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .toggleable(value = on, role = Role.Switch, onValueChange = onToggle)
                    .semantics { customActions = actions + pinAction }
                    .padding(start = Gap.gutter, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RowIcon(shortcutIcon(id))
                Spacer(Modifier.width(Gap.gutter))
                Column(Modifier.weight(1f)) {
                    Text(id.title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(note ?: id.detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                // Alfinete: fixo na barra (cor principal) ou não; com a barra cheia, só soltar.
                IconButton(
                    onClick = { onPin(!pinned) },
                    enabled = pinned || canPin,
                    colors = IconButtonDefaults.iconButtonColors(
                        contentColor = if (pinned) ensureContrast(c.primary, bg, 3f, c.onSurface) else c.onSurfaceVariant,
                    ),
                    modifier = Modifier.semantics {
                        contentDescription = if (pinned) "Tirar ${id.title} da barra" else "Fixar ${id.title} na barra"
                        stateDescription = if (pinned) "Na barra" else "Fora da barra"
                    },
                ) { Icon(if (pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin, null, modifier = Modifier.size(20.dp)) }
                Switch(checked = on, onCheckedChange = null, modifier = Modifier.padding(horizontal = 4.dp))
                if (handle != null) {
                    Box(
                        Modifier.size(44.dp).then(handle).clearAndSetSemantics { },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Outlined.DragHandle, null, tint = c.onSurfaceVariant) }
                } else {
                    Spacer(Modifier.width(12.dp))
                }
            }
        }
    }
}

/** A faixa do teclado como vai ficar: configurações, atalhos, os fixados e o microfone, no tema atual. */
@Composable
private fun StripPreview(s: AppSettings, modifier: Modifier = Modifier) {
    VoiceTheme(s.themeMode, s.appearance) {
        val kc = LocalKeyColors.current
        val pinned = Shortcuts.strip(s.shortcuts, ShortcutContext(bitwardenInstalled = true))
        val names = pinned.joinToString(", ") { it.title }
        Row(
            modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(Radii.card - 10.dp))
                .material(LocalAppearance.current.finish, kc.board, LocalDark.current, isKey = false)
                .padding(horizontal = 6.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = if (pinned.isEmpty()) "Prévia da barra: sem atalhos fixados" else "Prévia da barra: $names"
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon: @Composable (androidx.compose.ui.graphics.vector.ImageVector) -> Unit = { v ->
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { Icon(v, null, tint = kc.onBoardHint, modifier = Modifier.size(22.dp)) }
            }
            val micDisc: @Composable () -> Unit = {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(kc.key), contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Mic, null, tint = ensureContrast(MaterialTheme.colorScheme.primary, kc.key, 3f, kc.label), modifier = Modifier.size(20.dp))
                    }
                }
            }
            if (s.toggleRight) { icon(Icons.Outlined.Settings); icon(Icons.Outlined.GridView) } else micDisc()
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                if (pinned.isEmpty()) {
                    Text("Sem atalhos na barra", color = kc.onBoardHint, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                } else {
                    pinned.forEach { icon(shortcutIcon(it)) }
                }
            }
            if (s.toggleRight) micDisc() else { icon(Icons.Outlined.GridView); icon(Icons.Outlined.Settings) }
        }
    }
}
