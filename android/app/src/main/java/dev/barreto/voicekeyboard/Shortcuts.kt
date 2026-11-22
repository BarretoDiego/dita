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
    SEND_TO_COMPUTER("sendclip", "Enviar ao PC", "Enviar ao computador", "Manda o que está copiado para o computador"),
    REWRITE("rewrite", "Reescrever", "Reescrever mensagem", "Muda o tom com o agente escolhido"),
    SEARCH("search", "Buscar", "Buscar e compartilhar", "Google, YouTube e música: toque para colar o link"),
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
    BITWARDEN("bitwarden", "Abrir cofre", "Abrir cofre", "Abre o aplicativo Bitwarden"),
    SWITCH_KEYBOARD("switchKeyboard", "Trocar teclado", "Trocar de teclado", "Volta ao teclado anterior"),
    SETTINGS("settings", "Ajustes", "Configurações do Dita", "Abre as configurações"),
    ;

    companion object {
        fun fromWire(v: String?): ShortcutId? = entries.firstOrNull { it.wire == v }
    }
}

/** O que o campo atual e o aparelho permitem agora. */
data class ShortcutContext(
    /** Senha ou PIN: nada de câmera, leitura, histórico, enviar, copiar nem recortar (colar simples pode). */
    val secret: Boolean = false,
    val voice: Boolean = true,
    val emoji: Boolean = true,
    val rewrite: Boolean = true,
    val bitwardenInstalled: Boolean = false,
)

/**
 * Escolha do usuário. [off] são os que a pessoa desligou de propósito: um id do catálogo que não está em
 * [enabled] nem em [off] é novo (chegou numa atualização) e entra ligado na leitura ([Shortcuts.restore]).
 * Ids desconhecidos (de versões mais novas) ficam guardados, mas não aparecem.
 */
data class ShortcutPrefs(val enabled: List<String>, val pinned: List<String>, val off: List<String> = emptyList()) {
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
        off = emptyList(),
    )

    /**
     * Ids que existiam antes de guardarmos [ShortcutPrefs.off]. Num dado sem `off`, o que não está ligado
     * desta lista foi desligado pela pessoa; o resto do catálogo é novo. Lista fixa: não mude ao criar atalhos.
     */
    val LEGACY: List<String> = listOf(
        "paste", "clipboard", "copy", "cut", "selectAll", "undo", "redo", "cursor", "camera", "gallery",
        "scanText", "scanQr", "dictation", "emoji", "stickers", "bitwarden", "switchKeyboard", "settings",
    )

    fun validId(s: String) = s.length <= MAX_ID && ID.matches(s)

    /**
     * Forma canônica: ids válidos sem repetir, no máximo [MAX_ENABLED]; fixos só entre os ligados,
     * na ordem dos ligados, no máximo [MAX_PINNED] no total (o relay recusa mais que isso); desligados
     * válidos sem repetir, fora dos ligados, no máximo [MAX_ENABLED].
     */
    fun normalize(enabled: List<String>, pinned: List<String>, off: List<String> = emptyList()): ShortcutPrefs {
        val e = enabled.filter(::validId).distinct().take(MAX_ENABLED)
        val want = pinned.toSet()
        val p = e.filter { it in want }.take(MAX_PINNED)
        val on = e.toSet()
        val o = off.filter { validId(it) && it !in on }.distinct().take(MAX_ENABLED)
        return ShortcutPrefs(e, p, o)
    }

    fun ShortcutPrefs.normalized() = normalize(enabled, pinned, off)

    /**
     * Leitura do que foi guardado (preferências ou perfil). Sem [off] (dado antigo): desligados são os de
     * [LEGACY] fora dos ligados. Depois, cada id do catálogo que não está ligado nem desligado é novo: entra
     * ligado (não fixado), logo depois do id que o precede no catálogo, ou no fim se esse não estiver ligado.
     */
    fun restore(enabled: List<String>, pinned: List<String>, off: List<String>?): ShortcutPrefs {
        val n = normalize(enabled, pinned, off ?: LEGACY.filter { it !in enabled })
        val e = n.enabled.toMutableList()
        val o = n.off.toSet()
        ShortcutId.entries.forEachIndexed { i, id ->
            if (id.wire in e || id.wire in o) return@forEachIndexed
            val at = if (i > 0) e.indexOf(ShortcutId.entries[i - 1].wire) else -1
            if (at >= 0) e.add(at + 1, id.wire) else e.add(id.wire)
        }
        return normalize(e, n.pinned, n.off)
    }

    /** O campo e o aparelho permitem este atalho agora? */
    fun available(id: ShortcutId, c: ShortcutContext): Boolean = when (id) {
        ShortcutId.CLIPBOARD, ShortcutId.SEND_TO_COMPUTER, ShortcutId.SEARCH, ShortcutId.COPY, ShortcutId.CUT,
        ShortcutId.CAMERA, ShortcutId.GALLERY, ShortcutId.SCAN_TEXT, ShortcutId.SCAN_QR -> !c.secret
        ShortcutId.REWRITE -> c.rewrite && !c.secret
        ShortcutId.DICTATION -> c.voice && !c.secret
        ShortcutId.EMOJI, ShortcutId.STICKERS -> c.emoji && !c.secret
        ShortcutId.BITWARDEN -> c.bitwardenInstalled
        else -> true
    }

    /** Quadradinhos do painel, na ordem escolhida. */
    fun panel(p: ShortcutPrefs, c: ShortcutContext): List<ShortcutId> = p.enabledIds.filter { available(it, c) }

    /** Reordena só as posições visíveis neste campo, inclusive quando há ids de versões mais novas. */
    fun moveInPanel(p: ShortcutPrefs, c: ShortcutContext, from: ShortcutId, to: ShortcutId): ShortcutPrefs {
        val visible = panel(p, c).map { it.wire }.toMutableList()
        val start = visible.indexOf(from.wire)
        val end = visible.indexOf(to.wire)
        if (start < 0 || end < 0 || start == end) return p
        visible.add(end, visible.removeAt(start))
        val slots = visible.toSet()
        val order = visible.iterator()
        return normalize(p.enabled.map { if (it in slots) order.next() else it }, p.pinned, p.off)
    }

    /** Ícones fixos na barra (na ordem dos ligados). */
    fun strip(p: ShortcutPrefs, c: ShortcutContext): List<ShortcutId> =
        p.normalized().pinnedIds.filter { available(it, c) }.take(MAX_PINNED)

    /** Desligar tira da barra e guarda em [ShortcutPrefs.off]; ligar põe no fim e tira de lá. */
    fun setEnabled(p: ShortcutPrefs, id: ShortcutId, on: Boolean): ShortcutPrefs {
        if (on) return normalize(if (id.wire in p.enabled) p.enabled else p.enabled + id.wire, p.pinned, p.off - id.wire)
        return normalize(p.enabled - id.wire, p.pinned - id.wire, if (id.wire in p.off) p.off else p.off + id.wire)
    }

    /** Fixa ou solta da barra. Fixar liga o atalho; com a barra cheia, não muda nada. */
    fun setPinned(p: ShortcutPrefs, id: ShortcutId, on: Boolean): ShortcutPrefs {
        if (!on) return normalize(p.enabled, p.pinned - id.wire, p.off)
        if (id.wire in p.pinned) return p.normalized()
        if (!canPin(p)) return p.normalized()
        val e = if (id.wire in p.enabled) p.enabled else p.enabled + id.wire
        return normalize(e, p.pinned + id.wire, p.off - id.wire)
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
        return normalize(known + unknown, p.pinned, p.off)
    }

    /**
     * "Voltar ao padrão": o padrão do app (tudo ligado, nada em [ShortcutPrefs.off]), guardando no fim os
     * ids ligados que esta versão não conhece.
     */
    fun resetToDefault(p: ShortcutPrefs): ShortcutPrefs =
        normalize(DEFAULT.enabled + p.enabled.filter { ShortcutId.fromWire(it) == null }, DEFAULT.pinned)

    /** Igual ao padrão no que esta versão mostra (os desconhecidos não contam). */
    fun isDefault(p: ShortcutPrefs): Boolean {
        val n = p.normalized()
        return n.enabledIds.map { it.wire } == DEFAULT.enabled && n.pinnedIds.map { it.wire } == DEFAULT.pinned
    }

    /**
     * Ordem da tela de configurações: ligados na ordem escolhida, depois os desligados na ordem do catálogo.
     */
    fun settingsOrder(p: ShortcutPrefs): List<ShortcutId> =
        p.enabledIds + ShortcutId.entries.filter { it.wire !in p.enabled }

    // ---------- perfil (sincronizado com o relay) ----------

    fun toJson(p: ShortcutPrefs): JSONObject {
        val n = p.normalized()
        return JSONObject().put("enabled", JSONArray(n.enabled)).put("pinned", JSONArray(n.pinned)).put("off", JSONArray(n.off))
    }

    /** Perfil inválido devolve null (o local fica como está). Sem `off`: perfil antigo ([restore]). */
    fun fromJson(o: JSONObject?): ShortcutPrefs? {
        if (o == null) return null
        val e = o.optJSONArray("enabled") ?: return null
        val pin = o.optJSONArray("pinned") ?: JSONArray()
        fun strings(a: JSONArray): List<String>? = (0 until a.length()).map { a.opt(it) as? String ?: return null }
        val off = if (o.has("off")) strings(o.optJSONArray("off") ?: return null) ?: return null else null
        return restore(strings(e) ?: return null, strings(pin) ?: return null, off)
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
