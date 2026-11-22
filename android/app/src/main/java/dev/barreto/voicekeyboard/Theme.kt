package dev.barreto.voicekeyboard

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/*
 * Identidade do Dita: "tinta e sinal".
 * Tinta = azul-marinho do texto; Sinal = âmbar da luz de "no ar" que acende quando você fala.
 */
object Brand {
    val Signal = Color(0xFFFFB224)
    val SignalDeep = Color(0xFFE59500)
    val Ink = Color(0xFF14213D)
    val InkSoft = Color(0xFF1D2B53)
    val Paper = Color(0xFFF3F5FA)
    val Night = Color(0xFF0C1324)
}

private val Light = lightColorScheme(
    primary = Brand.Signal,
    onPrimary = Color(0xFF231700),
    primaryContainer = Color(0xFFFFE5B0),
    onPrimaryContainer = Color(0xFF3D2A00),
    secondary = Brand.InkSoft,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE3F5),
    onSecondaryContainer = Color(0xFF101B33),
    tertiary = Color(0xFF2F7D5B),
    onTertiary = Color.White,
    background = Brand.Paper,
    onBackground = Color(0xFF101B33),
    surface = Brand.Paper,
    onSurface = Color(0xFF101B33),
    surfaceVariant = Color(0xFFE1E6F0),
    onSurfaceVariant = Color(0xFF4A556E),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF9FAFD),
    surfaceContainer = Color(0xFFE8ECF3),
    surfaceContainerHigh = Color(0xFFDFE4EE),
    surfaceContainerHighest = Color(0xFFCFD6E4),
    outline = Color(0xFF8A93A8),
    outlineVariant = Color(0xFFD3D9E5),
    error = Color(0xFFBA1A1A),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFFFB938),
    onPrimary = Color(0xFF261A00),
    primaryContainer = Color(0xFF473305),
    onPrimaryContainer = Color(0xFFFFDFA0),
    secondary = Color(0xFFB9C6EA),
    onSecondary = Color(0xFF18264A),
    secondaryContainer = Color(0xFF2A3963),
    onSecondaryContainer = Color(0xFFDCE3F5),
    tertiary = Color(0xFF7FD6AA),
    onTertiary = Color(0xFF00391F),
    background = Brand.Night,
    onBackground = Color(0xFFE6EAF5),
    surface = Brand.Night,
    onSurface = Color(0xFFE6EAF5),
    surfaceVariant = Color(0xFF26324F),
    onSurfaceVariant = Color(0xFFA9B3CA),
    surfaceContainerLowest = Color(0xFF151F37),
    surfaceContainerLow = Color(0xFF131C31),
    surfaceContainer = Color(0xFF111A2E),
    surfaceContainerHigh = Color(0xFF1C2741),
    surfaceContainerHighest = Color(0xFF2A3654),
    outline = Color(0xFF737D96),
    outlineVariant = Color(0xFF2C3753),
    error = Color(0xFFFFB4AB),
)

@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
/** Bricolage Grotesque (OFL): só nos títulos e na marca. O resto usa a fonte do sistema. */
private fun bricolage(weight: Int) = Font(
    R.font.bricolage,
    FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.Setting("opsz", 36f)),
)

val BrandFont = FontFamily(bricolage(500), bricolage(600), bricolage(700), bricolage(800))

private val BaseType = Typography()
private val AppType = BaseType.copy(
    displaySmall = BaseType.displaySmall.copy(fontFamily = BrandFont, fontWeight = FontWeight(800), letterSpacing = (-1).sp),
    headlineMedium = BaseType.headlineMedium.copy(fontFamily = BrandFont, fontWeight = FontWeight(700), letterSpacing = (-0.5).sp),
    headlineSmall = BaseType.headlineSmall.copy(fontFamily = BrandFont, fontWeight = FontWeight(700)),
    titleLarge = BaseType.titleLarge.copy(fontFamily = BrandFont, fontWeight = FontWeight(700)),
    titleMedium = BaseType.titleMedium.copy(fontWeight = FontWeight.SemiBold),
)

/** Cores das teclas (fora do esquema Material para ficar parecido com teclado de verdade). */
@Immutable
data class KeyColors(
    val board: Color,
    val key: Color,
    val keyPressed: Color,
    val special: Color,
    val label: Color,
    val hint: Color,
    val trail: Color,
)

private val LightKeys = KeyColors(
    board = Color(0xFFE3E8F0),
    key = Color.White,
    keyPressed = Color(0xFFD7DDE8),
    special = Color(0xFFC9D1DF),
    label = Color(0xFF101B33),
    hint = Color(0xFF7B859C),
    trail = Brand.SignalDeep,
)

private val DarkKeys = KeyColors(
    board = Color(0xFF0E1628),
    key = Color(0xFF26314C),
    keyPressed = Color(0xFF35425F),
    special = Color(0xFF1A2440),
    label = Color(0xFFE6EAF5),
    hint = Color(0xFF8792AC),
    trail = Color(0xFFFFB938),
)

val LocalKeyColors = staticCompositionLocalOf { LightKeys }

@Composable
fun VoiceTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    androidx.compose.runtime.CompositionLocalProvider(LocalKeyColors provides if (dark) DarkKeys else LightKeys) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = AppType, content = content)
    }
}
