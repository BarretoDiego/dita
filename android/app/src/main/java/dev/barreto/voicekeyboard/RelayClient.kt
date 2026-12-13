package dev.barreto.voicekeyboard

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class Transcription(val text: String, val raw: String, val elapsedMs: Long)
data class ProviderState(val id: String, val label: String, val ok: Boolean, val detail: String)

class RelayException(message: String, val status: Int = 0) : IOException(message)

object RelayClient {
    /** Quem está fora do ar ou sem login agora (ver [RouteBoard]). */
    val routes = RouteBoard()

    /** Último endereço que respondeu; tentado primeiro. */
    @Volatile private var lastGood: String? = null

    /** Trocou de servidor (pareamento novo ou endereço manual): esquece o último endereço que respondeu. */
    fun forgetRoutes() { lastGood = null }

    /** Endereços de relay antigo (só leem o segredo na URL), decididos um a um por [Pairing.isLegacyRelay]. */
    private val secretInQuery = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Tenta o endereço principal e os reservas do pareamento até um responder. */
    private fun <T> anyRelay(settings: AppSettings, block: (AppSettings) -> T): T {
        val urls = settings.allUrls
        val order = (listOfNotNull(lastGood?.takeIf { it in urls }) + urls).distinct()
        var last: IOException? = null
        for (u in order) {
            try {
                return block(settings.copy(relayUrl = u)).also { lastGood = u }
            } catch (e: RelayException) {
                throw e
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("Nenhum computador configurado")
    }

    data class Claim(val requestId: String, val code: String)
    data class ClaimStatus(val status: String, val token: String?, val name: String?)

    private fun pairConn(url: String, path: String, fp: String?): HttpURLConnection =
        (URL(url.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
            Pairing.secure(this, url, fp)
        }

    /** Pede para entrar: o computador mostra o código e espera o "Aprovar". */
    suspend fun claim(url: String, secret: String, device: String, nonce: String, fp: String?): Claim = withContext(Dispatchers.IO) {
        val conn = pairConn(url, "/v1/pair/claim", fp)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject().put("secret", secret).put("device", device).put("nonce", nonce).toString().toByteArray()
            conn.outputStream.use { it.write(body) }
            val json = conn.readJson()
            Claim(json.getString("requestId"), json.getString("code"))
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Estado do pedido. O segredo vai no cabeçalho X-Pair-Secret (fora da URL e dos logs de proxy).
     * Só um relay comprovadamente antigo (404 sem X-Pair-V e sem corpo JSON) recebe o segredo em ?secret=,
     * e a decisão vale só para aquele endereço: um 404 do relay novo (pedido expirado) nunca expõe o segredo na URL.
     */
    suspend fun claimStatus(url: String, requestId: String, secret: String, fp: String?): ClaimStatus = withContext(Dispatchers.IO) {
        val path = "/v1/pair/claim/" + URLEncoder.encode(requestId, "UTF-8")
        val key = url.trimEnd('/')
        fun once(inQuery: Boolean): ClaimStatus {
            val conn = pairConn(url, if (inQuery) "$path?secret=$secret" else path, fp)
            try {
                if (!inQuery) conn.setRequestProperty("X-Pair-Secret", secret)
                val code = conn.responseCode
                if (!inQuery && code == 404) {
                    val body = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    if (Pairing.isLegacyRelay(code, conn.getHeaderField(Pairing.CONTRACT_HEADER), body)) throw LegacyPairing()
                    val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() }
                    throw RelayException(msg ?: "Pedido de pareamento não encontrado", code)
                }
                val json = conn.readJson()
                return ClaimStatus(json.optString("status"), json.optString("token").ifBlank { null }, json.optString("name").ifBlank { null })
            } finally {
                conn.disconnect()
            }
        }
        if (key in secretInQuery) return@withContext once(true)
        try {
            once(false)
        } catch (_: LegacyPairing) {
            secretInQuery.add(key)
            once(true)
        }
    }

    /** O endereço respondeu como relay antigo (sem o contrato X-Pair-V). */
    private class LegacyPairing : IOException("relay antigo")

    /** Token guardado: o relay pode apagar a cópia de reentrega. Relay antigo não tem a rota; falha é ignorada. */
    suspend fun claimAck(url: String, requestId: String, secret: String, fp: String?) = withContext(Dispatchers.IO) {
        runCatching {
            val conn = pairConn(url, "/v1/pair/claim/" + URLEncoder.encode(requestId, "UTF-8") + "/ack", fp)
            try {
                conn.requestMethod = "POST"
                conn.setRequestProperty("X-Pair-Secret", secret)
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
                conn.outputStream.close()
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
        Unit
    }

    private fun open(settings: AppSettings, path: String, connectMs: Int = 10_000): HttpURLConnection {
        val base = settings.relayUrl.trim().trimEnd('/')
        val url = URL(base + path)
        return (url.openConnection() as HttpURLConnection).apply {
            Pairing.secure(this, base, settings.pinFp.ifBlank { null })
            connectTimeout = connectMs
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer ${settings.token.trim()}")
            setRequestProperty("Accept", "application/json")
        }
    }

    private fun HttpURLConnection.readJson(): JSONObject {
        val code = responseCode
        val body = (if (code in 200..299) inputStream else errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (code !in 200..299) {
            val msg = json?.optString("message")?.takeIf { it.isNotBlank() }
                ?: when (code) {
                    401 -> "Token inválido (confira nas configurações)"
                    else -> "HTTP $code"
                }
            throw RelayException(msg, code)
        }
        return json ?: throw RelayException("Resposta inválida do computador", code)
    }

    data class ModelChoice(val id: String, val name: String)
    data class ModelCatalog(val models: List<ModelChoice>, val selected: String)
    suspend fun writingModels(settings: AppSettings, agent: WritingAgent): ModelCatalog = withContext(Dispatchers.IO) {
        anyRelay(settings) { route ->
            val c = open(route, "/v1/rewrite/models?agent=${agent.wire}")
            try {
                c.readTimeout = 32_000
                val json = c.readJson()
                val list = json.getJSONArray("models")
                ModelCatalog((0 until list.length()).map { i ->
                    val item = list.getJSONObject(i)
                    ModelChoice(item.getString("id"), item.getString("name"))
                }, json.optString("selected"))
            } finally { c.disconnect() }
        }
    }

    suspend fun rewrite(settings0: AppSettings, text: String, agent: String, tone: WritingTone, model: String = ""): String =
        withContext(Dispatchers.IO) { routes.run(settings0.dictationRoutes, "rewrite:$agent") { pc ->
            rewriteOn(pc.applyTo(settings0), text, agent, tone, model)
        } }

    private fun rewriteOn(settings0: AppSettings, text: String, agent: String, tone: WritingTone, model: String): String =
        anyRelay(settings0) { settings ->
            val conn = open(settings, "/v1/rewrite")
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.readTimeout = 100_000
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val body = JSONObject().put("text", text).put("agent", agent).put("tone", tone.wire).apply { if (model.isNotBlank()) put("model", model) }.toString().toByteArray()
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
                if (conn.responseCode == 404) throw RelayException("Atualize o relay para usar a reescrita", 404)
                conn.readJson().getString("text").also {
                    if (it.isBlank() || it.length > 8000) throw RelayException("O agente devolveu uma resposta inválida")
                }
            } finally {
                conn.disconnect()
            }
        }

    /**
     * Ditado: tenta o computador escolhido e, se ele estiver fora do ar ou sem login para este provider,
     * os outros pareados (Mac Mini, homelab, o que houver) até um transcrever.
     */
    suspend fun transcribe(settings0: AppSettings, provider: ProviderId, wav: ByteArray): Transcription =
        withContext(Dispatchers.IO) {
            val all = settings0.dictationRoutes
            // Com mais de um computador, não espera 10 s por um que sumiu: tem outro para tentar.
            val connectMs = if (all.size > 1) 5_000 else 10_000
            routes.run(all, provider.wire) { pc -> transcribeOn(pc.applyTo(settings0), provider, wav, connectMs) }
        }

    private fun transcribeOn(settings0: AppSettings, provider: ProviderId, wav: ByteArray, connectMs: Int): Transcription =
        anyRelay(settings0) { settings ->
            val q = "provider=${provider.wire}" +
                "&language=${URLEncoder.encode(settings.language, "UTF-8")}" +
                "&postprocess=${if (settings.postprocess) 1 else 0}"
            val conn = open(settings, "/v1/transcribe?$q", connectMs)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(wav.size)
                conn.setRequestProperty("Content-Type", "audio/wav")
                val dict = settings.dictionary.trim()
                if (dict.isNotEmpty()) {
                    conn.setRequestProperty(
                        "X-Voice-Dictionary",
                        Base64.encodeToString(dict.toByteArray(Charsets.UTF_8), Base64.NO_WRAP),
                    )
                }
                conn.outputStream.use { it.write(wav) }
                val json = conn.readJson()
                Transcription(json.optString("text"), json.optString("raw"), json.optLong("elapsedMs"))
            } finally {
                conn.disconnect()
            }
        }

    /**
     * Pergunta a cada computador pareado, em paralelo e rápido, se está no ar e se consegue [provider].
     * Roda enquanto o usuário fala: na hora de enviar, a fila já põe na frente quem vai funcionar,
     * sem esperar o tempo limite de um Mac Mini desligado.
     */
    suspend fun probe(settings0: AppSettings, provider: ProviderId) {
        val all = settings0.dictationRoutes
        if (all.size < 2) return
        coroutineScope {
            all.map { pc -> async(Dispatchers.IO) { probeOne(pc, pc.applyTo(settings0), provider) } }.awaitAll()
        }
    }

    private fun probeOne(pc: SavedComputer, settings0: AppSettings, provider: ProviderId) {
        try {
            val state = anyRelay(settings0) { settings ->
                val conn = open(settings, "/v1/providers", 3_000)
                try {
                    conn.readTimeout = 4_000
                    val arr = conn.readJson().getJSONArray("providers")
                    (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { it.optString("id") == provider.wire }
                } finally {
                    conn.disconnect()
                }
            }
            if (state == null || state.optBoolean("ok")) routes.markUp(pc, provider.wire) else routes.markDown(pc, provider.wire)
        } catch (e: RelayException) {
            if (RouteBoard.failsOver(e.status)) routes.markDown(pc, null)
        } catch (_: IOException) {
            routes.markDown(pc, null)
        }
    }

    /** GIF, vídeo ou imagem -> figurinha WebP 512x512 (conversão com ffmpeg no relay). */
    suspend fun sticker(settings0: AppSettings, bytes: ByteArray, mime: String): ByteArray = withContext(Dispatchers.IO) { anyRelay(settings0) { settings ->
        val conn = open(settings, "/v1/sticker")
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.setRequestProperty("Content-Type", mime)
            conn.setRequestProperty("Accept", "image/webp")
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() }
                throw RelayException(msg ?: if (code == 404) "O Dita do computador ainda não converte figurinhas animadas; atualize-o" else "HTTP $code")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    } }

    /**
     * Autocomplete contextual (`/v1/complete`): sugere correção, próximas palavras e até 3 frases
     * com failover entre computadores pareados (Mac Mini -> homelab) e fallback de modelos no relay.
     */
    suspend fun complete(settings0: AppSettings, req: CompleteRequest): CompleteResult =
        withContext(Dispatchers.IO) {
            val all = settings0.dictationRoutes
            val connectMs = if (all.size > 1) 2_500 else 4_000
            routes.run(all, "complete") { pc -> completeOn(pc.applyTo(settings0), req, connectMs) }
        }

    private fun completeOn(settings0: AppSettings, req: CompleteRequest, connectMs: Int): CompleteResult =
        anyRelay(settings0) { settings ->
            val payload = JSONObject()
                .put("before", req.before)
                .put("after", req.after)
                .put("word", req.word)
                .put("app", req.app)
                .put("appName", req.appName)
                .put("fieldAction", req.fieldAction)
                .put("fieldLabel", req.fieldLabel)
                .put("hint", req.hint)
                .put("language", req.language)
                .put("mode", req.mode)
                .put("recent", org.json.JSONArray(req.recent))
                .put("vocab", org.json.JSONArray(req.vocab))
                .toString()
                .toByteArray()
            val conn = open(settings, "/v1/complete", connectMs)
            try {
                conn.readTimeout = 5_500
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(payload.size)
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload) }
                val json = conn.readJson()
                val wordsArr = json.optJSONArray("words")
                val phrasesArr = json.optJSONArray("phrases")
                val words = if (wordsArr != null) (0 until wordsArr.length()).mapNotNull { wordsArr.optString(it).takeIf(String::isNotBlank) } else emptyList()
                val phrases = if (phrasesArr != null) (0 until phrasesArr.length()).mapNotNull { phrasesArr.optString(it).takeIf(String::isNotBlank) } else emptyList()
                CompleteResult(
                    fix = json.optString("fix"),
                    words = words,
                    phrases = phrases,
                    source = json.optString("source"),
                    elapsedMs = json.optLong("elapsedMs"),
                )
            } finally {
                conn.disconnect()
            }
        }

    /**
     * Busca pelo relay (`/v1/search`): YouTube, YouTube Music, Spotify e Imagens (`source=images`),
     * com failover automático entre computadores pareados.
     */
    suspend fun search(settings0: AppSettings, source: String, q: String, limit: Int): List<LinkResult> =
        withContext(Dispatchers.IO) {
            routes.run(settings0.dictationRoutes, "search") { pc -> searchOn(pc.applyTo(settings0), source, q, limit) }
        }

    private fun searchOn(settings0: AppSettings, source: String, q: String, limit: Int): List<LinkResult> =
        anyRelay(settings0) { settings ->
            val conn = open(settings, "/v1/search?source=${URLEncoder.encode(source, "UTF-8")}&limit=$limit&q=${URLEncoder.encode(q, "UTF-8")}", 4_000)
            try {
                conn.readTimeout = 20_000
                val code = conn.responseCode
                if (code !in 200..299) throw RelayException(if (code == 404) "Busca indisponível no computador" else "HTTP $code", code)
                LinkSearch.parseRelay(conn.inputStream.bufferedReader().use { it.readText() })
            } finally {
                conn.disconnect()
            }
        }

    suspend fun providers(settings0: AppSettings): List<ProviderState> = withContext(Dispatchers.IO) { anyRelay(settings0) { settings ->
        val conn = open(settings, "/v1/providers")
        try {
            val arr = conn.readJson().getJSONArray("providers")
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                ProviderState(o.optString("id"), o.optString("label"), o.optBoolean("ok"), o.optString("detail"))
            }
        } finally {
            conn.disconnect()
        }
    } }
}
