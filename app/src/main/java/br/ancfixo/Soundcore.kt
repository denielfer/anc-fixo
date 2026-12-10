package br.ancfixo

import java.util.UUID

/**
 * Protocolo serial (RFCOMM) dos fones Soundcore, do jeito que o OpenSCQ30 documentou
 * (github.com/Oppzippy/OpenSCQ30, módulo do A3957 = Liberty 5).
 *
 * Pacote: [direção 5 bytes][comando 2 bytes][tamanho total u16 LE][corpo][checksum]
 * - saída (celular → fone): 08 EE 00 00 00
 * - entrada (fone → celular): 09 FF 00 00 01
 * - checksum = soma de todos os bytes anteriores, truncada em 8 bits.
 */
object Soundcore {
    val PREFIXO_SAIDA = bytes(0x08, 0xEE, 0x00, 0x00, 0x00)
    val PREFIXO_ENTRADA = bytes(0x09, 0xFF, 0x00, 0x00, 0x01)

    /** Pede o estado completo; a resposta vem com o mesmo comando. */
    val PEDIR_ESTADO = Comando(0x01, 0x01)

    /** O fone avisa sozinho quando o modo de som muda (corpo = 7 bytes de [ModosSom]). */
    val AVISO_MODOS_SOM = Comando(0x06, 0x01)

    /** Define o modo de som (corpo = 7 bytes de [ModosSom]); o fone responde com o mesmo comando. */
    val DEFINIR_MODOS_SOM = Comando(0x06, 0x81)

    /** Onde os 7 bytes de modo de som ficam no corpo da resposta de estado do A3957. */
    const val POSICAO_MODOS_NO_ESTADO = 119

    val UUID_SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    private val UUID_FABRICANTE: UUID = UUID.fromString("0cf12d31-fac3-4553-bd80-d6832e700000")
    private const val MASCARA_BAIXA_FABRICANTE = 0xFFFFFL.inv() // últimos 20 bits variam

    fun ehUuidDoFabricante(uuid: UUID): Boolean =
        uuid.mostSignificantBits == UUID_FABRICANTE.mostSignificantBits &&
            (uuid.leastSignificantBits and MASCARA_BAIXA_FABRICANTE) ==
            (UUID_FABRICANTE.leastSignificantBits and MASCARA_BAIXA_FABRICANTE)

    /** Prefere o serviço próprio da Soundcore; se o fone não anunciar, cai no SPP padrão. */
    fun escolherUuid(anunciados: List<UUID>): UUID =
        anunciados.firstOrNull(::ehUuidDoFabricante) ?: UUID_SPP

    fun montar(comando: Comando, corpo: ByteArray = ByteArray(0)): ByteArray {
        val tamanho = PREFIXO_SAIDA.size + 2 + 2 + corpo.size + 1
        val saida = ByteArray(tamanho)
        PREFIXO_SAIDA.copyInto(saida, 0)
        saida[5] = comando.a.toByte()
        saida[6] = comando.b.toByte()
        saida[7] = (tamanho and 0xFF).toByte()
        saida[8] = (tamanho shr 8 and 0xFF).toByte()
        corpo.copyInto(saida, 9)
        saida[tamanho - 1] = checksum(saida, tamanho - 1)
        return saida
    }

    fun checksum(dados: ByteArray, ate: Int = dados.size): Byte = checksumDoTrecho(dados, 0, ate)

    /** Checksum de `dados[de until ate]`. */
    internal fun checksumDoTrecho(dados: ByteArray, de: Int, ate: Int): Byte {
        var soma = 0
        for (i in de until ate) soma += dados[i].toInt() and 0xFF
        return (soma and 0xFF).toByte()
    }

    internal fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
}

data class Comando(val a: Int, val b: Int) {
    override fun toString() = "%02x %02x".format(a, b)
}

class Pacote(val comando: Comando, val corpo: ByteArray)

/**
 * Junta os pedaços que chegam do socket e devolve os pacotes inteiros.
 * Lixo, pacote com checksum errado ou tamanho absurdo: descarta e procura o próximo prefixo.
 *
 * Os bytes ficam num buffer reaproveitado, com [inicio]/[fim] marcando o trecho ainda não consumido:
 * consumir um pacote ou pular lixo só anda o índice, sem copiar o resto do buffer.
 */
class LeitorPacotes {
    private var buffer = ByteArray(1024)
    private var inicio = 0 // primeiro byte ainda não consumido
    private var fim = 0 // logo depois do último byte guardado

    fun alimentar(dados: ByteArray, n: Int = dados.size): List<Pacote> {
        guardar(dados, n)
        var saida: MutableList<Pacote>? = null
        while (true) {
            val achou = indiceDoPrefixo(inicio)
            if (achou < 0) {
                // guarda só o finzinho, que pode ser o começo de um prefixo partido
                inicio = maxOf(inicio, fim - (Soundcore.PREFIXO_ENTRADA.size - 1))
                break
            }
            inicio = achou
            val disponivel = fim - inicio
            if (disponivel < 9) break
            val tamanho = byte(7) or (byte(8) shl 8)
            if (tamanho < 10 || tamanho > TAMANHO_MAXIMO) {
                inicio++
                continue
            }
            if (disponivel < tamanho) break
            if (Soundcore.checksumDoTrecho(buffer, inicio, inicio + tamanho - 1) != buffer[inicio + tamanho - 1]) {
                inicio++
                continue
            }
            val pacote = Pacote(Comando(byte(5), byte(6)), buffer.copyOfRange(inicio + 9, inicio + tamanho - 1))
            (saida ?: mutableListOf<Pacote>().also { saida = it }).add(pacote)
            inicio += tamanho
        }
        return saida ?: emptyList()
    }

    private fun byte(i: Int) = buffer[inicio + i].toInt() and 0xFF

    /** Põe os bytes novos no fim; antes, puxa o pendente para o começo ou cresce se não couber. */
    private fun guardar(dados: ByteArray, n: Int) {
        if (fim + n > buffer.size) {
            val pendente = fim - inicio
            val destino = if (pendente + n > buffer.size) ByteArray(maxOf(buffer.size * 2, pendente + n)) else buffer
            buffer.copyInto(destino, 0, inicio, fim)
            buffer = destino
            inicio = 0
            fim = pendente
        }
        dados.copyInto(buffer, fim, 0, n)
        fim += n
    }

    private fun indiceDoPrefixo(de: Int): Int {
        val p = Soundcore.PREFIXO_ENTRADA
        var i = de
        while (i + p.size <= fim) {
            var ok = true
            for (j in p.indices) if (buffer[i + j] != p[j]) { ok = false; break }
            if (ok) return i
            i++
        }
        return -1
    }

    private companion object {
        const val TAMANHO_MAXIMO = 4096
    }
}

/**
 * Os 7 bytes de modo de som do Liberty 5 (A3957):
 * 0 ambiente (0 ANC, 1 transparente, 2 normal)
 * 1 nível do ANC: manual 1–5 no nibble alto, adaptativo no nibble baixo
 * 2 tipo de transparência
 * 3 tipo de ANC (0 manual, 1 adaptativo, 2 transporte)
 * 4 vento (bit 0 = redução ligada, bit 1 = vento detectado)
 * 5 sensibilidade do adaptativo
 * 6 modo transporte
 */
data class ModosSom(
    val ambiente: Int,
    val ancManual: Int,
    val ancAdaptativo: Int,
    val transparencia: Int,
    val tipoAnc: Int,
    val vento: Int,
    val sensibilidade: Int,
    val transporte: Int,
) {
    fun bytes(): ByteArray = Soundcore.bytes(
        ambiente, (ancManual shl 4) or ancAdaptativo, transparencia, tipoAnc, vento, sensibilidade, transporte,
    )

    fun travadoEm(nivel: Int) = ambiente == ANC && tipoAnc == MANUAL && ancManual == nivel

    /** Mesmo estado, só que em ANC manual no nível pedido (o resto — vento, transparência — fica como está). */
    fun corrigidoPara(nivel: Int) = copy(ambiente = ANC, tipoAnc = MANUAL, ancManual = nivel)

    fun descricao(): String = when (ambiente) {
        ANC -> when (tipoAnc) {
            MANUAL -> "ANC manual $ancManual"
            ADAPTATIVO -> "ANC adaptativo"
            TRANSPORTE -> "ANC transporte"
            else -> "ANC (tipo $tipoAnc)"
        }
        TRANSPARENTE -> "Transparente"
        NORMAL -> "Normal (sem ANC)"
        else -> "Desconhecido ($ambiente)"
    } + if (vento and 0x02 != 0) " · vento" else ""

    companion object {
        const val ANC = 0
        const val TRANSPARENTE = 1
        const val NORMAL = 2
        const val MANUAL = 0
        const val ADAPTATIVO = 1
        const val TRANSPORTE = 2
        const val TAMANHO = 7

        /** Lê 7 bytes a partir de [inicio]; null se faltar byte ou os valores não fizerem sentido. */
        fun ler(dados: ByteArray, inicio: Int = 0): ModosSom? {
            if (dados.size < inicio + TAMANHO) return null
            fun b(i: Int) = dados[inicio + i].toInt() and 0xFF
            val m = ModosSom(
                ambiente = b(0),
                ancManual = b(1) shr 4,
                ancAdaptativo = b(1) and 0x0F,
                transparencia = b(2),
                tipoAnc = b(3),
                vento = b(4),
                sensibilidade = b(5),
                transporte = b(6),
            )
            val sensato = m.ambiente in 0..2 && m.tipoAnc in 0..2 && m.ancManual in 1..5 && m.vento <= 3
            return m.takeIf { sensato }
        }

        /** Modo de som dentro da resposta completa de estado (comando 01 01). */
        fun lerDoEstado(corpo: ByteArray) = ler(corpo, Soundcore.POSICAO_MODOS_NO_ESTADO)
    }
}
