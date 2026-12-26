package br.ancfixo

/**
 * Decide se o modo que o fone informou precisa ser corrigido. Não mexe em Bluetooth: é só a regra,
 * para dar para testar.
 *
 * - Fora do nível pedido (transparente, normal, outro nível, adaptativo…) → corrigir.
 * - Pausado (o usuário quer o transparente de propósito por um tempo) → deixa.
 * - Freio: se já corrigiu [maxCorrecoes] vezes dentro de [janelaMs], o fone provavelmente está
 *   insistindo (ex.: um lado fora do ouvido); espera a janela passar em vez de brigar em laço.
 */
class Guardiao(
    private val maxCorrecoes: Int = 4,
    private val janelaMs: Long = 60_000,
) {
    private val correcoes = ArrayDeque<Long>()

    sealed interface Decisao {
        data object JaEsta : Decisao
        data object Pausado : Decisao
        data class Freado(val ateMs: Long) : Decisao
        data class Corrigir(val alvo: ModosSom) : Decisao
    }

    fun avaliar(atual: ModosSom, nivel: Int, agoraMs: Long, pausadoAteMs: Long): Decisao {
        if (atual.travadoEm(nivel)) return Decisao.JaEsta
        if (agoraMs < pausadoAteMs) return Decisao.Pausado
        while (correcoes.isNotEmpty() && agoraMs - correcoes.first() >= janelaMs) correcoes.removeFirst()
        if (correcoes.size >= maxCorrecoes) return Decisao.Freado(correcoes.first() + janelaMs)
        return Decisao.Corrigir(atual.corrigidoPara(nivel))
    }

    /** Chamar quando a correção foi de fato enviada. */
    fun registrarCorrecao(agoraMs: Long) {
        correcoes.addLast(agoraMs)
    }

    /** O usuário mudou o nível ou retomou: o freio é contra o fone insistindo, não contra o que ele pede. */
    fun soltarFreio() = correcoes.clear()
}
