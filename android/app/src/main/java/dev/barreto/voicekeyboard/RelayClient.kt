package dev.barreto.voicekeyboard

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class Transcription(val text: String, val raw: String, val elapsedMs: Long)
data class ProviderState(val id: String, val label: String, val ok: Boolean, val detail: String)

class RelayException(message: String) : IOException(message)

object RelayClient {
    private fun open(settings: AppSettings, path: String): HttpURLConnection {
        val url = URL(settings.relayUrl.trim().trimEnd('/') + path)
        return (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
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
            throw RelayException(msg)
        }
        return json ?: throw RelayException("Resposta inválida do relay")
    }

    suspend fun transcribe(settings: AppSettings, provider: ProviderId, wav: ByteArray): Transcription =
        withContext(Dispatchers.IO) {
            val q = "provider=${provider.wire}" +
                "&language=${URLEncoder.encode(settings.language, "UTF-8")}" +
                "&postprocess=${if (settings.postprocess) 1 else 0}"
            val conn = open(settings, "/v1/transcribe?$q")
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

    suspend fun providers(settings: AppSettings): List<ProviderState> = withContext(Dispatchers.IO) {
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
    }
}
