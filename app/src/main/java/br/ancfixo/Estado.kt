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

/** O que o serviço mostra para a tela (mesmo processo, então um StateFlow basta). */
object Painel {
    data class Visao(
        val conexao: String = "Parado",
        val conectado: Boolean = false,
        val modoAtual: String? = null,
        val correcoes: Int = 0,
        val log: List<String> = emptyList(),
    )

    private val _visao = MutableStateFlow(Visao())
    val visao: StateFlow<Visao> = _visao

    fun conexao(texto: String, conectado: Boolean) = _visao.update {
        it.copy(conexao = texto, conectado = conectado, modoAtual = if (conectado) it.modoAtual else null)
    }

    fun modo(texto: String) = _visao.update { it.copy(modoAtual = texto) }

    fun contarCorrecao() = _visao.update { it.copy(correcoes = it.correcoes + 1) }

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
