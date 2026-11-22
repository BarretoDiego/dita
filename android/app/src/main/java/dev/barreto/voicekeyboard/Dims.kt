package dev.barreto.voicekeyboard

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class KbSize(val factor: Float, val label: String) {
    COMPACT(0.88f, "Compacta"),
    NORMAL(1f, "Normal"),
    TALL(1.1f, "Alta"),
}

/**
 * Medidas do teclado. Tudo sai daqui para os três modos (teclas, ditado, emojis)
 * terem a mesma altura e o teclado nunca passar de uma fração da tela.
 */
@Immutable
data class KbDims(val strip: Dp, val rows: List<Dp>, val landscape: Boolean) {
    val body: Dp get() = rows.fold(0.dp) { a, b -> a + b }
    fun rowTop(i: Int): Dp = rows.take(i).fold(0.dp) { a, b -> a + b }

    companion object {
        /** Retrato: barra 44 + números 40 + 4 linhas de 48 = 276 dp (o Gboard com números fica perto disso). */
        fun compute(size: KbSize, numberRow: Boolean, landscape: Boolean, screenHeightDp: Int): KbDims {
            val f = size.factor
            var strip = if (landscape) 32f else 44f
            val num = if (landscape) 26f else 40f
            val row = if (landscape) 33f else 48f
            var rows = (if (numberRow) listOf(num) else emptyList()) + List(4) { row }
            rows = rows.map { it * f }
            // Teto: no máximo 42% da tela em pé e 50% deitado (sobra espaço para a conversa).
            val natural = strip + rows.sum() + 6f
            val cap = screenHeightDp * if (landscape) 0.5f else 0.42f
            if (cap > 0 && natural > cap) {
                val k = (cap / natural).coerceAtLeast(0.6f)
                rows = rows.map { it * k }
                strip *= k
            }
            return KbDims(strip.dp, rows.map { it.dp }, landscape)
        }
    }
}

val LocalKbDims = staticCompositionLocalOf { KbDims.compute(KbSize.NORMAL, true, false, 0) }

@Composable
fun rememberKbDims(settings: AppSettings): KbDims {
    val conf = LocalConfiguration.current
    val landscape = conf.orientation == Configuration.ORIENTATION_LANDSCAPE
    return KbDims.compute(settings.kbSize, settings.numberRow, landscape, conf.screenHeightDp)
}
