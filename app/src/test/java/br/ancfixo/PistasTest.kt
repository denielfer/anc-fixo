package br.ancfixo

import br.ancfixo.FiltroDePistas.Resultado
import org.junit.Assert.assertEquals
import org.junit.Test

class PistasTest {
    private val tws = Comando(0x01, 0x02)
    private val bateria = Comando(0x01, 0x03)

    @Test
    fun rajadaCurtaVale() {
        val f = FiltroDePistas(maxPorJanela = 3, janelaMs = 60_000)
        repeat(3) { assertEquals(Resultado.Vale, f.avaliar(tws, it * 100L)) }
    }

    @Test
    fun comandoFrequenteViraRuidoEFicaIgnorado() {
        val f = FiltroDePistas(maxPorJanela = 3, janelaMs = 60_000)
        repeat(3) { f.avaliar(tws, it * 1_000L) }
        assertEquals(Resultado.VirouRuido, f.avaliar(tws, 3_000))
        assertEquals(Resultado.Ruido, f.avaliar(tws, 3_500))
        assertEquals(Resultado.Ruido, f.avaliar(tws, 10 * 60_000L))
    }

    @Test
    fun cadaComandoContaSeparado() {
        val f = FiltroDePistas(maxPorJanela = 2, janelaMs = 60_000)
        f.avaliar(tws, 0)
        f.avaliar(tws, 1)
        assertEquals(Resultado.Vale, f.avaliar(bateria, 2))
        assertEquals(Resultado.VirouRuido, f.avaliar(tws, 3))
        assertEquals(Resultado.Vale, f.avaliar(bateria, 4))
    }

    @Test
    fun foraDaJanelaNaoConta() {
        val f = FiltroDePistas(maxPorJanela = 2, janelaMs = 60_000)
        f.avaliar(tws, 0)
        f.avaliar(tws, 1_000)
        // Os dois primeiros saem da janela: tirar e pôr o fone de tempos em tempos sempre vale.
        assertEquals(Resultado.Vale, f.avaliar(tws, 61_000))
        assertEquals(Resultado.Vale, f.avaliar(tws, 62_000))
    }
}
