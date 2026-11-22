package dev.barreto.voicekeyboard

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class TState { PRESS, GLIDE, CURSOR, LONG, REPEAT, DONE }

private class Tracker(val id: PointerId, val key: Key, val down: Offset) {
    var state = TState.PRESS
    var deadline = Long.MAX_VALUE
    var anchorX = down.x
    val points = ArrayList<Offset>()
}

/** Balão acima da tecla: prévia do caractere ou opções de acento (segurando). */
private data class Bubble(val key: Key, val options: List<String>, val selected: Int, val left: Float)

@Composable
fun KeysPanel(ime: VoiceImeService, modifier: Modifier = Modifier) {
    val kc = LocalKeyColors.current
    val dims = LocalKbDims.current
    val keys = KeyLayout.keys(ime.page, ime.settings.numberRow)
    val shift = ime.shift
    val currentShift by rememberUpdatedState(ime.shift)
    val pressed = remember { mutableStateListOf<Key>() }
    val trail = remember { mutableStateListOf<Offset>() }
    var bubble by remember { mutableStateOf<Bubble?>(null) }
    val scope = rememberCoroutineScope()
    val glideOn by rememberUpdatedState(ime.settings.glide && !ime.plainField && ime.page == Page.LETTERS && ime.emojiQuery == null)

    BoxWithConstraints(modifier.fillMaxWidth().height(dims.body)) {
        val density = LocalDensity.current
        val keyW = with(density) { maxWidth.toPx() } / KeyLayout.COLS
        val rowTops = with(density) { dims.rows.indices.map { dims.rowTop(it).toPx() } }
        val rowHs = with(density) { dims.rows.map { it.toPx() } }
        val keyWdp = maxWidth / KeyLayout.COLS
        val compact = dims.rows.last() < 44.dp

        fun rowAt(y: Float): Int {
            for (i in rowTops.indices.reversed()) if (y >= rowTops[i]) return i
            return 0
        }
        fun hit(o: Offset): Key? = KeyLayout.hitRow(keys, o.x / keyW, rowAt(o.y))
        val centers = KeyLayout.letterCenters(keys) { r -> (rowTops[r] + rowHs[r] / 2) / keyW }

        fun bubbleFor(key: Key, options: List<String>, sel: Int): Bubble {
            val width = options.size * keyW
            val left = (key.cx * keyW - width / 2).coerceIn(0f, KeyLayout.COLS * keyW - width)
            return Bubble(key, options, sel, left)
        }

        fun cased(s: String) = if (currentShift != Shift.OFF && s.length == 1 && s[0].isLetter()) s.uppercase() else s

        // Teclas
        keys.forEach { key ->
            KeyView(
                key = key,
                shift = shift,
                enter = ime.enterAction,
                pressed = key in pressed,
                showDigitHint = key.row == 0 && key.variants.isNotEmpty(),
                compact = compact,
                modifier = Modifier
                    .offset { IntOffset((key.x * keyW).roundToInt(), rowTops[key.row].roundToInt()) }
                    .width(keyWdp * key.w)
                    .height(dims.rows[key.row]),
            )
        }

        // Rastro do deslizar
        Canvas(Modifier.fillMaxSize()) {
            if (trail.size > 1) {
                val path = Path().apply {
                    moveTo(trail[0].x, trail[0].y)
                    for (i in 1 until trail.size) lineTo(trail[i].x, trail[i].y)
                }
                drawPath(path, kc.trail.copy(alpha = 0.85f), style = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }

        // Toque, deslizar, segurar, arrastar no espaço; vários dedos ao mesmo tempo.
        Box(
            Modifier
                .fillMaxSize()
                .semantics { contentDescription = "Teclado" }
                .pointerInput(keys, keyW, rowTops) {
                    val trackers = ArrayList<Tracker>()
                    awaitPointerEventScope {
                        while (true) {
                            val next = trackers.minOfOrNull { it.deadline } ?: Long.MAX_VALUE
                            val event: PointerEvent? = if (next == Long.MAX_VALUE) {
                                awaitPointerEvent()
                            } else {
                                val wait = next - SystemClock.uptimeMillis()
                                if (wait <= 0) null else withTimeoutOrNull(wait) { awaitPointerEvent() }
                            }
                            val now = SystemClock.uptimeMillis()

                            for (t in trackers) {
                                if (now < t.deadline) continue
                                when {
                                    t.key.kind == KeyKind.BACKSPACE -> {
                                        ime.backspace()
                                        t.state = TState.REPEAT
                                        t.deadline = now + 55
                                    }
                                    t.key.kind == KeyKind.SPACE && t.state == TState.PRESS -> {
                                        t.state = TState.DONE
                                        t.deadline = Long.MAX_VALUE
                                        ime.keyDown()
                                        ime.showPicker()
                                    }
                                    t.state == TState.PRESS && t.key.variants.isNotEmpty() -> {
                                        t.state = TState.LONG
                                        t.deadline = Long.MAX_VALUE
                                        ime.keyDown()
                                        val opts = t.key.variants.map(::cased)
                                        bubble = bubbleFor(t.key, opts, 0)
                                    }
                                    else -> t.deadline = Long.MAX_VALUE
                                }
                            }
                            if (event == null) continue

                            for (c in event.changes) {
                                val t = trackers.firstOrNull { it.id == c.id }
                                if (c.changedToDown()) {
                                    val key = hit(c.position) ?: continue
                                    // Dedo novo enquanto outro ainda está numa letra: confirma a anterior (digitação rápida).
                                    trackers.filter { it.state == TState.PRESS && it.key.kind == KeyKind.CHAR }.forEach {
                                        ime.onKeyTap(it.key)
                                        pressed.remove(it.key)
                                        trackers.remove(it)
                                    }
                                    ime.keyDown()
                                    val nt = Tracker(c.id, key, c.position)
                                    nt.deadline = when {
                                        key.kind == KeyKind.BACKSPACE -> { ime.backspace(); now + 400 }
                                        key.kind == KeyKind.SPACE -> now + 500
                                        key.variants.isNotEmpty() -> now + 320
                                        else -> Long.MAX_VALUE
                                    }
                                    trackers.add(nt)
                                    pressed.add(key)
                                    bubble = if (key.kind == KeyKind.CHAR && trackers.size == 1) bubbleFor(key, listOf(cased(key.label)), -1) else null
                                    c.consume()
                                    continue
                                }
                                if (t == null) continue
                                if (c.pressed) {
                                    val d = c.position - t.down
                                    when (t.state) {
                                        TState.PRESS -> when {
                                            t.key.isLetter && glideOn && trackers.size == 1 && d.getDistance() > keyW * 0.6f -> {
                                                t.state = TState.GLIDE
                                                t.deadline = Long.MAX_VALUE
                                                t.points.add(t.down)
                                                t.points.add(c.position)
                                                pressed.clear()
                                                bubble = null
                                                trail.clear()
                                                trail.add(t.down)
                                                trail.add(c.position)
                                            }
                                            t.key.kind == KeyKind.SPACE && abs(d.x) > keyW * 0.4f -> {
                                                t.state = TState.CURSOR
                                                t.deadline = Long.MAX_VALUE
                                                t.anchorX = c.position.x
                                            }
                                        }
                                        TState.GLIDE -> {
                                            t.points.add(c.position)
                                            trail.add(c.position)
                                        }
                                        TState.CURSOR -> {
                                            val step = keyW * 0.45f
                                            val steps = ((c.position.x - t.anchorX) / step).toInt()
                                            if (steps != 0) {
                                                ime.moveCursor(steps)
                                                t.anchorX += steps * step
                                            }
                                        }
                                        TState.LONG -> bubble?.let { b ->
                                            val sel = ((c.position.x - b.left) / keyW).toInt().coerceIn(0, b.options.size - 1)
                                            if (sel != b.selected) bubble = b.copy(selected = sel)
                                        }
                                        else -> Unit
                                    }
                                    c.consume()
                                } else {
                                    when (t.state) {
                                        TState.PRESS -> if (t.key.kind != KeyKind.BACKSPACE) ime.onKeyTap(t.key)
                                        TState.GLIDE -> {
                                            val pts = t.points.map { P(it.x / keyW, it.y / keyW) }
                                            ime.onGlide(pts, centers)
                                            scope.launch { delay(90); trail.clear() }
                                        }
                                        TState.LONG -> bubble?.let { b -> ime.typeText(b.options[b.selected.coerceAtLeast(0)]) }
                                        else -> Unit
                                    }
                                    pressed.remove(t.key)
                                    trackers.remove(t)
                                    if (trackers.isEmpty()) bubble = null
                                    c.consume()
                                }
                            }
                        }
                    }
                },
        )

        // Balão de prévia / acentos
        bubble?.let { b ->
            val top = rowTops[b.key.row] - with(density) { 40.dp.toPx() }
            Row(
                Modifier
                    .offset { IntOffset(b.left.roundToInt(), top.roundToInt()) }
                    .height(48.dp)
                    .shadow(6.dp, RoundedCornerShape(10.dp))
                    .clip(RoundedCornerShape(10.dp))
                    .background(kc.key),
            ) {
                b.options.forEachIndexed { i, s ->
                    val sel = i == b.selected
                    Box(
                        Modifier
                            .width(keyWdp)
                            .fillMaxSize()
                            .padding(3.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            s,
                            fontSize = 24.sp,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary else kc.label,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyView(key: Key, shift: Shift, enter: EnterAction, pressed: Boolean, showDigitHint: Boolean, compact: Boolean, modifier: Modifier) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val isEnter = key.kind == KeyKind.ENTER
    val special = key.kind != KeyKind.CHAR && key.kind != KeyKind.SPACE
    val bg = when {
        isEnter -> if (pressed) Brand.SignalDeep else c.primary
        pressed -> kc.keyPressed
        special -> kc.special
        else -> kc.key
    }
    Box(modifier.padding(horizontal = 3.dp, vertical = if (compact) 3.dp else 4.dp)) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(9.dp))
                .background(bg),
            contentAlignment = Alignment.Center,
        ) {
            when (key.kind) {
                KeyKind.CHAR -> {
                    val label = if (shift != Shift.OFF && key.isLetter) key.label.uppercase() else key.label
                    Text(label, fontSize = if (compact) 19.sp else if (key.isLetter) 23.sp else 21.sp, color = kc.label)
                    if (showDigitHint) {
                        Text(
                            key.variants.first(),
                            fontSize = 10.sp,
                            color = kc.hint,
                            modifier = Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 5.dp),
                        )
                    }
                }
                KeyKind.SPACE -> Text(key.label, fontSize = 13.sp, color = kc.hint)
                KeyKind.SHIFT -> ShiftGlyph(shift, kc.label)
                KeyKind.BACKSPACE -> Icon(Icons.AutoMirrored.Outlined.Backspace, "Apagar", tint = kc.label, modifier = Modifier.size(22.dp))
                KeyKind.ENTER -> Icon(enterIcon(enter), enterLabel(enter), tint = c.onPrimary, modifier = Modifier.size(24.dp))
                KeyKind.EMOJI -> Icon(Icons.Outlined.EmojiEmotions, "Emojis e figurinhas", tint = kc.label, modifier = Modifier.size(22.dp))
                else -> Text(key.label, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = kc.label)
            }
        }
    }
}

private fun enterIcon(a: EnterAction): ImageVector = when (a) {
    EnterAction.SEARCH -> Icons.Filled.Search
    EnterAction.SEND -> Icons.AutoMirrored.Filled.Send
    EnterAction.GO, EnterAction.NEXT -> Icons.AutoMirrored.Filled.ArrowForward
    EnterAction.DONE -> Icons.Filled.Check
    EnterAction.RETURN -> Icons.AutoMirrored.Filled.KeyboardReturn
}

private fun enterLabel(a: EnterAction) = when (a) {
    EnterAction.SEARCH -> "Buscar"
    EnterAction.SEND -> "Enviar"
    EnterAction.GO -> "Ir"
    EnterAction.NEXT -> "Próximo"
    EnterAction.DONE -> "Concluir"
    EnterAction.RETURN -> "Nova linha"
}

/** Seta de shift: vazada (desligado), cheia (próxima maiúscula), cheia com traço (caps lock). */
@Composable
private fun ShiftGlyph(shift: Shift, color: Color) {
    Canvas(Modifier.size(24.dp).semantics {
        contentDescription = when (shift) { Shift.OFF -> "Maiúscula"; Shift.ONCE -> "Maiúscula ligada"; Shift.LOCK -> "Caps lock" }
    }) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.12f)
            lineTo(w * 0.9f, h * 0.52f)
            lineTo(w * 0.66f, h * 0.52f)
            lineTo(w * 0.66f, h * 0.76f)
            lineTo(w * 0.34f, h * 0.76f)
            lineTo(w * 0.34f, h * 0.52f)
            lineTo(w * 0.1f, h * 0.52f)
            close()
        }
        if (shift == Shift.OFF) {
            drawPath(path, color, style = Stroke(width = 1.8.dp.toPx(), join = StrokeJoin.Round))
        } else {
            drawPath(path, color, style = Fill)
        }
        if (shift == Shift.LOCK) {
            drawLine(color, Offset(w * 0.34f, h * 0.9f), Offset(w * 0.66f, h * 0.9f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}
