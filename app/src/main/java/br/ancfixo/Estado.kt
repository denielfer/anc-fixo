package br.ancfixo

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
}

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

    private val hora = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun conexao(texto: String, conectado: Boolean) = _visao.update {
        it.copy(conexao = texto, conectado = conectado, modoAtual = if (conectado) it.modoAtual else null)
    }

    fun modo(texto: String) = _visao.update { it.copy(modoAtual = texto) }

    fun contarCorrecao() = _visao.update { it.copy(correcoes = it.correcoes + 1) }

    fun log(texto: String) = _visao.update {
        it.copy(log = (listOf("${hora.format(Date())}  $texto") + it.log).take(60))
    }
}
