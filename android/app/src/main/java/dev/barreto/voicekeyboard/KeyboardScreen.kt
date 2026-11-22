package dev.barreto.voicekeyboard

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Painel no estilo do ditado do Gboard: microfone grande no centro, ⌨ à esquerda, ⌫ à direita. */
@Composable
fun KeyboardScreen(ime: VoiceImeService) {
    VoiceTheme {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp)
                    .padding(top = 8.dp, bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TopBar(ime)
                Spacer(Modifier.height(10.dp))
                Hint(ime)
                Spacer(Modifier.height(14.dp))
                MicRow(ime)
            }
        }
    }
}

@Composable
private fun TopBar(ime: VoiceImeService) {
    Box(Modifier.fillMaxWidth().height(40.dp)) {
        Row(
            Modifier.align(Alignment.Center),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ime.settings.keyboardProviders.forEach { p ->
                ProviderChip(p, selected = p == ime.settings.defaultProvider) { ime.selectProvider(p) }
            }
        }
        IconKey(
            Icons.Outlined.Settings, "Configurações",
            Modifier.align(Alignment.CenterEnd).size(40.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            background = Color.Transparent,
            onClick = ime::openSettings,
        )
    }
}

@Composable
private fun ProviderChip(p: ProviderId, selected: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val bg by animateColorAsState(if (selected) c.secondaryContainer else Color.Transparent, label = "chipBg")
    Box(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .combinedClickable(onClick = onClick)
            .semantics { contentDescription = p.title; this.selected = selected }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            p.short,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) c.onSecondaryContainer else c.onSurfaceVariant,
        )
    }
}

@Composable
private fun Hint(ime: VoiceImeService) {
    val phase = ime.phase
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(phase) {
        while (phase is Phase.Recording) {
            now = SystemClock.elapsedRealtime()
            delay(250)
        }
    }
    val c = MaterialTheme.colorScheme
    val (text, color) = when (phase) {
        is Phase.Recording -> {
            val secs = ((now - phase.startedAt) / 1000).coerceAtLeast(0)
            val action = if (phase.tapMode) "toque para terminar" else "solte para terminar"
            "Fale agora · %d:%02d · %s".format(secs / 60, secs % 60, action) to c.onSurface
        }
        is Phase.Transcribing -> "Transcrevendo com ${phase.provider.short}…" to c.onSurfaceVariant
        is Phase.Done -> "“${phase.text}”" to c.onSurfaceVariant
        is Phase.Message -> phase.text to (if (phase.isError) c.error else c.onSurfaceVariant)
        Phase.Idle -> "Toque para falar" to c.onSurfaceVariant
    }
    Text(
        text,
        color = color,
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .padding(horizontal = 8.dp)
            .then(if (phase is Phase.Message && phase.openSettings) Modifier.combinedClickable(onClick = ime::openSettings) else Modifier),
    )
}

@Composable
private fun MicRow(ime: VoiceImeService) {
    val scope = rememberCoroutineScope()
    val busy = ime.phase is Phase.Recording || ime.phase is Phase.Transcribing
    Row(
        Modifier.fillMaxWidth().height(128.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Esquerda: voltar ao teclado anterior; desfazer / cancelar.
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.Start)) {
            IconKey(Icons.Filled.Keyboard, "Voltar ao teclado anterior", Modifier.size(52.dp), onLongClick = ime::showPicker, onClick = ime::switchKeyboard)
            if (busy) {
                IconKey(Icons.Filled.Close, "Cancelar", Modifier.size(52.dp), onClick = ime::cancelRecording)
            } else {
                IconKey(
                    Icons.AutoMirrored.Filled.Undo, "Desfazer último ditado",
                    Modifier.size(52.dp).alpha(if (ime.lastInserted != null) 1f else 0.3f),
                    onClick = ime::undoLast,
                )
            }
        }

        MicButton(ime)

        // Direita: apagar (segure para repetir) e enter.
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            val c = MaterialTheme.colorScheme
            Box(
                Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(c.surfaceContainerHighest)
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
            ) { Icon(Icons.AutoMirrored.Filled.Backspace, null, tint = c.onSurface, modifier = Modifier.size(22.dp)) }
            IconKey(Icons.AutoMirrored.Filled.KeyboardReturn, "Enter", Modifier.size(52.dp), onClick = ime::enter)
        }
    }
}

@Composable
private fun MicButton(ime: VoiceImeService) {
    val phase = ime.phase
    val recording = phase is Phase.Recording
    val transcribing = phase is Phase.Transcribing
    val c = MaterialTheme.colorScheme

    val level by animateFloatAsState(if (recording) ime.level else 0f, spring(stiffness = 300f), label = "level")
    val breathe = rememberInfiniteTransition(label = "breathe")
    val pulse by breathe.animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "pulse")
    val fill by animateColorAsState(if (recording || transcribing) c.primary else c.primaryContainer, label = "fill")
    val iconTint by animateColorAsState(if (recording || transcribing) c.onPrimary else c.onPrimaryContainer, label = "tint")
    val ring = c.primary

    Box(
        Modifier
            .size(128.dp)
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
        // Ondas: anel que segue o volume + anel que "respira" enquanto ouve.
        if (recording) {
            Canvas(Modifier.size(128.dp)) {
                val base = size.minDimension / 2 * 0.62f
                val maxR = size.minDimension / 2
                drawCircle(ring.copy(alpha = 0.18f), radius = base + (maxR - base) * level.coerceIn(0f, 1f))
                drawCircle(ring.copy(alpha = 0.22f * (1f - pulse)), radius = base + (maxR - base) * pulse)
            }
        }
        Box(
            Modifier.size(80.dp).clip(CircleShape).background(fill),
            contentAlignment = Alignment.Center,
        ) {
            if (transcribing) {
                CircularProgressIndicator(Modifier.size(34.dp), color = iconTint, strokeWidth = 3.dp)
            } else {
                Icon(Icons.Filled.Mic, null, tint = iconTint, modifier = Modifier.size(36.dp))
            }
        }
    }
}

@Composable
private fun IconKey(
    icon: ImageVector,
    label: String,
    modifier: Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    background: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(CircleShape)
            .background(background)
            .combinedClickable(onClickLabel = label, onClick = onClick, onLongClick = onLongClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp)) }
}
