package dev.barreto.voicekeyboard

import android.os.SystemClock
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val RecordRed = Color(0xFFD93A3A)

@Composable
fun KeyboardScreen(ime: VoiceImeService) {
    VoiceTheme {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusRow(ime)
                ProviderRow(ime)
                BottomRow(ime)
            }
        }
    }
}

@Composable
private fun StatusRow(ime: VoiceImeService) {
    val phase = ime.phase
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(phase) {
        while (phase is Phase.Recording) {
            now = SystemClock.elapsedRealtime()
            delay(250)
        }
    }
    Row(
        Modifier.fillMaxWidth().height(36.dp).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            when (phase) {
                is Phase.Recording -> {
                    val secs = ((now - phase.startedAt) / 1000).coerceAtLeast(0)
                    Column {
                        Text(
                            "${phase.provider.short} · %d:%02d · %s".format(secs / 60, secs % 60, if (phase.tapMode) "toque para enviar" else "solte para enviar"),
                            style = MaterialTheme.typography.labelLarge,
                            color = RecordRed,
                        )
                        LinearProgressIndicator(
                            progress = { ime.level },
                            modifier = Modifier.fillMaxWidth(0.9f).padding(top = 3.dp).height(3.dp),
                            color = RecordRed,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        )
                    }
                }
                is Phase.Transcribing -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Transcrevendo com ${phase.provider.short}…", style = MaterialTheme.typography.labelLarge)
                }
                is Phase.Message -> Text(
                    phase.text,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (phase.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (phase.openSettings) Modifier.combinedClickable(onClick = ime::openSettings) else Modifier,
                )
                Phase.Idle -> Text(
                    "Segure para falar · toque para iniciar/parar",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        SmallKey(Icons.Filled.Settings, "Configurações", onClick = ime::openSettings)
    }
}

@Composable
private fun ProviderRow(ime: VoiceImeService) {
    val providers = ime.settings.keyboardProviders
    Row(Modifier.fillMaxWidth().height(96.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        providers.forEachIndexed { index, p ->
            ProviderButton(ime, p, isDefault = index == 0, weight = if (index == 0) 1.5f else 1f)
        }
    }
}

@Composable
private fun RowScope.ProviderButton(ime: VoiceImeService, provider: ProviderId, isDefault: Boolean, weight: Float) {
    val phase = ime.phase
    val recordingThis = phase is Phase.Recording && phase.provider == provider
    val busy = phase is Phase.Transcribing
    val pulse = rememberInfiniteTransition(label = "pulse")
    val pulseAlpha by pulse.animateFloat(1f, 0.55f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "a")
    val colors = MaterialTheme.colorScheme
    val bg = when {
        recordingThis -> RecordRed
        isDefault -> colors.primary
        else -> colors.secondaryContainer
    }
    val fg = when {
        recordingThis -> Color.White
        isDefault -> colors.onPrimary
        else -> colors.onSecondaryContainer
    }
    Box(
        Modifier
            .weight(weight)
            .fillMaxHeight()
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .alpha(if (busy && !(phase is Phase.Transcribing && phase.provider == provider)) 0.5f else if (recordingThis) pulseAlpha else 1f)
            .semantics {
                contentDescription = "Ditar com ${provider.title}"
                role = Role.Button
                // Toque acessível = toque rápido: inicia a gravação ou envia.
                onClick(label = if (recordingThis) "Enviar" else "Gravar") {
                    ime.onProviderPress(provider)
                    ime.onProviderRelease(provider)
                    true
                }
            }
            .pointerInput(provider) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    ime.onProviderPress(provider)
                    waitForUpOrCancellation()
                    ime.onProviderRelease(provider)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (phase is Phase.Transcribing && phase.provider == provider) {
                CircularProgressIndicator(Modifier.size(26.dp), color = fg, strokeWidth = 2.5.dp)
            } else {
                Icon(Icons.Filled.Mic, null, tint = fg, modifier = Modifier.size(if (isDefault) 32.dp else 26.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(provider.short, color = fg, fontWeight = FontWeight.SemiBold, fontSize = if (isDefault) 16.sp else 14.sp)
        }
    }
}

@Composable
private fun BottomRow(ime: VoiceImeService) {
    val scope = rememberCoroutineScope()
    val recording = ime.phase is Phase.Recording || ime.phase is Phase.Transcribing
    Row(Modifier.fillMaxWidth().height(52.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Key(Icons.Filled.Keyboard, "Voltar ao teclado anterior", Modifier.weight(1f), onLongClick = ime::showPicker, onClick = ime::switchKeyboard)
        if (recording) {
            Key(Icons.Filled.Close, "Cancelar", Modifier.weight(1f), tint = RecordRed, onClick = ime::cancelRecording)
        } else {
            Key(Icons.AutoMirrored.Filled.Undo, "Desfazer último ditado", Modifier.weight(1f).alpha(if (ime.lastInserted != null) 1f else 0.35f), onClick = ime::undoLast)
        }
        Key(Icons.Filled.SpaceBar, "Espaço", Modifier.weight(3f), onClick = ime::space)
        // Backspace com repetição enquanto segura.
        Box(
            Modifier
                .weight(1.2f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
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
        ) { Icon(Icons.AutoMirrored.Filled.Backspace, null, tint = MaterialTheme.colorScheme.onSurface) }
        Key(Icons.AutoMirrored.Filled.KeyboardReturn, "Enter", Modifier.weight(1.2f), onClick = ime::enter)
    }
}

@Composable
private fun Key(
    icon: ImageVector,
    label: String,
    modifier: Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .combinedClickable(onClickLabel = label, onClick = onClick, onLongClick = onLongClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = tint) }
}

@Composable
private fun SmallKey(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp)) }
}
