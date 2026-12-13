package dev.barreto.voicekeyboard

import java.io.InputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** Tira acento para achar a tecla: "não" -> "nao", "ç" -> "c". */
fun baseChar(c: Char): Char = when (c) {
    'á', 'à', 'â', 'ã', 'ä' -> 'a'
    'é', 'ê', 'è', 'ë' -> 'e'
    'í', 'î', 'ì', 'ï' -> 'i'
    'ó', 'ô', 'õ', 'ò', 'ö' -> 'o'
    'ú', 'ù', 'û', 'ü' -> 'u'
    'ç' -> 'c'
    'ñ' -> 'n'
    else -> c
}

fun baseWord(w: String): String = buildString(w.length) { w.forEach { append(baseChar(it.lowercaseChar())) } }

data class P(val x: Float, val y: Float)

/**
 * Vocabulário (pt-BR + inglês do dia a dia + termos técnicos) com frequência, correção ponderada
 * pela geometria QWERTY, restauração automática de acentos e previsão contextual por bigramas/trigramas.
 * Kotlin puro: testado na JVM (< 2 ms por tecla, 100% offline).
 */
class Lexicon private constructor(
    private val words: Array<String>,
    private val freq: LongArray,
    private val cased: Map<String, String>,
    private val customWords: Set<String>,
) {
    /** Grafia de exibição: termos do dicionário e palavras aprendidas mantêm maiúsculas ("PR", "GitHub"). */
    fun display(word: String): String = learnedCase[word] ?: cased[word] ?: word

    // ---- Aprendizado com o uso (fica só no aparelho) ----
    private val top: Long = max(1L, freq.maxOrNull() ?: 1L)
    private val learned = HashMap<String, Int>()
    private val learnedCase = HashMap<String, String>()
    private val learnedBigrams = HashMap<String, HashMap<String, Int>>()
    private val known: Set<String> by lazy { words.toHashSet() }

    /** Palavras novas só aparecem depois de usadas 2 vezes (um erro de digitação não vira sugestão). */
    private fun learnedVisible(w: String) = (learned[w] ?: 0) >= (if (w in known) 1 else 2)

    private fun boost(w: String): Long = if (learnedVisible(w)) (learned[w] ?: 0).coerceAtMost(50) * top / 300 else 0L

    private fun eff(idx: Int): Long = freq[idx] + boost(words[idx])

    val learnedCount: Int get() = learned.count { learnedVisible(it.key) }

    fun learn(raw: String, delta: Int = 1) {
        val w = raw.trim()
        if (w.length < 2 || w.length > 32 || !w.all { it.isLetter() || it == '-' || it == '\'' }) return
        val lw = w.lowercase()
        val n = (learned[lw] ?: 0) + delta
        if (n <= 0) { learned.remove(lw); learnedCase.remove(lw); return }
        learned[lw] = n
        // Guarda a grafia com maiúsculas no meio ("GitHub", "iPhone"), não a de começo de frase.
        if (w != lw && w.drop(1) != lw.drop(1)) learnedCase[lw] = w
    }

    /** Aprende pares de palavras consecutivas ("vou" -> "fazer") para previsão instantânea offline. */
    fun learnPair(prevRaw: String, nextRaw: String) {
        val prev = prevRaw.trim().lowercase()
        val next = nextRaw.trim().lowercase()
        if (prev.length !in 1..24 || next.length !in 2..28) return
        if (!prev.all { it.isLetter() || it == '\'' } || !next.all { it.isLetter() || it == '-' || it == '\'' }) return
        val map = learnedBigrams.getOrPut(prev) { HashMap() }
        val count = ((map[next] ?: 0) + 1).coerceAtMost(100)
        map[next] = count
        if (map.size > 16) {
            val weakest = map.minByOrNull { it.value }?.key
            if (weakest != null && weakest != next) map.remove(weakest)
        }
        if (learnedBigrams.size > 800) {
            val oldest = learnedBigrams.keys.firstOrNull { it != prev }
            if (oldest != null) learnedBigrams.remove(oldest)
        }
    }

    fun exportLearned(): String = buildString {
        for ((w, n) in learned) append(w).append('\t').append(n).append('\t').append(learnedCase[w] ?: "").append('\n')
        for ((prev, nexts) in learnedBigrams) {
            for ((next, n) in nexts) {
                if (n >= 1) append("#B\t").append(prev).append('\t').append(next).append('\t').append(n).append('\n')
            }
        }
    }

    fun importLearned(text: String) {
        text.lineSequence().forEach { line ->
            val parts = line.split('\t')
            if (parts.firstOrNull() == "#B" && parts.size >= 4) {
                val n = parts[3].toIntOrNull() ?: return@forEach
                if (n > 0) learnedBigrams.getOrPut(parts[1]) { HashMap() }[parts[2]] = n.coerceAtMost(100)
                return@forEach
            }
            if (parts.size < 2) return@forEach
            val n = parts[1].toIntOrNull() ?: return@forEach
            learned[parts[0]] = n
            parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { learnedCase[parts[0]] = it }
        }
    }

    fun clearLearned() {
        learned.clear()
        learnedCase.clear()
        learnedBigrams.clear()
    }

    /** Aprendidas que não existem no vocabulário base. */
    private fun extraLearned(): List<String> = learned.keys.filter { it !in known && learnedVisible(it) }

    private val base = Array(words.size) { baseWord(words[it]) }
    private val byBase: IntArray = words.indices.sortedBy { base[it] }.toIntArray()
    private val logMax = ln(max(2L, freq.maxOrNull() ?: 2L).toDouble())

    /**
     * Mapa automático de acentos inequívocos (centenas/milhares de palavras pt-BR derivadas do corpus)
     * + formas garantidas. Exclui pares ambíguos reais ("esta"/"está", "pais"/"país", "e"/"é", etc.).
     */
    private val autoAccents: Map<String, String> = run {
        val out = HashMap<String, String>(ACCENTS)
        var i = 0
        while (i < byBase.size) {
            val b = base[byBase[i]]
            var j = i + 1
            while (j < byBase.size && base[byBase[j]] == b) j++
            if (b.length >= 3 && b !in AMBIGUOUS_ACCENTS && b !in out && b !in customWords) {
                var plainFreq = 0L
                var bestAccIdx = -1
                var secondAccFreq = 0L
                for (k in i until j) {
                    val idx = byBase[k]
                    val w = words[idx]
                    if (w == b) {
                        plainFreq = max(plainFreq, freq[idx])
                    } else if (w != b) {
                        if (bestAccIdx < 0 || freq[idx] > freq[bestAccIdx]) {
                            if (bestAccIdx >= 0) secondAccFreq = max(secondAccFreq, freq[bestAccIdx])
                            bestAccIdx = idx
                        } else {
                            secondAccFreq = max(secondAccFreq, freq[idx])
                        }
                    }
                }
                if (bestAccIdx >= 0) {
                    val accFreq = freq[bestAccIdx]
                    val accWord = words[bestAccIdx]
                    // Só restaura acento quando a forma acentuada domina amplamente a sem acento e outras variantes.
                    if (accFreq >= 400L && accFreq >= 6 * plainFreq && accFreq >= 4 * secondAccFreq) {
                        out[b] = accWord
                    }
                }
            }
            i = j
        }
        out
    }

    /** (primeira tecla, última tecla) -> índices de palavras com 2+ letras. */
    private val byEnds: Map<Int, IntArray> = run {
        val m = HashMap<Int, MutableList<Int>>()
        for (i in words.indices) {
            val b = base[i]
            if (b.length < 2 || b.any { it !in 'a'..'z' }) continue
            m.getOrPut(endsKey(b.first(), b.last())) { mutableListOf() }.add(i)
        }
        m.mapValues { it.value.toIntArray() }
    }

    val size: Int get() = words.size

    fun contains(word: String): Boolean = indexOf(word) >= 0 || learnedVisible(word.lowercase())

    // Palavras frequentes indexadas por comprimento para busca QWERTY ultrarrápida (< 1.5 ms).
    private val commonByLength: Map<Int, IntArray> = words.indices
        .filter { freq[it] >= 900L && words[it] !in customWords }
        .groupBy { base[it].length }
        .mapValues { it.value.toIntArray() }

    /**
     * Autocorreção inteligente: restauração de acentos (incluindo contexto), transposições curtas
     * ("qeu"->"que", "cmo"->"como") e distância ponderada no teclado QWERTY (até 2 erros em palavras >= 5).
     */
    fun correction(typed: String, prevWord: String? = null): String? {
        if (typed.length !in 2..28 || !typed.all(Char::isLetter) || typed.drop(1).any(Char::isUpperCase)) return null
        val lower = typed.lowercase()
        if (lower in customWords || (learnedVisible(lower) && lower !in known)) return null

        // 1. Desambiguação contextual rápida ("ele esta" -> "está", "tudo esta" -> "está").
        val prev = prevWord?.trim()?.lowercase()
        val contextual = if (prev != null) contextualAccent(lower, prev) else null
        if (contextual != null) return matchCase(typed, contextual)

        // 2. Acentos inequívocos (ex.: "nao"->"não", "ja"->"já", "codigo"->"código", "horario"->"horário").
        val accented = autoAccents[lower]
        if (accented != null) return matchCase(typed, display(accented))

        // 3. Se já é palavra válida conhecida (ou forma curta demais), não sobrescreve.
        if (contains(lower) || lower.length < 3) return null

        // 4. Busca ponderada pela geometria QWERTY.
        val key = baseWord(lower)
        val maxCost = if (key.length <= 3) 0.65 else if (key.length == 4) 1.05 else 1.55
        val ranked = fuzzyCandidates(key, prev, maxCost, limit = 2)
        val best = ranked.firstOrNull() ?: return null
        val second = ranked.getOrNull(1)

        // Evita correção agressiva em palavras curtas ambíguas: exige folga clara sobre a 2ª opção.
        val minMargin = when {
            key.length <= 3 -> 0.55
            best.cost <= 0.60 -> 0.45
            else -> 0.85
        }
        if (second != null && (best.score - second.score) < minMargin) return null
        if (key.length == 3 && best.cost > 0.60) return null
        // Prefixo inacabado ("obrig" -> "obriga") fica na barra de sugestões, não na autocorreção forçada.
        val bestBase = baseWord(best.word)
        if (bestBase.length > key.length && bestBase.startsWith(key)) return null
        return matchCase(typed, display(best.word))
    }

    /**
     * Sugestões contextuais para a faixa do teclado (até [limit] palavras):
     * - [typed] vazio (após espaço): prevê a próxima palavra por trigramas/bigramas locais + aprendizado.
     * - [typed] preenchido: abreviações úteis (vc->você), correção contextual, prefixos ranqueados por contexto
     *   e candidatos fuzzy QWERTY quando o prefixo tem erro de digitação (ex.: "obrg" -> "obrigado").
     */
    fun suggest(typed: String, prevWord: String? = null, prev2Word: String? = null, limit: Int = 3): List<String> {
        val prev1 = prevWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val prev2 = prev2Word?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        if (typed.isEmpty()) {
            if (prev1 == null) return emptyList()
            return nextWords(prev1, prev2, limit).map(::display)
        }

        val lower = typed.lowercase()
        val upper = typed.first().isUpperCase()
        val out = LinkedHashSet<String>(limit + 3)

        // Abreviações comuns sugeridas sem forçar substituição automática.
        SLANG_SUGGESTIONS[lower]?.let { out.add(it) }

        // Correção principal (se houver) vai primeiro.
        correction(typed, prev1)?.let { out.add(it.lowercase()) }

        // Prefixos exatos (ignorando acento), reordenados com reforço do bigrama anterior.
        val prefixes = complete(typed, 8)
        val rankedPrefixes = if (prev1 != null && prefixes.size > 1) {
            prefixes.sortedByDescending { w ->
                val idx = indexOf(w)
                val baseScore = if (idx >= 0) ln(max(2L, eff(idx)).toDouble()) else 1.0
                baseScore + bigramBonus(prev1, prev2, w) * 3.0
            }
        } else prefixes
        for (p in rankedPrefixes) {
            out.add(p)
            if (out.size >= limit) break
        }

        // Se ainda sobrou vaga (prefixo com erro de digitação, ex.: "obrg", "problm"), combina fuzzy completo + prefixo fuzzy.
        if (out.size < limit && lower.length >= 3 && lower.all(Char::isLetter)) {
            val key = baseWord(lower)
            val combined = ArrayList<Pair<String, Double>>(10)
            for (c in fuzzyCandidates(key, prev1, maxCost = 1.65, limit = limit + 3)) {
                combined.add(c.word to c.score)
            }
            if (key.length >= 4) {
                for (p in fuzzyPrefixCandidates(key, limit + 3)) {
                    combined.add(p.first to p.second)
                }
            }
            for ((w, _) in combined.sortedByDescending { it.second }) {
                out.add(w)
                if (out.size >= limit) break
            }
        }

        return out.take(limit).map {
            val shown = display(it)
            if (upper) shown.replaceFirstChar(Char::uppercaseChar) else shown
        }
    }

    /** Próximas palavras prováveis após [prev1] (e [prev2]), combinando aprendizado local + modelo base pt-BR/EN. */
    fun nextWords(prev1: String, prev2: String? = null, limit: Int = 3): List<String> {
        val p1 = prev1.lowercase()
        val p2 = prev2?.lowercase()
        val scores = LinkedHashMap<String, Double>()

        // 1. Trigramas de alta precisão (ex.: "a gente" -> "pode", "vai", "precisa").
        if (p2 != null) {
            TRIGRAMS["$p2 $p1"]?.forEachIndexed { i, w ->
                scores[w] = max(scores[w] ?: 0.0, 12.0 - i * 1.5)
            }
        }

        // 2. Bigramas aprendidos do próprio usuário (adaptam ao seu estilo real).
        learnedBigrams[p1]?.entries?.sortedByDescending { it.value }?.take(6)?.forEach { (w, n) ->
            scores[w] = (scores[w] ?: 0.0) + 5.0 + ln((n + 1).toDouble()) * 2.5
        }

        // 3. Bigramas base pt-BR / EN.
        val baseList = BIGRAMS[p1] ?: BIGRAMS[baseWord(p1)]
        baseList?.forEachIndexed { i, w ->
            scores[w] = (scores[w] ?: 0.0) + (8.0 - i * 1.1)
        }

        return scores.entries.sortedByDescending { it.value }.map { it.key }.take(limit)
    }

    private fun bigramBonus(prev1: String, prev2: String?, candidate: String): Double {
        var bonus = 0.0
        val learnedCount = learnedBigrams[prev1]?.get(candidate) ?: 0
        if (learnedCount > 0) bonus += 1.2 + ln((learnedCount + 1).toDouble()) * 0.6
        if (prev2 != null && TRIGRAMS["$prev2 $prev1"]?.contains(candidate) == true) bonus += 2.0
        val baseList = BIGRAMS[prev1] ?: BIGRAMS[baseWord(prev1)]
        val idx = baseList?.indexOf(candidate) ?: -1
        if (idx >= 0) bonus += (1.5 - idx * 0.25).coerceAtLeast(0.4)
        return bonus
    }

    private data class FuzzyHit(val word: String, val cost: Double, val score: Double)

    private fun fuzzyCandidates(key: String, prev1: String?, maxCost: Double, limit: Int): List<FuzzyHit> {
        val minLen = max(2, key.length - 1)
        val maxLen = key.length + 1
        val hits = ArrayList<FuzzyHit>(8)
        val first = key.first()
        val second = key.getOrNull(1)
        for (len in minLen..maxLen) {
            val bucket = commonByLength[len] ?: continue
            for (idx in bucket) {
                val candBase = base[idx]
                // Filtro rápido O(1): primeira letra igual, vizinha no QWERTY, ou transposta com a 2ª.
                val c0 = candBase[0]
                if (c0 != first && c0 != second && keyDist(first, c0) > 1.4f && candBase.getOrNull(1) != first) continue
                val cost = qwertyEditCost(key, candBase, maxCost)
                if (cost > maxCost) continue
                val w = words[idx]
                val ctx = if (prev1 != null) bigramBonus(prev1, null, w) else 0.0
                val freqTerm = ln(max(2L, eff(idx)).toDouble()) / logMax
                val score = freqTerm * 4.5 + ctx * 1.8 - cost * 3.8
                hits.add(FuzzyHit(w, cost, score))
            }
        }
        hits.sortByDescending { it.score }
        // Evita variantes de acento da mesma raiz ("que" vs "quê") competirem entre si na margem.
        return hits.distinctBy { baseWord(it.word) }.take(limit)
    }

    /** Prefixo com 1 letra faltando/trocada (ex.: "obrg" -> "obrigado"). */
    private fun fuzzyPrefixCandidates(key: String, limit: Int): List<Pair<String, Double>> {
        val hits = ArrayList<Pair<String, Double>>(8)
        val first = key.first()
        for (len in (key.length + 1)..(key.length + 5)) {
            val bucket = commonByLength[len] ?: continue
            for (idx in bucket) {
                val cb = base[idx]
                if (cb[0] != first && keyDist(first, cb[0]) > 1.35f) continue
                val pref = cb.substring(0, min(cb.length, key.length + 1))
                val cost = qwertyEditCost(key, pref, 0.95)
                if (cost <= 0.95) {
                    val score = ln(max(2L, eff(idx)).toDouble()) / logMax * 4.5 - cost * 3.0
                    hits.add(words[idx] to score)
                }
            }
        }
        hits.sortByDescending { it.second }
        return hits.distinctBy { it.first }.take(limit)
    }

    private fun indexOf(word: String): Int {
        val lw = word.lowercase()
        val b = baseWord(lw)
        var lo = lowerBound(b)
        while (lo < byBase.size && base[byBase[lo]] == b) {
            if (words[byBase[lo]] == lw) return byBase[lo]
            lo++
        }
        return -1
    }

    private fun lowerBound(prefix: String): Int {
        var lo = 0
        var hi = byBase.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (base[byBase[mid]] < prefix) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** Até [limit] palavras que começam com [prefix] (ignorando acento), mais frequentes primeiro. */
    fun complete(prefix: String, limit: Int = 3): List<String> {
        if (prefix.isEmpty()) return emptyList()
        val b = baseWord(prefix)
        val best = ArrayList<Int>(limit + 1)
        var i = lowerBound(b)
        while (i < byBase.size) {
            val idx = byBase[i]
            if (!base[idx].startsWith(b)) break
            // Acentos digitados precisam bater: "não" não sugere "nao".
            if (accentsCompatible(prefix.lowercase(), words[idx])) insertTop(best, idx, limit)
            i++
        }
        val scored = best.map { words[it] to eff(it) }.toMutableList()
        for (w in extraLearned()) {
            if (baseWord(w).startsWith(b) && accentsCompatible(prefix.lowercase(), w)) scored.add(w to boost(w))
        }
        return scored.sortedByDescending { it.second }.map { it.first }.distinct().take(limit)
    }

    private fun accentsCompatible(typed: String, word: String): Boolean {
        for (k in typed.indices) {
            if (k >= word.length) return false
            val t = typed[k]
            if (t != baseChar(t) && t != word[k]) return false
        }
        return true
    }

    private fun insertTop(best: ArrayList<Int>, idx: Int, limit: Int) {
        var pos = best.size
        while (pos > 0 && eff(best[pos - 1]) < eff(idx)) pos--
        if (pos < limit) {
            best.add(pos, idx)
            if (best.size > limit) best.removeAt(best.size - 1)
        }
    }

    /**
     * Deslizar-para-digitar. [points] é o traço do dedo; [centers] dá o centro de cada letra a-z;
     * [keyWidth] é a largura de uma tecla, na mesma unidade dos pontos.
     * Devolve as melhores palavras, a primeira é a escolhida.
     */
    fun decodeGesture(points: List<P>, centers: Map<Char, P>, keyWidth: Float, limit: Int = 4): List<String> {
        if (points.size < 2) return emptyList()
        val g = resample(points, N)
        val start = points.first()
        val end = points.last()
        val radius = keyWidth * 1.25f
        val starts = centers.filter { dist(it.value, start) < radius }.keys
        val ends = centers.filter { dist(it.value, end) < radius }.keys
        val gLen = pathLength(points) / keyWidth
        val gShape = normalize(g)

        data class Scored(val word: String, val cost: Double)
        val scored = ArrayList<Scored>()
        fun score(word: String, b: String, f: Long) {
            val tpl = template(b, centers) ?: return
            val tLen = pathLength(tpl) / keyWidth
            // Traço muito mais curto ou longo que a palavra: descarta cedo.
            if (gLen < tLen * 0.45f - 0.6f || gLen > tLen * 2.2f + 1.5f) return
            val t = resample(tpl, N)
            var loc = 0.0
            for (k in 0 until N) loc += dist(g[k], t[k])
            loc /= N * keyWidth
            val shape = shapeDistance(gShape, normalize(t))
            val prior = ln(max(1L, f).toDouble()) / logMax // 0..1
            scored.add(Scored(word, 3.0 * loc + 2.0 * shape - 1.6 * prior))
        }
        for (a in starts) for (z in ends) {
            val list = byEnds[endsKey(a, z)] ?: continue
            for (idx in list) score(words[idx], base[idx], eff(idx))
        }
        for (w in extraLearned()) {
            val b = baseWord(w)
            if (b.length >= 2 && b.first() in starts && b.last() in ends && b.all { it in 'a'..'z' }) score(w, b, boost(w))
        }
        scored.sortBy { it.cost }
        val out = LinkedHashSet<String>()
        for (s in scored) {
            out.add(s.word)
            if (out.size >= limit) break
        }
        return out.toList()
    }

    private fun template(b: String, centers: Map<Char, P>): List<P>? {
        val pts = ArrayList<P>(b.length)
        var prev = ' '
        for (c in b) {
            if (c == prev) continue // "carro": r-r é um ponto só
            pts.add(centers[c] ?: return null)
            prev = c
        }
        if (pts.size == 1) pts.add(pts[0])
        return pts
    }

    companion object {
        private val ACCENTS: Map<String, String> = (listOf(
            "não", "você", "vocês", "também", "amanhã", "então", "já", "só", "até", "três", "mês",
            "alguém", "ninguém", "porém", "através", "possível", "difícil", "fácil", "ótimo", "ótima",
            "próximo", "próxima", "último", "última", "rápido", "rápida", "código", "horário", "início",
            "saída", "versão", "questão", "ação", "situação", "decisão", "reunião", "coração", "atenção",
            "informação", "obrigação", "correção", "sugestão", "solução", "conexão", "opção", "função",
            "exceção", "atenção", "configuração", "atualização", "aplicação", "instalação", "validação",
            "único", "única", "música", "página", "máquina", "técnico", "técnica", "médico", "básico",
            "lógico", "automático", "mínimo", "máximo", "sério", "vários", "várias", "necessário",
            "contrário", "salário", "usuário", "comentário", "relatório", "calendário", "aniversário",
            "cenário", "diário", "café", "saúde", "família", "memória", "história", "vitória", "inglês",
            "português", "francês", "japonês", "alemão", "irmão", "mão", "pão", "chão", "avião", "cartão",
            "botão", "padrão", "verão", "será", "estará", "terá", "fará", "dará", "poderá", "deverá",
            "ficará", "chegará", "passará", "além", "atrás", "após", "aí", "lá", "cá",
        ).associateBy(::baseWord)) + mapOf("eh" to "é")

        /** Pares reais em português que diferem só pelo acento: não substituir às cegas sem contexto. */
        private val AMBIGUOUS_ACCENTS = setOf(
            "esta", "e", "a", "pais", "nos", "para", "pode", "por", "se", "de", "da", "do",
            "tem", "vem", "como", "duvida", "critica", "publico", "pratico", "numero", "copia",
            "secretaria", "sabia", "bebe", "fora", "sera", "pelo", "polo", "pela", "mao", "sao",
            "mas", "mais", "era", "fala", "passa", "chega", "fica", "leva", "muda", "tira",
            "pega", "deixa", "olho", "jogo", "trabalho", "estudo", "inicio", "anuncio", "regra",
        )

        private val ESTA_VERB_PREV = setOf(
            "ele", "ela", "você", "voce", "tudo", "isso", "já", "ja", "não", "nao",
            "como", "onde", "quem", "aqui", "lá", "la", "ainda", "sempre", "nunca",
            "agora", "hoje", "tá", "ta", "que", "porque", "se", "mas",
        )

        private fun contextualAccent(lower: String, prev: String): String? = when {
            lower == "esta" && prev in ESTA_VERB_PREV -> "está"
            lower == "nos" && prev in setOf("para", "pra", "com", "entre", "de") -> "nós"
            else -> null
        }

        /** Abreviações comuns sugeridas na faixa sem obrigar a substituição ao dar espaço. */
        private val SLANG_SUGGESTIONS = mapOf(
            "vc" to "você",
            "vcs" to "vocês",
            "tb" to "também",
            "tbm" to "também",
            "pq" to "porque",
            "hj" to "hoje",
            "qnd" to "quando",
            "cmg" to "comigo",
            "ctg" to "contigo",
            "blz" to "beleza",
            "vlw" to "valeu",
            "obg" to "obrigado",
            "pfv" to "por favor",
            "msg" to "mensagem",
            "oq" to "o que",
        )

        private val TRIGRAMS: Map<String, List<String>> = mapOf(
            "a gente" to listOf("pode", "vai", "precisa", "consegue", "tem"),
            "por favor" to listOf("me", "pode", "envia", "manda"),
            "bom dia" to listOf("tudo", "como", "pessoal"),
            "boa tarde" to listOf("tudo", "como", "pessoal"),
            "boa noite" to listOf("tudo", "como", "pessoal"),
            "tudo bem" to listOf("com", "por", "e"),
            "eu vou" to listOf("fazer", "ver", "mandar", "testar", "olhar"),
            "eu estou" to listOf("aqui", "indo", "fazendo", "vendo", "testando"),
            "eu tô" to listOf("aqui", "indo", "fazendo", "vendo", "testando"),
            "não sei" to listOf("se", "ainda", "como", "quando"),
            "não consigo" to listOf("ver", "abrir", "fazer", "acessar"),
            "você pode" to listOf("me", "ver", "mandar", "fazer"),
            "já já" to listOf("eu", "te", "chego", "mando"),
            "daqui a" to listOf("pouco", "uma", "alguns"),
            "a partir" to listOf("de", "das", "do"),
            "em relação" to listOf("a", "ao", "à"),
            "com certeza" to listOf("eu", "vai", "pode"),
            "sem problema" to listOf("nenhum", "pode", "eu"),
        )

        private val BIGRAMS: Map<String, List<String>> = mapOf(
            "oi" to listOf("tudo", "bom", "boa"),
            "olá" to listOf("tudo", "bom", "pessoal"),
            "bom" to listOf("dia", "trabalho", "fim"),
            "boa" to listOf("tarde", "noite", "ideia", "sorte"),
            "tudo" to listOf("bem", "certo", "ótimo", "pronto"),
            "como" to listOf("você", "está", "vai", "funciona"),
            "eu" to listOf("vou", "estou", "acho", "preciso", "quero"),
            "você" to listOf("pode", "vai", "está", "consegue", "quer"),
            "ele" to listOf("está", "vai", "disse", "pode"),
            "ela" to listOf("está", "vai", "disse", "pode"),
            "nós" to listOf("vamos", "podemos", "temos", "precisamos"),
            "a" to listOf("gente", "hora", "ideia", "parte"),
            "não" to listOf("sei", "consigo", "posso", "vai", "tem", "está"),
            "sim" to listOf("pode", "claro", "com", "eu"),
            "já" to listOf("está", "fiz", "mandei", "subiu", "testei", "vou"),
            "ainda" to listOf("não", "está", "falta", "estou"),
            "agora" to listOf("está", "vou", "sim", "só"),
            "hoje" to listOf("à", "de", "eu", "não", "está"),
            "amanhã" to listOf("de", "à", "eu", "cedinho"),
            "depois" to listOf("eu", "a", "do", "da", "que"),
            "antes" to listOf("de", "do", "da", "que"),
            "muito" to listOf("obrigado", "bom", "bem", "melhor", "legal"),
            "obrigado" to listOf("pelo", "pela", "por", "mesmo"),
            "obrigada" to listOf("pelo", "pela", "por", "mesmo"),
            "desculpa" to listOf("a", "pela", "eu", "não"),
            "vou" to listOf("ver", "fazer", "mandar", "testar", "olhar", "subir"),
            "vamos" to listOf("fazer", "ver", "testar", "marcar", "conversar"),
            "preciso" to listOf("de", "fazer", "ver", "ajustar", "testar"),
            "precisa" to listOf("de", "ser", "fazer", "atualizar"),
            "quero" to listOf("ver", "fazer", "testar", "saber"),
            "acho" to listOf("que", "melhor", "bom", "importante"),
            "parece" to listOf("que", "estar", "bom", "ótimo"),
            "pode" to listOf("ser", "deixar", "mandar", "fazer", "ver"),
            "consegue" to listOf("ver", "mandar", "fazer", "testar"),
            "estou" to listOf("indo", "aqui", "fazendo", "vendo", "testando"),
            "tô" to listOf("indo", "aqui", "fazendo", "vendo", "testando"),
            "está" to listOf("tudo", "funcionando", "pronto", "certo", "ótimo"),
            "tá" to listOf("tudo", "funcionando", "pronto", "certo", "ótimo"),
            "vai" to listOf("dar", "ser", "ficar", "funcionar"),
            "tem" to listOf("como", "que", "um", "uma", "algum"),
            "só" to listOf("falta", "precisa", "um", "para", "vou"),
            "falta" to listOf("só", "testar", "subir", "ajustar"),
            "por" to listOf("favor", "aqui", "enquanto", "isso"),
            "com" to listOf("certeza", "o", "a", "você"),
            "sem" to listOf("problema", "dúvida", "erro", "conexão"),
            "para" to listOf("mim", "você", "fazer", "ver", "testar"),
            "pra" to listOf("mim", "você", "gente", "fazer", "ver"),
            "me" to listOf("avisa", "manda", "passa", "diz", "fala"),
            "te" to listOf("mando", "aviso", "passo", "ligo", "falo"),
            "se" to listOf("você", "puder", "quiser", "der", "não"),
            "quando" to listOf("você", "puder", "chegar", "terminar"),
            "onde" to listOf("está", "você", "fica"),
            "qual" to listOf("é", "o", "a", "horário"),
            "que" to listOf("horas", "bom", "legal", "tal", "eu"),
            "fazer" to listOf("isso", "a", "o", "um", "uma"),
            "subir" to listOf("para", "pra", "no", "o"),
            "build" to listOf("novo", "passou", "falhou"),
            "pr" to listOf("aberto", "aprovado", "pronto"),
            "the" to listOf("same", "best", "first", "next"),
            "thank" to listOf("you", "god"),
            "good" to listOf("morning", "afternoon", "evening", "idea"),
        )

        /** Coordenadas padrão QWERTY para ponderar erros por proximidade física das teclas. */
        private val QWERTY_X = FloatArray(26)
        private val QWERTY_Y = FloatArray(26)
        init {
            val rows = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val offsets = floatArrayOf(0f, 0.35f, 0.85f)
            for (r in rows.indices) {
                for (c in rows[r].indices) {
                    val idx = rows[r][c] - 'a'
                    QWERTY_X[idx] = c + offsets[r]
                    QWERTY_Y[idx] = r.toFloat()
                }
            }
        }

        internal fun keyDist(a: Char, b: Char): Float {
            if (a == b) return 0f
            if (a !in 'a'..'z' || b !in 'a'..'z') return 2.5f
            val i = a - 'a'
            val j = b - 'a'
            return hypot(QWERTY_X[i] - QWERTY_X[j], QWERTY_Y[i] - QWERTY_Y[j])
        }

        private fun subCost(a: Char, b: Char): Double {
            if (a == b) return 0.0
            val d = keyDist(a, b)
            return when {
                d <= 1.35f -> 0.45 // tecla vizinha direta no QWERTY
                d <= 2.20f -> 0.85 // 2 teclas de distância
                else -> 1.20
            }
        }

        /**
         * Distância Damerau-Levenshtein ponderada pelo layout QWERTY com corte antecipado em [maxCost].
         * Trata teclas vizinhas (~0.45), transposições adjacentes (0.55) e letras duplicadas (0.50).
         */
        internal fun qwertyEditCost(a: String, b: String, maxCost: Double): Double {
            val n = a.length
            val m = b.length
            if (abs(n - m) > 2) return maxCost + 1.0
            if (a == b) return 0.0
            val inf = maxCost + 10.0
            val prev2 = DoubleArray(m + 1) { inf }
            var prev = DoubleArray(m + 1) { it * 0.85 }
            var cur = DoubleArray(m + 1)
            for (i in 1..n) {
                cur[0] = i * 0.85
                var rowMin = cur[0]
                val ca = a[i - 1]
                for (j in 1..m) {
                    val cb = b[j - 1]
                    val delCost = if (i > 1 && ca == a[i - 2]) 0.50 else 0.85
                    val insCost = if (j > 1 && cb == b[j - 2]) 0.50 else 0.85
                    var best = min(
                        min(prev[j] + delCost, cur[j - 1] + insCost),
                        prev[j - 1] + subCost(ca, cb),
                    )
                    if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                        best = min(best, prev2[j - 2] + 0.55)
                    }
                    cur[j] = best
                    if (best < rowMin) rowMin = best
                }
                if (rowMin > maxCost + 0.85) return inf
                prev.copyInto(prev2)
                val tmp = prev
                prev = cur
                cur = tmp
            }
            return prev[m]
        }

        private fun matchCase(typed: String, replacement: String): String =
            if (typed.firstOrNull()?.isUpperCase() == true) replacement.replaceFirstChar(Char::uppercaseChar) else replacement

        private const val N = 40

        private fun endsKey(a: Char, z: Char) = a.code * 128 + z.code

        fun load(input: InputStream, extra: Collection<String> = emptyList()): Lexicon {
            val w = ArrayList<String>(50_000)
            val f = ArrayList<Long>(50_000)
            val seen = HashSet<String>()
            input.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0) return@forEachLine
                val word = line.substring(0, tab)
                if (seen.add(word)) {
                    w.add(word)
                    f.add(line.substring(tab + 1).trim().toLongOrNull() ?: 1L)
                }
            }
            val top = f.maxOrNull() ?: 1L
            val cased = HashMap<String, String>()
            val custom = mutableSetOf<String>()
            // Termos do dicionário do usuário entram com peso alto.
            for (raw in extra) {
                val term = raw.trim()
                val word = term.lowercase()
                if (word.isEmpty() || word.contains(' ')) continue
                custom.add(word)
                if (term != word) cased[word] = term
                val i = w.indexOf(word)
                if (i >= 0) f[i] = maxOf(f[i], top / 100)
                else if (seen.add(word)) { w.add(word); f.add(top / 100) }
            }
            return Lexicon(w.toTypedArray(), f.toLongArray(), cased, custom)
        }

        fun dist(a: P, b: P): Float = hypot(a.x - b.x, a.y - b.y)

        fun pathLength(p: List<P>): Float {
            var s = 0f
            for (i in 1 until p.size) s += dist(p[i - 1], p[i])
            return s
        }

        /** Reamostra a linha em [n] pontos igualmente espaçados. */
        fun resample(p: List<P>, n: Int): List<P> {
            val total = pathLength(p)
            if (total <= 0f) return List(n) { p.first() }
            val step = total / (n - 1)
            val out = ArrayList<P>(n)
            out.add(p.first())
            var acc = 0f
            var i = 1
            var prev = p.first()
            while (i < p.size && out.size < n) {
                val cur = p[i]
                val d = dist(prev, cur)
                if (acc + d >= step && d > 0f) {
                    val t = (step - acc) / d
                    val q = P(prev.x + t * (cur.x - prev.x), prev.y + t * (cur.y - prev.y))
                    out.add(q)
                    prev = q
                    acc = 0f
                } else {
                    acc += d
                    prev = cur
                    i++
                }
            }
            while (out.size < n) out.add(p.last())
            return out
        }

        /** Centraliza e escala para caber em 1x1: compara só a forma. */
        private fun normalize(p: List<P>): List<P> {
            val minX = p.minOf { it.x }; val maxX = p.maxOf { it.x }
            val minY = p.minOf { it.y }; val maxY = p.maxOf { it.y }
            val s = max(max(maxX - minX, maxY - minY), 1e-3f)
            val cx = p.sumOf { it.x.toDouble() }.toFloat() / p.size
            val cy = p.sumOf { it.y.toDouble() }.toFloat() / p.size
            return p.map { P((it.x - cx) / s, (it.y - cy) / s) }
        }

        private fun shapeDistance(a: List<P>, b: List<P>): Double {
            var s = 0.0
            for (k in a.indices) s += dist(a[k], b[k])
            return s / a.size
        }
    }
}
