package dev.barreto.voicekeyboard

import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Qual computador pareado atende o ditado agora.
 *
 * A ordem é a da lista de computadores (o escolhido em Ajustes primeiro). Quem não respondeu, ou
 * respondeu que não consegue transcrever (login do Codex ausente, assinatura sem limite…), vai para o
 * fim da fila por um tempo, mas continua sendo tentado por último: o ditado só falha se TODOS falharem.
 */
class RouteBoard(private val now: () -> Long = System::currentTimeMillis) {
    /** "<url>|*" = computador fora do ar; "<url>|<provider>" = no ar, mas sem conseguir esse provider. */
    private val coolUntil = ConcurrentHashMap<String, Long>()

    private fun key(pc: SavedComputer, provider: String?) = "${pc.url}|${provider ?: "*"}"

    fun isCooling(pc: SavedComputer, provider: String?): Boolean {
        val t = now()
        return (coolUntil[key(pc, null)] ?: 0L) > t || (provider != null && (coolUntil[key(pc, provider)] ?: 0L) > t)
    }

    fun markDown(pc: SavedComputer, provider: String?, forMs: Long = if (provider == null) NODE_COOL_MS else PROVIDER_COOL_MS) {
        coolUntil[key(pc, provider)] = now() + forMs
    }

    fun markUp(pc: SavedComputer, provider: String?) {
        coolUntil.remove(key(pc, null))
        if (provider != null) coolUntil.remove(key(pc, provider))
    }

    /** Mesma ordem, mas quem está de castigo vai para o fim. */
    fun order(routes: List<SavedComputer>, provider: String?): List<SavedComputer> {
        val (cool, ready) = routes.partition { isCooling(it, provider) }
        return ready + cool
    }

    /**
     * Tenta [block] em cada computador, na ordem, até um funcionar. Só passa para o próximo quando o
     * problema é do computador (sem rede, login, limite); erro do pedido (áudio inválido, grande demais) volta direto.
     */
    suspend fun <T> run(routes: List<SavedComputer>, provider: String?, block: suspend (SavedComputer) -> T): T {
        val ordered = order(routes, provider)
        val failures = ArrayList<Pair<SavedComputer, IOException>>(ordered.size)
        for (pc in ordered) {
            try {
                return block(pc).also { markUp(pc, provider) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                if (!failsOver(e.status)) throw e
                markDown(pc, if (e.status == 401 || e.status == 403) null else provider)
                failures += pc to e
            } catch (e: IOException) {
                markDown(pc, null)
                failures += pc to e
            }
        }
        if (failures.size == 1) throw failures[0].second
        throw summary(failures)
    }

    companion object {
        const val NODE_COOL_MS = 30_000L
        const val PROVIDER_COOL_MS = 60_000L

        /** O problema é deste computador, não do pedido. */
        fun failsOver(status: Int) = status == 401 || status == 403 || status == 404 || status == 408 || status == 429 || status >= 500

        fun summary(failures: List<Pair<SavedComputer, IOException>>): RelayException {
            if (failures.isEmpty()) return RelayException("Nenhum computador configurado")
            val offline = failures.filter { it.second !is RelayException }
            val msg = if (offline.size == failures.size) {
                "Nenhum computador respondeu (${failures.joinToString { it.first.label }})"
            } else {
                failures.joinToString("; ") { (pc, e) ->
                    "${pc.label}: " + if (e is RelayException) (e.message ?: "erro").take(60) else "sem conexão"
                }
            }
            return RelayException(msg, failures.mapNotNull { (it.second as? RelayException)?.status }.firstOrNull() ?: 0)
        }
    }
}
