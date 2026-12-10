package br.ancfixo

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fica em primeiro plano, espera o fone conectar, abre o canal serial da Soundcore e, toda vez que o fone
 * avisa que saiu do ANC manual no nível escolhido, manda de volta. Toda a lógica roda numa fila única
 * ([serial]); só a leitura bloqueante do socket vai para a thread de E/S.
 */
@SuppressLint("MissingPermission") // só roda com BLUETOOTH_CONNECT concedida (checado em onStartCommand)
class VigiaService : Service() {

    companion object {
        const val ACAO_PAUSAR = "br.ancfixo.PAUSAR"
        const val ACAO_RETOMAR = "br.ancfixo.RETOMAR"
        const val ACAO_PARAR = "br.ancfixo.PARAR"
        const val ACAO_REAVALIAR = "br.ancfixo.REAVALIAR"
        const val ACAO_RECONECTAR = "br.ancfixo.RECONECTAR"

        const val PAUSA_MS = 15 * 60_000L
        private const val CANAL = "vigia"
        private const val ID_NOTIFICACAO = 1
        private const val ESPERA_ANTES_DE_CORRIGIR_MS = 1_500L
        private const val INTERVALO_CONSULTA_MS = 45_000L

        fun temPermissao(context: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

        fun comando(context: Context, acao: String? = null) {
            val intent = Intent(context, VigiaService::class.java).setAction(acao)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val escopo = CoroutineScope(SupervisorJob() + serial)
    private val acorde = Channel<Unit>(Channel.CONFLATED)
    private val guardiao = Guardiao()
    private lateinit var config: Config
    private var laco: Job? = null
    private var sessao: Sessao? = null
    private var a2dp: BluetoothProfile? = null
    private var headset: BluetoothProfile? = null
    private val hora = SimpleDateFormat("HH:mm", Locale.ROOT)

    private val adaptador: BluetoothAdapter?
        get() = getSystemService(BluetoothManager::class.java)?.adapter

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        config = Config(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CANAL, "Vigia do ANC", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Mostra se o ANC está travado"
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this, ID_NOTIFICACAO, notificacao(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: Exception) {
            Painel.log("Não deu para ficar em primeiro plano: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!temPermissao(this)) {
            Painel.log("Falta a permissão de Bluetooth")
            config.ativo = false
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACAO_PARAR -> {
                config.ativo = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACAO_PAUSAR -> {
                config.pausadoAteMs = System.currentTimeMillis() + PAUSA_MS
                Painel.log("Pausado por 15 min (até ${hora.format(Date(config.pausadoAteMs))})")
                escopo.launch { sessao?.agendar(0) }
                atualizarNotificacao()
            }
            ACAO_RETOMAR -> {
                config.pausadoAteMs = 0
                Painel.log("Retomado")
                escopo.launch { sessao?.agendar(0) }
                atualizarNotificacao()
            }
            ACAO_REAVALIAR -> escopo.launch { sessao?.agendar(300) }
            ACAO_RECONECTAR -> acorde.trySend(Unit)
        }
        config.ativo = true
        if (laco == null) iniciar()
        return START_STICKY
    }

    private fun iniciar() {
        val filtro = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, receptor, filtro, ContextCompat.RECEIVER_NOT_EXPORTED)
        val ouvinte = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(perfil: Int, proxy: BluetoothProfile) {
                if (perfil == BluetoothProfile.A2DP) a2dp = proxy else headset = proxy
                acorde.trySend(Unit)
            }

            override fun onServiceDisconnected(perfil: Int) {
                if (perfil == BluetoothProfile.A2DP) a2dp = null else headset = null
            }
        }
        adaptador?.getProfileProxy(this, ouvinte, BluetoothProfile.A2DP)
        adaptador?.getProfileProxy(this, ouvinte, BluetoothProfile.HEADSET)

        // A notificação acompanha o painel.
        escopo.launch {
            Painel.visao.map { Triple(it.conexao, it.modoAtual, it.correcoes) }.distinctUntilChanged().collect {
                atualizarNotificacao()
            }
        }
        laco = escopo.launch { lacoPrincipal() }
    }

    private val receptor = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val dispositivo: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            if (dispositivo != null && dispositivo.address != config.mac) return
            // Dá um tempo para o fone terminar de subir os perfis antes de abrir o canal serial.
            escopo.launch {
                delay(2_500)
                acorde.trySend(Unit)
            }
        }
    }

    override fun onDestroy() {
        laco?.cancel()
        sessao?.fechar()
        escopo.cancel()
        runCatching { unregisterReceiver(receptor) }
        adaptador?.let { ad ->
            a2dp?.let { ad.closeProfileProxy(BluetoothProfile.A2DP, it) }
            headset?.let { ad.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        }
        Painel.conexao("Parado", false)
        super.onDestroy()
    }

    private fun dispositivoEscolhido(): BluetoothDevice? {
        val ad = adaptador ?: return null
        if (!ad.isEnabled) return null
        val mac = config.mac ?: return null
        return ad.bondedDevices?.firstOrNull { it.address == mac }
    }

    /** true/false se os perfis de áudio já responderam; null se ainda não dá para saber. */
    private fun foneConectado(d: BluetoothDevice): Boolean? {
        val perfis = listOfNotNull(a2dp, headset)
        if (perfis.isEmpty()) return null
        return perfis.any { it.getConnectionState(d) == BluetoothProfile.STATE_CONNECTED }
    }

    private suspend fun esperar(ms: Long) {
        withTimeoutOrNull(ms) { acorde.receive() }
    }

    private suspend fun lacoPrincipal() {
        var falhas = 0
        while (escopo.isActive) {
            val d = dispositivoEscolhido()
            if (d == null) {
                Painel.conexao(
                    if (adaptador?.isEnabled == true) "Escolha o fone no app" else "Bluetooth desligado", false,
                )
                esperar(10 * 60_000L)
                continue
            }
            val nome = d.name ?: d.address
            if (foneConectado(d) == false) {
                Painel.conexao("Esperando o $nome conectar", false)
                falhas = 0
                esperar(10 * 60_000L)
                continue
            }
            Painel.conexao("Conectando ao $nome…", false)
            try {
                Sessao(d, nome).rodar()
                falhas = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                falhas++
                Painel.log("Sem canal com o fone: ${e.message ?: e.javaClass.simpleName}")
                if (falhas == 2) {
                    Painel.log("Se o app soundcore estiver aberto, force a parada dele: ele pode estar segurando o canal")
                }
            }
            sessao = null
            Painel.conexao("Esperando o $nome", false)
            esperar(listOf(5_000L, 20_000L, 60_000L, 180_000L)[minOf(falhas, 3)])
        }
    }

    /** Uma conexão RFCOMM com o fone. Tudo aqui roda em [serial], exceto a leitura bloqueante. */
    private inner class Sessao(private val dispositivo: BluetoothDevice, private val nome: String) {
        private var socket: BluetoothSocket? = null
        private var ultimo: ModosSom? = null
        private var enviado: ModosSom? = null
        private var correcao: Job? = null
        private var avisouEstadoDesconhecido = false

        suspend fun rodar() {
            val uuid = Soundcore.escolherUuid(dispositivo.uuids?.map { it.uuid }.orEmpty())
            val s = dispositivo.createRfcommSocketToServiceRecord(uuid)
            socket = s
            sessao = this
            try {
                withContext(Dispatchers.IO) { s.connect() }
                Painel.conexao("Conectado ao $nome", true)
                Painel.log("Conectado ao $nome")
                val consulta = escopo.launch {
                    while (true) {
                        escrever(Soundcore.montar(Soundcore.PEDIR_ESTADO))
                        delay(INTERVALO_CONSULTA_MS)
                    }
                }
                try {
                    val leitor = LeitorPacotes()
                    val buffer = ByteArray(1024)
                    val entrada = s.inputStream
                    while (true) {
                        val n = withContext(Dispatchers.IO) { entrada.read(buffer) }
                        if (n < 0) throw IOException("o fone fechou o canal")
                        for (p in leitor.alimentar(buffer, n)) tratar(p)
                    }
                } finally {
                    consulta.cancel()
                    correcao?.cancel()
                }
            } finally {
                fechar()
                if (sessao === this) sessao = null
                Painel.log("Desconectado do $nome")
            }
        }

        fun fechar() {
            runCatching { socket?.close() }
        }

        private suspend fun escrever(dados: ByteArray) {
            val s = socket ?: return
            try {
                withContext(Dispatchers.IO) {
                    s.outputStream.write(dados)
                    s.outputStream.flush()
                }
            } catch (e: IOException) {
                fechar() // faz a leitura falhar e a sessão terminar
            }
        }

        private fun tratar(p: Pacote) {
            when (p.comando) {
                Soundcore.AVISO_MODOS_SOM -> ModosSom.ler(p.corpo)?.let { recebeu(it, "aviso") }
                Soundcore.PEDIR_ESTADO -> {
                    val m = ModosSom.lerDoEstado(p.corpo)
                    if (m != null) {
                        recebeu(m, "consulta")
                    } else if (!avisouEstadoDesconhecido) {
                        avisouEstadoDesconhecido = true
                        val trecho = p.corpo.copyOfRange(
                            minOf(115, p.corpo.size), minOf(130, p.corpo.size),
                        ).joinToString(" ") { "%02x".format(it) }
                        Painel.log("Estado com formato diferente (${p.corpo.size} bytes, [$trecho]); sigo só pelos avisos")
                    }
                }
                Soundcore.DEFINIR_MODOS_SOM -> enviado?.let {
                    // O fone confirmou; nem sempre ele manda um aviso depois, então assume o que foi enviado.
                    enviado = null
                    recebeu(it, "confirmado")
                }
            }
        }

        private fun recebeu(m: ModosSom, origem: String) {
            if (m != ultimo) {
                Painel.modo(m.descricao())
                if (origem != "confirmado" || ultimo == null) Painel.log("Fone: ${m.descricao()} ($origem)")
            }
            ultimo = m
            agendar(ESPERA_ANTES_DE_CORRIGIR_MS)
        }

        /**
         * Espera um pouco antes de corrigir: ao pôr o fone no ouvido ele passa por estados intermediários,
         * e uma mudança nova reinicia a espera.
         */
        fun agendar(esperaMs: Long) {
            correcao?.cancel()
            correcao = escopo.launch {
                delay(esperaMs)
                val m = ultimo ?: return@launch
                val agora = System.currentTimeMillis()
                when (val d = guardiao.avaliar(m, config.nivel, agora, config.pausadoAteMs)) {
                    Guardiao.Decisao.JaEsta -> Unit
                    Guardiao.Decisao.Pausado -> agendar(config.pausadoAteMs - agora + 200)
                    is Guardiao.Decisao.Freado -> {
                        Painel.log("O fone está insistindo em ${m.descricao()}; tento de novo às ${hora.format(Date(d.ateMs))}")
                        agendar(d.ateMs - agora + 200)
                    }
                    is Guardiao.Decisao.Corrigir -> {
                        enviado = d.alvo
                        escrever(Soundcore.montar(Soundcore.DEFINIR_MODOS_SOM, d.alvo.bytes()))
                        guardiao.registrarCorrecao(agora)
                        Painel.contarCorrecao()
                        Painel.log("Corrigido: ${m.descricao()} → ${d.alvo.descricao()}")
                        delay(1_500)
                        escrever(Soundcore.montar(Soundcore.PEDIR_ESTADO))
                    }
                }
            }
        }
    }

    private fun notificacao(): Notification {
        val v = Painel.visao.value
        val pausado = System.currentTimeMillis() < config.pausadoAteMs
        val titulo = when {
            !v.conectado -> v.conexao
            pausado -> "Pausado até ${hora.format(Date(config.pausadoAteMs))}"
            else -> "ANC travado no nível ${config.nivel}"
        }
        val texto = listOfNotNull(
            v.modoAtual?.let { "Agora: $it" },
            v.correcoes.takeIf { it > 0 }?.let { "$it correç${if (it == 1) "ão" else "ões"}" },
        ).joinToString(" · ")
        fun acao(acao: String, codigo: Int) = PendingIntent.getForegroundService(
            this, codigo, Intent(this, VigiaService::class.java).setAction(acao),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_fone)
            .setContentTitle(titulo)
            .setContentText(texto.ifEmpty { null })
            .setContentIntent(abrir)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                if (pausado) addAction(0, "Retomar", acao(ACAO_RETOMAR, 1))
                else addAction(0, "Pausar 15 min", acao(ACAO_PAUSAR, 2))
                addAction(0, "Desligar", acao(ACAO_PARAR, 3))
            }
            .build()
    }

    private fun atualizarNotificacao() {
        getSystemService(NotificationManager::class.java).notify(ID_NOTIFICACAO, notificacao())
    }
}
