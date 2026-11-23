package dev.barreto.voicekeyboard

import org.json.JSONArray
import org.json.JSONObject

/** Cada servidor mantém suas próprias credenciais, endereços reserva e certificado. */
data class SavedComputer(val url: String, val token: String, val name: String = "", val fallbacks: String = "", val pin: String = "") {
    val label: String get() = name.ifBlank {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return@ifBlank url
        if (host.endsWith(".ts.net")) host.substringBefore('.') else host
    }
    val configured get() = url.isNotBlank() && token.isNotBlank()
    fun applyTo(s: AppSettings) = s.copy(relayUrl = url, token = token, pairedName = name, relayFallbacks = fallbacks, pinFp = pin)

    companion object {
        fun bundled() = SavedComputer(BuildConfig.RELAY_URL.trimEnd('/'), BuildConfig.RELAY_TOKEN)
        fun decode(raw: String): List<SavedComputer> = runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let {
                SavedComputer(it.getString("url"), it.getString("token"), it.optString("name"), it.optString("fallbacks"), it.optString("pin"))
            } }.filter { it.configured }
        }.getOrDefault(emptyList())
        fun encode(list: List<SavedComputer>): String = JSONArray().apply {
            list.forEach { put(JSONObject().put("url", it.url).put("token", it.token).put("name", it.name).put("fallbacks", it.fallbacks).put("pin", it.pin)) }
        }.toString()
    }
}

val AppSettings.computer get() = SavedComputer(relayUrl.trimEnd('/'), token, pairedName, relayFallbacks, pinFp)
val AppSettings.availableComputers get() = (listOf(computer) + savedComputers + SavedComputer.bundled())
    .filter { it.configured }.distinctBy { it.url }
fun AppSettings.useComputer(next: SavedComputer) = next.applyTo(this).copy(savedComputers = availableComputers)
fun AppSettings.clipConnection(): AppSettings? = if (clipServer.isEmpty()) this
    else availableComputers.find { it.url == clipServer }?.applyTo(this)

val AppSettings.autoClipboardEnabled: Boolean
    get() = clipReceive && clipAutoSync && clipConnection()?.isConfigured == true
