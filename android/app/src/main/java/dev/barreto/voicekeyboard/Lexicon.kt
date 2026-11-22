package dev.barreto.voicekeyboard

import java.io.InputStream
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max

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
 * Vocabulário (pt-BR + inglês do dia a dia + termos técnicos) com frequência.
 * Serve a sugestão por prefixo e a decodificação do deslizar-para-digitar.
 * Kotlin puro: testado na JVM.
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

    fun exportLearned(): String = buildString {
        for ((w, n) in learned) append(w).append('\t').append(n).append('\t').append(learnedCase[w] ?: "").append('\n')
    }

    fun importLearned(text: String) {
        text.lineSequence().forEach { line ->
            val parts = line.split('\t')
            if (parts.size < 2) return@forEach
            val n = parts[1].toIntOrNull() ?: return@forEach
            learned[parts[0]] = n
            parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { learnedCase[parts[0]] = it }
        }
    }

    fun clearLearned() { learned.clear(); learnedCase.clear() }

    /** Aprendidas que não existem no vocabulário base. */
    private fun extraLearned(): List<String> = learned.keys.filter { it !in known && learnedVisible(it) }

    private val base = Array(words.size) { baseWord(words[it]) }
    private val byBase: IntArray = words.indices.sortedBy { base[it] }.toIntArray()
    private val logMax = ln(max(2L, freq.maxOrNull() ?: 2L).toDouble())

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

    // O corpus também contém grafias informais frequentes. Só estas formas inequívocas
    // podem substituir uma entrada já conhecida ("esta" e "está" continuam distintas).
    private val commonByLength = words.indices.filter { freq[it] >= 2500L && words[it] !in customWords }.groupBy { base[it].length }

    fun correction(typed: String): String? {
        if (typed.length !in 3..28 || !typed.all(Char::isLetter) || typed.drop(1).any(Char::isUpperCase)) return null
        val lower = typed.lowercase()
        if (lower in customWords || learnedVisible(lower) && lower !in known) return null
        val candidate = ACCENTS[lower] ?: run {
            if (contains(lower) || lower.length < 4) return null
            val key = baseWord(lower)
            var best = -1
            var second = 0L
            for (length in key.length - 1..key.length + 1) {
                for (idx in commonByLength[length].orEmpty()) {
                    if (!oneEdit(key, base[idx])) continue
                    if (best < 0 || freq[idx] > freq[best]) {
                        if (best >= 0) second = freq[best]
                        best = idx
                    } else second = maxOf(second, freq[idx])
                }
            }
            if (best < 0 || freq[best] < 4 * second) return null
            display(words[best])
        }
        return if (typed.first().isUpperCase()) candidate.replaceFirstChar(Char::uppercaseChar) else candidate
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
        private val ACCENTS = listOf("não", "você", "vocês", "também", "amanhã", "então",
            "alguém", "ninguém", "porém", "através", "possível", "difícil", "fácil", "reunião",
            "coração", "atenção", "informação", "obrigação", "correção", "sugestão").associateBy(::baseWord)

        /** Uma troca, inserção, remoção ou transposição adjacente. */
        private fun oneEdit(a: String, b: String): Boolean {
            val n = minOf(a.length, b.length)
            var i = 0
            while (i < n && a[i] == b[i]) i++
            if (i == n) return true
            if (a.length < b.length) return a.regionMatches(i, b, i + 1, n - i)
            if (a.length > b.length) return a.regionMatches(i + 1, b, i, n - i)
            if (a.regionMatches(i + 1, b, i + 1, n - i - 1)) return true
            return i + 1 < n && a[i] == b[i + 1] && a[i + 1] == b[i] &&
                a.regionMatches(i + 2, b, i + 2, n - i - 2)
        }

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
