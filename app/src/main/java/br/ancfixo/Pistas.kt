package br.ancfixo

/**
 * Decide se um pacote que o fone mandou por conta própria (estado dos lados, bateria, estojo…) vale como pista
 * de que ele mudou — e por isso o modo deve ser relido. Não mexe em Bluetooth: é só a regra, para dar para testar.
 *
 * Um comando que chega mais de [maxPorJanela] vezes dentro de [janelaMs] é ruído (o fone manda o tempo todo, não
 * só quando sai ou volta ao ouvido): deixa de valer até o fim da conexão, para não reler sem parar.
 */
class FiltroDePistas(
    private val maxPorJanela: Int = 10,
    private val janelaMs: Long = 60_000,
) {
    enum class Resultado { Vale, VirouRuido, Ruido }

    private val vezes = HashMap<Comando, ArrayDeque<Long>>()
    private val ruidosos = HashSet<Comando>()

    fun avaliar(comando: Comando, agoraMs: Long): Resultado {
        if (comando in ruidosos) return Resultado.Ruido
        val fila = vezes.getOrPut(comando) { ArrayDeque() }
        while (fila.isNotEmpty() && agoraMs - fila.first() >= janelaMs) fila.removeFirst()
        fila.addLast(agoraMs)
        if (fila.size > maxPorJanela) {
            ruidosos.add(comando)
            vezes.remove(comando)
            return Resultado.VirouRuido
        }
        return Resultado.Vale
    }
}
