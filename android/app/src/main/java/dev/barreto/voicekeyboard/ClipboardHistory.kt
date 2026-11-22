package dev.barreto.voicekeyboard

import org.json.JSONArray
import org.json.JSONObject

data class Clip(val id: Long, val text: String, val at: Long, val pinned: Boolean = false) {
    /** Uma linha para a prévia (quebras e espaços seguidos viram um espaço). */
    val preview: String get() = text.replace(Regex("\\s+"), " ").trim()
}

/**
 * Histórico do que foi copiado, só neste celular. Some sozinho depois de [ttlMs] (1 h); itens fixados
 * ficam até o usuário soltar. Nunca guarda o que o app marcou como sensível nem o que veio de campo de
 * senha ou de campo em modo anônimo. Nada daqui vai para o perfil sincronizado.
 * Lógica pura (relógio injetado): o serviço do teclado liga na área de transferência do Android.
 */
class ClipboardHistory(
    private val now: () -> Long = System::currentTimeMillis,
    val ttlMs: Long = TTL_MS,
    val maxItems: Int = MAX_ITEMS,
) {
    private val items = ArrayList<Clip>()
    private var nextId = 1L

    companion object {
        const val TTL_MS = 60 * 60 * 1000L
        /** Janela do chip "Colar" na barra (como no Gboard). */
        const val RECENT_MS = 2 * 60 * 1000L
        const val MAX_ITEMS = 24
        const val MAX_PINNED = 12
        /** Textos enormes ficam de fora (o histórico é para trechos, não documentos). */
        const val MAX_CHARS = 20_000

        /** Regra de privacidade: só guarda texto comum copiado fora de campo secreto ou anônimo. */
        fun shouldRecord(text: String?, sensitive: Boolean, secretField: Boolean, incognitoField: Boolean): Boolean =
            !text.isNullOrBlank() && !sensitive && !secretField && !incognitoField && text.length <= MAX_CHARS
    }

    /** Fixados primeiro (mais recentes antes), depois os outros do mais novo para o mais velho. */
    fun items(): List<Clip> {
        prune()
        return items.filter { it.pinned }.sortedByDescending { it.at } + items.filter { !it.pinned }.sortedByDescending { it.at }
    }

    /** Último copiado nos últimos 2 minutos (para o chip "Colar"), ou null. */
    fun recent(windowMs: Long = RECENT_MS): Clip? {
        prune()
        val last = items.maxByOrNull { it.at } ?: return null
        return last.takeIf { now() - it.at <= windowMs }
    }

    /** Copiou de novo o mesmo texto: sobe para o topo (mantém se estava fixado). */
    fun add(text: String): Clip? {
        if (text.isBlank() || text.length > MAX_CHARS) return null
        val t = now()
        val old = items.firstOrNull { it.text == text }
        if (old != null) items.remove(old)
        val clip = Clip(old?.id ?: nextId++, text, t, pinned = old?.pinned == true)
        items.add(clip)
        prune()
        return clip
    }

    fun setPinned(id: Long, pinned: Boolean): Boolean {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return false
        if (pinned && !items[i].pinned && items.count { it.pinned } >= MAX_PINNED) return false
        // Soltar conta como copiado agora: ainda vale 1 h a partir daqui.
        items[i] = items[i].copy(pinned = pinned, at = if (pinned) items[i].at else maxOf(items[i].at, now()))
        return true
    }

    fun remove(id: Long) {
        items.removeAll { it.id == id }
    }

    /** Apaga os não fixados. */
    fun clear() {
        items.removeAll { !it.pinned }
    }

    private fun prune() {
        val t = now()
        items.removeAll { !it.pinned && t - it.at > ttlMs }
        val loose = items.filter { !it.pinned }.sortedByDescending { it.at }
        if (loose.size > maxItems) items.removeAll(loose.drop(maxItems).toSet())
    }

    // ---------- fixados em arquivo privado do app ----------

    fun pinnedJson(): String = JSONArray().apply {
        items.filter { it.pinned }.forEach { put(JSONObject().put("text", it.text).put("at", it.at)) }
    }.toString()

    fun restorePinned(json: String) {
        runCatching {
            val arr = JSONArray(json)
            for (i in 0 until minOf(arr.length(), MAX_PINNED)) {
                val o = arr.getJSONObject(i)
                val text = o.optString("text")
                if (text.isBlank() || items.any { it.text == text }) continue
                items.add(Clip(nextId++, text, o.optLong("at", now()), pinned = true))
            }
        }
    }
}
