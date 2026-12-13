package dev.barreto.voicekeyboard

import android.content.Context
import androidx.core.content.edit
import androidx.compose.ui.graphics.toArgb

enum class ProviderId(val wire: String, val short: String, val title: String) {
    // Nome curto nos chips; o que cada um usa aparece nas configurações.
    CHATGPT("chatgpt", "GPT", "ChatGPT"),
    CLAUDE("claude", "Claude", "Claude"),
    GEMINI("gemini", "Gemini", "Gemini"),
    LOCAL("local", "Local", "Local");

    companion object {
        fun fromWire(value: String?): ProviderId? = entries.firstOrNull { it.wire == value }
    }
}

data class AppSettings(
    val relayUrl: String = BuildConfig.RELAY_URL,
    /** Endereços reserva do pareamento (um por linha), tentados se o principal não responder. */
    val relayFallbacks: String = "",
    /** SHA-256 do certificado da rede local (pareamento com o Dita Desktop). */
    val pinFp: String = "",
    val pairedName: String = "",
    val token: String = BuildConfig.RELAY_TOKEN,
    val savedComputers: List<SavedComputer> = emptyList(),
    /** Se o computador escolhido não responder (ou não conseguir transcrever), tenta os outros pareados. */
    val computerFailover: Boolean = true,
    val clipServer: String = SavedComputer.bundled().takeIf { it.configured }?.url.orEmpty(),
    val defaultProvider: ProviderId = ProviderId.CHATGPT,
    val language: String = "pt-BR",
    val postprocess: Boolean = false,
    val dictionary: String = DEFAULT_DICTIONARY,
    // Gemini só funciona com chave do AI Studio no relay: oculto até configurar.
    val enabledProviders: Set<ProviderId> = setOf(ProviderId.CHATGPT, ProviderId.CLAUDE, ProviderId.LOCAL),
    val openIn: OpenIn = OpenIn.LAST,
    val lastMode: KbMode = KbMode.KEYS,
    val glide: Boolean = true,
    val rewriteEnabled: Boolean = true,
    val rewriteAgent: WritingAgent = WritingAgent.SERVER,
    val autoCorrect: Boolean = true,
    /** Autocomplete inteligente de frases (3 sugestões + ghost text) via relay com fallback automático. */
    val smartComplete: Boolean = true,
    val completeEngine: CompleteEngine = CompleteEngine.AUTO,
    /** Espelha a sugestão principal como texto fantasma transparente dentro do campo (experimental). */
    val inlineGhostText: Boolean = false,
    val haptics: Boolean = true,
    val learn: Boolean = true,
    /** Logins do serviço de preenchimento (Bitwarden) na barra do teclado. */
    val inlineAutofill: Boolean = true,
    /** Botão de troca (microfone/teclado) à direita; configurações à esquerda. Bom para destros. */
    val toggleRight: Boolean = true,
    val kbSize: KbSize = KbSize.NORMAL,
    val numberRow: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val accentColor: Long = 0xFFFFB224,
    val baseColor: Long = 0xFF14213D,
    /** 0 = teclas na cor alternativa. */
    val keyColor: Long = 0,
    val finish: Finish = Finish.FLAT,
    /** Luz dos acabamentos brilhantes: segue o movimento do aparelho ou fica fixa em [lightAngle]. */
    val lightMotion: Boolean = false,
    /** Graus, horário a partir do topo (315 = luz vindo de cima à esquerda). */
    val lightAngle: Int = 315,
    /** Fonte das teclas: "system" ou o id de uma fonte baixada/importada (agente de visual decide o catálogo). */
    val keyFont: String = "system",
    /** Temas salvos pelo usuário (JSON). */
    val customThemes: String = "[]",
    /** Muda quando o usuário apaga o que o teclado aprendeu. */
    val learnedResetAt: Long = 0L,
    /** Atalhos ligados (na ordem do painel) e os fixos na barra. */
    val shortcuts: ShortcutPrefs = Shortcuts.DEFAULT,
    /** O que se copia no computador pareado aparece aqui (chip "Colar" e "Copiados"). Por aparelho, fora do perfil. */
    val clipReceive: Boolean = true,
    val clipAutoSync: Boolean = BuildConfig.PERSONAL_CLIP_SYNC,
) {
    val allUrls: List<String> get() = (listOf(relayUrl) + relayFallbacks.lines()).map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()

    val appearance: Appearance
        get() = Appearance(themeMode, androidx.compose.ui.graphics.Color(accentColor), androidx.compose.ui.graphics.Color(baseColor), finish, if (keyColor == 0L) null else androidx.compose.ui.graphics.Color(keyColor))

    fun withAppearance(a: Appearance) = copy(
        themeMode = a.mode,
        accentColor = colorLong(a.accentColor),
        baseColor = colorLong(a.baseColor),
        keyColor = a.keyColor?.let(::colorLong) ?: 0L,
        finish = a.finish,
    )

    val customPresets: List<ThemePreset>
        get() = runCatching {
            val arr = org.json.JSONArray(customThemes)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                Appearance.fromCode(o.getString("code"))?.let { (name, look) -> ThemePreset(o.getString("id"), name, "Seu tema", look, author = "Você", custom = true) }
            }
        }.getOrDefault(emptyList())

    val startMode: KbMode get() = when (openIn) {
        OpenIn.KEYS -> KbMode.KEYS
        OpenIn.VOICE -> KbMode.VOICE
        OpenIn.LAST -> lastMode
    }

    /** Termos de uma palavra do dicionário, para o teclado sugerir e reconhecer no deslizar. */
    val dictionaryWords: List<String>
        get() = dictionary.lines().map { it.substringBefore("=>").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.contains(' ') }

    val dictionaryCount: Int
        get() = dictionary.lines().count { it.isNotBlank() && !it.trimStart().startsWith("#") }

    /** Providers visíveis nos chips do teclado (ordem fixa). */
    val keyboardProviders: List<ProviderId>
        get() = ProviderId.entries.filter { it in enabledProviders || it == defaultProvider }

    val isConfigured: Boolean get() = relayUrl.isNotBlank() && token.isNotBlank()

    companion object {
        val DEFAULT_DICTIONARY = listOf(
            "# Um termo por linha, ou correção: errado => certo",
            "plugin", "fork", "merge", "deploy", "PR", "pull request", "nightly",
            "branch", "commit", "rebase", "Codex", "Claude", "T3 Code",
        ).joinToString("\n")
    }
}

const val LEARNED_FILE = "learned.tsv"

fun colorLong(c: androidx.compose.ui.graphics.Color): Long = (c.toArgb().toLong() and 0xFFFFFFFFL)

/** Quantas palavras o teclado já aprendeu (linhas do arquivo). */
fun learnedWordCount(filesDir: java.io.File): Int =
    java.io.File(filesDir, LEARNED_FILE).takeIf { it.exists() }?.readLines()?.count { it.isNotBlank() && !it.startsWith("#B\t") } ?: 0

enum class KbMode { KEYS, VOICE, EMOJI }
enum class OpenIn { KEYS, VOICE, LAST }

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("voice_keyboard", Context.MODE_PRIVATE)

    init {
        // v0.1 salvava Gemini como visível e token vazio; recomeça desses padrões.
        if (sp.getInt("schema", 1) < 2) sp.edit { remove("enabled"); putInt("schema", 2) }
    }

    fun watchClipboard(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.registerOnSharedPreferenceChangeListener(listener)

    fun unwatchClipboard(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.unregisterOnSharedPreferenceChangeListener(listener)

    fun load(): AppSettings {
        val d = AppSettings()
        val enabled = sp.getStringSet("enabled", null)?.mapNotNull { ProviderId.fromWire(it) }?.toSet()
        val url = sp.getString("url", null)?.takeIf { it.isNotBlank() } ?: d.relayUrl
        return AppSettings(
            // Vazio = usa o que veio embutido no build.
            relayUrl = url,
            relayFallbacks = sp.getString("urlFallbacks", "") ?: "",
            pinFp = sp.getString("pinFp", "") ?: "",
            pairedName = sp.getString("pairedName", "") ?: "",
            token = sp.getString("token", null)?.takeIf { it.isNotBlank() } ?: d.token.takeIf { url.trimEnd('/') == d.relayUrl.trimEnd('/') }.orEmpty(),
            savedComputers = SavedComputer.decode(sp.getString("computers", "[]") ?: "[]"),
            computerFailover = sp.getBoolean("failover", d.computerFailover),
            clipServer = sp.getString("clipServer", d.clipServer) ?: d.clipServer,
            defaultProvider = ProviderId.fromWire(sp.getString("default", null)) ?: d.defaultProvider,
            language = sp.getString("language", d.language) ?: d.language,
            postprocess = sp.getBoolean("postprocess", d.postprocess),
            dictionary = sp.getString("dictionary", d.dictionary) ?: d.dictionary,
            enabledProviders = enabled ?: d.enabledProviders,
            openIn = runCatching { OpenIn.valueOf(sp.getString("openIn", null)!!) }.getOrDefault(d.openIn),
            lastMode = runCatching { KbMode.valueOf(sp.getString("mode", null)!!) }.getOrDefault(d.lastMode),
            rewriteEnabled = sp.getBoolean("rewriteEnabled", d.rewriteEnabled),
            rewriteAgent = WritingAgent.fromWire(sp.getString("rewriteAgent", null)),
            autoCorrect = sp.getBoolean("autoCorrect", d.autoCorrect),
            smartComplete = sp.getBoolean("smartComplete", d.smartComplete),
            completeEngine = CompleteEngine.fromWire(sp.getString("completeEngine", d.completeEngine.wire)),
            inlineGhostText = sp.getBoolean("inlineGhostText", d.inlineGhostText),
            glide = sp.getBoolean("glide", d.glide),
            haptics = sp.getBoolean("haptics", d.haptics),
            learn = sp.getBoolean("learn", d.learn),
            inlineAutofill = sp.getBoolean("inlineAutofill", d.inlineAutofill),
            toggleRight = sp.getBoolean("toggleRight", d.toggleRight),
            kbSize = runCatching { KbSize.valueOf(sp.getString("kbSize", null)!!) }.getOrDefault(d.kbSize),
            numberRow = sp.getBoolean("numberRow", d.numberRow),
            themeMode = runCatching { ThemeMode.valueOf(sp.getString("themeMode", null)!!) }.getOrDefault(d.themeMode),
            accentColor = sp.getLong("accentColor", d.accentColor),
            baseColor = sp.getLong("baseColor", d.baseColor),
            keyColor = sp.getLong("keyColor", d.keyColor),
            customThemes = sp.getString("customThemes", d.customThemes) ?: d.customThemes,
            finish = runCatching { Finish.valueOf(sp.getString("finish", null)!!) }.getOrDefault(d.finish),
            lightMotion = sp.getBoolean("lightMotion", d.lightMotion),
            lightAngle = sp.getInt("lightAngle", d.lightAngle),
            keyFont = sp.getString("keyFont", d.keyFont)?.takeIf { it.isNotBlank() } ?: d.keyFont,
            learnedResetAt = sp.getLong("learnedResetAt", 0L),
            // Sem a chave: padrão do catálogo. Vazia: o usuário desligou todos. Sem shortcutsOff (versão
            // anterior): Shortcuts.restore deduz os desligados e liga só os atalhos novos.
            shortcuts = if (sp.contains("shortcutsEnabled")) {
                Shortcuts.restore(
                    Shortcuts.decode(sp.getString("shortcutsEnabled", "")!!),
                    Shortcuts.decode(sp.getString("shortcutsPinned", "")!!),
                    if (sp.contains("shortcutsOff")) Shortcuts.decode(sp.getString("shortcutsOff", "")!!) else null,
                )
            } else d.shortcuts,
            clipReceive = sp.getBoolean("clipReceive", d.clipReceive),
            clipAutoSync = sp.getBoolean("clipAutoSync", d.clipAutoSync),
        )
    }

    /** Troca só o provider ativo (chips do teclado). */
    fun saveProvider(p: ProviderId) {
        sp.edit { putString("default", p.wire) }
    }

    fun saveMode(m: KbMode) {
        sp.edit { putString("mode", if (m == KbMode.VOICE) m.name else KbMode.KEYS.name) }
    }

    fun recentEmojis(): List<String> = sp.getString("recentEmoji", "")!!.split(' ').filter { it.isNotBlank() }

    fun pushRecentEmoji(e: String) {
        val list = (listOf(e) + recentEmojis().filter { it != e }).take(32)
        sp.edit { putString("recentEmoji", list.joinToString(" ")) }
    }

    /** Apaga as palavras aprendidas (o teclado percebe na próxima vez que abrir). */
    fun resetLearned(filesDir: java.io.File) {
        java.io.File(filesDir, LEARNED_FILE).delete()
        sp.edit { putLong("learnedResetAt", System.currentTimeMillis()) }
    }

    private fun android.content.SharedPreferences.Editor.putShortcuts(shortcuts: ShortcutPrefs) {
        val sc = Shortcuts.normalize(shortcuts.enabled, shortcuts.pinned, shortcuts.off)
        putString("shortcutsEnabled", Shortcuts.encode(sc.enabled))
        putString("shortcutsPinned", Shortcuts.encode(sc.pinned))
        putString("shortcutsOff", Shortcuts.encode(sc.off))
    }

    val shortcutOrderPending: Boolean get() = sp.getBoolean("shortcutOrderPending", false)

    fun savePanelOrder(shortcuts: ShortcutPrefs) {
        sp.edit { putShortcuts(shortcuts); putBoolean("shortcutOrderPending", true) }
    }

    fun markPanelOrderSynced() = sp.edit { remove("shortcutOrderPending") }

    fun save(s: AppSettings) {
        sp.edit {
            putString("url", s.relayUrl.trim().trimEnd('/'))
            putString("urlFallbacks", s.relayFallbacks)
            putString("pinFp", s.pinFp)
            putString("pairedName", s.pairedName)
            putString("token", s.token.trim())
            putString("computers", SavedComputer.encode(s.knownComputers))
            putBoolean("failover", s.computerFailover)
            putString("clipServer", s.clipServer)
            putString("default", s.defaultProvider.wire)
            putString("language", s.language.trim().ifBlank { "pt-BR" })
            putBoolean("postprocess", s.postprocess)
            putString("dictionary", s.dictionary)
            putStringSet("enabled", s.enabledProviders.map { it.wire }.toSet())
            putString("openIn", s.openIn.name)
            putBoolean("rewriteEnabled", s.rewriteEnabled)
            putString("rewriteAgent", s.rewriteAgent.wire)
            putBoolean("autoCorrect", s.autoCorrect)
            putBoolean("smartComplete", s.smartComplete)
            putString("completeEngine", s.completeEngine.wire)
            putBoolean("inlineGhostText", s.inlineGhostText)
            putBoolean("glide", s.glide)
            putBoolean("haptics", s.haptics)
            putBoolean("learn", s.learn)
            putBoolean("inlineAutofill", s.inlineAutofill)
            putBoolean("toggleRight", s.toggleRight)
            putString("kbSize", s.kbSize.name)
            putBoolean("numberRow", s.numberRow)
            putString("themeMode", s.themeMode.name)
            putLong("accentColor", s.accentColor)
            putLong("baseColor", s.baseColor)
            putLong("keyColor", s.keyColor)
            putString("customThemes", s.customThemes)
            putString("finish", s.finish.name)
            putBoolean("lightMotion", s.lightMotion)
            putInt("lightAngle", s.lightAngle)
            putString("keyFont", s.keyFont.ifBlank { "system" })
            putShortcuts(s.shortcuts)
            putBoolean("clipReceive", s.clipReceive)
            putBoolean("clipAutoSync", s.clipAutoSync)
        }
    }
}
