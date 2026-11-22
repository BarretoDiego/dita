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
        val urls = params.filter { it.first == "url" }.map { it.second.trim().trimEnd('/') }
            .filter { runCatching { URI(it).scheme == "https" }.getOrDefault(false) }
        if (urls.isEmpty()) return null
        val fp = one("fp")?.lowercase()?.replace(":", "")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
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

    fun newNonce(): String = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Endereço com certificado público (Tailscale) não precisa de pino. */
    fun needsPin(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull() ?: return true
        return !host.endsWith(".ts.net")
    }

    fun sha256Hex(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

    /**
     * Aceita só o certificado com a impressão digital do QR (rede local, autoassinado).
     * O nome do host não é checado: o pino já identifica o servidor.
     */
    fun pinnedSocketFactory(fingerprint: String): SSLSocketFactory {
        // Primeiro a confiança normal do sistema (URL personalizada com certificado público);
        // se falhar, só aceita o certificado com a impressão digital do QR.
        val system = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as java.security.KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw java.security.cert.CertificateException("cliente")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (runCatching { system.checkServerTrusted(chain, authType) }.isSuccess) return
                val leaf = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("Sem certificado")
                if (sha256Hex(leaf.encoded) != fingerprint) throw java.security.cert.CertificateException("Certificado não confere com o pareamento")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }.socketFactory
    }

    /** Aplica o pino na conexão quando o endereço é da rede local. */
    fun secure(conn: java.net.HttpURLConnection, url: String, fingerprint: String?) {
        if (conn is HttpsURLConnection && fingerprint != null && needsPin(url)) {
            conn.sslSocketFactory = pinnedSocketFactory(fingerprint)
            // Com certificado público, o nome do host continua sendo checado; com o pino, o pino identifica o servidor.
            val default = HttpsURLConnection.getDefaultHostnameVerifier()
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { host, session ->
                default.verify(host, session) || runCatching {
                    sha256Hex((session.peerCertificates.first() as X509Certificate).encoded) == fingerprint
                }.getOrDefault(false)
            }
        }
    }
}
