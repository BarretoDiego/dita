package dev.barreto.voicekeyboard

import java.util.ArrayDeque

enum class CompleteEngine(val wire: String, val label: String, val detail: String) {
    AUTO("auto", "Automático", "Gemini Flash-Lite → Codex → Local (Ollama)"),
    LOCAL("local", "Local", "Micro-modelo local (Ollama) → Gemini → Codex"),
    CODEX("codex", "Codex", "Codex rápido → Gemini → Local"),
    OFF("off", "Só offline", "Apenas autocorretor e bigramas no aparelho");

    companion object {
        fun fromWire(w: String?): CompleteEngine = entries.firstOrNull { it.wire == w } ?: AUTO
    }
}

data class CompleteRequest(
    val before: String,
    val after: String,
    val word: String,
    val recent: List<String>,
    val app: String,
    val appName: String = "",
    val fieldAction: String = "",
    val fieldLabel: String = "",
    val hint: String = "",
    val vocab: List<String> = emptyList(),
    val language: String = "pt-BR",
    val mode: String = "auto",
)

data class CompleteResult(
    val fix: String = "",
    val words: List<String> = emptyList(),
    val phrases: List<String> = emptyList(),
    val source: String = "",
    val elapsedMs: Long = 0L,
)

/**
 * Memória curta de sessão em RAM por aplicativo (últimas mensagens enviadas pelo usuário).
 * Nunca grava em disco e ignora campos de senha/sensíveis.
 */
class SessionMemory(private val now: () -> Long = System::currentTimeMillis) {
    private data class Entry(val text: String, val at: Long)
    private val byApp = HashMap<String, ArrayDeque<Entry>>()

    fun remember(pkg: String, text: String) {
        val clean = text.trim().replace(Regex("\\s+"), " ").take(200)
        if (pkg.isBlank() || clean.length < 4) return
        val q = byApp.getOrPut(pkg) { ArrayDeque() }
        if (q.peekLast()?.text == clean) return
        q.addLast(Entry(clean, now()))
        while (q.size > MAX_PER_APP) q.removeFirst()
        prune(q)
    }

    fun recentFor(pkg: String): List<String> {
        val q = byApp[pkg] ?: return emptyList()
        prune(q)
        return q.map { it.text }
    }

    private fun prune(q: ArrayDeque<Entry>) {
        val cutoff = now() - TTL_MS
        while (q.isNotEmpty() && q.peekFirst()!!.at < cutoff) q.removeFirst()
    }

    companion object {
        private const val MAX_PER_APP = 5
        private const val TTL_MS = 15 * 60_000L
    }
}

object SmartComplete {
    data class CursorContext(val current: String, val prev1: String?, val prev2: String?)

    /** Extrai (palavraAtual, palavraAnterior, penúltimaPalavra) do texto antes do cursor. */
    fun cursorContext(before: String): CursorContext {
        if (before.isEmpty()) return CursorContext("", null, null)
        var i = before.length
        while (i > 0 && (before[i - 1].isLetter() || before[i - 1] == '\'')) i--
        val current = before.substring(i)
        // Só usa palavras anteriores na mesma frase (para em pontuação forte ou quebra de linha).
        val head = before.substring(0, i)
        if (head.trimEnd().lastOrNull()?.let { it in ".!?\n" } == true) {
            return CursorContext(current, null, null)
        }
        val tokens = head.split(Regex("[^\\p{L}']+")).filter { it.isNotEmpty() }
        val prev1 = tokens.lastOrNull()
        val prev2 = if (tokens.size >= 2) tokens[tokens.size - 2] else null
        return CursorContext(current, prev1, prev2)
    }

    /**
     * Se o usuário continuou digitando exatamente o começo de uma frase sugerida,
     * mantém a sugestão instantaneamente aparando o que já foi digitado (0 ms, sem nova chamada).
     */
    fun trimForTyped(phrases: List<String>, baseBefore: String, currentBefore: String): List<String> {
        if (phrases.isEmpty() || !currentBefore.startsWith(baseBefore)) return emptyList()
        val typed = currentBefore.substring(baseBefore.length)
        if (typed.isEmpty()) return phrases
        val typedLow = typed.lowercase()
        return phrases.mapNotNull { phrase ->
            val pLow = phrase.lowercase()
            if (pLow.startsWith(typedLow)) {
                phrase.substring(typed.length).takeIf { it.isNotBlank() }
            } else {
                // Tolera diferença de acento no prefixo digitado (ex.: "amanha" batendo com "amanhã de manhã").
                if (phrase.length >= typed.length && baseWord(phrase.substring(0, typed.length)) == baseWord(typed)) {
                    phrase.substring(typed.length).takeIf { it.isNotBlank() }
                } else null
            }
        }
    }

    /** Calcula o texto exato a inserir ao aceitar uma frase sugerida, garantindo espaçamento natural e sem duplicar palavra parcial. */
    fun textToInsert(before: String, phrase: String, isTrimmed: Boolean = false): String {
        if (isTrimmed) return phrase
        val clean = phrase.trimStart()
        if (clean.isEmpty()) return ""
        // Se há uma palavra parcial no cursor (ex.: "eu qu") e a frase veio completa ("quero ver"),
        // remove o prefixo já digitado ("qu") para não duplicar ("eu qu quero ver").
        val partial = cursorContext(before).current
        if (partial.isNotEmpty() && !before.last().isWhitespace()) {
            val cleanLow = clean.lowercase()
            val partLow = partial.lowercase()
            if (cleanLow.startsWith(partLow)) {
                return clean.substring(partial.length)
            }
            if (clean.length >= partial.length && baseWord(clean.substring(0, partial.length)) == baseWord(partial)) {
                return clean.substring(partial.length)
            }
        }
        val startsPunct = clean.first() in ".,;:!?…)]}"
        val needsSpace = before.isNotEmpty() && !before.last().isWhitespace() && !startsPunct &&
            before.last() !in "([{\"“'"
        return if (needsSpace) " $clean" else clean
    }
}
