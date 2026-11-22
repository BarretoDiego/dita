package dev.barreto.voicekeyboard

import android.content.Context
import androidx.core.content.edit

enum class ProviderId(val wire: String, val short: String, val title: String) {
    CHATGPT("chatgpt", "GPT", "ChatGPT (login do Codex)"),
    CLAUDE("claude", "Claude", "Claude (ditado do Claude Code)"),
    GEMINI("gemini", "Gemini", "Gemini (chave AI Studio)"),
    LOCAL("local", "Local", "Local (Qwen3-ASR no homelab)");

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
) {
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
        )
    }

    /** Troca só o provider ativo (chips do teclado). */
    fun saveProvider(p: ProviderId) {
        sp.edit { putString("default", p.wire) }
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
        }
    }
}
