package dev.barreto.voicekeyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** As páginas seguem a posição das teclas do Gboard (memória muscular de quem vem dele). */
class KeyLayoutGboardTest {
    private fun row(keys: List<Key>, r: Int) = keys.filter { it.row == r }.sortedBy { it.x }.map {
        when (it.kind) {
            KeyKind.CHAR -> it.label
            KeyKind.EMOJI -> "😊"
            KeyKind.BACKSPACE -> "⌫"
            KeyKind.ENTER -> "↵"
            KeyKind.SPACE -> "␣"
            KeyKind.SHIFT -> "⇧"
            else -> it.label
        }
    }

    @Test fun lettersBottomRowMatchesGboard() {
        assertEquals(listOf("?123", ",", "😊", "␣", ".", "↵"), row(KeyLayout.letters, 4))
    }

    /** Linhas contadas de baixo: as do Gboard ficam sempre no mesmo lugar, com ou sem a linha a mais. */
    private fun fromBottom(keys: List<Key>, i: Int) = row(keys, keys.maxOf { it.row } - i)

    private val gboardSymbols = listOf(
        listOf("ABC", ",", "1234", "␣", ".", "↵"),
        listOf("=\\<", "*", "\"", "'", ":", ";", "!", "?", "⌫"),
        listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"),
        "1234567890".map { it.toString() },
    )
    private val gboardSymbols2 = listOf(
        listOf("ABC", "<", "1234", "␣", ">", "↵"),
        listOf("?123", "%", "©", "®", "™", "✓", "[", "]", "⌫"),
        listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\"),
        listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "∆"),
    )

    @Test fun symbolsPagesMatchGboardWithoutNumberRow() {
        val k = KeyLayout.keys(Page.SYMBOLS, numberRow = false)
        assertEquals(3, k.maxOf { it.row })
        gboardSymbols.forEachIndexed { i, r -> assertEquals(r, fromBottom(k, i)) }
        val k2 = KeyLayout.keys(Page.SYMBOLS2, numberRow = false)
        assertEquals(3, k2.maxOf { it.row })
        gboardSymbols2.forEachIndexed { i, r -> assertEquals(r, fromBottom(k2, i)) }
    }

    @Test fun symbolsPagesKeepGboardRowsAndAddOneWithNumberRow() {
        val k = KeyLayout.keys(Page.SYMBOLS)
        assertEquals(4, k.maxOf { it.row })
        gboardSymbols.take(3).forEachIndexed { i, r -> assertEquals(r, fromBottom(k, i)) }
        assertEquals(KeyLayout.symbolsExtraRow, row(k, 1))
        // Números no topo, no mesmo lugar das letras.
        assertEquals("1234567890".map { it.toString() }, row(k, 0))
        val k2 = KeyLayout.keys(Page.SYMBOLS2)
        assertEquals(4, k2.maxOf { it.row })
        gboardSymbols2.forEachIndexed { i, r -> assertEquals(r, fromBottom(k2, i)) }
        assertEquals("1234567890".map { it.toString() }, row(k2, 0))
    }

    @Test fun nothingFromTheOldPagesIsLost() {
        // O que o Dita tinha a mais continua no "segurar".
        val all = (KeyLayout.keys(Page.SYMBOLS) + KeyLayout.keys(Page.SYMBOLS2)).flatMap { listOf(it.label) + it.variants }.toSet()
        for (c in listOf("«", "»", "…", "—", "¿", "¡", "·", "±", "→", "¶", "~", "^", "|", "<", ">", "[", "]", "{", "}", "\\", "%", "=")) {
            assertTrue("falta $c", c in all)
        }
    }

    @Test fun numbersPageHasWayBack() {
        val k = KeyLayout.keys(Page.NUMBERS)
        assertTrue(k.any { it.kind == KeyKind.TO_LETTERS })
        assertTrue((0..9).all { d -> k.any { it.label == "$d" } })
        assertEquals(3, k.maxOf { it.row })
    }
}
