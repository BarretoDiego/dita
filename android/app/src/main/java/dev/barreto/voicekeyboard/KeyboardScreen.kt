@file:OptIn(ExperimentalSharedTransitionApi::class)

package dev.barreto.voicekeyboard

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val MIC_KEY = "mic"

/**
 * Dois modos na mesma altura: teclas (com deslizar) e ditado.
 * Na troca, o microfone voa da barra de sugestões para o centro (e volta), enquanto o resto troca por baixo.
 */
@Composable
fun KeyboardScreen(ime: VoiceImeService) {
    VoiceTheme {
        val kc = LocalKeyColors.current
        val dims = rememberKbDims(ime.settings)
        androidx.compose.runtime.CompositionLocalProvider(LocalKbDims provides dims) {
        Surface(color = kc.board, modifier = Modifier.fillMaxWidth()) {
            val navInset = with(androidx.compose.ui.platform.LocalDensity.current) { ime.navInsetPx.toDp() }
            Box(Modifier.fillMaxWidth().padding(bottom = navInset + 6.dp)) {
                SharedTransitionLayout {
                    AnimatedContent(
                        targetState = if (ime.mode == KbMode.VOICE) KbMode.VOICE else KbMode.KEYS,
                        transitionSpec = {
                            (fadeIn(tween(240, delayMillis = 70)) togetherWith fadeOut(tween(140)))
                                .using(SizeTransform(clip = false))
                        },
                        label = "mode",
                    ) { m ->
                        val shared = this@SharedTransitionLayout
                        when (m) {
                            KbMode.VOICE -> VoiceMode(ime, shared, this)
                            else -> KeysMode(ime, shared, this)
                        }
                    }
                }
            }
        }
    }
}
}

// ---------------- Modo teclas ----------------

@Composable
private fun KeysMode(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope) {
    val right = ime.settings.toggleRight
    Column(Modifier.fillMaxWidth()) {
        if (ime.emojiQuery != null) {
            EmojiSearchStrip(ime)
        } else {
            Row(Modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                val mic: @Composable () -> Unit = {
                    Box(
                        Modifier
                            .size(44.dp)
                            .semantics { contentDescription = "Ditar"; role = Role.Button }
                            .combinedClickable(onClick = ime::startDictationFromKeys, onLongClick = ime::openSettings),
                        contentAlignment = Alignment.Center,
                    ) {
                        with(shared) {
                            MicDisc(
                                recording = false, transcribing = false,
                                modifier = Modifier
                                    .sharedBounds(
                                        rememberSharedContentState(MIC_KEY), anim,
                                        resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                                        boundsTransform = { _, _ -> spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow) },
                                    )
                                    .size(36.dp),
                                iconSize = 20.dp,
                            )
                        }
                    }
                }
                val gear: @Composable () -> Unit = { StripIcon(Icons.Outlined.Settings, "Configurações do Dita", onClick = ime::openSettings) }
                if (right) gear() else mic()
                Suggestions(ime, Modifier.weight(1f))
                ime.emojiSuggestion?.let { e ->
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(LocalKeyColors.current.key)
                            .combinedClickable(onClickLabel = "Inserir $e") { ime.pickEmojiSuggestion(e) },
                        contentAlignment = Alignment.Center,
                    ) { Text(e, fontSize = 22.sp) }
                    androidx.compose.foundation.layout.Spacer(Modifier.width(4.dp))
                }
                if (right) mic() else gear()
            }
        }
        with(anim) {
            AnimatedContent(
                targetState = ime.mode == KbMode.EMOJI,
                transitionSpec = {
                    (fadeIn(tween(200, delayMillis = 40)) + slideInVertically(tween(240)) { it / 14 }) togetherWith fadeOut(tween(120))
                },
                label = "emoji",
                modifier = Modifier.animateEnterExit(
                    enter = fadeIn(tween(220, delayMillis = 60)) + slideInVertically(tween(260)) { it / 10 },
                    exit = fadeOut(tween(120)) + slideOutVertically(tween(160)) { it / 12 },
                ),
            ) { emoji: Boolean ->
                if (emoji) EmojiPanel(ime) else KeysPanel(ime)
            }
        }
    }
}

@Composable
private fun Suggestions(ime: VoiceImeService, modifier: Modifier) {
    val list = ime.suggestions
    val kc = LocalKeyColors.current
    Row(modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until 3) {
            val word = list.getOrNull(i)
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(vertical = 6.dp, horizontal = 2.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .then(if (word != null) Modifier.combinedClickable(onClickLabel = "Usar $word") { ime.pickSuggestion(word) } else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                if (word != null) {
                    Text(
                        word,
                        fontSize = 16.sp,
                        fontWeight = if (i == 0) FontWeight.SemiBold else FontWeight.Normal,
                        color = kc.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (i < 2) Box(Modifier.width(1.dp).height(18.dp).background(kc.hint.copy(alpha = if (list.size > i + 1) 0.3f else 0f)))
        }
    }
}

// ---------------- Modo ditado ----------------

@Composable
private fun VoiceMode(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope) {
    val dims = LocalKbDims.current
    val body = Modifier.fillMaxWidth().height(dims.body)
    // O ditado cabe na mesma altura das teclas: o microfone encolhe junto.
    val hintH = if (dims.body < 200.dp) 40.dp else 56.dp
    val micBox = (dims.body - hintH).coerceAtMost(150.dp)
    Column(Modifier.fillMaxWidth()) {
        // Barra: voltar às teclas · motores · configurações
        Box(Modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp)) {
            val right = ime.settings.toggleRight
            StripIcon(
                Icons.Outlined.Keyboard, "Voltar às teclas",
                Modifier.align(if (right) Alignment.CenterEnd else Alignment.CenterStart),
                onLongClick = ime::showPicker,
                onClick = ime::showKeys,
            )
            Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ime.settings.keyboardProviders.forEach { p ->
                    ProviderChip(p, selected = p == ime.settings.defaultProvider) { ime.selectProvider(p) }
                }
            }
            StripIcon(Icons.Outlined.Settings, "Configurações do Dita", Modifier.align(if (right) Alignment.CenterStart else Alignment.CenterEnd), onClick = ime::openSettings)
        }
        Column(body, horizontalAlignment = Alignment.CenterHorizontally) {
            with(anim) {
                Hint(
                    ime, hintH,
                    Modifier.animateEnterExit(
                        enter = fadeIn(tween(260, delayMillis = 120)) + slideInVertically(tween(300, delayMillis = 80)) { -it / 3 },
                        exit = fadeOut(tween(100)),
                    ),
                )
            }
            MicRow(ime, shared, anim, micBox)
        }
    }
}

@Composable
private fun ProviderChip(p: ProviderId, selected: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val kc = LocalKeyColors.current
    val bg by animateColorAsState(if (selected) c.secondary else Color.Transparent, label = "chipBg")
    val fg by animateColorAsState(if (selected) c.onSecondary else kc.label, label = "chipFg")
    Box(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .combinedClickable(onClickLabel = "Usar ${p.title}", onClick = onClick)
            .semantics { contentDescription = p.title; this.selected = selected }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(p.short, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, color = fg)
    }
}

@Composable
private fun Hint(ime: VoiceImeService, height: androidx.compose.ui.unit.Dp, modifier: Modifier) {
    val phase = ime.phase
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(phase) {
        while (phase is Phase.Recording) {
            now = SystemClock.elapsedRealtime()
            delay(250)
        }
    }
    val c = MaterialTheme.colorScheme
    val kc = LocalKeyColors.current
    val (text, color) = when (phase) {
        is Phase.Recording -> {
            val secs = ((now - phase.startedAt) / 1000).coerceAtLeast(0)
            val action = if (phase.tapMode) "toque para terminar" else "solte para terminar"
            "Ouvindo %d:%02d, %s".format(secs / 60, secs % 60, action) to kc.label
        }
        is Phase.Transcribing -> "Escrevendo com ${phase.provider.short}…" to kc.hint
        is Phase.Done -> "“${phase.text}”" to kc.hint
        is Phase.Message -> phase.text to (if (phase.isError) c.error else kc.hint)
        Phase.Idle -> "Toque para falar ou segure enquanto fala" to kc.hint
    }
    Text(
        text,
        color = color,
        fontFamily = BrandFont,
        fontWeight = FontWeight(600),
        fontSize = 17.sp,
        lineHeight = 22.sp,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .then(if (phase is Phase.Message && phase.openSettings) Modifier.combinedClickable(onClick = ime::openSettings) else Modifier),
    )
}

@Composable
private fun MicRow(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope, micBox: androidx.compose.ui.unit.Dp) {
    val side = (micBox * 0.4f).coerceIn(40.dp, 54.dp)
    val scope = rememberCoroutineScope()
    val busy = ime.phase is Phase.Recording || ime.phase is Phase.Transcribing
    val sides = with(anim) {
        Modifier.animateEnterExit(
            enter = fadeIn(tween(220, delayMillis = 140)) + scaleIn(tween(260, delayMillis = 100), initialScale = 0.8f),
            exit = fadeOut(tween(90)) + scaleOut(tween(120), targetScale = 0.9f),
        )
    }
    Row(Modifier.fillMaxWidth().height(micBox).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        SideKeys(sides, Arrangement.spacedBy(10.dp, Alignment.Start)) {
            if (busy) {
                RoundKey(Icons.Filled.Close, "Cancelar", size = side, onClick = ime::cancelRecording)
            } else {
                RoundKey(Icons.AutoMirrored.Filled.Undo, "Desfazer último ditado", Modifier.alpha(if (ime.lastInserted != null) 1f else 0.35f), size = side, onClick = ime::undoLast)
            }
            RoundKey(Icons.Filled.SpaceBar, "Espaço", size = side, onClick = ime::space)
        }

        MicButton(ime, shared, anim, micBox)

        SideKeys(sides, Arrangement.spacedBy(10.dp, Alignment.End)) {
            val kc = LocalKeyColors.current
            Box(
                Modifier
                    .size(side)
                    .clip(CircleShape)
                    .background(kc.key)
                    .semantics { contentDescription = "Apagar"; role = Role.Button }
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
            ) { Icon(Icons.AutoMirrored.Outlined.Backspace, null, tint = kc.label, modifier = Modifier.size(22.dp)) }
            RoundKey(Icons.AutoMirrored.Filled.KeyboardReturn, "Enter", size = side, onClick = ime::enter)
        }
    }
}

@Composable
private fun RowScope.SideKeys(modifier: Modifier, arrangement: Arrangement.Horizontal, content: @Composable RowScope.() -> Unit) {
    Row(modifier.weight(1f), horizontalArrangement = arrangement, verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
private fun MicButton(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope, box: androidx.compose.ui.unit.Dp) {
    val phase = ime.phase
    val recording = phase is Phase.Recording
    val transcribing = phase is Phase.Transcribing
    val ring = MaterialTheme.colorScheme.primary

    val level by animateFloatAsState(if (recording) ime.level else 0f, spring(stiffness = 300f), label = "level")
    val breathe = rememberInfiniteTransition(label = "breathe")
    val pulse by breathe.animateFloat(0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart), label = "pulse")

    Box(
        Modifier
            .size(box)
            .semantics {
                contentDescription = "Ditar com ${ime.settings.defaultProvider.title}"
                role = Role.Button
                onClick(label = if (recording) "Terminar" else "Falar") {
                    ime.onMicPress()
                    ime.onMicRelease()
                    true
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    ime.onMicPress()
                    waitForUpOrCancellation()
                    ime.onMicRelease()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (recording) {
            // "No ar": um anel segue o volume da voz, outro respira enquanto ouve.
            Canvas(Modifier.fillMaxSize()) {
                val base = size.minDimension / 2 * 0.58f
                val maxR = size.minDimension / 2
                drawCircle(ring.copy(alpha = 0.22f), radius = base + (maxR - base) * level.coerceIn(0f, 1f))
                drawCircle(ring.copy(alpha = 0.26f * (1f - pulse)), radius = base + (maxR - base) * pulse)
            }
        }
        with(shared) {
            MicDisc(
                recording = recording,
                transcribing = transcribing,
                modifier = Modifier
                    .sharedBounds(
                        rememberSharedContentState(MIC_KEY), anim,
                        resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                        boundsTransform = { _, _ -> spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow) },
                    )
                    .size(box * 0.57f),
                iconSize = (box * 0.25f).coerceAtMost(38.dp),
            )
        }
    }
}

/** O disco do microfone: o mesmo nos dois modos, só muda de tamanho e de lugar. */
@Composable
private fun MicDisc(recording: Boolean, transcribing: Boolean, modifier: Modifier, iconSize: androidx.compose.ui.unit.Dp) {
    val c = MaterialTheme.colorScheme
    val active = recording || transcribing
    val fill by animateColorAsState(if (active) c.primary else c.primaryContainer, label = "fill")
    val tint by animateColorAsState(if (active) c.onPrimary else c.onPrimaryContainer, label = "tint")
    Box(modifier.clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
        if (transcribing) {
            CircularProgressIndicator(Modifier.size(iconSize * 0.9f), color = tint, strokeWidth = 3.dp)
        } else {
            Icon(Icons.Filled.Mic, null, tint = tint, modifier = Modifier.size(iconSize))
        }
    }
}

@Composable
private fun RoundKey(icon: ImageVector, label: String, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 54.dp, onClick: () -> Unit) {
    val kc = LocalKeyColors.current
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(kc.key)
            .combinedClickable(onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = kc.label, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun StripIcon(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val kc = LocalKeyColors.current
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .combinedClickable(onClickLabel = label, onClick = onClick, onLongClick = onLongClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = kc.hint, modifier = Modifier.size(22.dp)) }
}
