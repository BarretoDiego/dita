package dev.barreto.voicekeyboard

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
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
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.Dp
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
    val keys = KeyLayout.keys(ime.page, ime.settings.numberRow, ime.field)
    val numeric = ime.page == Page.NUMPAD || ime.page == Page.PHONE || ime.page == Page.NUMBERS
    val shift = ime.shift
    val currentShift by rememberUpdatedState(ime.shift)
    val pressed = remember { mutableStateListOf<Key>() }
    val trail = remember { mutableStateListOf<Offset>() }
    val trailAlpha = remember { androidx.compose.animation.core.Animatable(1f) }
    var bubble by remember { mutableStateOf<Bubble?>(null) }
    val scope = rememberCoroutineScope()
    val glideOn by rememberUpdatedState(ime.settings.glide && !ime.plainField && ime.page == Page.LETTERS && ime.emojiQuery == null)

    BoxWithConstraints(modifier.fillMaxWidth().height(dims.body)) {
        val density = LocalDensity.current
        val keyW = with(density) { maxWidth.toPx() } / KeyLayout.COLS
        // Layout com outro número de linhas (numérico, senha): divide a mesma altura por igual.
        val rowCount = keys.maxOf { it.row } + 1
        val rowDps = if (rowCount == dims.rows.size) dims.rows else List(rowCount) { dims.body / rowCount }
        val rowTops = with(density) { rowDps.indices.map { i -> rowDps.take(i).fold(0.dp) { a, b -> a + b }.toPx() } }
        val rowHs = with(density) { rowDps.map { it.toPx() } }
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

        // Teclas (trocar de página faz um fade curto, sem pular)
        androidx.compose.animation.Crossfade(targetState = keys, animationSpec = tween(130), label = "page") { shown ->
            KeyGrid(
                keys = shown,
                rows = dims.rows,
                body = dims.body,
                shift = shift,
                enter = ime.enterAction,
                isPressed = { it in pressed },
                compact = compact,
                big = numeric,
                keyModifier = { key -> Modifier.keyA11y(ime, key, shift) },
            )
        }

        // Rastro do deslizar
        Canvas(Modifier.fillMaxSize()) {
            if (trail.size > 1) {
                val path = Path().apply {
                    moveTo(trail[0].x, trail[0].y)
                    for (i in 1 until trail.size) lineTo(trail[i].x, trail[i].y)
                }
                drawPath(path, kc.trail.copy(alpha = 0.85f * trailAlpha.value), style = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }

        // Toque, deslizar, segurar, arrastar no espaço; vários dedos ao mesmo tempo.
        Box(
            Modifier
                .fillMaxSize()
                // Sem nó de acessibilidade aqui: o TalkBack acha cada tecla por baixo (keyA11y).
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
                                        ime.feel(Haptic.LONG)
                                        ime.showPicker()
                                    }
                                    t.state == TState.PRESS && t.key.variants.isNotEmpty() -> {
                                        t.state = TState.LONG
                                        t.deadline = Long.MAX_VALUE
                                        ime.feel(Haptic.LONG)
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
                                    val key = hit(c.position)?.takeIf { it.kind != KeyKind.NONE } ?: continue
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
                                    // Campo secreto (senha, PIN): nada de balão mostrando o caractere para quem olha de lado.
                                    bubble = if (key.kind == KeyKind.CHAR && trackers.size == 1 && ime.showKeyPreview) bubbleFor(key, listOf(cased(key.label)), -1) else null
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
                                                ime.feel(Haptic.GESTURE_START)
                                                scope.launch { trailAlpha.snapTo(1f) }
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
                                            if (sel != b.selected) { bubble = b.copy(selected = sel); ime.feel(Haptic.TICK) }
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
                                            scope.launch {
                                                trailAlpha.animateTo(0f, tween(220))
                                                trail.clear()
                                                trailAlpha.snapTo(1f)
                                            }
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
            val pop = remember(b.key, b.options.size) { androidx.compose.animation.core.Animatable(0.6f) }
            androidx.compose.runtime.LaunchedEffect(b.key, b.options.size) { pop.animateTo(1f, Motion.settle) }
            Row(
                Modifier
                    .offset { IntOffset(b.left.roundToInt(), top.roundToInt()) }
                    .graphicsLayer {
                        scaleX = pop.value; scaleY = pop.value
                        alpha = ((pop.value - 0.6f) / 0.4f).coerceIn(0f, 1f)
                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
                    }
                    .height(48.dp)
                    .shadow(6.dp, RoundedCornerShape(Radii.control))
                    .clip(RoundedCornerShape(Radii.control))
                    .background(kc.key),
            ) {
                b.options.forEachIndexed { i, s ->
                    val sel = i == b.selected
                    Box(
                        Modifier
                            .width(keyWdp)
                            .fillMaxSize()
                            .padding(3.dp)
                            .clip(RoundedCornerShape(Radii.control - 3.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            s,
                            fontSize = 24.sp,
                            fontFamily = LocalKeyFont.current,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary else kc.label,
                        )
                    }
                }
            }
        }
    }
}

/** As teclas de uma página, cada uma no seu lugar; usado pelo teclado e pela prévia das configurações. */
@Composable
internal fun KeyGrid(
    keys: List<Key>,
    rows: List<Dp>,
    body: Dp,
    shift: Shift,
    enter: EnterAction,
    isPressed: (Key) -> Boolean,
    compact: Boolean,
    big: Boolean,
    keyModifier: (Key) -> Modifier = { Modifier },
) {
    val count = keys.maxOf { it.row } + 1
    // Layout com outro número de linhas (numérico, senha): divide a mesma altura por igual.
    val dps = if (count == rows.size) rows else List(count) { body / count }
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().height(body)) {
        val keyWdp = maxWidth / KeyLayout.COLS
        keys.forEach { key ->
            val top = dps.take(key.row).fold(0.dp) { a, b -> a + b }
            KeyView(
                key = key,
                shift = shift,
                enter = enter,
                pressed = isPressed(key),
                showDigitHint = key.variants.isNotEmpty(),
                compact = compact,
                big = big,
                modifier = Modifier
                    .offset(x = keyWdp * key.x, y = top)
                    .width(keyWdp * key.w)
                    .height(dps[key.row])
                    .then(keyModifier(key)),
                origin = with(density) { Offset((keyWdp * key.x).toPx(), top.toPx()) },
            )
        }
    }
}

/**
 * Cada tecla vira um botão para o TalkBack: tocar duas vezes digita; "segurar" (acentos, símbolos,
 * trocar de teclado) vira ação nomeada no menu de ações.
 */
private fun Modifier.keyA11y(ime: VoiceImeService, key: Key, shift: Shift): Modifier =
    // Focável: o Acesso com interruptor e o teclado físico percorrem as teclas como botões.
    (if (key.kind == KeyKind.NONE) this else this.focusable()).clearAndSetSemantics {
    if (key.kind == KeyKind.NONE) return@clearAndSetSemantics
    contentDescription = keyDescription(key, shift, ime.enterAction)
    role = Role.Button
    onClick(label = if (key.kind == KeyKind.CHAR) "Digitar" else null) {
        if (key.kind == KeyKind.BACKSPACE) ime.backspace() else ime.onKeyTap(key)
        true
    }
    val up = shift != Shift.OFF
    val holds = when {
        key.kind == KeyKind.SPACE -> listOf(CustomAccessibilityAction("Trocar de teclado") { ime.showPicker(); true })
        key.variants.isNotEmpty() -> key.variants.map { v ->
            val t = if (up && v.length == 1 && v[0].isLetter()) v.uppercase() else v
            CustomAccessibilityAction("Digitar ${spoken(t)}") { ime.typeText(t); true }
        }
        else -> emptyList()
    }
    if (holds.isNotEmpty()) customActions = holds
}

private fun spoken(s: String): String = when (s) {
    "," -> "vírgula"; "." -> "ponto"; "?" -> "interrogação"; "!" -> "exclamação"; ":" -> "dois-pontos"; ";" -> "ponto e vírgula"
    "@" -> "arroba"; "#" -> "cerquilha"; "-" -> "hífen"; "_" -> "sublinhado"; "/" -> "barra"; "…" -> "reticências"; "\"" -> "aspas"; "'" -> "apóstrofo"
    else -> s
}

private fun keyDescription(key: Key, shift: Shift, enter: EnterAction): String = when (key.kind) {
    KeyKind.CHAR -> {
        val l = if (shift != Shift.OFF && key.isLetter) key.label.uppercase() else key.label
        spoken(l) + (key.sub?.let { " $it" } ?: "")
    }
    KeyKind.SHIFT -> when (shift) { Shift.OFF -> "Maiúscula"; Shift.ONCE -> "Maiúscula ligada"; Shift.LOCK -> "Caps lock ligado" }
    KeyKind.BACKSPACE -> "Apagar"
    KeyKind.SPACE -> "Espaço"
    KeyKind.ENTER -> enterLabel(enter)
    KeyKind.TO_SYMBOLS -> "Números e símbolos"
    KeyKind.TO_SYMBOLS2 -> "Mais símbolos"
    KeyKind.TO_NUMBERS -> "Teclado numérico"
    KeyKind.TO_LETTERS -> "Letras"
    KeyKind.EMOJI -> "Emojis e figurinhas"
    KeyKind.NONE -> ""
}

/**
 * Onde fica a dica do canto (o que sai segurando a tecla), em dp/sp. Lógica pura, testada:
 *  - teclado numérico ([big]): 12 sp a 5 dp do topo e 6 da direita, como sempre;
 *  - couro ([stitched]): 8 sp, por dentro da costura, que corre a 1,8 dp da borda (a letra desce 3 dp);
 *  - linha de números: 8 sp com o topo alinhado ao topo do algarismo. O topo do algarismo fica em
 *    meio da face − 0,37 × corpo + descida; o glifo de 8 sp começa ~0,65 dp abaixo da caixa.
 */
internal data class HintMetrics(val size: Float, val top: Float, val end: Float, val minW: Float, val minH: Float) {
    companion object {
        fun of(big: Boolean, digitRow: Boolean, stitched: Boolean, faceH: Float, digitSize: Float, digitDy: Float): HintMetrics = when {
            big -> HintMetrics(12f, 5f, 6f, 16f, 16f)
            digitRow -> HintMetrics(
                8f,
                (faceH / 2 - digitSize * 0.37f + digitDy - 0.65f).coerceAtLeast(if (stitched) 4.5f else 2f),
                if (stitched) 4.5f else 2.5f, 10f, 8f,
            )
            stitched -> HintMetrics(8f, 4.5f, 5f, 10f, 10f)
            else -> HintMetrics(9f, 2f, 2.5f, 10f, 10f)
        }
    }
}

/** Pontuação que senta na linha de base: não desce como as letras (a vírgula já fica embaixo). */
private val lowPunct = setOf(",", ".", ";", ":", "_")

@Composable
internal fun KeyView(
    key: Key, shift: Shift, enter: EnterAction, pressed: Boolean, showDigitHint: Boolean, compact: Boolean, big: Boolean, modifier: Modifier,
    origin: Offset = Offset.Zero,
) {
    if (key.kind == KeyKind.NONE) return
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val finish = LocalAppearance.current.finish
    val textured = finish != Finish.FLAT && shadersSupported
    val keyFont = LocalKeyFont.current
    val isEnter = key.kind == KeyKind.ENTER
    val special = key.kind != KeyKind.CHAR && key.kind != KeyKind.SPACE
    val ink = if (special && !isEnter) kc.specialLabel else kc.label
    val target = when {
        isEnter -> if (pressed) androidx.compose.ui.graphics.lerp(c.primary, Color.Black, 0.12f) else c.primary
        pressed -> if (special) androidx.compose.ui.graphics.lerp(kc.special, kc.specialLabel, 0.12f) else kc.keyPressed
        special -> kc.special
        else -> kc.key
    }
    // Afunda rápido no toque e volta com mola; a cor volta mais devagar que entra.
    val bg by androidx.compose.animation.animateColorAsState(target, tween(if (pressed) 30 else 180), label = "keyBg")
    val scale by androidx.compose.animation.core.animateFloatAsState(if (pressed) 0.98f else 1f, Motion.press, label = "keyScale")
    val edgeColor = when {
        isEnter -> androidx.compose.ui.graphics.lerp(c.primary, Color.Black, 0.25f)
        special -> kc.specialEdge
        else -> kc.edge
    }
    // A face desce 1,5 dp sobre a borda quando pressionada: parece uma tecla de verdade afundando.
    val sink by androidx.compose.animation.core.animateDpAsState(if (pressed) 1.5.dp else 0.dp, tween(if (pressed) 25 else 140), label = "sink")
    val radius = if (compact) Radii.keyCompact else Radii.key
    val shape = RoundedCornerShape(radius)
    // Sombra só sob texto claro em material com textura (metal, vidro, couro): some no liso.
    val shadowed: (Color) -> androidx.compose.ui.text.TextStyle = { col ->
        if (textured && col.luminance() > 0.5f) androidx.compose.ui.text.TextStyle(
            shadow = androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha = 0.45f), Offset(0f, 1.5f), 3f),
        ) else androidx.compose.ui.text.TextStyle.Default
    }
    Box(modifier.padding(horizontal = 3.dp, vertical = if (compact) 3.dp else 4.dp)) {
        Box(Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale }) {
            // Borda de baixo: só a faixa que aparece abaixo da face (nunca por trás dela),
            // assim o vidro translúcido não mostra uma sombra escura atravessando a tecla.
            val edgePath = remember { Path() }
            val facePath = remember { Path() }
            val crescent = remember { Path() }
            Box(
                Modifier.fillMaxSize().drawBehind {
                    val r = androidx.compose.ui.geometry.CornerRadius(radius.toPx())
                    val s = sink.toPx()
                    edgePath.reset(); facePath.reset(); crescent.reset()
                    edgePath.addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 2.dp.toPx(), size.width, size.height, r))
                    facePath.addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, s, size.width, size.height - 1.5.dp.toPx() + s, r))
                    crescent.op(edgePath, facePath, androidx.compose.ui.graphics.PathOperation.Difference)
                    drawPath(crescent, edgeColor)
                },
            )
            Box(
            Modifier
                .fillMaxSize()
                .offset { IntOffset(0, sink.roundToPx()) }
                .padding(bottom = 1.5.dp)
                .clip(shape)
                .then(
                    if (textured) {
                        Modifier.material(finish, bg, LocalDark.current, isKey = true, origin = origin, radius = radius)
                    } else {
                        Modifier.background(
                            if (kc.sheen > 0f && !isEnter) androidx.compose.ui.graphics.Brush.verticalGradient(
                                listOf(androidx.compose.ui.graphics.lerp(bg, Color.White, kc.sheen), bg),
                            ) else androidx.compose.ui.graphics.SolidColor(bg),
                        )
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
          BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // Altura real da face: deitado, a linha de números tem ~18 dp e não cabe o mesmo texto nem o mesmo deslocamento.
            val faceH = maxHeight
            when (key.kind) {
                KeyKind.CHAR -> {
                    val label = if (shift != Shift.OFF && key.isLetter) key.label.uppercase() else key.label
                    // Opção do "segurar" no canto: menor, mais suave e com espaço reservado.
                    // O caractere principal fica um pouco abaixo do centro, para os dois nunca se tocarem.
                    val first = key.variants.firstOrNull()?.takeIf { showDigitHint }
                    val hint = first?.takeIf { it.length <= 2 }
                        ?.let { if (shift != Shift.OFF && it.length == 1 && it[0].isLetter()) it.uppercase() else it }
                    // Opção longa demais para o canto (.com → .com.br, .net…): só um ponto indicando "segure".
                    val holdDot = first != null && hint == null
                    // Mesma descida em todas as letras: a linha de base fica alinhada, com ou sem dica.
                    // 1,5 dp: o centro da altura-x fica um pouco abaixo do meio (espaço para a dica) e a perna do q, p, g ainda respira.
                    val stitched = finish == Finish.LEATHER || finish == Finish.LEATHER_GLOSS
                    val drop = when {
                        big -> if (hint != null) 3.dp else 0.dp
                        label in lowPunct -> 0.dp
                        // No couro a dica fica por dentro da costura, mais baixa: todas as letras descem junto (a linha de base continua alinhada).
                        stitched -> 3.dp
                        else -> 1.5.dp
                    }
                    val digitRow = !big && key.row == 0 && label.firstOrNull()?.isDigit() == true
                    // Linha de números: tecla mais baixa e símbolos largos (@ % &) no canto.
                    // O número vai um pouco para baixo e para a esquerda, igual em todas, para a dica nunca encostar;
                    // tecla baixa (deitado) encolhe o número e o deslocamento na mesma proporção.
                    val digitDy = ((faceH - 22.dp) / 2).coerceIn(0.dp, 4.dp)
                    val digitSize = minOf(if (compact) 16f else 18f, faceH.value * 0.62f)
                    if (big) {
                        Column(Modifier.offset(y = drop), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(label, fontSize = if (label.length > 2) 18.sp else 26.sp, fontFamily = keyFont, color = kc.label, style = shadowed(kc.label))
                            key.sub?.let { Text(it, fontSize = 10.sp, fontFamily = keyFont, color = kc.hint, letterSpacing = 1.sp) }
                        }
                    } else {
                        Text(
                            label,
                            style = shadowed(kc.label),
                            fontFamily = keyFont,
                            fontSize = when {
                                label.length > 2 -> 12.sp
                                digitRow -> digitSize.sp
                                compact -> minOf(19f, (faceH.value * 0.72f)).sp
                                key.isLetter -> 22.sp
                                else -> 21.sp
                            },
                            color = kc.label,
                            maxLines = 1,
                            softWrap = false,
                            // Algarismo à esquerda do meio e a dica colada na direita: os dois nunca se tocam (no couro, ainda mais à esquerda).
                            modifier = if (digitRow) Modifier.offset(x = if (hint != null) (if (stitched) (-4).dp else (-3).dp) else 0.dp, y = digitDy) else Modifier.offset(y = drop),
                        )
                    }
                    if (hint != null && key.sub == null) {
                        // Caixa no canto com o glifo centralizado: "!" e "@" ficam com o mesmo respiro da borda.
                        // Tamanho mínimo fixo (não corta glifos largos) e, no couro, por dentro da costura (a 1,8 dp da borda).
                        // Linha de números: dica de 8 sp com o topo alinhado ao topo do algarismo
                        // (topo do algarismo = meio da face − 0,37 do corpo + a descida; o "8 sp" começa ~0,65 dp abaixo da caixa).
                        val hm = HintMetrics.of(big, digitRow, stitched, faceH.value, digitSize, digitDy.value)
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = hm.top.dp, end = hm.end.dp)
                                .defaultMinSize(hm.minW.dp, hm.minH.dp),
                            contentAlignment = if (digitRow) Alignment.TopEnd else Alignment.Center,
                        ) {
                            Text(
                                hint,
                                fontSize = hm.size.sp,
                                lineHeight = hm.size.sp,
                                fontWeight = FontWeight.Medium,
                                fontFamily = keyFont,
                                color = kc.hint,
                                style = shadowed(kc.hint),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    } else if (holdDot) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = if (stitched) 6.5.dp else 4.5.dp, end = if (stitched) 6.5.dp else 4.5.dp)
                                .size(3.5.dp)
                                .clip(CircleShape)
                                .background(kc.hint),
                        )
                    }
                }
                KeyKind.SPACE -> if (big) Icon(Icons.Filled.SpaceBar, null, tint = kc.label, modifier = Modifier.size(24.dp))
                    else Text(key.label, fontSize = 13.sp, fontFamily = keyFont, color = kc.spaceLabel, style = shadowed(kc.spaceLabel), maxLines = 1)
                KeyKind.SHIFT -> androidx.compose.animation.Crossfade(shift, animationSpec = tween(120), label = "shift") { ShiftGlyph(it, ink) }
                KeyKind.BACKSPACE -> Icon(Icons.AutoMirrored.Outlined.Backspace, null, tint = ink, modifier = Modifier.size(22.dp))
                KeyKind.ENTER -> Icon(enterIcon(enter), null, tint = c.onPrimary, modifier = Modifier.size(24.dp))
                KeyKind.EMOJI -> Icon(Icons.Outlined.EmojiEmotions, null, tint = ink, modifier = Modifier.size(22.dp))
                // "1234" em duas linhas, como no Gboard: cabe na tecla de 1 unidade.
                KeyKind.TO_NUMBERS -> Text(
                    "12\n34", fontSize = 13.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium, fontFamily = keyFont, color = ink,
                    style = shadowed(ink), textAlign = androidx.compose.ui.text.style.TextAlign.Center, letterSpacing = 1.sp,
                )
                else -> Text(key.label, fontSize = 15.sp, fontWeight = FontWeight.Medium, fontFamily = keyFont, color = ink, style = shadowed(ink), maxLines = 1, softWrap = false)
            }
          }
        }
        }
    }
}

internal fun enterIcon(a: EnterAction): ImageVector = when (a) {
    EnterAction.SEARCH -> Icons.Filled.Search
    EnterAction.SEND -> Icons.AutoMirrored.Filled.Send
    EnterAction.GO, EnterAction.NEXT -> Icons.AutoMirrored.Filled.ArrowForward
    EnterAction.PREVIOUS -> Icons.AutoMirrored.Filled.ArrowBack
    EnterAction.DONE -> Icons.Filled.Check
    EnterAction.RETURN -> Icons.AutoMirrored.Filled.KeyboardReturn
}

internal fun enterLabel(a: EnterAction) = when (a) {
    EnterAction.SEARCH -> "Buscar"
    EnterAction.SEND -> "Enviar"
    EnterAction.GO -> "Ir"
    EnterAction.NEXT -> "Próximo"
    EnterAction.PREVIOUS -> "Anterior"
    EnterAction.DONE -> "Concluir"
    EnterAction.RETURN -> "Nova linha"
}

/** Seta de shift: vazada (desligado), cheia (próxima maiúscula), cheia com traço (caps lock). */
@Composable
private fun ShiftGlyph(shift: Shift, color: Color) {
    Canvas(Modifier.size(24.dp)) {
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
