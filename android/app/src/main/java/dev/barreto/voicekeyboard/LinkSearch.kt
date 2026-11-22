package dev.barreto.voicekeyboard

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Onde buscar, pelo atalho "Buscar": Google, YouTube ou música. */
enum class LinkTab(val label: String, val hint: String) {
    GOOGLE("Google", "Buscar no Google"),
    YOUTUBE("YouTube", "Buscar vídeo"),
    MUSIC("Música", "Buscar música"),
}

/** Para qual serviço vai o link de uma música (a busca é a mesma; o link muda). */
enum class MusicTarget(val wire: String, val label: String, val short: String) {
    SPOTIFY("spotify", "Spotify", "Spotify"),
    YT_MUSIC("ytmusic", "YouTube Music", "YT Music"),
    APPLE("apple", "Apple Music", "Apple"),
    YOUTUBE("youtube", "YouTube", "YouTube"),
    DEEZER("deezer", "Deezer", "Deezer"),
    ;

    companion object {
        fun fromWire(v: String?) = entries.firstOrNull { it.wire == v } ?: SPOTIFY
    }
}

/**
 * Um resultado para tocar e colar o link. [url] vazio: o link depende do serviço escolhido e sai na hora
 * do toque ([LinkSearch.musicLink]); [artist]/[track] servem para achar a mesma música em outro serviço.
 */
data class LinkResult(
    val title: String,
    val subtitle: String,
    val url: String,
    val thumb: String? = null,
    val durationS: Int? = null,
    val artist: String = "",
    val track: String = "",
)

/**
 * Busca e links. Lógica de formato pura (testada na JVM); a rede fica nas funções `suspend`.
 *  - Google: sugestões abertas do Google; o link é o da pesquisa.
 *  - YouTube: pelo relay (yt-dlp no computador), sem chave.
 *  - Música: catálogo da Apple (iTunes Search, Brasil), sem chave, com capa e artista. O link de cada
 *    serviço sai no toque: Apple direto; YouTube e YouTube Music pelo relay; Spotify pelo relay (se o
 *    computador tiver a chave do Spotify) ou a busca do Spotify; Deezer pela API aberta.
 * Sem relay, tudo que depende dele vira um link de busca no próprio serviço (nunca fica sem link).
 */
object LinkSearch {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    /** Espaço como %20 (os apps abrem melhor que "+" no caminho). */
    private fun encPath(s: String) = enc(s).replace("+", "%20")

    fun googleUrl(q: String) = "https://www.google.com/search?q=${enc(q.trim())}"
    fun youtubeSearchUrl(q: String) = "https://www.youtube.com/results?search_query=${enc(q.trim())}"
    fun ytMusicSearchUrl(q: String) = "https://music.youtube.com/search?q=${enc(q.trim())}"
    fun spotifySearchUrl(q: String) = "https://open.spotify.com/search/${encPath(q.trim())}"
    fun deezerSearchUrl(q: String) = "https://www.deezer.com/search/${encPath(q.trim())}"

    /** Resposta de suggestqueries (client=firefox): `["consulta", ["sugestão", ...]]`. */
    fun parseGoogleSuggest(json: String, limit: Int = 8): List<String> = runCatching {
        val arr = JSONArray(json).getJSONArray(1)
        (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }.take(limit)
    }.getOrDefault(emptyList())

    /** A própria consulta primeiro, depois as sugestões (sem repetir). */
    fun googleResults(q: String, suggestions: List<String>): List<LinkResult> {
        val t = q.trim()
        if (t.isEmpty()) return emptyList()
        return (listOf(t) + suggestions).distinctBy { it.lowercase() }.map { LinkResult(it, "Pesquisa Google", googleUrl(it)) }
    }

    /** iTunes Search: músicas com link do Apple Music (sem o `uo=` de rastreio) e capa de 200 px. */
    fun parseItunes(json: String): List<LinkResult> = runCatching {
        val arr = JSONObject(json).getJSONArray("results")
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val name = o.optString("trackName").trim()
            val artist = o.optString("artistName").trim()
            val url = o.optString("trackViewUrl").trim()
            if (name.isEmpty() || url.isEmpty()) return@mapNotNull null
            val album = o.optString("collectionName").trim()
            LinkResult(
                title = name,
                subtitle = listOf(artist, album).filter { it.isNotEmpty() && it != name }.joinToString(" · "),
                url = cleanAppleUrl(url),
                thumb = o.optString("artworkUrl100").takeIf { it.isNotBlank() }?.replace("100x100bb", "200x200bb"),
                durationS = o.optLong("trackTimeMillis", 0).takeIf { it > 0 }?.let { (it / 1000).toInt() },
                artist = artist,
                track = name,
            )
        }.distinctBy { "${it.artist.lowercase()}|${it.track.lowercase()}" }
    }.getOrDefault(emptyList())

    fun cleanAppleUrl(u: String): String {
        val q = u.substringAfter('?', "")
        if (q.isEmpty()) return u
        val kept = q.split('&').filter { !it.startsWith("uo=") }
        return u.substringBefore('?') + if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
    }

    /** Deezer: o primeiro resultado da busca (`data[0].link`). */
    fun parseDeezerFirst(json: String): String? = runCatching {
        JSONObject(json).getJSONArray("data").getJSONObject(0).getString("link").takeIf { it.startsWith("https://") }
    }.getOrNull()

    /** Resposta do relay `/v1/search`. */
    fun parseRelay(json: String): List<LinkResult> = runCatching {
        val arr = JSONObject(json).getJSONArray("results")
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val url = o.optString("url")
            if (!url.startsWith("https://")) return@mapNotNull null
            LinkResult(
                o.optString("title").trim().ifEmpty { url },
                o.optString("subtitle").trim(),
                url,
                o.optString("thumb").takeIf { it.startsWith("https://") },
                o.optInt("durationS", 0).takeIf { it > 0 },
            )
        }
    }.getOrDefault(emptyList())

    /** "3:15" / "1:02:03". */
    fun duration(s: Int?): String? {
        if (s == null || s <= 0) return null
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** O que se procura em outro serviço para achar a mesma música. */
    fun musicQuery(r: LinkResult) = listOf(r.artist, r.track).filter { it.isNotBlank() }.joinToString(" ").ifBlank { r.title }

    // ---- Rede ----

    private fun get(url: String, timeout: Int = 8_000): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = timeout
        c.setRequestProperty("User-Agent", "Dita-Keyboard")
        c.setRequestProperty("Accept", "application/json")
        try {
            if (c.responseCode !in 200..299) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    suspend fun google(q: String): List<LinkResult> = withContext(Dispatchers.IO) {
        val sug = runCatching { parseGoogleSuggest(get("https://suggestqueries.google.com/complete/search?client=firefox&hl=pt-BR&q=${enc(q.trim())}")) }
            .getOrDefault(emptyList())
        googleResults(q, sug)
    }

    suspend fun music(q: String): List<LinkResult> = withContext(Dispatchers.IO) {
        parseItunes(get("https://itunes.apple.com/search?media=music&entity=song&country=BR&limit=15&term=${enc(q.trim())}"))
    }

    /** Vídeos do YouTube pelo relay. Sem relay: erro (a tela oferece abrir a busca no YouTube). */
    suspend fun youtube(settings: AppSettings, q: String): List<LinkResult> = RelayClient.search(settings, "youtube", q.trim(), 8)

    /** Link da música no serviço escolhido. Nunca falha: no pior caso, a busca daquela música no serviço. */
    suspend fun musicLink(settings: AppSettings, r: LinkResult, target: MusicTarget): String {
        val q = musicQuery(r)
        suspend fun relayFirst(source: String): String? =
            if (!settings.isConfigured) null
            else runCatching { RelayClient.search(settings, source, q, 1).firstOrNull()?.url }.getOrNull()
        return when (target) {
            MusicTarget.APPLE -> r.url
            MusicTarget.SPOTIFY -> relayFirst("spotify") ?: spotifySearchUrl(q)
            MusicTarget.YT_MUSIC -> relayFirst("ytmusic") ?: ytMusicSearchUrl(q)
            MusicTarget.YOUTUBE -> relayFirst("youtube") ?: youtubeSearchUrl(q)
            MusicTarget.DEEZER -> withContext(Dispatchers.IO) {
                val dq = if (r.artist.isNotBlank() && r.track.isNotBlank()) "artist:\"${r.artist}\" track:\"${r.track}\"" else q
                runCatching { parseDeezerFirst(get("https://api.deezer.com/search?limit=1&q=${enc(dq)}")) }.getOrNull()
            } ?: deezerSearchUrl(q)
        }
    }
}
