package dev.barreto.voicekeyboard

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Item da área de transferência compartilhada como o relay manda (GET /v1/clip e SSE). */
data class SharedClip(val id: String, val text: String, val from: String, val device: String, val at: Long, val origin: String = "") {
    val fromComputer: Boolean get() = from == "computer"
}

/** O que o atalho "Enviar ao computador" manda. */
sealed interface SendPick {
    data class Text(val text: String) : SendPick
    /** Marcado como sensível (senha, código): nunca sai do celular. */
    data object Sensitive : SendPick
    /** O mais novo veio do próprio computador: mandar de volta não faz sentido. */
    data object FromComputer : SendPick
    data object TooLong : SendPick
    data object Nothing : SendPick
}

/**
 * Área de transferência compartilhada com o computador pareado (rotas /v1/clip do relay).
 * O IME usa a conexão para envio manual ou sincronização automática. A rede fica em [ClipLink].
 */
object ClipShare {
    /** Mesmo limite do relay (CLIP_MAX_CHARS). */
    const val MAX_CHARS = 64 * 1024
    const val MAX_DEVICE = 40

    /** Corpo do POST /v1/clip: sempre `from: "phone"`. */
    fun body(text: String, device: String, origin: String = ""): String {
        val o = JSONObject().put("text", text).put("from", "phone")
        if (origin.isNotEmpty()) o.put("origin", origin)
        device.trim().take(MAX_DEVICE).takeIf { it.isNotEmpty() }?.let { o.put("device", it) }
        return o.toString()
    }

    /** Nome curto do celular: o que a pessoa deu ao aparelho, senão o modelo. */
    fun deviceName(userName: String?, model: String?): String =
        listOf(userName, model).firstNotNullOfOrNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }?.take(MAX_DEVICE) ?: "Celular"

    fun parseClip(o: JSONObject?): SharedClip? {
        if (o == null) return null
        val text = o.opt("text") as? String ?: return null
        val at = (o.opt("at") as? Number)?.toLong() ?: return null
        if (text.isBlank() || at <= 0) return null
        return SharedClip(o.optString("id"), text, o.optString("from"), o.optString("device").trim(), at, o.optString("origin"))
    }

    /** Resposta do GET /v1/clip (`{clips: [...]}`); resposta estranha vira lista vazia. */
    fun parseList(body: String): List<SharedClip> = runCatching {
        val arr = JSONObject(body).optJSONArray("clips") ?: return emptyList()
        (0 until arr.length()).mapNotNull { parseClip(arr.optJSONObject(it)) }
    }.getOrDefault(emptyList())

    /** `data:` de um evento `clip` do SSE. */
    fun parseEvent(data: String): SharedClip? = runCatching { parseClip(JSONObject(data)) }.getOrNull()

    /**
     * O que entra no celular: itens dos outros aparelhos, mais novos que [since], sem repetir, do mais
     * velho para o mais novo (o último vira o chip "Colar"). O [since] avança também com os ecos do
     * próprio celular, para não pedir de novo.
     */
    fun accept(clips: List<SharedClip>, since: Long, own: String = ""): Pair<List<SharedClip>, Long> {
        val fresh = clips.filter { it.at > since }
        val next = (fresh.maxOfOrNull { it.at } ?: since).coerceAtLeast(since)
        val keep = fresh.filter { (if (it.origin.isEmpty()) it.fromComputer else it.origin != own) && it.text.isNotBlank() && it.text.length <= ClipboardHistory.MAX_CHARS }
            .sortedBy { it.at }
        // Mesmo texto duas vezes no lote (ou o mesmo item pelo SSE e pelo GET): fica a vez mais nova.
        val newest = keep.associateBy { it.text }
        return keep.filter { newest[it.text] === it } to next
    }

    /**
     * Escolhe o que enviar: o que está copiado agora no sistema ([systemText], null se não deu para ler)
     * ou, sem isso, o mais novo do histórico. Marcado como sensível nunca vai.
     */
    fun pickToSend(systemText: String?, systemSensitive: Boolean, latest: Clip?): SendPick {
        if (systemSensitive) return SendPick.Sensitive
        val text = systemText?.takeIf { it.isNotBlank() }
        if (text != null) {
            if (latest != null && latest.text == text && latest.fromComputer) return SendPick.FromComputer
            return if (text.length > MAX_CHARS) SendPick.TooLong else SendPick.Text(text)
        }
        latest ?: return SendPick.Nothing
        if (latest.fromComputer) return SendPick.FromComputer
        return if (latest.text.length > MAX_CHARS) SendPick.TooLong else SendPick.Text(latest.text)
    }

    /** Aviso para cada resposta do envio (null = deu certo). */
    fun sendError(code: Int): String? = when (code) {
        in 200..299 -> null
        400 -> "Nada para enviar"
        401, 403 -> "O computador não reconheceu este celular. Pareie de novo."
        404 -> "O Dita do computador ainda não recebe textos. Atualize-o."
        413 -> "Texto grande demais para enviar"
        in 500..599 -> "O computador teve um problema. Tente de novo."
        else -> "Não deu para enviar (erro $code)"
    }

    const val OFFLINE = "Sem conexão com o computador"

    /** Espera antes de reconectar o SSE: 2 s, 4 s, 8 s… até 1 min. */
    fun backoff(attempt: Int): Long = (2_000L shl attempt.coerceIn(0, 5)).coerceAtMost(60_000L)

    // ---------- último `at` visto (relógio do relay), por aparelho ----------

    private const val PREFS = "clip_share"
    private fun state(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun since(ctx: Context, url: String): Long = state(ctx).getLong("since:$url", 0L)
    fun saveSince(ctx: Context, url: String, at: Long) = state(ctx).edit { putLong("since:$url", at) }

    /** Servidor novo (pareamento ou endereço manual): o `since` era do relógio do anterior. */
    @Synchronized
    fun origin(ctx: Context): String = state(ctx).getString("origin", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").also {
        state(ctx).edit { putString("origin", it) }
    }
}

/** Leitor de Server-Sent Events, linha a linha (o relay manda `event:` + `data:` e comentários `:`). */
class SseParser {
    data class Event(val event: String, val data: String)

    private var event = ""
    private val data = StringBuilder()

    /** Uma linha sem o `\n`; devolve o evento quando a linha em branco o fecha. */
    fun line(raw: String): Event? {
        val l = raw.removeSuffix("\r")
        if (l.isEmpty()) {
            if (data.isEmpty() && event.isEmpty()) return null
            val e = Event(event.ifEmpty { "message" }, data.toString())
            event = ""
            data.clear()
            return e
        }
        if (l.startsWith(":")) return null
        val field = l.substringBefore(':')
        val value = if (':' in l) l.substringAfter(':').removePrefix(" ") else ""
        when (field) {
            "event" -> event = value
            "data" -> { if (data.isNotEmpty()) data.append('\n'); data.append(value) }
        }
        return null
    }
}

/**
 * Rede da área compartilhada. [send] manda um texto; [start]/[stop] seguram o SSE de /v1/clip/events só
 * enquanto o recebimento está ativo. A cada conexão, busca o que perdeu com
 * GET /v1/clip?since=. Relay antigo (404) ou token recusado: para de tentar por [PAUSE_MS].
 * [onReceive] roda na thread principal com os itens novos do computador (do mais velho ao mais novo).
 */
class ClipLink(
    private val ctx: Context,
    private val scope: CoroutineScope,
    /** O segundo argumento indica o histórico da primeira conexão, que não substitui a cópia local. */
    private val onReceive: (List<SharedClip>, Boolean) -> Unit,
) {
    @Volatile private var conn: HttpURLConnection? = null
    private var job: Job? = null
    @Volatile private var lastGood: String? = null
    private var pausedUntil = 0L
    private var since = 0L
    private var server: String? = null

    private companion object {
        const val PAUSE_MS = 30 * 60_000L
        /** O relay manda `: ping` a cada 25 s; sem nada por 70 s, a conexão caiu. */
        const val READ_TIMEOUT = 70_000
        /** Conexão que durou isso já conta como boa: a espera volta ao começo. */
        const val STABLE_MS = 30_000L
    }

    private sealed interface End {
        data object Dropped : End
        data object Stop : End
    }

    private fun open(s: AppSettings, base: String, path: String, accept: String, readTimeout: Int): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            this.readTimeout = readTimeout
            setRequestProperty("Authorization", "Bearer ${s.token.trim()}")
            setRequestProperty("Accept", accept)
            instanceFollowRedirects = false
            useCaches = false
            Pairing.secure(this, base, s.pinFp.ifBlank { null })
        }

    private fun order(s: AppSettings): List<String> {
        val urls = s.allUrls
        return (listOfNotNull(lastGood?.takeIf { it in urls }) + urls).distinct()
    }

    /** Envia ao computador. Devolve null se deu certo, senão o aviso para mostrar. */
    suspend fun send(settings: AppSettings, text: String, device: String): String? = withContext(Dispatchers.IO) {
        val s = settings.clipConnection() ?: return@withContext "Escolha um servidor para a área de transferência"
        if (!s.isConfigured) return@withContext "Pareie com o computador primeiro"
        val body = ClipShare.body(text, device, ClipShare.origin(ctx)).toByteArray()
        var err: String = ClipShare.OFFLINE
        for (base in order(s)) {
            val c = try { open(s, base, "/v1/clip", "application/json", 10_000) } catch (_: IOException) { continue }
            try {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body) }
                val code = c.responseCode
                // 5xx: este endereço está com problema; tenta o próximo.
                if (code in 500..599) { err = ClipShare.sendError(code)!!; continue }
                lastGood = base
                return@withContext ClipShare.sendError(code)
            } catch (_: IOException) {
                // sem rota por este endereço: próximo
            } finally {
                c.disconnect()
            }
        }
        err
    }

    /** Conecta ao servidor escolhido quando o recebimento está habilitado. */
    fun start(settings: AppSettings) {
        val s = settings.clipConnection() ?: return stop()
        if (!s.isConfigured || !s.clipReceive) return stop()
        // Pareou com outro servidor (nas configurações): a pausa e o endereço bom eram do anterior.
        val k = s.allUrls.joinToString("\n") + "\n" + s.token.trim().hashCode()
        if (k != server) { stop(); server = k; lastGood = null; pausedUntil = 0L }
        if (job?.isActive == true) return
        if (SystemClock.elapsedRealtime() < pausedUntil) return
        // Relido a cada vez: as configurações zeram ao parear de novo.
        since = ClipShare.since(ctx, s.relayUrl)
        job = scope.launch(Dispatchers.IO) { loop(s) }
    }

    /** Interrompe a assinatura e libera o socket. */
    fun stop() {
        job?.cancel()
        job = null
        val c = conn ?: return
        conn = null
        // Fechar o socket destrava a leitura parada; fora da thread principal (pode mexer na rede).
        scope.launch(Dispatchers.IO) { runCatching { c.disconnect() } }
    }

    private suspend fun loop(s: AppSettings) {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            val began = SystemClock.elapsedRealtime()
            val end = runCatching { session(s) }.getOrElse { End.Dropped }
            if (end == End.Stop) return
            if (SystemClock.elapsedRealtime() - began > STABLE_MS) attempt = 0
            delay(ClipShare.backoff(attempt++))
        }
    }

    /** Uma conexão SSE pelo primeiro endereço que responder; volta quando ela cai. */
    private suspend fun session(s: AppSettings): End {
        for (base in order(s)) {
            val c = try {
                open(s, base, "/v1/clip/events", "text/event-stream", READ_TIMEOUT).also { conn = it }
            } catch (_: IOException) { continue }
            try {
                val code = try { c.responseCode } catch (_: IOException) { continue }
                // O teclado fechou enquanto conectava: não fica pendurado numa conexão que ninguém quer.
                if (!currentCoroutineContext().isActive) return End.Stop
                when {
                    code == 404 || code == 401 || code == 403 -> {
                        // Relay sem a função ou token recusado: insistir não muda nada.
                        pausedUntil = SystemClock.elapsedRealtime() + PAUSE_MS
                        return End.Stop
                    }
                    code in 500..599 -> continue
                    code != 200 -> return End.Dropped
                }
                lastGood = base
                catchUp(s, base)
                val parser = SseParser()
                c.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    while (currentCoroutineContext().isActive) {
                        val line = r.readLine() ?: break
                        val ev = parser.line(line) ?: continue
                        if (ev.event == "clip") ClipShare.parseEvent(ev.data)?.let { deliver(s.relayUrl, listOf(it)) }
                    }
                }
                return End.Dropped
            } catch (_: IOException) {
                return End.Dropped
            } finally {
                if (conn === c) conn = null
                runCatching { c.disconnect() }
            }
        }
        return End.Dropped
    }

    /** O que chegou enquanto estava desconectado. */
    private suspend fun catchUp(s: AppSettings, base: String) {
        val after = withContext(Dispatchers.Main) { since }
        val c = open(s, base, "/v1/clip?since=$after", "application/json", 10_000)
        try {
            if (c.responseCode != 200) return
            val body = c.inputStream.bufferedReader().use { it.readText() }
            deliver(s.relayUrl, ClipShare.parseList(body), baseline = after == 0L)
        } finally {
            c.disconnect()
        }
    }

    private suspend fun deliver(url: String, clips: List<SharedClip>, baseline: Boolean = false) {
        if (clips.isEmpty()) return
        withContext(Dispatchers.Main) {
            val (fresh, next) = ClipShare.accept(clips, since, ClipShare.origin(ctx))
            if (next > since) {
                since = next
                ClipShare.saveSince(ctx, url, next)
            }
            if (fresh.isNotEmpty()) onReceive(fresh, baseline)
        }
    }
}
