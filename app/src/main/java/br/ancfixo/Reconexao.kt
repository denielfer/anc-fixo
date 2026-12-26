package br.ancfixo

/**
 * Decide quando tentar de novo abrir o canal depois de uma falha. Não mexe em Bluetooth: é só a regra,
 * para dar para testar.
 *
 * O canal só atende um app por vez, e quem o segura pode soltar a qualquer momento: a espera cresce com as
 * falhas, mas para em 1 min. Um sinal de que o fone voltou a ser usado aqui (música tocando) antecipa a
 * tentativa, desde que a última não tenha sido há menos de [intervaloDePistaMs] — players avisam em rajada.
 */
class Reconexao(private val intervaloDePistaMs: Long = 15_000) {
    private var ultimaTentativaMs: Long? = null

    fun registrarTentativa(agoraMs: Long) {
        ultimaTentativaMs = agoraMs
    }

    fun aceitaPista(agoraMs: Long): Boolean =
        ultimaTentativaMs?.let { agoraMs - it >= intervaloDePistaMs } ?: true

    fun esperaMs(falhas: Int): Long = ESPERAS_MS[falhas.coerceIn(0, ESPERAS_MS.lastIndex)]

    private companion object {
        val ESPERAS_MS = longArrayOf(5_000, 20_000, 60_000)
    }
}
