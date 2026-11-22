package dev.barreto.voicekeyboard

import java.io.InputStream

data class Emoji(val char: String, val group: Int, val name: String, val keywords: List<String>, val tones: List<String>)

/**
 * Emojis do Unicode 16 com nomes e palavras-chave em português (CLDR).
 * Serve o painel, a busca ("kkk" acha 😂) e a sugestão de emoji enquanto você digita.
 */
class EmojiData private constructor(val all: List<Emoji>) {
    val byGroup: List<List<Emoji>> = (0 until GROUPS.size).map { g -> all.filter { it.group == g } }
    private val byChar = all.associateBy { it.char }
    private val keywordIndex: Map<String, List<Emoji>> = buildMap<String, MutableList<Emoji>> {
        for (e in all) for (k in (e.keywords + e.name)) {
            for (token in k.split(' ')) {
                val t = baseWord(token)
                if (t.length >= 2) getOrPut(t) { mutableListOf() }.let { if (e !in it) it.add(e) }
            }
        }
    }

    fun find(char: String): Emoji? = byChar[char]

    /** Busca por nome ou palavra-chave, sem acento. Nome exato primeiro. */
    fun search(query: String, limit: Int = 60): List<Emoji> {
        val q = baseWord(query.trim())
        if (q.isEmpty()) return emptyList()
        return all.asSequence()
            .mapNotNull { e ->
                val name = baseWord(e.name)
                val kws = e.keywords.map(::baseWord)
                val score = when {
                    name == q || kws.any { it == q } -> 0
                    name.startsWith(q) || kws.any { it.startsWith(q) } -> 1
                    name.contains(q) || kws.any { it.contains(q) } -> 2
                    else -> -1
                }
                if (score < 0) null else score to e
            }
            .sortedBy { it.first }
            .map { it.second }
            .take(limit)
            .toList()
    }

    /** Emojis para a palavra que acabou de ser digitada ("pizza" -> 🍕). Só correspondência exata. */
    fun forWord(word: String, limit: Int = 2): List<Emoji> =
        keywordIndex[baseWord(word)]?.take(limit) ?: emptyList()

    companion object {
        /** Ordem das abas (igual ao arquivo). */
        val GROUPS = listOf("Carinhas", "Pessoas", "Animais e natureza", "Comida", "Viagem e lugares", "Atividades", "Objetos", "Símbolos", "Bandeiras")
        val GROUP_ICONS = listOf("😀", "👋", "🐻", "🍔", "🚗", "⚽", "💡", "❤️", "🏳️")

        fun load(input: InputStream, hasGlyph: (String) -> Boolean = { true }): EmojiData {
            val list = ArrayList<Emoji>(2000)
            input.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                val p = line.split('\t')
                if (p.size < 5) return@forEachLine
                // Esconde emojis que a fonte do celular ainda não desenha.
                if (!hasGlyph(p[1])) return@forEachLine
                list.add(
                    Emoji(
                        char = p[1],
                        group = p[0].toIntOrNull() ?: 0,
                        name = p[2],
                        keywords = if (p[3].isEmpty()) emptyList() else p[3].split('|'),
                        tones = if (p[4].isEmpty()) emptyList() else p[4].split(',').filter(hasGlyph),
                    ),
                )
            }
            return EmojiData(list)
        }
    }
}
