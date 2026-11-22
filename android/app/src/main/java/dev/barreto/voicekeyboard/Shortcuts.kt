package dev.barreto.voicekeyboard

import org.json.JSONArray
import org.json.JSONObject

/**
 * Atalhos do teclado: catálogo, o que cada campo permite e a escolha do usuário (quais ligados, em que
 * ordem, quais ficam na barra). Lógica pura, sem Android: os testes rodam na JVM.
 */
enum class ShortcutId(
    val wire: String,
    /** Rótulo curto do quadradinho no painel. */
    val label: String,
    /** Nome nas configurações (pode ser mais longo que o rótulo). */
    val title: String,
    val detail: String,
) {
    PASTE("paste", "Colar", "Colar", "O que está copiado agora"),
    CLIPBOARD("clipboard", "Copiados", "Copiados", "O que você copiou na última hora"),
    COPY("copy", "Copiar", "Copiar", "O texto selecionado"),
    CUT("cut", "Recortar", "Recortar", "Copia e apaga a seleção"),
    SELECT_ALL("selectAll", "Selecionar tudo", "Selecionar tudo", "Todo o texto do campo"),
    UNDO("undo", "Desfazer", "Desfazer", "Volta a última edição"),
    REDO("redo", "Refazer", "Refazer", "Refaz o que foi desfeito"),
    CURSOR("cursor", "Cursor", "Mover o cursor", "Setas, início, fim e seleção"),
    CAMERA("camera", "Câmera", "Câmera", "Tira uma foto e envia como imagem"),
    GALLERY("gallery", "Galeria", "Galeria", "Envia uma foto ou GIF do celular"),
    SCAN_TEXT("scanText", "Ler texto", "Ler texto de foto", "Fotografa e escreve o texto (no celular)"),
    SCAN_QR("scanQr", "Ler QR", "Ler QR ou código de barras", "Escreve o conteúdo do código"),
    DICTATION("dictation", "Ditar", "Ditar", "Abre o ditado já ouvindo"),
    EMOJI("emoji", "Emojis", "Emojis", "Abre os emojis"),
    STICKERS("stickers", "Figurinhas", "Figurinhas", "Abre suas figurinhas"),
    BITWARDEN("bitwarden", "Bitwarden", "Bitwarden", "Abre o cofre de senhas"),
    SWITCH_KEYBOARD("switchKeyboard", "Trocar teclado", "Trocar de teclado", "Volta ao teclado anterior"),
    SETTINGS("settings", "Ajustes", "Configurações do Dita", "Abre as configurações"),
    ;

    companion object {
        fun fromWire(v: String?): ShortcutId? = entries.firstOrNull { it.wire == v }
    }
}

/** O que o campo atual e o aparelho permitem agora. */
data class ShortcutContext(
    /** Senha ou PIN: nada de câmera, leitura, histórico, copiar nem recortar (colar simples pode). */
    val secret: Boolean = false,
    val voice: Boolean = true,
    val emoji: Boolean = true,
    val bitwardenInstalled: Boolean = false,
)

/** Escolha do usuário. Ids desconhecidos (de versões mais novas) ficam guardados, mas não aparecem. */
data class ShortcutPrefs(val enabled: List<String>, val pinned: List<String>) {
    val enabledIds: List<ShortcutId> get() = enabled.mapNotNull(ShortcutId::fromWire)
    val pinnedIds: List<ShortcutId> get() = pinned.mapNotNull(ShortcutId::fromWire)
    fun isEnabled(id: ShortcutId) = id.wire in enabled
    fun isPinned(id: ShortcutId) = id.wire in pinned
}

object Shortcuts {
    /** Até 4 atalhos na barra, quando não há palavras sugeridas. */
    const val MAX_PINNED = 4
    /** Mesmo limite do relay. */
    const val MAX_ID = 32
    const val MAX_ENABLED = 64
    private val ID = Regex("^[A-Za-z][A-Za-z0-9_]{0,31}$")

    val DEFAULT = ShortcutPrefs(
        enabled = ShortcutId.entries.map { it.wire },
        pinned = listOf(ShortcutId.PASTE, ShortcutId.CLIPBOARD, ShortcutId.CAMERA).map { it.wire },
    )

    fun validId(s: String) = s.length <= MAX_ID && ID.matches(s)

    /**
     * Forma canônica: ids válidos sem repetir, no máximo [MAX_ENABLED]; fixos só entre os ligados,
     * na ordem dos ligados, no máximo [MAX_PINNED] no total (o relay recusa mais que isso).
     */
    fun normalize(enabled: List<String>, pinned: List<String>): ShortcutPrefs {
        val e = enabled.filter(::validId).distinct().take(MAX_ENABLED)
        val want = pinned.toSet()
        val p = e.filter { it in want }.take(MAX_PINNED)
        return ShortcutPrefs(e, p)
    }

    fun ShortcutPrefs.normalized() = normalize(enabled, pinned)

    /** O campo e o aparelho permitem este atalho agora? */
    fun available(id: ShortcutId, c: ShortcutContext): Boolean = when (id) {
        ShortcutId.CLIPBOARD, ShortcutId.COPY, ShortcutId.CUT,
        ShortcutId.CAMERA, ShortcutId.GALLERY, ShortcutId.SCAN_TEXT, ShortcutId.SCAN_QR -> !c.secret
        ShortcutId.DICTATION -> c.voice && !c.secret
        ShortcutId.EMOJI, ShortcutId.STICKERS -> c.emoji && !c.secret
        ShortcutId.BITWARDEN -> c.bitwardenInstalled
        else -> true
    }

    /** Quadradinhos do painel, na ordem escolhida. */
    fun panel(p: ShortcutPrefs, c: ShortcutContext): List<ShortcutId> = p.enabledIds.filter { available(it, c) }

    /** Ícones fixos na barra (na ordem dos ligados). */
    fun strip(p: ShortcutPrefs, c: ShortcutContext): List<ShortcutId> =
        p.normalized().pinnedIds.filter { available(it, c) }.take(MAX_PINNED)

    fun setEnabled(p: ShortcutPrefs, id: ShortcutId, on: Boolean): ShortcutPrefs {
        val e = if (on) (if (id.wire in p.enabled) p.enabled else p.enabled + id.wire) else p.enabled - id.wire
        return normalize(e, if (on) p.pinned else p.pinned - id.wire)
    }

    /** Fixa ou solta da barra. Fixar liga o atalho; com a barra cheia, não muda nada. */
    fun setPinned(p: ShortcutPrefs, id: ShortcutId, on: Boolean): ShortcutPrefs {
        if (!on) return normalize(p.enabled, p.pinned - id.wire)
        if (id.wire in p.pinned) return p.normalized()
        if (!canPin(p)) return p.normalized()
        val e = if (id.wire in p.enabled) p.enabled else p.enabled + id.wire
        return normalize(e, p.pinned + id.wire)
    }

    fun canPin(p: ShortcutPrefs): Boolean = p.normalized().pinnedIds.size < MAX_PINNED

    /**
     * Move um atalho ligado de [from] para [to] (índices na lista de ligados conhecidos, como na tela).
     * Ids desconhecidos ficam no fim, na ordem em que estavam.
     */
    fun move(p: ShortcutPrefs, from: Int, to: Int): ShortcutPrefs {
        val known = p.enabled.filter { ShortcutId.fromWire(it) != null }.toMutableList()
        if (from !in known.indices || to !in known.indices || from == to) return p.normalized()
        val item = known.removeAt(from)
        known.add(to, item)
        val unknown = p.enabled.filter { ShortcutId.fromWire(it) == null }
        return normalize(known + unknown, p.pinned)
    }

    /**
     * Ordem da tela de configurações: ligados na ordem escolhida, depois os desligados na ordem do catálogo.
     */
    fun settingsOrder(p: ShortcutPrefs): List<ShortcutId> =
        p.enabledIds + ShortcutId.entries.filter { it.wire !in p.enabled }

    // ---------- perfil (sincronizado com o relay) ----------

    fun toJson(p: ShortcutPrefs): JSONObject {
        val n = p.normalized()
        return JSONObject().put("enabled", JSONArray(n.enabled)).put("pinned", JSONArray(n.pinned))
    }

    /** Perfil inválido devolve null (o local fica como está). */
    fun fromJson(o: JSONObject?): ShortcutPrefs? {
        if (o == null) return null
        val e = o.optJSONArray("enabled") ?: return null
        val pin = o.optJSONArray("pinned") ?: JSONArray()
        fun strings(a: JSONArray): List<String>? = (0 until a.length()).map { a.opt(it) as? String ?: return null }
        return normalize(strings(e) ?: return null, strings(pin) ?: return null)
    }

    /** Guardado nas preferências como lista separada por vírgula (ids não têm vírgula). */
    fun encode(list: List<String>): String = list.joinToString(",")
    fun decode(s: String): List<String> = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}

/** Tipos de arquivo: o mesmo critério do ClipDescription.compareMimeTypes, sem depender do Android. */
object Mime {
    fun matches(concrete: String, pattern: String): Boolean {
        val (ct, cs) = split(concrete) ?: return false
        val (pt, ps) = split(pattern) ?: return false
        if (pt == "*" && ps == "*") return true
        if (pt != ct) return false
        return ps == "*" || ps == cs
    }

    private fun split(m: String): Pair<String, String>? {
        val parts = m.lowercase().substringBefore(';').trim().split('/')
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
        return parts[0] to parts[1]
    }

    /**
     * Como mandar uma imagem de tipo [have] para um campo que aceita [accepted]: o próprio tipo se o
     * campo aceitar, senão PNG (convertido), senão null (o app não recebe imagem pelo teclado).
     * Figurinha do WhatsApp (image/webp.wasticker) não conta como imagem comum.
     */
    fun forImage(have: String, accepted: List<String>): String? {
        val list = accepted.filter { !it.contains("wasticker") }
        if (list.any { matches(have, it) }) return have
        if (list.any { matches("image/png", it) }) return "image/png"
        if (list.any { matches("image/jpeg", it) }) return "image/jpeg"
        return null
    }

    fun acceptsImage(accepted: List<String>) = forImage("image/jpeg", accepted) != null
}
