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
 * Merge por campo: cada lado envia só o que editou desde a última versão que viu (snapshot); em conflito
 * os campos editados aqui vão por cima do perfil atual do servidor e o resto vem de lá.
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
            .put("keyFont", s.keyFont)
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
        p.optString("keyFont").takeIf { it.isNotBlank() }?.let { out = out.copy(keyFont = it) }
        return out
    }

    // ---------- merge por campo ----------

    /** Forma canônica para comparar: chaves ordenadas, sem nulos nem presetId (derivado do tema). */
    internal fun canon(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> v.keys().asSequence().filter { it != "presetId" && !v.isNull(it) }.sorted()
            .joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canon(v.opt(it)) }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canon(v.opt(it)) }
        is String -> JSONObject.quote(v)
        is Number -> if (v.toDouble() == v.toLong().toDouble()) v.toLong().toString() else v.toString()
        else -> v.toString()
    }

    /** Campos do perfil local diferentes do último estado conhecido do servidor ([base] null = tudo). */
    internal fun dirtyKeys(local: JSONObject, base: JSONObject?): Set<String> =
        local.keys().asSequence().filter { base == null || canon(local.opt(it)) != canon(base.opt(it)) }.toSet()

    /** [remote] com os campos [keys] trocados pelos de [local]. Campos que o app não conhece ficam como estão. */
    internal fun overlay(remote: JSONObject, local: JSONObject, keys: Set<String>): JSONObject {
        val out = JSONObject(remote.toString())
        keys.forEach { k -> if (local.has(k)) out.put(k, local.get(k)) }
        return out
    }

    private fun state(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun snapshot(sp: android.content.SharedPreferences): JSONObject? =
        sp.getString("snapshot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Servidor novo (pareamento ou endereço manual): o estado de sincronização era do anterior. */
    fun reset(ctx: Context) {
        state(ctx).edit { clear() }
    }

    // ---------- rede ----------

    private fun conn(s: AppSettings, base: String, method: String): HttpURLConnection =
        (URL("$base/v1/profile").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 6_000
            readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer ${s.token.trim()}")
            setRequestProperty("Accept", "application/json")
            Pairing.secure(this, base, s.pinFp.ifBlank { null })
        }

    private fun HttpURLConnection.body(): String =
        ((if (responseCode in 200..299) inputStream else errorStream)?.bufferedReader()?.use { it.readText() }).orEmpty()

    /** Tenta o endereço principal e os reservas até um responder (resposta HTTP, mesmo de erro, encerra). */
    private fun <T> anyUrl(s: AppSettings, block: (String) -> T): T? {
        for (u in s.allUrls) {
            try {
                return block(u)
            } catch (_: java.io.IOException) {
                // sem rota por este endereço: próximo
            }
        }
        return null
    }

    /**
     * Traz mudanças feitas no desktop. Devolve as configurações novas se o servidor tiver uma versão
     * que este aparelho ainda não viu; os campos editados aqui e ainda não enviados ficam por cima.
     * Relay sem /v1/profile (versão antiga) devolve null em silêncio.
     */
    suspend fun pull(ctx: Context, s: AppSettings): AppSettings? = withContext(Dispatchers.IO) {
        if (!s.isConfigured) return@withContext null
        val sp = state(ctx)
        runCatching {
            anyUrl(s) { base ->
                val c = conn(s, base, "GET")
                try {
                    if (c.responseCode != 200) return@anyUrl null
                    val o = JSONObject(c.body())
                    val version = o.optInt("version")
                    val updated = o.optLong("updatedAt")
                    val remote = o.optJSONObject("profile") ?: JSONObject()
                    val known = sp.getInt("version", -1)
                    val snap = snapshot(sp)
                    if (snap != null && version == known) return@anyUrl null
                    val local = toJson(s)
                    // Sem estado salvo (primeira vez / app atualizado): vale o mais recente.
                    val dirty = when {
                        snap != null -> dirtyKeys(local, snap)
                        sp.getLong("updatedAt", 0L) > updated -> local.keys().asSequence().toSet()
                        else -> emptySet()
                    }
                    sp.edit { putInt("version", version); putString("snapshot", remote.toString()) }
                    if (version == 0 || remote.length() == 0) return@anyUrl null
                    sp.edit { putLong("updatedAt", maxOf(updated, sp.getLong("updatedAt", 0L))) }
                    apply(s, overlay(remote, local, dirty))
                } finally {
                    c.disconnect()
                }
            }
        }.getOrNull()
    }

    /**
     * Envia só o que mudou aqui desde a última sincronização (nada mudou: não faz requisição).
     * Em conflito (409), refaz o merge sobre o perfil atual do servidor, mantendo só os campos editados aqui.
     * Devolve as configurações como ficaram no servidor (com o que veio do outro lado num conflito), ou null se falhou.
     */
    suspend fun push(ctx: Context, s: AppSettings): AppSettings? = withContext(Dispatchers.IO) {
        if (!s.isConfigured) return@withContext null
        val sp = state(ctx)
        val local = toJson(s)
        var base = snapshot(sp)
        val dirty = dirtyKeys(local, base)
        if (dirty.isEmpty()) return@withContext s
        var conflicted = false
        var version = sp.getInt("version", 0).coerceAtLeast(0)
        val now = System.currentTimeMillis()
        runCatching {
            anyUrl(s) { url ->
                repeat(3) {
                    val merged = overlay(base ?: JSONObject(), local, dirty)
                    val c = conn(s, url, "PUT")
                    try {
                        c.doOutput = true
                        c.setRequestProperty("Content-Type", "application/json")
                        val body = JSONObject().put("baseVersion", version).put("updatedAt", now).put("profile", merged)
                        c.outputStream.use { it.write(body.toString().toByteArray()) }
                        when (c.responseCode) {
                            200 -> {
                                val o = JSONObject(c.body())
                                sp.edit { putInt("version", o.optInt("version")); putLong("updatedAt", now); putString("snapshot", merged.toString()) }
                                return@anyUrl if (conflicted) apply(s, merged) else s
                            }
                            409 -> {
                                // Outro aparelho mudou antes: os campos dele ficam; só os editados aqui vão por cima.
                                val o = JSONObject(c.body())
                                version = o.optInt("version")
                                base = o.optJSONObject("profile") ?: JSONObject()
                                conflicted = true
                            }
                            else -> return@anyUrl null
                        }
                    } finally {
                        c.disconnect()
                    }
                }
                null
            }
        }.getOrNull()
    }
}
