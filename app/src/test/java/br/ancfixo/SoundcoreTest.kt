package br.ancfixo

import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundcoreTest {
    private fun b(vararg v: Int) = Soundcore.bytes(*v)

    /** Pacote de entrada montado à mão (o fone manda com prefixo 09 FF 00 00 01). */
    private fun entrada(comando: Comando, corpo: ByteArray): ByteArray {
        val tam = 5 + 2 + 2 + corpo.size + 1
        val p = Soundcore.PREFIXO_ENTRADA + b(comando.a, comando.b, tam and 0xFF, tam shr 8) + corpo
        return p + Soundcore.checksum(p)
    }

    @Test
    fun pedirEstadoBateComOExemploDoOpenScq30() {
        assertArrayEquals(
            b(0x08, 0xee, 0x00, 0x00, 0x00, 0x01, 0x01, 0x0a, 0x00, 0x02),
            Soundcore.montar(Soundcore.PEDIR_ESTADO),
        )
    }

    @Test
    fun definirModosMontaCorpoDe7Bytes() {
        val m = ModosSom(0, 5, 0, 0, 0, 1, 0, 0)
        val p = Soundcore.montar(Soundcore.DEFINIR_MODOS_SOM, m.bytes())
        assertEquals(17, p.size)
        assertArrayEquals(b(0x06, 0x81, 17, 0), p.copyOfRange(5, 9))
        assertArrayEquals(b(0x00, 0x50, 0x00, 0x00, 0x01, 0x00, 0x00), p.copyOfRange(9, 16))
        assertEquals(Soundcore.checksum(p, 16), p[16])
    }

    @Test
    fun leModoDentroDoEstadoRealDoLiberty5() {
        // Corpo do pacote de estado de um Liberty 5 real (issue 226 do OpenSCQ30): ANC manual 5.
        val corpo = ByteArray(154)
        b(0x00, 0x50, 0x00, 0x00, 0x00, 0x00, 0x00, 0x33).copyInto(corpo, 119)
        val m = ModosSom.lerDoEstado(corpo)!!
        assertEquals(ModosSom.ANC, m.ambiente)
        assertEquals(5, m.ancManual)
        assertTrue(m.travadoEm(5))
    }

    @Test
    fun rejeitaValoresSemSentido() {
        assertNull(ModosSom.ler(b(0x07, 0x50, 0, 0, 0, 0, 0)))  // ambiente inexistente
        assertNull(ModosSom.ler(b(0x00, 0x00, 0, 0, 0, 0, 0)))  // nível manual 0
        assertNull(ModosSom.ler(b(0x00, 0x50, 0, 0, 0, 0)))     // faltando byte
        assertNull(ModosSom.lerDoEstado(ByteArray(100)))
    }

    @Test
    fun correcaoMantemVentoETransparencia() {
        val atual = ModosSom.ler(b(0x01, 0x32, 0x01, 0x01, 0x03, 0x04, 0x00))!!
        val alvo = atual.corrigidoPara(5)
        assertArrayEquals(b(0x00, 0x52, 0x01, 0x00, 0x03, 0x04, 0x00), alvo.bytes())
    }

    @Test
    fun leitorJuntaPedacosEPulaLixo() {
        val aviso = entrada(Soundcore.AVISO_MODOS_SOM, b(0x01, 0x50, 0, 0, 0, 0, 0))
        val ack = entrada(Soundcore.DEFINIR_MODOS_SOM, ByteArray(0))
        val tudo = b(0xAA, 0x09, 0x00) + aviso + ack
        val leitor = LeitorPacotes()
        val pacotes = mutableListOf<Pacote>()
        for (i in tudo.indices step 4) {
            val pedaco = tudo.copyOfRange(i, minOf(i + 4, tudo.size))
            pacotes += leitor.alimentar(pedaco)
        }
        assertEquals(listOf(Soundcore.AVISO_MODOS_SOM, Soundcore.DEFINIR_MODOS_SOM), pacotes.map { it.comando })
        assertEquals(ModosSom.TRANSPARENTE, ModosSom.ler(pacotes[0].corpo)!!.ambiente)
        assertEquals(0, pacotes[1].corpo.size)
    }

    @Test
    fun leitorDescartaChecksumErrado() {
        val ruim = entrada(Soundcore.AVISO_MODOS_SOM, b(0x01, 0x50, 0, 0, 0, 0, 0))
        ruim[ruim.size - 1] = (ruim.last() + 1).toByte()
        val bom = entrada(Soundcore.AVISO_MODOS_SOM, b(0x02, 0x50, 0, 0, 0, 0, 0))
        val pacotes = LeitorPacotes().alimentar(ruim + bom)
        assertEquals(1, pacotes.size)
        assertEquals(ModosSom.NORMAL, ModosSom.ler(pacotes[0].corpo)!!.ambiente)
    }

    @Test
    fun leitorAguentaByteAByteEPacoteMaiorQueOBuffer() {
        // Corpo de 3000 bytes: maior que o buffer inicial (1024), obriga o leitor a crescer.
        val grande = entrada(Soundcore.PEDIR_ESTADO, ByteArray(3000) { (it % 251).toByte() })
        val aviso = entrada(Soundcore.AVISO_MODOS_SOM, b(0x00, 0x50, 0, 0, 0, 0, 0))
        val tudo = b(0x11, 0x22) + grande + b(0x09, 0xFF) + aviso
        val leitor = LeitorPacotes()
        val pacotes = mutableListOf<Pacote>()
        for (x in tudo) pacotes += leitor.alimentar(byteArrayOf(x))
        assertEquals(listOf(Soundcore.PEDIR_ESTADO, Soundcore.AVISO_MODOS_SOM), pacotes.map { it.comando })
        assertArrayEquals(ByteArray(3000) { (it % 251).toByte() }, pacotes[0].corpo)
    }

    @Test
    fun leitorReaproveitaOBufferEmMuitasLeituras() {
        // Muitos pacotes em pedaços de 7 bytes: o buffer é compactado várias vezes sem perder nada.
        val leitor = LeitorPacotes()
        val pedaco = ByteArray(1024)
        var lidos = 0
        val um = entrada(Soundcore.AVISO_MODOS_SOM, b(0x02, 0x30, 0, 0, 0, 0, 0))
        val fluxo = (1..500).fold(ByteArray(0)) { acc, _ -> acc + um }
        var i = 0
        while (i < fluxo.size) {
            val n = minOf(7, fluxo.size - i)
            fluxo.copyInto(pedaco, 0, i, i + n)
            lidos += leitor.alimentar(pedaco, n).size
            i += n
        }
        assertEquals(500, lidos)
    }

    @Test
    fun leitorPulaTamanhoAbsurdoSemPerderOPacoteSeguinte() {
        val absurdo = Soundcore.PREFIXO_ENTRADA + b(0x06, 0x01, 0xFF, 0xFF)
        val bom = entrada(Soundcore.AVISO_MODOS_SOM, b(0x01, 0x50, 0, 0, 0, 0, 0))
        val pacotes = LeitorPacotes().alimentar(absurdo + bom)
        assertEquals(1, pacotes.size)
        assertEquals(ModosSom.TRANSPARENTE, ModosSom.ler(pacotes[0].corpo)!!.ambiente)
    }

    @Test
    fun escolheUuidDoFabricanteSeAnunciado() {
        val fab = UUID.fromString("0cf12d31-fac3-4553-bd80-d6832e73b952")
        val outro = UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb")
        assertEquals(fab, Soundcore.escolherUuid(listOf(outro, fab)))
        assertEquals(Soundcore.UUID_SPP, Soundcore.escolherUuid(listOf(outro)))
    }

    @Test
    fun descricao() {
        assertEquals("ANC manual 5", ModosSom(0, 5, 0, 0, 0, 0, 0, 0).descricao())
        assertEquals("Transparente · vento", ModosSom(1, 5, 0, 0, 0, 3, 0, 0).descricao())
    }
}
