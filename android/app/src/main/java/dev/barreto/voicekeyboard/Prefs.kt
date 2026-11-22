package dev.barreto.voicekeyboard

import android.content.Context
import androidx.core.content.edit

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
    val token: String = BuildConfig.RELAY_TOKEN,
    val defaultProvider: ProviderId = ProviderId.CHATGPT,
    val language: String = "pt-BR",
    val postprocess: Boolean = false,
    val dictionary: String = DEFAULT_DICTIONARY,
    // Gemini só funciona com chave do AI Studio no relay: oculto até configurar.
    val enabledProviders: Set<ProviderId> = setOf(ProviderId.CHATGPT, ProviderId.CLAUDE, ProviderId.LOCAL),
    val openIn: OpenIn = OpenIn.LAST,
    val lastMode: KbMode = KbMode.KEYS,
    val glide: Boolean = true,
    val haptics: Boolean = true,
    val learn: Boolean = true,
    /** Botão de troca (microfone/teclado) à direita; configurações à esquerda. Bom para destros. */
    val toggleRight: Boolean = true,
    val kbSize: KbSize = KbSize.NORMAL,
    val numberRow: Boolean = true,
    /** Muda quando o usuário apaga o que o teclado aprendeu. */
    val learnedResetAt: Long = 0L,
) {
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

/** Quantas palavras o teclado já aprendeu (linhas do arquivo). */
fun learnedWordCount(filesDir: java.io.File): Int =
    java.io.File(filesDir, LEARNED_FILE).takeIf { it.exists() }?.readLines()?.count { it.isNotBlank() } ?: 0

enum class KbMode { KEYS, VOICE, EMOJI }
enum class OpenIn { KEYS, VOICE, LAST }

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("voice_keyboard", Context.MODE_PRIVATE)

    init {
        // v0.1 salvava Gemini como visível e token vazio; recomeça desses padrões.
        if (sp.getInt("schema", 1) < 2) sp.edit { remove("enabled"); putInt("schema", 2) }
    }

    fun load(): AppSettings {
        val d = AppSettings()
        val enabled = sp.getStringSet("enabled", null)?.mapNotNull { ProviderId.fromWire(it) }?.toSet()
        return AppSettings(
            // Vazio = usa o que veio embutido no build.
            relayUrl = sp.getString("url", null)?.takeIf { it.isNotBlank() } ?: d.relayUrl,
            token = sp.getString("token", null)?.takeIf { it.isNotBlank() } ?: d.token,
            defaultProvider = ProviderId.fromWire(sp.getString("default", null)) ?: d.defaultProvider,
            language = sp.getString("language", d.language) ?: d.language,
            postprocess = sp.getBoolean("postprocess", d.postprocess),
            dictionary = sp.getString("dictionary", d.dictionary) ?: d.dictionary,
            enabledProviders = enabled ?: d.enabledProviders,
            openIn = runCatching { OpenIn.valueOf(sp.getString("openIn", null)!!) }.getOrDefault(d.openIn),
            lastMode = runCatching { KbMode.valueOf(sp.getString("mode", null)!!) }.getOrDefault(d.lastMode),
            glide = sp.getBoolean("glide", d.glide),
            haptics = sp.getBoolean("haptics", d.haptics),
            learn = sp.getBoolean("learn", d.learn),
            toggleRight = sp.getBoolean("toggleRight", d.toggleRight),
            kbSize = runCatching { KbSize.valueOf(sp.getString("kbSize", null)!!) }.getOrDefault(d.kbSize),
            numberRow = sp.getBoolean("numberRow", d.numberRow),
            learnedResetAt = sp.getLong("learnedResetAt", 0L),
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

    fun save(s: AppSettings) {
        sp.edit {
            putString("url", s.relayUrl.trim().trimEnd('/'))
            putString("token", s.token.trim())
            putString("default", s.defaultProvider.wire)
            putString("language", s.language.trim().ifBlank { "pt-BR" })
            putBoolean("postprocess", s.postprocess)
            putString("dictionary", s.dictionary)
            putStringSet("enabled", s.enabledProviders.map { it.wire }.toSet())
            putString("openIn", s.openIn.name)
            putBoolean("glide", s.glide)
            putBoolean("haptics", s.haptics)
            putBoolean("learn", s.learn)
            putBoolean("toggleRight", s.toggleRight)
            putString("kbSize", s.kbSize.name)
            putBoolean("numberRow", s.numberRow)
        }
    }
}
