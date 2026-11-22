package dev.barreto.voicekeyboard

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** As seções das configurações. HOME é a lista; as outras abrem por cima dela. */
internal enum class Pane(val title: String, val icon: ImageVector) {
    HOME("Dita", Icons.Outlined.Palette),
    APPEARANCE("Aparência", Icons.Outlined.Palette),
    KEYBOARD("Teclado", Icons.Outlined.Keyboard),
    SHORTCUTS("Atalhos", Icons.Outlined.GridView),
    DICTATION("Ditado", Icons.Outlined.Mic),
    PASSWORDS("Senhas", Icons.Outlined.Key),
    STICKERS("Figurinhas", Icons.Outlined.EmojiEmotions),
    SERVER("Computador", Icons.Outlined.Computer),
    ABOUT("Sobre", Icons.Outlined.Info),
}

/**
 * Troca entre a lista e as subtelas. Entrar desliza da direita com a mola de [Motion.nav];
 * voltar (botão, gesto ou predictive back) faz o caminho inverso. Durante o gesto de voltar
 * a subtela encolhe e anda para o lado do dedo, como o Android faz entre apps.
 */
@Composable
internal fun SettingsNavHost(pane: Pane, onBack: () -> Unit, content: @Composable (Pane) -> Unit) {
    val progress = remember { Animatable(0f) }
    val edge = remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    val scope = rememberCoroutineScope()

    PredictiveBackHandler(enabled = pane != Pane.HOME) { events ->
        try {
            events.collect { e ->
                edge.intValue = e.swipeEdge
                progress.snapTo(e.progress)
            }
            onBack()
        } catch (e: CancellationException) {
            // Gesto desistido: a subtela volta ao tamanho cheio.
            scope.launch { progress.animateTo(0f, tween(180)) }
            throw e
        }
    }
    // Saiu da subtela: zera o gesto depois que a transição terminar (a tela que sai mantém a pose).
    LaunchedEffect(pane) {
        if (pane == Pane.HOME && progress.value != 0f) {
            kotlinx.coroutines.delay(400)
            progress.snapTo(0f)
        }
    }

    val c = androidx.compose.material3.MaterialTheme.colorScheme
    // Durante o gesto, o que aparece em volta da subtela encolhida é um fundo um tom abaixo.
    val behind = if (progress.value > 0f) c.surfaceContainerHighest else androidx.compose.ui.graphics.Color.Transparent
    AnimatedContent(
        targetState = pane,
        transitionSpec = {
            val forward = targetState != Pane.HOME
            if (forward) {
                (slideInHorizontally(Motion.nav) { it / 4 } + fadeIn(tween(220, delayMillis = 40))) togetherWith
                    (slideOutHorizontally(Motion.nav) { -it / 12 } + fadeOut(tween(120)))
            } else {
                (slideInHorizontally(Motion.nav) { -it / 12 } + fadeIn(tween(220, delayMillis = 40))) togetherWith
                    (slideOutHorizontally(Motion.nav) { it / 4 } + fadeOut(tween(160)))
            }
        },
        label = "pane",
        modifier = Modifier.fillMaxSize().background(behind),
    ) { target ->
        val gesture = if (target != Pane.HOME) Modifier.graphicsLayer {
            val p = progress.value
            if (p > 0f) {
                val s = 1f - 0.1f * p
                scaleX = s; scaleY = s
                val dir = if (edge.intValue == BackEventCompat.EDGE_LEFT) 1f else -1f
                translationX = dir * p * 24.dp.toPx()
                transformOrigin = TransformOrigin(if (dir > 0) 1f else 0f, 0.5f)
                shape = RoundedCornerShape(Radii.panel * p)
                clip = true
            }
        } else Modifier
        Box(Modifier.fillMaxSize().then(gesture).background(c.background)) { content(target) }
    }
}
