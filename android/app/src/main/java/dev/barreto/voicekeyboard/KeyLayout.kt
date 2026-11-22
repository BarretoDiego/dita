package dev.barreto.voicekeyboard

enum class KeyKind { CHAR, SHIFT, BACKSPACE, SPACE, ENTER, TO_SYMBOLS, TO_SYMBOLS2, TO_LETTERS, EMOJI }

/** Tecla em unidades de "largura de tecla": a linha tem 10 de largura. */
data class Key(
    val kind: KeyKind,
    val label: String,
    val row: Int,
    val x: Float,
    val w: Float = 1f,
    val variants: List<String> = emptyList(),
) {
    val cx: Float get() = x + w / 2
    val isLetter: Boolean get() = kind == KeyKind.CHAR && label.length == 1 && label[0] in 'a'..'z'
}

enum class Page { LETTERS, SYMBOLS, SYMBOLS2 }

object KeyLayout {
    const val COLS = 10f
    const val ROWS = 5

    /** Linha de números; segurando, sai o símbolo mais usado de cada um (mostrado no canto). */
    val numberSymbols = listOf("1" to "!", "2" to "@", "3" to "#", "4" to "$", "5" to "%", "6" to "&", "7" to "*", "8" to "(", "9" to ")", "0" to "-")

    private val accents = mapOf(
        "a" to listOf("á", "ã", "à", "â"),
        "e" to listOf("é", "ê", "è"),
        "i" to listOf("í", "î"),
        "o" to listOf("ó", "õ", "ô"),
        "u" to listOf("ú", "ü"),
        "c" to listOf("ç"),
        "n" to listOf("ñ"),
    )

    private fun charRow(chars: List<String>, row: Int, startX: Float, variants: (Int, String) -> List<String> = { _, _ -> emptyList() }) =
        chars.mapIndexed { i, s -> Key(KeyKind.CHAR, s, row, startX + i, 1f, variants(i, s)) }

    private fun numberRow() = numberSymbols.mapIndexed { i, (d, sym) -> Key(KeyKind.CHAR, d, 0, i.toFloat(), 1f, listOf(sym)) }

    private fun bottomRow(toggle: Key) = listOf(
        toggle,
        Key(KeyKind.EMOJI, "", 4, 1.5f, 1f),
        Key(KeyKind.CHAR, ",", 4, 2.5f, 1f, listOf("@", "#", ";", ":")),
        Key(KeyKind.SPACE, "Português", 4, 3.5f, 4f),
        Key(KeyKind.CHAR, ".", 4, 7.5f, 1f, listOf("?", "!", ",", ":", ";", "…")),
        Key(KeyKind.ENTER, "", 4, 8.5f, 1.5f),
    )

    val letters: List<Key> = buildList {
        addAll(numberRow())
        addAll(charRow("qwertyuiop".map { it.toString() }, 1, 0f) { _, s -> accents[s] ?: emptyList() })
        addAll(charRow("asdfghjkl".map { it.toString() }, 2, 0.5f) { _, s -> accents[s] ?: emptyList() })
        add(Key(KeyKind.SHIFT, "", 3, 0f, 1.5f))
        addAll(charRow("zxcvbnm".map { it.toString() }, 3, 1.5f) { _, s -> accents[s] ?: emptyList() })
        add(Key(KeyKind.BACKSPACE, "", 3, 8.5f, 1.5f))
        addAll(bottomRow(Key(KeyKind.TO_SYMBOLS, "?123", 4, 0f, 1.5f)))
    }

    val symbols: List<Key> = buildList {
        addAll(numberRow())
        addAll(charRow(listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"), 1, 0f))
        addAll(charRow(listOf("%", "=", "*", "\"", "'", ":", ";", "!", "?", "~"), 2, 0f))
        add(Key(KeyKind.TO_SYMBOLS2, "=\\<", 3, 0f, 1.5f))
        addAll(charRow(listOf("[", "]", "{", "}", "<", ">", "|"), 3, 1.5f))
        add(Key(KeyKind.BACKSPACE, "", 3, 8.5f, 1.5f))
        addAll(bottomRow(Key(KeyKind.TO_LETTERS, "ABC", 4, 0f, 1.5f)))
    }

    val symbols2: List<Key> = buildList {
        addAll(numberRow())
        addAll(charRow(listOf("`", "^", "€", "£", "¥", "°", "•", "§", "¶", "\\"), 1, 0f))
        addAll(charRow(listOf("©", "®", "™", "«", "»", "…", "—", "¿", "¡", "·"), 2, 0f))
        add(Key(KeyKind.TO_SYMBOLS, "?123", 3, 0f, 1.5f))
        addAll(charRow(listOf("±", "×", "÷", "√", "π", "∆", "→"), 3, 1.5f))
        add(Key(KeyKind.BACKSPACE, "", 3, 8.5f, 1.5f))
        addAll(bottomRow(Key(KeyKind.TO_LETTERS, "ABC", 4, 0f, 1.5f)))
    }

    fun keys(page: Page) = when (page) {
        Page.LETTERS -> letters
        Page.SYMBOLS -> symbols
        Page.SYMBOLS2 -> symbols2
    }

    /** Tecla sob o ponto (em unidades: x 0..10, y 0..4). Fora das teclas, pega a mais próxima da linha. */
    fun hit(keys: List<Key>, ux: Float, uy: Float): Key? {
        val row = uy.toInt().coerceIn(0, ROWS - 1)
        val inRow = keys.filter { it.row == row }
        return inRow.firstOrNull { ux >= it.x && ux < it.x + it.w }
            ?: inRow.minByOrNull { kotlin.math.abs(it.cx - ux) }
    }

    /** Centros das letras, com a altura da linha em unidades de largura ([rowAspect] = altura/largura). */
    fun letterCenters(rowAspect: Float): Map<Char, P> =
        letters.filter { it.isLetter }.associate { it.label[0] to P(it.cx, (it.row + 0.5f) * rowAspect) }
}
