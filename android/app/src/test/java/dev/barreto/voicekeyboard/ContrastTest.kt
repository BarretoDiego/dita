package dev.barreto.voicekeyboard

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contraste contra o pior pixel do material: cada texto do teclado é medido contra o ponto mais escuro e
 * o mais claro que o shader desenha (não contra a cor lisa), em todos os temas prontos e em combinações
 * de cor alternativa × acabamento × cor das teclas.
 */
class ContrastTest {
    private fun looks(): List<Pair<String, Appearance>> {
        val presets = Presets.all.map { it.id to it.look }
        val combos = Palette.bases.flatMap { b ->
            Finish.entries.flatMap { f ->
                Palette.keys.map { k ->
                    "${b.name}/${f.name}/${k.name}" to Appearance(ThemeMode.SYSTEM, Palette.accents[0].color, b.color, f, k.color.takeIf { it != Color.Unspecified })
                }
            }
        }
        return presets + combos
    }

    private fun Appearance.both(): List<Pair<Boolean, KeyColors>> = when (mode) {
        ThemeMode.DARK -> listOf(true to keyColors(true, shaders = true))
        ThemeMode.LIGHT -> listOf(false to keyColors(false, shaders = true))
        ThemeMode.SYSTEM -> listOf(true to keyColors(true, shaders = true), false to keyColors(false, shaders = true))
    }

    private fun Appearance.ranges(dark: Boolean, kc: KeyColors) = Triple(
        Appearance.surfaceRange(finish, kc.key, kc.board, isKey = true, dark = dark),
        Appearance.surfaceRange(finish, kc.special, kc.board, isKey = true, dark = dark),
        Appearance.surfaceRange(finish, kc.board, kc.board, isKey = false, dark = dark),
    )

    /** Contraste de uma cor translúcida: composta sobre cada ponto da superfície. */
    private fun translucent(fg: Color, range: List<Color>): Float =
        range.minOf { bg -> contrastRatio(lerp(bg, fg.copy(alpha = 1f), fg.alpha), bg) }

    @Test
    fun `temas prontos - letras 4,5, dicas 3 e Portugues 4,5 contra o pior pixel`() {
        val fails = mutableListOf<String>()
        for (p in Presets.all) for ((dark, kc) in p.look.both()) {
            val (key, special, board) = p.look.ranges(dark, kc)
            val tag = "${p.id}${if (dark) "/escuro" else "/claro"}"
            if (minContrast(kc.label, key) < 4.5f) fails += "$tag letra ${minContrast(kc.label, key)}"
            if (minContrast(kc.specialLabel, special) < 4.5f) fails += "$tag especial ${minContrast(kc.specialLabel, special)}"
            if (minContrast(kc.hint, key) < 3f) fails += "$tag dica ${minContrast(kc.hint, key)}"
            if (translucent(kc.spaceLabel, key) < 4.5f) fails += "$tag Português ${translucent(kc.spaceLabel, key)}"
            if (minContrast(kc.onBoard, board) < 4.5f) fails += "$tag sugestões ${minContrast(kc.onBoard, board)}"
            if (minContrast(kc.onBoardHint, board) < 3f) fails += "$tag ícones da barra ${minContrast(kc.onBoardHint, board)}"
        }
        assertTrue(fails.joinToString("\n"), fails.isEmpty())
    }

    @Test
    fun `qualquer combinacao - dicas e Portugues no minimo legal contra o pior pixel`() {
        val fails = mutableListOf<String>()
        for ((name, look) in looks()) for ((dark, kc) in look.both()) {
            val (key, _, board) = look.ranges(dark, kc)
            val tag = "$name${if (dark) "/escuro" else "/claro"}"
            // Dica e "Português" nunca ficam abaixo do que a própria letra alcança nesse material.
            val labelBest = minContrast(kc.label, key)
            if (minContrast(kc.hint, key) < minOf(3f, labelBest) - 0.01f) fails += "$tag dica ${minContrast(kc.hint, key)}"
            if (translucent(kc.spaceLabel, key) < minOf(4.5f, labelBest) - 0.01f) fails += "$tag Português ${translucent(kc.spaceLabel, key)}"
            val boardBest = minContrast(kc.onBoard, board)
            if (minContrast(kc.onBoardHint, board) < minOf(3f, boardBest) - 0.01f) fails += "$tag barra ${minContrast(kc.onBoardHint, board)}"
        }
        assertTrue(fails.take(40).joinToString("\n"), fails.isEmpty())
    }

    @Test
    fun `faixa do material - mais escuro nunca passa do mais claro e o liso nao varia`() {
        val c = Color(0xFF7A4A24)
        for (f in Finish.entries) for (isKey in listOf(true, false)) {
            val (lo, hi) = Appearance.surfaceRange(f, c, c, isKey, dark = true)
            assertTrue("$f", lo.red <= hi.red && lo.green <= hi.green && lo.blue <= hi.blue)
        }
        val (lo, hi) = Appearance.surfaceRange(Finish.FLAT, c, c, isKey = false, dark = false)
        assertTrue(lo == hi)
        // Sem shader (Android 12 ou menos): a cor lisa.
        assertTrue(Appearance.surfaceRange(Finish.METAL_POLISHED, c, c, isKey = true, dark = true, shaders = false).all { it == c })
    }

    @Test
    fun `ensureContrastAll vale para os dois extremos`() {
        val range = listOf(Color(0xFF303030), Color(0xFF9A9A9A))
        val fg = ensureContrastAll(Color(0xFF808080), range, 3f, Color.Black)
        // Nenhuma cor dá 3:1 nos dois: fica a mais próxima do alvo, e o pior ponto não piora.
        assertTrue(minContrast(fg, range) >= minContrast(Color(0xFF808080), range))
        val easy = listOf(Color(0xFF101010), Color(0xFF202020))
        assertTrue(minContrast(ensureContrastAll(Color(0xFF606060), easy, 4.5f, Color.White), easy) >= 4.5f)
    }
}
