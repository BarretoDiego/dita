package dev.barreto.voicekeyboard

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sincroniza tema e configurações com o perfil guardado no relay (GET/PUT /v1/profile),
 * que o Dita Desktop também edita. Token, endereços e pino nunca entram no perfil.
 * Conflito: vale a alteração mais recente (updatedAt).
 */
object ProfileSync {
    private const val PREFS = "profile_sync"

    fun toJson(s: AppSettings): JSONObject {
        val look = s.appearance
        val theme = JSONObject()
            .put("mode", look.mode.name)
            .put("accent", Appearance.hex(look.accentColor))
            .put("base", Appearance.hex(look.baseColor))
            .put("finish", look.finish.name)
        look.keyColor?.let { theme.put("key", Appearance.hex(it)) }
        Presets.all.firstOrNull { it.look == look }?.let { theme.put("presetId", it.id) }
        val custom = JSONArray()
        s.customPresets.forEach { p ->
            val o = JSONObject().put("id", p.id).put("name", p.name).put("mode", p.look.mode.name)
                .put("accent", Appearance.hex(p.look.accentColor)).put("base", Appearance.hex(p.look.baseColor)).put("finish", p.look.finish.name)
            p.look.keyColor?.let { o.put("key", Appearance.hex(it)) }
            custom.put(o)
        }
        return JSONObject()
            .put("theme", theme)
            .put("customThemes", custom)
            .put("language", s.language)
            .put("postprocess", s.postprocess)
            .put("dictionary", s.dictionary)
            .put("defaultProvider", s.defaultProvider.wire)
            .put("enabledProviders", JSONArray(s.enabledProviders.map { it.wire }))
            .put("openIn", s.openIn.name)
            .put("glide", s.glide)
            .put("haptics", s.haptics)
            .put("learn", s.learn)
            .put("inlineAutofill", s.inlineAutofill)
            .put("toggleRight", s.toggleRight)
            .put("kbSize", s.kbSize.name)
            .put("numberRow", s.numberRow)
            .put("lightMotion", s.lightMotion)
            .put("lightAngle", s.lightAngle)
    }

    /** Aplica o perfil remoto sobre as configurações locais (campos ausentes ficam como estão). */
    fun apply(s: AppSettings, p: JSONObject): AppSettings {
        var out = s
        p.optJSONObject("theme")?.let { t ->
            val look = Appearance(
                mode = runCatching { ThemeMode.valueOf(t.getString("mode")) }.getOrDefault(s.themeMode),
                accentColor = Appearance.parseHex(t.optString("accent")) ?: s.appearance.accentColor,
                baseColor = Appearance.parseHex(t.optString("base")) ?: s.appearance.baseColor,
                finish = runCatching { Finish.valueOf(t.getString("finish")) }.getOrDefault(s.finish),
                keyColor = t.optString("key").takeIf { it.isNotBlank() }?.let(Appearance::parseHex),
            )
            out = out.withAppearance(look)
        }
        p.optJSONArray("customThemes")?.let { arr ->
            val stored = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val look = Appearance(
                    runCatching { ThemeMode.valueOf(o.getString("mode")) }.getOrDefault(ThemeMode.SYSTEM),
                    Appearance.parseHex(o.optString("accent")) ?: continue,
                    Appearance.parseHex(o.optString("base")) ?: continue,
                    runCatching { Finish.valueOf(o.getString("finish")) }.getOrDefault(Finish.FLAT),
                    o.optString("key").takeIf { it.isNotBlank() }?.let(Appearance::parseHex),
                )
                stored.put(JSONObject().put("id", o.optString("id", "c$i")).put("code", look.toCode(o.optString("name", "Tema"))))
            }
            out = out.copy(customThemes = stored.toString())
        }
        if (p.has("language")) out = out.copy(language = p.getString("language"))
        if (p.has("postprocess")) out = out.copy(postprocess = p.getBoolean("postprocess"))
        if (p.has("dictionary")) out = out.copy(dictionary = p.getString("dictionary"))
        ProviderId.fromWire(p.optString("defaultProvider"))?.let { out = out.copy(defaultProvider = it) }
        p.optJSONArray("enabledProviders")?.let { arr ->
            out = out.copy(enabledProviders = (0 until arr.length()).mapNotNull { ProviderId.fromWire(arr.optString(it)) }.toSet())
        }
        runCatching { OpenIn.valueOf(p.getString("openIn")) }.getOrNull()?.let { out = out.copy(openIn = it) }
        if (p.has("glide")) out = out.copy(glide = p.getBoolean("glide"))
        if (p.has("haptics")) out = out.copy(haptics = p.getBoolean("haptics"))
        if (p.has("learn")) out = out.copy(learn = p.getBoolean("learn"))
        if (p.has("inlineAutofill")) out = out.copy(inlineAutofill = p.getBoolean("inlineAutofill"))
        if (p.has("toggleRight")) out = out.copy(toggleRight = p.getBoolean("toggleRight"))
        runCatching { KbSize.valueOf(p.getString("kbSize")) }.getOrNull()?.let { out = out.copy(kbSize = it) }
        if (p.has("numberRow")) out = out.copy(numberRow = p.getBoolean("numberRow"))
        if (p.has("lightMotion")) out = out.copy(lightMotion = p.getBoolean("lightMotion"))
        if (p.has("lightAngle")) out = out.copy(lightAngle = p.getInt("lightAngle").mod(360))
        return out
    }

    private fun conn(s: AppSettings, method: String): HttpURLConnection {
        val base = s.relayUrl.trim().trimEnd('/')
        return (URL("$base/v1/profile").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 6_000
            readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer ${s.token.trim()}")
            setRequestProperty("Accept", "application/json")
            Pairing.secure(this, base, s.pinFp.ifBlank { null })
        }
    }

    private fun HttpURLConnection.body(): String =
        ((if (responseCode in 200..299) inputStream else errorStream)?.bufferedReader()?.use { it.readText() }).orEmpty()

    /**
     * Traz mudanças feitas no desktop. Devolve as configurações novas se o perfil remoto for mais recente.
     * Relay sem /v1/profile (versão antiga) devolve null em silêncio.
     */
    suspend fun pull(ctx: Context, s: AppSettings): AppSettings? = withContext(Dispatchers.IO) {
        if (!s.isConfigured) return@withContext null
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching {
            val c = conn(s, "GET")
            try {
                if (c.responseCode != 200) return@runCatching null
                val o = JSONObject(c.body())
                val version = o.optInt("version")
                val updated = o.optLong("updatedAt")
                val profile = o.optJSONObject("profile") ?: return@runCatching null
                val localUpdated = sp.getLong("updatedAt", 0L)
                sp.edit { putInt("version", version) }
                if (version == 0 || profile.length() == 0 || updated <= localUpdated) return@runCatching null
                sp.edit { putLong("updatedAt", updated) }
                apply(s, profile)
            } finally {
                c.disconnect()
            }
        }.getOrNull()
    }

    /** Envia as configurações atuais. Em conflito, fica a mais recente. */
    suspend fun push(ctx: Context, s: AppSettings): Boolean = withContext(Dispatchers.IO) {
        if (!s.isConfigured) return@withContext false
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        runCatching {
            repeat(2) {
                val c = conn(s, "PUT")
                try {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    val body = JSONObject().put("baseVersion", sp.getInt("version", 0)).put("updatedAt", now).put("profile", toJson(s))
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                    when (c.responseCode) {
                        200 -> {
                            val o = JSONObject(c.body())
                            sp.edit { putInt("version", o.optInt("version")); putLong("updatedAt", now) }
                            return@runCatching true
                        }
                        409 -> {
                            // Alguém (o desktop) mudou antes: se o remoto for mais novo, desiste; senão tenta de novo por cima.
                            val o = JSONObject(c.body())
                            if (o.optLong("updatedAt") > now) return@runCatching false
                            sp.edit { putInt("version", o.optInt("version")) }
                        }
                        else -> return@runCatching false
                    }
                } finally {
                    c.disconnect()
                }
            }
            false
        }.getOrDefault(false)
    }
}
