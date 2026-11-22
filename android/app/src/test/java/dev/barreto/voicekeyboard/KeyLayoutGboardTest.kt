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

    @Test fun symbolsPageMatchesGboard() {
        val k = KeyLayout.keys(Page.SYMBOLS)
        assertEquals("1234567890".map { it.toString() }, row(k, 0))
        assertEquals(listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"), row(k, 1))
        assertEquals(listOf("=\\<", "*", "\"", "'", ":", ";", "!", "?", "⌫"), row(k, 2))
        assertEquals(listOf("ABC", ",", "1234", "␣", ".", "↵"), row(k, 3))
    }

    @Test fun symbols2PageMatchesGboard() {
        val k = KeyLayout.keys(Page.SYMBOLS2)
        assertEquals(listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "∆"), row(k, 0))
        assertEquals(listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\"), row(k, 1))
        assertEquals(listOf("?123", "%", "©", "®", "™", "✓", "[", "]", "⌫"), row(k, 2))
        assertEquals(listOf("ABC", "<", "1234", "␣", ">", "↵"), row(k, 3))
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
