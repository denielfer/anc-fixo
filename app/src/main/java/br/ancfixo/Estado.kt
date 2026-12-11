package br.ancfixo

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Preferências: fone escolhido, nível alvo e se o vigia deve ficar ligado. */
class Config(context: Context) {
    private val p = context.getSharedPreferences("config", Context.MODE_PRIVATE)

    var ativo: Boolean
        get() = p.getBoolean("ativo", false)
        set(v) = p.edit().putBoolean("ativo", v).apply()

    var mac: String?
        get() = p.getString("mac", null)
        set(v) = p.edit().putString("mac", v).apply()

    var nivel: Int
        get() = p.getInt("nivel", 5)
        set(v) = p.edit().putInt("nivel", v.coerceIn(1, 5)).apply()

    var pausadoAteMs: Long
        get() = p.getLong("pausadoAte", 0)
        set(v) = p.edit().putLong("pausadoAte", v).apply()

    /**
     * Chama [aoMudar] (na thread principal) quando qualquer preferência mudar, inclusive pelo serviço
     * (pausa pela notificação, desligou por falta de permissão). Devolve a função que cancela.
     */
    fun observar(aoMudar: () -> Unit): () -> Unit {
        val ouvinte = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> aoMudar() }
        p.registerOnSharedPreferenceChangeListener(ouvinte)
        return { p.unregisterOnSharedPreferenceChangeListener(ouvinte) }
    }
}

// DateTimeFormatter é imutável e seguro entre threads (SimpleDateFormat não é, e o log vem de duas threads).
private val HORA_MINUTO: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val HORA_SEGUNDO: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/** "HH:mm" no fuso do celular. */
fun horaMinuto(ms: Long): String =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(HORA_MINUTO)

/** Em que pé está a conexão com o fone (a tela escolhe o texto e a ação de cada uma). */
enum class Etapa {
    Parado,
    BluetoothDesligado,
    SemFone, // nenhum fone escolhido, ou o escolhido não está mais pareado
    Esperando, // fone desligado/longe
    Conectando,
    NovaTentativa, // o canal falhou ou caiu; tenta de novo daqui a pouco
    Conectado,
}

/** O que o serviço mostra para a tela (mesmo processo, então um StateFlow basta). */
object Painel {
    data class Visao(
        val conexao: String = "Parado",
        val etapa: Etapa = Etapa.Parado,
        /** Último modo que o fone informou (null fora de uma conexão). */
        val modo: ModosSom? = null,
        val correcoes: Int = 0,
        /** "14:02 · Transparente → ANC manual 5" */
        val ultimaCorrecao: String? = null,
        /** > 0 enquanto o freio segura as correções (o fone está insistindo). */
        val freadoAteMs: Long = 0,
        /** Várias tentativas seguidas sem resposta: provavelmente outro app segura o canal. */
        val canalOcupado: Boolean = false,
        val log: List<String> = emptyList(),
    ) {
        val conectado: Boolean get() = etapa == Etapa.Conectado
    }

    private val _visao = MutableStateFlow(Visao())
    val visao: StateFlow<Visao> = _visao

    fun conexao(texto: String, etapa: Etapa) = _visao.update {
        val conectado = etapa == Etapa.Conectado
        it.copy(
            conexao = texto,
            etapa = etapa,
            modo = if (conectado) it.modo else null,
            freadoAteMs = if (conectado) it.freadoAteMs else 0,
        )
    }

    fun modo(m: ModosSom) = _visao.update { it.copy(modo = m) }

    fun contarCorrecao(de: ModosSom, para: ModosSom) {
        val resumo = "${horaMinuto(System.currentTimeMillis())} · ${de.descricao()} → ${para.descricao()}"
        _visao.update { it.copy(correcoes = it.correcoes + 1, ultimaCorrecao = resumo) }
    }

    fun freado(ateMs: Long) = _visao.update { it.copy(freadoAteMs = ateMs) }

    fun canalOcupado(sim: Boolean) = _visao.update { it.copy(canalOcupado = sim) }

    private const val LINHAS_DO_LOG = 60

    fun log(texto: String) {
        // Formata fora do update: o bloco pode rodar de novo se outra thread mexer junto.
        val linha = "${LocalTime.now().format(HORA_SEGUNDO)}  $texto"
        _visao.update {
            it.copy(
                log = ArrayList<String>(LINHAS_DO_LOG).apply {
                    add(linha)
                    addAll(it.log.take(LINHAS_DO_LOG - 1))
                },
            )
        }
    }
}
