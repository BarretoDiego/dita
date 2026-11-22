package dev.barreto.voicekeyboard

import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Pareamento com o Dita Desktop por QR code:
 * dita://pair?v=2&name=<nome>&pair=<segredo de uso único>&url=<https>&url=<https>...&fp=<sha256 do certificado da rede local>
 * As URLs vêm em ordem de preferência (Tailscale HTTPS, rede local HTTPS, personalizada).
 * O QR não traz o token: o celular pede para entrar, os dois mostram o mesmo código de 6 dígitos
 * e só depois do "Aprovar" no computador chega um token exclusivo deste aparelho.
 */
data class PairInfo(val name: String, val secret: String, val urls: List<String>, val fingerprint: String?)

object Pairing {
    fun parse(raw: String): PairInfo? {
        val text = raw.trim()
        if (!text.startsWith("dita://pair")) return null
        val query = text.substringAfter('?', "")
        val params = query.split('&').filter { '=' in it }.map {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        fun one(k: String) = params.firstOrNull { it.first == k }?.second
        if (one("v") != "2") return null
        val secret = one("pair")?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{32,128}")) } ?: return null
        val fp = one("fp")?.lowercase()?.replace(":", "")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        // Rede local é certificado autoassinado: sem a impressão digital do QR, o endereço não é usado.
        val urls = params.filter { it.first == "url" }.map { it.second.trim().trimEnd('/') }
            .filter { runCatching { URI(it).scheme == "https" }.getOrDefault(false) }
            .filter { fp != null || route(it) != Route.LAN }
        if (urls.isEmpty()) return null
        return PairInfo(one("name").orEmpty().ifBlank { "Computador" }.take(60), secret, urls, fp)
    }

    /** Código de confirmação: HMAC-SHA256(segredo, nonce), 4 primeiros bytes, módulo 1.000.000. */
    fun code(secretHex: String, nonce: String): String {
        val key = ByteArray(secretHex.length / 2) { secretHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val mac = javax.crypto.Mac.getInstance("HmacSHA256").run {
            init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
            doFinal(nonce.toByteArray(Charsets.UTF_8))
        }
        val n = ((mac[0].toLong() and 0xff) shl 24) or ((mac[1].toLong() and 0xff) shl 16) or ((mac[2].toLong() and 0xff) shl 8) or (mac[3].toLong() and 0xff)
        return "%06d".format(n % 1_000_000)
    }

    /**
     * Cabeçalho que o relay novo põe em todas as respostas de pareamento. Um 404 com ele (ou com o corpo
     * JSON de erro do relay) é "pedido não encontrado" de verdade, não "relay antigo sem o X-Pair-Secret".
     */
    const val CONTRACT_HEADER = "X-Pair-V"

    /** Só repete com ?secret= na URL quando o relay é comprovadamente antigo: 404 sem o cabeçalho e sem corpo JSON. */
    fun isLegacyRelay(status: Int, contractHeader: String?, body: String): Boolean {
        if (status != 404 || !contractHeader.isNullOrBlank()) return false
        val json = runCatching { org.json.JSONObject(body) }.getOrNull()
        return json?.has("error") != true
    }

    /** Dica quando nenhum endereço do QR responde, conforme as rotas que ele trouxe. */
    fun unreachableHint(urls: List<String>): String {
        val local = urls.any { route(it) == Route.LAN }
        val tailnet = urls.any { runCatching { URI(it).host.orEmpty() }.getOrDefault("").endsWith(".ts.net") }
        return when {
            local && tailnet -> "Confira se o computador está ligado e se o celular está na mesma rede que ele ou com o Tailscale ligado."
            tailnet -> "Confira se o computador está ligado e se o Tailscale está ligado no celular."
            local -> "Confira se o computador está ligado e se o celular está na mesma rede que ele."
            else -> "Confira se o computador está ligado e com o Dita aberto."
        }
    }

    fun newNonce(): String = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /**
     * Rota de um endereço, que decide como o certificado é conferido:
     *  - LAN (IP privado, link-local, CGNAT, loopback ou nome .local): certificado autoassinado do Dita Desktop,
     *    só vale com a impressão digital do QR (sem ela, não conecta);
     *  - PUBLIC (Tailscale *.ts.net e URLs próprias): cadeia do sistema + nome do host, sem pino.
     */
    enum class Route { LAN, PUBLIC }

    fun route(url: String): Route {
        val host = runCatching { URI(url).host }.getOrNull()?.trim('[', ']')?.lowercase() ?: return Route.LAN
        if (host.endsWith(".local") || host == "localhost") return Route.LAN
        val v4 = host.split('.').takeIf { it.size == 4 }?.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }?.takeIf { it.size == 4 }
        if (v4 != null) {
            val (a, b) = v4
            return when {
                a == 10 || a == 127 -> Route.LAN
                a == 172 && b in 16..31 -> Route.LAN
                a == 192 && b == 168 -> Route.LAN
                a == 169 && b == 254 -> Route.LAN
                a == 100 && b in 64..127 -> Route.LAN // CGNAT (IPs da tailnet sem o nome .ts.net)
                else -> Route.PUBLIC
            }
        }
        if (':' in host) {
            // IPv6: loopback, ULA (fc00::/7) e link-local (fe80::/10)
            return if (host == "::1" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb")) Route.LAN else Route.PUBLIC
        }
        return Route.PUBLIC
    }

    /** Só a rede local usa o pino do QR. */
    fun needsPin(url: String): Boolean = route(url) == Route.LAN

    fun sha256Hex(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

    /** Aceita só o certificado com a impressão digital do QR (rede local, autoassinado). */
    fun pinnedSocketFactory(fingerprint: String): SSLSocketFactory {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw java.security.cert.CertificateException("cliente")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("Sem certificado")
                if (sha256Hex(leaf.encoded) != fingerprint) throw java.security.cert.CertificateException("Certificado não confere com o pareamento")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }.socketFactory
    }

    /**
     * Rede local com pino: só o certificado do QR, e o pino identifica o servidor (o IP muda, o nome não importa).
     * Rede local sem pino: fica a confiança padrão (autoassinado falha, como deve).
     * Tailscale e URL própria: confiança padrão do sistema, com checagem do nome do host.
     */
    fun secure(conn: java.net.HttpURLConnection, url: String, fingerprint: String?) {
        if (conn is HttpsURLConnection && fingerprint != null && route(url) == Route.LAN) {
            conn.sslSocketFactory = pinnedSocketFactory(fingerprint)
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, session ->
                runCatching { sha256Hex((session.peerCertificates.first() as X509Certificate).encoded) == fingerprint }.getOrDefault(false)
            }
        }
    }
}
