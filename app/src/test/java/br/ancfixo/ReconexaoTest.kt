package br.ancfixo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconexaoTest {
    @Test
    fun esperaCresceEParaEmUmMinuto() {
        val r = Reconexao()
        assertEquals(listOf(5_000L, 20_000L, 60_000L, 60_000L, 60_000L), listOf(0, 1, 2, 3, 50).map(r::esperaMs))
    }

    @Test
    fun pistaValeAntesDaPrimeiraTentativa() {
        assertTrue(Reconexao().aceitaPista(0))
    }

    @Test
    fun rajadaDePistasNaoViraRajadaDeTentativas() {
        val r = Reconexao(intervaloDePistaMs = 15_000)
        r.registrarTentativa(100_000)
        assertFalse(r.aceitaPista(100_500))
        assertFalse(r.aceitaPista(114_999))
        assertTrue(r.aceitaPista(115_000))
    }
}
