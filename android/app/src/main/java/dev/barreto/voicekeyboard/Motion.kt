package dev.barreto.voicekeyboard

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.ripple
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role

/**
 * Curvas do app: rápidas na entrada, molas firmes no toque (sem quicar demais).
 * Compose já respeita "remover animações" do sistema.
 */
object Motion {
    val press = spring<Float>(dampingRatio = 0.8f, stiffness = 1400f)
    /** Escala ao pressionar: pílulas e cartões afundam pouco, ícones um pouco mais. */
    const val PILL = 0.97f
    const val ICON = 0.92f
    val settle = spring<Float>(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow)
    fun quick(ms: Int = 140) = tween<Float>(ms)
    /** Troca de tela nas configurações: desliza com a mola firme do toque, sem quicar. */
    val nav = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = androidx.compose.ui.unit.IntOffset.VisibilityThreshold,
    )
}

/**
 * Toque com resposta física: encolhe um pouco enquanto pressionado e volta com mola.
 * Substitui o combinedClickable puro em botões, chips e células.
 */
fun Modifier.pressable(
    label: String? = null,
    pressedScale: Float = Motion.PILL,
    onLongClick: (() -> Unit)? = null,
    /** Papel para o TalkBack: botão, a não ser que seja aba (Role.Tab) ou outro. */
    role: Role? = Role.Button,
    /** Desligado também para o TalkBack (anuncia "desativado") e sem resposta ao toque. */
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) pressedScale else 1f, Motion.press, label = "press")
    this
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .combinedClickable(
            interactionSource = source,
            indication = ripple(bounded = true),
            enabled = enabled,
            role = role,
            onClickLabel = label,
            onLongClick = onLongClick,
            onClick = onClick,
        )
}

/** Vibrações com significado: toque de tecla, segurar, marcas do cursor, início/fim de gesto, confirmar e recusar. */
enum class Haptic { TAP, LONG, TICK, GESTURE_START, GESTURE_END, CONFIRM, REJECT }

fun View.haptic(kind: Haptic) {
    val c = when (kind) {
        Haptic.TAP -> HapticFeedbackConstants.KEYBOARD_TAP
        Haptic.LONG -> HapticFeedbackConstants.LONG_PRESS
        Haptic.TICK -> HapticFeedbackConstants.TEXT_HANDLE_MOVE
        Haptic.GESTURE_START -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_START else HapticFeedbackConstants.VIRTUAL_KEY
        Haptic.GESTURE_END -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_END else HapticFeedbackConstants.KEYBOARD_RELEASE
        Haptic.CONFIRM -> HapticFeedbackConstants.CONFIRM
        Haptic.REJECT -> HapticFeedbackConstants.REJECT
    }
    performHapticFeedback(c)
}
