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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp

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
/** Bricolage Grotesque (OFL): títulos e marca (e, se o usuário escolher, as teclas). */
internal fun bricolage(weight: Int) = Font(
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
    /** Nome do idioma no espaço: a cor da letra translúcida, com 4,5:1 garantido. */
    val spaceLabel: Color = hint,
    val trail: Color,
    /** Borda de baixo das teclas (dá profundidade; some quando a tecla afunda). */
    val edge: Color,
    val specialEdge: Color,
    /** Brilho no topo da face da tecla (só no escuro). */
    val sheen: Float,
    /** Texto e ícones sobre o fundo (barra de sugestões, abas), que pode ter cor diferente das teclas. */
    val onBoard: Color = label,
    val onBoardHint: Color = hint,
    /** Texto e ícones das teclas especiais (shift, apagar, ?123, ABC), que podem ter outra cor de fundo. */
    val specialLabel: Color = label,
)

/** Tinta e papel: as duas cores de texto do app, escolhidas por contraste. */
val InkText = Color(0xFF101B33)
val PaperText = Color(0xFFE9EDF6)

/** Razão de contraste WCAG entre duas cores (1..21). */
fun contrastRatio(a: Color, b: Color): Float {
    val la = a.copy(alpha = 1f).luminance()
    val lb = b.copy(alpha = 1f).luminance()
    return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
}

/** A cor de texto com mais contraste sobre [bg]. */
fun bestOn(bg: Color, dark: Color = InkText, light: Color = PaperText): Color =
    if (contrastRatio(dark, bg) >= contrastRatio(light, bg)) dark else light

/** O pior contraste de [fg] sobre os pontos de uma superfície com textura. */
fun minContrast(fg: Color, bgs: List<Color>): Float = bgs.minOf { contrastRatio(fg, it) }

/** A cor de texto que fica melhor no pior ponto de [bgs]. */
fun bestOnAll(bgs: List<Color>, dark: Color = InkText, light: Color = PaperText): Color =
    if (minContrast(dark, bgs) >= minContrast(light, bgs)) dark else light

/** Como [ensureContrast], mas valendo para todos os pontos de [bgs] (o mais escuro e o mais claro do material). */
fun ensureContrastAll(fg: Color, bgs: List<Color>, min: Float, toward: Color = bestOnAll(bgs)): Color {
    if (minContrast(fg, bgs) >= min) return fg
    var t = 0.04f
    while (t < 1f) {
        val c = lerp(fg, toward, t)
        if (minContrast(c, bgs) >= min) return c
        t += 0.04f
    }
    return toward
}

/** Puxa [fg] na direção de [toward] só o necessário para chegar a [min]:1 sobre [bg]. */
fun ensureContrast(fg: Color, bg: Color, min: Float, toward: Color = bestOn(bg)): Color {
    if (contrastRatio(fg, bg) >= min) return fg
    var t = 0.08f
    while (t < 1f) {
        val c = lerp(fg, toward, t)
        if (contrastRatio(c, bg) >= min) return c
        t += 0.08f
    }
    return toward
}

private val LightKeys = KeyColors(
    board = Color(0xFFE3E8F0),
    key = Color.White,
    keyPressed = Color(0xFFD7DDE8),
    special = Color(0xFFC9D1DF),
    label = Color(0xFF101B33),
    hint = Color(0xFF7B859C),
    trail = Brand.SignalDeep,
    edge = Color(0xFFB9C1D0),
    specialEdge = Color(0xFFA9B2C3),
    sheen = 0f,
    specialLabel = Color(0xFF101B33),
)

private val DarkKeys = KeyColors(
    board = Color(0xFF0E1628),
    key = Color(0xFF26314C),
    keyPressed = Color(0xFF35425F),
    special = Color(0xFF1A2440),
    label = Color(0xFFE6EAF5),
    hint = Color(0xFF8792AC),
    trail = Color(0xFFFFB938),
    edge = Color(0xFF080D1A),
    specialEdge = Color(0xFF070B16),
    sheen = 0.045f,
)

val LocalKeyColors = staticCompositionLocalOf { LightKeys }

/**
 * Raios de canto do app inteiro. Regra: um elemento colado no canto de outro usa
 * raio interno = raio externo − margem (cantos concêntricos).
 */
object Radii {
    val key = 9.dp
    val keyCompact = 8.dp
    val control = 12.dp
    val field = 16.dp
    val tile = 14.dp
    val card = 24.dp
    val panel = 28.dp
}

/** O app de configurações com as cores do tema escolhido (mesmo fundo e destaque do teclado). */
private fun appScheme(base: androidx.compose.material3.ColorScheme, a: Appearance, k: KeyColors, dark: Boolean): androidx.compose.material3.ColorScheme {
    fun on(c: Color) = bestOn(c)
    val bg = if (dark) lerp(Color.Black, a.baseColor, 0.62f) else lerp(Color.White, a.baseColor, 0.07f)
    val card = if (dark) lerp(bg, a.baseColor, 0.55f).let { lerp(it, Color.White, 0.04f) } else lerp(Color.White, a.baseColor, 0.015f)
    val text = on(bg)
    val ready = if (dark) lerp(bg, a.baseColor, 0.9f).let { lerp(it, Color.White, 0.10f) } else a.baseColor
    return base.copy(
        primary = a.accentColor,
        onPrimary = a.onAccent,
        primaryContainer = lerp(card, a.accentColor, if (dark) 0.30f else 0.24f),
        // Tom da cor principal no texto, mas nunca abaixo de 4,5:1 sobre o próprio container.
        onPrimaryContainer = lerp(card, a.accentColor, if (dark) 0.30f else 0.24f).let { pc -> ensureContrast(lerp(on(card), a.accentColor, 0.30f), pc, 4.5f, on(pc)) },
        secondary = ready,
        onSecondary = on(ready),
        secondaryContainer = lerp(card, text, 0.10f),
        onSecondaryContainer = text,
        background = bg,
        onBackground = text,
        surface = bg,
        onSurface = text,
        onSurfaceVariant = lerp(text, bg, 0.32f),
        surfaceContainerLowest = card,
        surfaceContainerLow = lerp(card, bg, 0.5f),
        surfaceContainer = lerp(card, text, 0.05f),
        surfaceContainerHigh = lerp(card, text, 0.09f),
        surfaceContainerHighest = lerp(card, text, 0.14f),
        outline = lerp(text, bg, 0.55f),
        outlineVariant = lerp(text, bg, 0.82f),
    )
}

/** Visual do teclado em uso (material e se está no escuro), para teclas e fundo. */
val LocalAppearance = staticCompositionLocalOf { Appearance.DEFAULT }
val LocalDark = staticCompositionLocalOf { false }

/**
 * Tema do app e do teclado. [mode] vem das configurações (sistema, claro, escuro).
 * Com [appearance], o teclado usa a cor principal e a alternativa escolhidas.
 */
@Composable
fun VoiceTheme(mode: ThemeMode = ThemeMode.SYSTEM, appearance: Appearance? = null, forApp: Boolean = false, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val baseScheme = if (dark) Dark else Light
    val keys = appearance?.keyColors(dark) ?: if (dark) DarkKeys else LightKeys
    val scheme = if (appearance != null && forApp) appScheme(baseScheme, appearance, keys, dark) else if (appearance == null) baseScheme else baseScheme.copy(
        primary = appearance.accentColor,
        onPrimary = appearance.onAccent,
        primaryContainer = androidx.compose.ui.graphics.lerp(keys.key, appearance.accentColor, if (dark) 0.28f else 0.22f),
        onPrimaryContainer = androidx.compose.ui.graphics.lerp(keys.key, appearance.accentColor, if (dark) 0.28f else 0.22f).let { pc ->
            ensureContrast(androidx.compose.ui.graphics.lerp(keys.label, appearance.accentColor, 0.35f), pc, 4.5f, bestOn(pc))
        },
        // Chip escolhido: "negativo" da tecla.
        secondary = keys.onBoard,
        onSecondary = keys.board,
        secondaryContainer = androidx.compose.ui.graphics.lerp(keys.board, keys.onBoard, 0.16f),
    )
    if (forApp) AppSystemBars(dark)
    androidx.compose.runtime.CompositionLocalProvider(
        LocalKeyColors provides keys,
        LocalAppearance provides (appearance ?: Appearance.DEFAULT),
        LocalDark provides dark,
    ) {
        MaterialTheme(colorScheme = scheme, typography = AppType, content = content)
    }
}

/**
 * Ícones das barras de status e navegação legíveis no tema do app (claros no escuro, escuros no claro),
 * sem o véu que o Android põe sobre a barra de navegação de 3 botões.
 */
@Composable
private fun AppSystemBars(dark: Boolean) {
    val view = androidx.compose.ui.platform.LocalView.current
    if (view.isInEditMode) return
    androidx.compose.runtime.SideEffect {
        val window = view.context.findActivity()?.window ?: return@SideEffect
        applySystemBars(window, lightBars = !dark)
    }
}

/** [lightBars] = fundo claro atrás das barras, ícones escuros. */
fun applySystemBars(window: android.view.Window, lightBars: Boolean) {
    androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).run {
        isAppearanceLightStatusBars = lightBars
        isAppearanceLightNavigationBars = lightBars
    }
    window.isNavigationBarContrastEnforced = false
    @Suppress("DEPRECATION")
    window.navigationBarColor = android.graphics.Color.TRANSPARENT
}

private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}
