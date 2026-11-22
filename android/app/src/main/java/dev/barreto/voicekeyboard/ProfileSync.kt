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
 * os campos editados aqui vão por cima do perfil atual do servidor e o resto vem de lá. O tema conta
 * propriedade por propriedade (mode, accent, base, key, finish): trocar a cor aqui e o acabamento no
 * desktop dá as duas mudanças.
 * Fonte instalada de arquivo ("user-*") fica só neste aparelho: não é enviada e o servidor guarda a
 * última do catálogo.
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
            .put("rewriteEnabled", s.rewriteEnabled)
            .put("rewriteAgent", s.rewriteAgent.wire)
            .put("autoCorrect", s.autoCorrect)
            .put("glide", s.glide)
            .put("haptics", s.haptics)
            .put("learn", s.learn)
            .put("inlineAutofill", s.inlineAutofill)
            .put("toggleRight", s.toggleRight)
            .put("kbSize", s.kbSize.name)
            .put("numberRow", s.numberRow)
            .put("lightMotion", s.lightMotion)
            .put("lightAngle", s.lightAngle)
            .put("shortcuts", Shortcuts.toJson(s.shortcuts))
            .apply { if (!KeyFonts.isLocalOnly(s.keyFont)) put("keyFont", s.keyFont) }
    }

    /**
     * Aplica o perfil remoto sobre as configurações locais (campos ausentes ficam como estão).
     * [fontExists] diz se uma fonte instalada ("user-*") existe aqui; a de outro aparelho é ignorada.
     */
    fun apply(s: AppSettings, p: JSONObject, fontExists: (String) -> Boolean = { false }): AppSettings {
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
        if (p.has("rewriteEnabled")) out = out.copy(rewriteEnabled = p.getBoolean("rewriteEnabled"))
        WritingAgent.entries.firstOrNull { it.wire == p.optString("rewriteAgent") }?.let { out = out.copy(rewriteAgent = it) }
        if (p.has("autoCorrect")) out = out.copy(autoCorrect = p.getBoolean("autoCorrect"))
        if (p.has("glide")) out = out.copy(glide = p.getBoolean("glide"))
        if (p.has("haptics")) out = out.copy(haptics = p.getBoolean("haptics"))
        if (p.has("learn")) out = out.copy(learn = p.getBoolean("learn"))
        if (p.has("inlineAutofill")) out = out.copy(inlineAutofill = p.getBoolean("inlineAutofill"))
        if (p.has("toggleRight")) out = out.copy(toggleRight = p.getBoolean("toggleRight"))
        runCatching { KbSize.valueOf(p.getString("kbSize")) }.getOrNull()?.let { out = out.copy(kbSize = it) }
        if (p.has("numberRow")) out = out.copy(numberRow = p.getBoolean("numberRow"))
        if (p.has("lightMotion")) out = out.copy(lightMotion = p.getBoolean("lightMotion"))
        if (p.has("lightAngle")) out = out.copy(lightAngle = p.getInt("lightAngle").mod(360))
        Shortcuts.fromJson(p.optJSONObject("shortcuts"))?.let { out = out.copy(shortcuts = it) }
        p.optString("keyFont").takeIf { it.isNotBlank() && (!KeyFonts.isLocalOnly(it) || fontExists(it)) }
            ?.let { out = out.copy(keyFont = it) }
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

    /** Propriedades do tema que contam separadas no merge ("theme.accent"…); presetId é derivado delas. */
    internal val THEME_PROPS = listOf("mode", "accent", "base", "key", "finish")
    private const val THEME = "theme"

    /** Chaves de merge de um perfil: os campos de cima, com o tema aberto nas propriedades. */
    private fun mergeKeys(o: JSONObject): Set<String> =
        o.keys().asSequence().flatMap { k -> if (k == THEME) THEME_PROPS.map { "$THEME.$it" }.asSequence() else sequenceOf(k) }.toSet()

    private fun valueOf(o: JSONObject?, key: String): Any? {
        if (o == null) return null
        if (!key.startsWith("$THEME.")) return o.opt(key)
        return o.optJSONObject(THEME)?.opt(key.removePrefix("$THEME."))
    }

    /** Perfil padrão de um aparelho novo: sem estado conhecido do servidor, só conta como editado o que saiu dele. */
    internal val defaults: JSONObject by lazy { toJson(AppSettings()) }

    /**
     * Campos do perfil local diferentes do último estado conhecido do servidor. Sem referência ([base] null
     * ou perfil vazio), editado é só o que difere do padrão: assim um aparelho recém-pareado não leva tudo
     * por cima do que o desktop já tinha.
     */
    internal fun dirtyKeys(local: JSONObject, base: JSONObject?, fresh: JSONObject = defaults): Set<String> {
        val ref = if (base == null || base.length() == 0) fresh else base
        return mergeKeys(local).filter { canon(valueOf(local, it)) != canon(valueOf(ref, it)) }.toSet()
    }

    /** [remote] com os campos [keys] trocados pelos de [local]. Campos que o app não conhece ficam como estão. */
    internal fun overlay(remote: JSONObject, local: JSONObject, keys: Set<String>): JSONObject {
        val out = JSONObject(remote.toString())
        keys.filter { !it.startsWith("$THEME.") }.forEach { k -> if (local.has(k)) out.put(k, local.get(k)) else out.remove(k) }
        val props = keys.filter { it.startsWith("$THEME.") }.map { it.removePrefix("$THEME.") }
        if (props.isNotEmpty()) {
            val mine = local.optJSONObject(THEME) ?: JSONObject()
            val theme = out.optJSONObject(THEME)?.let { JSONObject(it.toString()) } ?: JSONObject()
            props.forEach { k -> if (mine.has(k)) theme.put(k, mine.get(k)) else theme.remove(k) }
            // presetId é derivado: só vale se o tema mesclado ficou igual ao daqui.
            theme.remove("presetId")
            if (THEME_PROPS.all { canon(theme.opt(it)) == canon(mine.opt(it)) }) mine.optString("presetId").takeIf { it.isNotBlank() }?.let { theme.put("presetId", it) }
            out.put(THEME, theme)
        }
        return out
    }

    /**
     * Com uma fonte instalada aqui em uso, a fonte do perfil (a última do catálogo) só entra se mudou no
     * outro lado desde a última versão vista ([seen]); sem referência, fica a daqui.
     */
    internal fun keepLocalFont(merged: JSONObject, s: AppSettings, remote: JSONObject, seen: JSONObject?): JSONObject {
        if (!KeyFonts.isLocalOnly(s.keyFont)) return merged
        if (seen != null && canon(remote.opt("keyFont")) != canon(seen.opt("keyFont"))) return merged
        return JSONObject(merged.toString()).apply { remove("keyFont") }
    }

    private fun state(ctx: Context, url: String): android.content.SharedPreferences {
        val id = java.util.UUID.nameUUIDFromBytes(url.trimEnd('/').toByteArray(Charsets.UTF_8))
        return ctx.getSharedPreferences("${PREFS}_$id", Context.MODE_PRIVATE)
    }
    private fun snapshot(sp: android.content.SharedPreferences): JSONObject? =
        sp.getString("snapshot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    // ---------- rede ----------

    private fun conn(s: AppSettings, base: String, method: String): HttpURLConnection =
        (URL("$base/v1/profile").openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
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
        val sp = state(ctx, s.relayUrl)
        runCatching {
            anyUrl(s) { base ->
                val c = conn(s, base, "GET")
                try {
                    // 5xx: o computador está com problema por este endereço; tenta o próximo.
                    if (c.responseCode >= 500) throw java.io.IOException("HTTP ${c.responseCode}")
                    if (c.responseCode != 200) return@anyUrl null
                    val o = JSONObject(c.body())
                    val version = o.optInt("version")
                    val updated = o.optLong("updatedAt")
                    val remote = o.optJSONObject("profile") ?: JSONObject()
                    val known = sp.getInt("version", -1)
                    val snap = snapshot(sp)
                    if (snap != null && version == known) return@anyUrl null
                    val local = toJson(s)
                    // Sem estado salvo (primeira vez / app atualizado): vale o mais recente, e só o que saiu do padrão.
                    val dirty = when {
                        snap != null -> dirtyKeys(local, snap)
                        sp.getLong("updatedAt", 0L) > updated -> dirtyKeys(local, null)
                        else -> emptySet()
                    }
                    sp.edit { putInt("version", version); putString("snapshot", remote.toString()) }
                    if (version == 0 || remote.length() == 0) return@anyUrl null
                    sp.edit { putLong("updatedAt", maxOf(updated, sp.getLong("updatedAt", 0L))) }
                    apply(s, keepLocalFont(overlay(remote, local, dirty), s, remote, snap)) { KeyFonts.isReady(ctx, it) }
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
        val sp = state(ctx, s.relayUrl)
        val local = toJson(s)
        val seen = snapshot(sp)
        var base = seen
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
                                return@anyUrl if (conflicted) apply(s, keepLocalFont(merged, s, merged, seen)) { KeyFonts.isReady(ctx, it) } else s
                            }
                            409 -> {
                                // Outro aparelho mudou antes: os campos dele ficam; só os editados aqui vão por cima.
                                val o = JSONObject(c.body())
                                version = o.optInt("version")
                                base = o.optJSONObject("profile") ?: JSONObject()
                                conflicted = true
                            }
                            in 500..599 -> throw java.io.IOException("HTTP ${c.responseCode}")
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
