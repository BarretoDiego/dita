package dev.barreto.voicekeyboard

enum class KeyKind { CHAR, SHIFT, BACKSPACE, SPACE, ENTER, TO_SYMBOLS, TO_SYMBOLS2, TO_LETTERS, TO_NUMBERS, EMOJI, NONE }

/** Tecla em unidades de "largura de tecla": a linha tem 10 de largura. */
data class Key(
    val kind: KeyKind,
    val label: String,
    val row: Int,
    val x: Float,
    val w: Float = 1f,
    val variants: List<String> = emptyList(),
    /** Legenda pequena (letras do discador: 2 ABC). */
    val sub: String? = null,
) {
    val cx: Float get() = x + w / 2
    val isLetter: Boolean get() = kind == KeyKind.CHAR && label.length == 1 && label[0] in 'a'..'z'
}

/** NUMBERS: o teclado numérico da tecla "1234" (texto livre); NUMPAD: o de campos numéricos. */
enum class Page { LETTERS, SYMBOLS, SYMBOLS2, NUMBERS, NUMPAD, PHONE }

object KeyLayout {
    const val COLS = 10f
    const val ROWS = 5

    /** Linha de números; segurando, sai o símbolo mais usado de cada um (mostrado no canto). */
    val numberSymbols: List<Pair<String, String>> = listOf("1" to "!", "2" to "@", "3" to "#", "4" to "$", "5" to "%", "6" to "&", "7" to "*", "8" to "(", "9" to ")", "0" to "-")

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

    /**
     * Nas páginas de símbolos, ! @ # $ já estão na linha de baixo: aqui o "segurar" oferece
     * expoentes e frações (a dica do canto mostra o primeiro).
     */
    val numberAlternates: List<Pair<String, List<String>>> = listOf(
        "1" to listOf("¹", "½", "⅓", "¼", "⅛"),
        "2" to listOf("²", "⅔"),
        "3" to listOf("³", "¾", "⅜"),
        "4" to listOf("⁴"),
        "5" to listOf("⁵", "⅝"),
        "6" to listOf("⁶"),
        "7" to listOf("⁷", "⅞"),
        "8" to listOf("⁸", "∞"),
        "9" to listOf("⁹"),
        "0" to listOf("⁰", "∅", "ⁿ"),
    )

    private fun numberRowAlt() = numberAlternates.mapIndexed { i, (d, v) -> Key(KeyKind.CHAR, d, 0, i.toFloat(), 1f, v) }

    /**
     * Linha de baixo das letras na ordem do Gboard (memória muscular): ?123, vírgula, emoji, espaço,
     * ponto, enter.
     */
    private fun bottomRow(toggle: Key) = listOf(
        toggle,
        Key(KeyKind.CHAR, ",", 4, 1.5f, 1f, listOf("@", "#", ";", ":")),
        Key(KeyKind.EMOJI, "", 4, 2.5f, 1f),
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

    /** Linha de baixo dos símbolos (Gboard): ABC, [esq], 1234, espaço, [dir], enter. */
    private fun symbolsBottom(row: Int, left: Key, right: Key) = listOf(
        Key(KeyKind.TO_LETTERS, "ABC", row, 0f, 1.5f),
        left.copy(row = row, x = 1.5f, w = 1f),
        Key(KeyKind.TO_NUMBERS, "1234", row, 2.5f, 1f),
        Key(KeyKind.SPACE, "Português", row, 3.5f, 4f),
        right.copy(row = row, x = 7.5f, w = 1f),
        Key(KeyKind.ENTER, "", row, 8.5f, 1.5f),
    )

    /** Caracteres que o Dita oferece além do Gboard ficam no "segurar" da tecla parecida. */
    private val symbolExtras: Map<String, List<String>> = mapOf(
        "$" to listOf("€", "£", "¥", "¢", "₿"),
        "-" to listOf("—", "–", "·"),
        "+" to listOf("±"),
        "(" to listOf("[", "{", "<"),
        ")" to listOf("]", "}", ">"),
        "/" to listOf("\\", "|"),
        "*" to listOf("★", "†"),
        "\"" to listOf("«", "»", "“", "”"),
        "'" to listOf("‘", "’"),
        "!" to listOf("¡"),
        "?" to listOf("¿"),
        "%" to listOf("‰"),
        "•" to listOf("·"),
        "§" to listOf("¶"),
        "=" to listOf("≠", "≈", "≤", "≥"),
        "<" to listOf("«", "≤", "←"),
        ">" to listOf("»", "≥", "→"),
        "^" to listOf("ˆ"),
        "°" to listOf("º", "ª"),
        "~" to listOf("≈"),
    )

    private fun symRow(chars: List<String>, row: Int, startX: Float) = charRow(chars, row, startX) { _, s -> symbolExtras[s] ?: emptyList() }

    /** Linhas do Gboard da página ?123 abaixo dos números (a de baixo é a [row] + 2). */
    private fun symbolsGboardRows(row: Int): List<Key> = buildList {
        addAll(symRow(listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"), row, 0f))
        add(Key(KeyKind.TO_SYMBOLS2, "=\\<", row + 1, 0f, 1.5f))
        addAll(symRow(listOf("*", "\"", "'", ":", ";", "!", "?"), row + 1, 1.5f))
        add(Key(KeyKind.BACKSPACE, "", row + 1, 8.5f, 1.5f))
        addAll(symbolsBottom(row + 2, Key(KeyKind.CHAR, ",", 0, 0f, 1f, listOf("@", "#", ";", ":")), Key(KeyKind.CHAR, ".", 0, 0f, 1f, listOf("…", "?", "!"))))
    }

    /** As 4 linhas do Gboard da página =\< (a primeira é a [row]). */
    private fun symbols2GboardRows(row: Int): List<Key> = buildList {
        addAll(symRow(listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "∆"), row, 0f))
        addAll(symRow(listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\"), row + 1, 0f))
        add(Key(KeyKind.TO_SYMBOLS, "?123", row + 2, 0f, 1.5f))
        addAll(symRow(listOf("%", "©", "®", "™", "✓", "[", "]"), row + 2, 1.5f))
        add(Key(KeyKind.BACKSPACE, "", row + 2, 8.5f, 1.5f))
        addAll(symbolsBottom(row + 3, Key(KeyKind.CHAR, "<", 0, 0f, 1f, symbolExtras["<"]!!), Key(KeyKind.CHAR, ">", 0, 0f, 1f, symbolExtras[">"]!!)))
    }

    /**
     * Linha a mais da ?123 (o Dita tem uma linha além do Gboard): o que mais se usa da página =\<,
     * sem trocar de página. Fica entre os números e as linhas do Gboard.
     */
    val symbolsExtraRow: List<String> = listOf("%", "~", "`", "|", "<", ">", "[", "]", "{", "}")

    /**
     * Página ?123 com a linha de números ligada: 5 linhas, a mesma altura de cada linha das letras
     * (trocar de página não mexe em nada). De baixo para cima, as 3 linhas do Gboard ficam onde
     * sempre estiveram; em cima, os números (no mesmo lugar das letras) e a linha a mais.
     */
    val symbols: List<Key> = buildList {
        addAll(numberRowAlt())
        addAll(symRow(symbolsExtraRow, 1, 0f))
        addAll(symbolsGboardRows(2))
    }

    /** Página =\< com a linha de números: os números em cima e as 4 linhas do Gboard. */
    val symbols2: List<Key> = buildList {
        addAll(numberRowAlt())
        addAll(symbols2GboardRows(1))
    }

    /** Sem a linha de números: exatamente as páginas do Gboard, em 4 linhas. */
    private val symbolsNoNumbers: List<Key> = numberRowAlt() + symbolsGboardRows(1)
    private val symbols2NoNumbers: List<Key> = symbols2GboardRows(0)

    // ---- Sem a linha de números: 4 linhas nas letras ----

    private val lettersNoNumbers: List<Key> = letters.filter { it.row > 0 }.map {
        // Sem a linha de cima, os números vão para o "segurar" da primeira linha de letras.
        if (it.row == 1 && it.isLetter) it.copy(row = 0, variants = listOf(numberSymbols["qwertyuiop".indexOf(it.label)].first) + it.variants)
        else it.copy(row = it.row - 1)
    }

    /**
     * Tecla "1234" (texto livre): números grandes como numa calculadora, com operadores ao lado e
     * ABC para voltar. Separador decimal do idioma, o outro no "segurar".
     */
    fun numbers(decimalSep: Char = localeDecimalSeparator()): List<Key> {
        val sep = decimalSep.toString()
        val otherSep = if (decimalSep == ',') "." else ","
        return buildList {
            "123".forEachIndexed { i, d -> add(pad(0, i, d.toString())) }
            add(pad(0, 3, "-", listOf("+", "×", "÷", "=", "%")))
            "456".forEachIndexed { i, d -> add(pad(1, i, d.toString())) }
            add(pad(1, 3, "", kind = KeyKind.SPACE))
            "789".forEachIndexed { i, d -> add(pad(2, i, d.toString())) }
            add(pad(2, 3, "", kind = KeyKind.BACKSPACE))
            add(pad(3, 0, "ABC", kind = KeyKind.TO_LETTERS))
            add(pad(3, 1, "0"))
            add(pad(3, 2, sep, listOf(otherSep, "/", ":")))
            add(pad(3, 3, "", kind = KeyKind.ENTER))
        }
    }

    // ---- Teclados numéricos (4 colunas de 2,5 unidades, 4 linhas) ----

    private fun pad(r: Int, c: Int, label: String, variants: List<String> = emptyList(), sub: String? = null, kind: KeyKind = KeyKind.CHAR) =
        Key(kind, label, r, c * 2.5f, 2.5f, variants, sub)

    /** Separador decimal do idioma do aparelho (pt-BR: vírgula). */
    fun localeDecimalSeparator(locale: java.util.Locale = java.util.Locale.getDefault()): Char =
        java.text.DecimalFormatSymbols.getInstance(locale).decimalSeparator

    /**
     * Números, PIN, data e hora: 1-9, 0 no meio e só os separadores que o campo aceita.
     * Número: "-" só se o campo for com sinal; separador decimal do idioma só se for decimal
     * (o outro separador no segurar); sem espaço. PIN: só dígitos. Data/hora: separadores
     * próprios e espaço (data e hora juntas), sem operadores.
     */
    fun numpad(spec: FieldSpec, decimalSep: Char = localeDecimalSeparator()): List<Key> {
        val none = { r: Int, c: Int -> pad(r, c, "", kind = KeyKind.NONE) }
        fun charOrNone(r: Int, c: Int, label: String?, variants: List<String> = emptyList()) =
            if (label.isNullOrEmpty()) none(r, c) else pad(r, c, label, variants)
        val sep = decimalSep.toString()
        val otherSep = if (decimalSep == ',') "." else ","
        // [linha 0 col 3], [linha 1 col 3], [linha 3 col 0], [linha 3 col 2]
        data class Slots(val side: Key, val mid: Key, val left: Key, val right: Key)
        val slots = when (spec.kind) {
            FieldKind.DATE -> Slots(charOrNone(0, 3, "."), pad(1, 3, "", kind = KeyKind.SPACE), charOrNone(3, 0, "/"), charOrNone(3, 2, "-"))
            FieldKind.TIME -> Slots(charOrNone(0, 3, "."), pad(1, 3, "", kind = KeyKind.SPACE), charOrNone(3, 0, ":"), none(3, 2))
            FieldKind.DATETIME -> Slots(charOrNone(0, 3, "-"), pad(1, 3, "", kind = KeyKind.SPACE), charOrNone(3, 0, "/"), charOrNone(3, 2, ":"))
            FieldKind.PIN -> Slots(none(0, 3), none(1, 3), none(3, 0), none(3, 2))
            else -> Slots(
                none(0, 3),
                none(1, 3),
                if (spec.signed) pad(3, 0, "-", listOf("+")) else none(3, 0),
                if (spec.decimal) pad(3, 2, sep, listOf(otherSep)) else none(3, 2),
            )
        }
        return buildList {
            "123".forEachIndexed { i, d -> add(pad(0, i, d.toString())) }
            add(slots.side)
            "456".forEachIndexed { i, d -> add(pad(1, i, d.toString())) }
            add(slots.mid)
            "789".forEachIndexed { i, d -> add(pad(2, i, d.toString())) }
            add(pad(2, 3, "", kind = KeyKind.BACKSPACE))
            add(slots.left)
            add(pad(3, 1, "0"))
            add(slots.right)
            add(pad(3, 3, "", kind = KeyKind.ENTER))
        }
    }

    /** Discador: letras embaixo dos números, + no 0, pausas e símbolos no segurar. */
    val phone: List<Key> = buildList {
        val subs = listOf("", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ")
        (1..9).forEach { n -> add(pad((n - 1) / 3, (n - 1) % 3, n.toString(), sub = subs[n - 1].ifEmpty { null })) }
        add(pad(0, 3, "+", listOf("-", "(", ")")))
        add(pad(1, 3, "", kind = KeyKind.SPACE))
        add(pad(2, 3, "", kind = KeyKind.BACKSPACE))
        add(pad(3, 0, "*", listOf("(", ")", ",", ";", "/", "N")))
        add(pad(3, 1, "0", listOf("+"), sub = "+"))
        add(pad(3, 2, "#", listOf("-", ".", ",", ";")))
        add(pad(3, 3, "", kind = KeyKind.ENTER))
    }

    /** Linha de baixo por tipo de campo: email ganha @ e .com, URL ganha / e .com, senha perde o emoji. */
    private fun specialBottom(keys: List<Key>, spec: FieldSpec): List<Key> {
        val bottomRow = keys.maxOf { it.row }
        val dotCom = Key(KeyKind.CHAR, ".com", bottomRow, 2.5f, 1f, listOf(".com.br", ".br", ".net", ".org", ".io", ".dev"))
        val replace: List<Key> = when (spec.kind) {
            FieldKind.EMAIL -> listOf(Key(KeyKind.CHAR, "@", bottomRow, 1.5f, 1f), dotCom)
            FieldKind.URL -> listOf(Key(KeyKind.CHAR, "/", bottomRow, 1.5f, 1f, listOf(":", "?", "&", "=", "#")), dotCom)
            FieldKind.PASSWORD, FieldKind.RAW -> listOf(Key(KeyKind.CHAR, ",", bottomRow, 1.5f, 1f, listOf("@", "#", ";", ":")), Key(KeyKind.CHAR, "-", bottomRow, 2.5f, 1f, listOf("_", "+", "=", "/")))
            else -> return keys
        }
        // Tira o emoji e a vírgula (posições 1,5 e 2,5) e põe as teclas do campo.
        return keys.filterNot { it.row == bottomRow && (it.kind == KeyKind.EMOJI || (it.kind == KeyKind.CHAR && it.label == ",")) } + replace
    }

    /**
     * Páginas de símbolos em campos sem emoji (senha, e-mail, URL, terminal): a tecla de emoji
     * vira um caractere útil para o campo, na mesma posição.
     */
    private fun symbolsFor(keys: List<Key>, spec: FieldSpec): List<Key> {
        if (spec.emoji) return keys
        val label = when (spec.kind) {
            FieldKind.EMAIL -> "@"
            FieldKind.URL -> "/"
            else -> "_"
        }
        return keys.map { if (it.kind == KeyKind.EMOJI) Key(KeyKind.CHAR, label, it.row, it.x, it.w) else it }
    }

    fun keys(page: Page, numberRow: Boolean = true, spec: FieldSpec = FieldSpec.DEFAULT, decimalSep: Char = localeDecimalSeparator()): List<Key> {
        // Senha: linha de números sempre, em todas as páginas (a altura não muda ao trocar).
        val nr = numberRow || spec.isSecret
        return when (page) {
            Page.LETTERS -> specialBottom(if (nr) letters else lettersNoNumbers, spec)
            Page.SYMBOLS -> symbolsFor(if (nr) symbols else symbolsNoNumbers, spec)
            Page.SYMBOLS2 -> symbolsFor(if (nr) symbols2 else symbols2NoNumbers, spec)
            Page.NUMBERS -> numbers(decimalSep)
            Page.NUMPAD -> numpad(spec, decimalSep)
            Page.PHONE -> phone
        }
    }

    fun rowCount(numberRow: Boolean) = if (numberRow) 5 else 4

    /** Tecla na linha [row] sob x (em unidades). Fora das teclas, pega a mais próxima. */
    fun hitRow(keys: List<Key>, ux: Float, row: Int): Key? {
        val inRow = keys.filter { it.row == row }
        return inRow.firstOrNull { ux >= it.x && ux < it.x + it.w } ?: inRow.minByOrNull { kotlin.math.abs(it.cx - ux) }
    }

    /** Centros reais das letras, com as alturas de linha do teclado na tela (unidade = largura de tecla). */
    fun letterCenters(keys: List<Key>, rowCenterY: (Int) -> Float): Map<Char, P> =
        keys.filter { it.isLetter }.associate { it.label[0] to P(it.cx, rowCenterY(it.row)) }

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
