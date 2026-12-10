package br.ancfixo

import br.ancfixo.Guardiao.Decisao
import org.junit.Assert.assertEquals
import org.junit.Test

class GuardiaoTest {
    private val anc5 = ModosSom(0, 5, 0, 0, 0, 0, 0, 0)
    private val transparente = ModosSom(1, 5, 0, 0, 0, 0, 0, 0)
    private val anc3 = ModosSom(0, 3, 0, 0, 0, 0, 0, 0)
    private val adaptativo = ModosSom(0, 5, 1, 0, 1, 0, 0, 0)

    @Test
    fun jaNoNivelNaoFazNada() {
        assertEquals(Decisao.JaEsta, Guardiao().avaliar(anc5, 5, 0, 0))
    }

    @Test
    fun corrigeTransparenteNivelErradoEAdaptativo() {
        val g = Guardiao()
        for (m in listOf(transparente, anc3, adaptativo)) {
            val d = g.avaliar(m, 5, 0, 0) as Decisao.Corrigir
            assertEquals(true, d.alvo.travadoEm(5))
        }
    }

    @Test
    fun pausadoDeixaQuieto() {
        assertEquals(Decisao.Pausado, Guardiao().avaliar(transparente, 5, 1_000, 5_000))
        assertEquals(true, Guardiao().avaliar(transparente, 5, 5_000, 5_000) is Decisao.Corrigir)
    }

    @Test
    fun freiaQuandoOFoneInsiste() {
        val g = Guardiao(maxCorrecoes = 3, janelaMs = 60_000)
        for (t in listOf(0L, 10_000L, 20_000L)) {
            assertEquals(true, g.avaliar(transparente, 5, t, 0) is Decisao.Corrigir)
            g.registrarCorrecao(t)
        }
        assertEquals(Decisao.Freado(60_000), g.avaliar(transparente, 5, 30_000, 0))
        // passou um minuto da primeira: volta a corrigir
        assertEquals(true, g.avaliar(transparente, 5, 60_000, 0) is Decisao.Corrigir)
    }
}
