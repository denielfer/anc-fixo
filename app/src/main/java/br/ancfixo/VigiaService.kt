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
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.IOException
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
import kotlinx.coroutines.job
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

        /**
         * Consulta de segurança: o fone já avisa sozinho quando muda de modo, então não precisa ser
         * frequente (cada consulta acorda o rádio do fone e devolve um pacote de ~150 bytes).
         */
        private const val INTERVALO_CONSULTA_MS = 3 * 60_000L

        /** Esperas até este tamanho seguram o processador acordado (wakelock) até a correção sair. */
        private const val ESPERA_CURTA_MS = 5_000L
        private const val FOLGA_DA_TRAVA_MS = 3_500L

        /**
         * Quando o áudio volta a tocar (despausou, o fone voltou ao ouvido), o fone às vezes muda de modo
         * sem avisar. Relê o estado duas vezes: logo depois e quando ele já terminou de se acomodar.
         */
        private val RELEITURAS_AO_TOCAR_MS = longArrayOf(2_000L, 8_000L)
        private const val ESPERA_RESPOSTA_RELEITURA_MS = 1_500L

        /**
         * Pistas (pacotes espontâneos do fone, música voltando) em rajada reiniciam a releitura para ela sair
         * depois da última; passado este tempo desde o começo da rajada, a releitura em curso vai até o fim.
         */
        private const val ADIAMENTO_MAXIMO_MS = 20_000L

        /** Pacote que chega logo depois de uma escrita nossa é resposta a ela, não pista de que o fone mudou. */
        private const val JANELA_DE_RESPOSTA_MS = 500L

        /** Tempo para o estado de "música tocando" se acomodar depois de um player mudar. */
        private const val ESPERA_MUSICA_MS = 500L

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
    private val reconexao = Reconexao() // só em [serial]
    private lateinit var config: Config
    private var laco: Job? = null
    private var fimDaPausa: Job? = null

    // Escritos na thread principal (callbacks do Android) e lidos em [serial], ou vice-versa.
    @Volatile private var sessao: Sessao? = null
    @Volatile private var a2dp: BluetoothProfile? = null
    @Volatile private var headset: BluetoothProfile? = null

    private val audio: AudioManager by lazy { getSystemService(AudioManager::class.java) }
    private var checagemMusica: Job? = null

    /**
     * Com a tela apagada e sem música, o processador pode dormir no meio da espera de 1,5 s e a correção
     * só sairia no próximo pacote. Sem contagem de referência: cada [PowerManager.WakeLock.acquire] só
     * renova o prazo.
     */
    private val trava: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ancfixo:correcao")
            .apply { setReferenceCounted(false) }
    }

    /** Separada de [trava]: a correção solta a dela ao terminar, e isso cortaria a releitura no meio. */
    private val travaReleitura: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ancfixo:releitura")
            .apply { setReferenceCounted(false) }
    }

    // Os PendingIntents não mudam: cria uma vez em vez de a cada atualização da notificação.
    private val abrirApp by lazy {
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    }
    private val acaoRetomar by lazy { pendente(ACAO_RETOMAR, 1) }
    private val acaoPausar by lazy { pendente(ACAO_PAUSAR, 2) }
    private val acaoParar by lazy { pendente(ACAO_PARAR, 3) }

    private fun pendente(acao: String, codigo: Int) = PendingIntent.getForegroundService(
        this, codigo, Intent(this, VigiaService::class.java).setAction(acao),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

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
            // No Android 14+ o tipo connectedDevice já exige a permissão de Bluetooth aqui.
            if (!temPermissao(this)) {
                Painel.log("Falta a permissão de Bluetooth")
                config.ativo = false
            } else {
                Painel.log("Não deu para ficar em primeiro plano: ${e.message}")
            }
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
                Painel.log("Pausado por 15 min (até ${horaMinuto(config.pausadoAteMs)})")
                escopo.launch {
                    sessao?.agendar(0)
                    agendarFimDaPausa()
                }
                atualizarNotificacao()
            }
            ACAO_RETOMAR -> {
                config.pausadoAteMs = 0
                Painel.log("Retomado")
                escopo.launch {
                    reavaliar(0)
                    agendarFimDaPausa()
                }
                atualizarNotificacao()
            }
            ACAO_REAVALIAR -> escopo.launch { reavaliar(300) }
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
        // Broadcasts protegidos vindos de com.android.bluetooth: RECEIVER_EXPORTED garante entrega no Android 14+.
        ContextCompat.registerReceiver(this, receptor, filtro, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(
            this, receptorAudio, IntentFilter(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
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
        audio.registerAudioPlaybackCallback(ouvinteMusica, null)

        // A notificação acompanha o painel.
        escopo.launch {
            Painel.visao.map { Triple(it.conexao, it.modo, it.correcoes) }.distinctUntilChanged().collect {
                atualizarNotificacao()
            }
        }
        // Se o serviço voltou (reinício, START_STICKY) no meio de uma pausa.
        escopo.launch { agendarFimDaPausa() }
        laco = escopo.launch { lacoPrincipal() }
    }

    /** Atualiza a notificação quando a pausa acaba (senão ela fica em "Pausado até…"). Roda em [serial]. */
    private fun agendarFimDaPausa() {
        fimDaPausa?.cancel()
        val falta = config.pausadoAteMs - System.currentTimeMillis()
        if (falta <= 0) return
        fimDaPausa = escopo.launch {
            delay(falta + 200)
            atualizarNotificacao()
        }
    }

    private fun dispositivoDo(intent: Intent): BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else {
        @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
    }

    /** O áudio do fone escolhido voltou a tocar: relê o modo, que pode ter mudado sem aviso. */
    private val receptorAudio = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val mac = config.mac ?: return
            if (dispositivoDo(intent)?.address != mac) return
            val estado = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            if (estado != BluetoothA2dp.STATE_PLAYING) return
            pedirReleitura()
        }
    }

    /**
     * Algum player começou ou parou. Pegar a música voltando pelo [AudioManager] cobre o caso em que o fone sai
     * e volta rápido para o ouvido: o A2DP às vezes nem chega a sair de "tocando", e [receptorAudio] não avisa.
     */
    private val ouvinteMusica = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            escopo.launch {
                checagemMusica?.cancel()
                checagemMusica = escopo.launch {
                    delay(ESPERA_MUSICA_MS)
                    if (!audio.isMusicActive) return@launch
                    val s = sessao
                    if (s != null) s.pista("música tocando") else tentarPorPista()
                }
            }
        }
    }

    /** Relê o modo na sessão aberta (se houver), segurando o processador até as releituras terminarem. */
    private fun pedirReleitura() {
        segurarParaReleitura()
        escopo.launch {
            val s = sessao
            if (s != null) {
                s.reler()
            } else {
                if (travaReleitura.isHeld) travaReleitura.release()
                tentarPorPista()
            }
        }
    }

    /** O usuário mudou o nível ou retomou: corrige já ou, sem canal, tenta abri-lo já (ao abrir, o nível vale). */
    private fun reavaliar(esperaMs: Long) {
        guardiao.soltarFreio()
        val s = sessao
        if (s != null) s.agendar(esperaMs) else acorde.trySend(Unit)
    }

    /** A música voltou e não há canal: não espera a próxima tentativa marcada. Roda em [serial]. */
    private fun tentarPorPista() {
        if (reconexao.aceitaPista(SystemClock.elapsedRealtime())) acorde.trySend(Unit)
    }

    /** Segura o processador até a última releitura e sua resposta saírem (com a tela apagada ele dormiria no delay). */
    private fun segurarParaReleitura() {
        travaReleitura.acquire(
            RELEITURAS_AO_TOCAR_MS.last() + ESPERA_RESPOSTA_RELEITURA_MS + FOLGA_DA_TRAVA_MS,
        )
    }

    private val receptor = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val dispositivo = dispositivoDo(intent)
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
        if (trava.isHeld) trava.release()
        if (travaReleitura.isHeld) travaReleitura.release()
        runCatching { unregisterReceiver(receptor) }
        runCatching { unregisterReceiver(receptorAudio) }
        runCatching { audio.unregisterAudioPlaybackCallback(ouvinteMusica) }
        adaptador?.let { ad ->
            a2dp?.let { ad.closeProfileProxy(BluetoothProfile.A2DP, it) }
            headset?.let { ad.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        }
        Painel.conexao("Parado", Etapa.Parado)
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
                if (adaptador?.isEnabled == true) {
                    Painel.conexao("Escolha o fone no app", Etapa.SemFone)
                } else {
                    Painel.conexao("Bluetooth desligado", Etapa.BluetoothDesligado)
                }
                esperar(10 * 60_000L)
                continue
            }
            val nome = d.name ?: d.address
            if (foneConectado(d) == false) {
                Painel.conexao("Esperando o $nome conectar", Etapa.Esperando)
                Painel.canalOcupado(false)
                falhas = 0
                esperar(10 * 60_000L)
                continue
            }
            Painel.conexao("Conectando ao $nome…", Etapa.Conectando)
            reconexao.registrarTentativa(SystemClock.elapsedRealtime())
            val s = Sessao(d, nome)
            try {
                s.rodar()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val motivo = e.message ?: e.javaClass.simpleName
                Painel.log(if (s.respondeu) "O canal caiu: $motivo" else "Sem canal com o fone: $motivo")
            }
            // rodar() só termina com erro; o que separa "falhou" de "caiu depois de funcionar" é o fone ter
            // respondido. Uma sessão boa zera a espera, senão toda queda alongaria a próxima reconexão.
            if (s.respondeu) {
                falhas = 0
                Painel.canalOcupado(false)
            } else if (++falhas == 2) {
                Painel.log("Outro app ou aparelho pode estar segurando o canal: o soundcore, ou o ANC Fixo em outro celular/tablet")
                Painel.canalOcupado(true)
            }
            sessao = null
            Painel.conexao("Sem canal com o $nome", Etapa.NovaTentativa)
            esperar(reconexao.esperaMs(falhas))
        }
    }

    /** Uma conexão RFCOMM com o fone. Tudo aqui roda em [serial], exceto a leitura bloqueante. */
    private inner class Sessao(private val dispositivo: BluetoothDevice, private val nome: String) {
        /** O fone mandou ao menos um pacote válido nesta sessão. */
        var respondeu = false
            private set

        private var socket: BluetoothSocket? = null
        private var conectado = false
        private var ultimo: ModosSom? = null
        private var enviado: ModosSom? = null
        private var correcao: Job? = null
        private var consulta: Job? = null
        private var releitura: Job? = null
        private var inicioReleituraMs = 0L
        private var ultimaEscritaMs = 0L
        private val comandosVistos = HashSet<Comando>()
        private val filtroDePistas = FiltroDePistas()
        private var estadoLegivel = false
        private var estadoIlegivel = false

        suspend fun rodar() {
            val uuid = Soundcore.escolherUuid(dispositivo.uuids?.map { it.uuid }.orEmpty())
            val s = dispositivo.createRfcommSocketToServiceRecord(uuid)
            socket = s
            sessao = this
            try {
                withContext(Dispatchers.IO) { s.connect() }
                conectado = true
                Painel.conexao("Conectado ao $nome", Etapa.Conectado)
                Painel.log("Conectado ao $nome")
                consulta = escopo.launch {
                    while (true) {
                        escrever(Soundcore.montar(Soundcore.PEDIR_ESTADO))
                        delay(INTERVALO_CONSULTA_MS)
                    }
                }
                // O canal costuma abrir logo depois de o fone sair do estojo ou voltar ao alcance, e ele às vezes
                // muda de modo nos primeiros segundos sem avisar (e o aviso de "tocando", se houve, já passou).
                pedirReleitura()
                val leitor = LeitorPacotes()
                val buffer = ByteArray(1024)
                val entrada = s.inputStream
                while (true) {
                    val n = withContext(Dispatchers.IO) { entrada.read(buffer) }
                    if (n < 0) throw IOException("o fone fechou o canal")
                    for (p in leitor.alimentar(buffer, n)) {
                        if (!respondeu) Painel.canalOcupado(false)
                        respondeu = true
                        tratar(p)
                    }
                }
            } finally {
                conectado = false
                consulta?.cancel()
                releitura?.cancel()
                correcao?.cancel()
                fechar()
                if (sessao === this) sessao = null
                Painel.log("Desconectado do $nome")
            }
        }

        fun fechar() {
            runCatching { socket?.close() }
        }

        /**
         * Pede o estado de novo nos instantes de [RELEITURAS_AO_TOCAR_MS]. Se o fone estiver fora do nível,
         * a resposta passa por [recebeu] e a correção sai como sempre. Sem estado legível não há o que reler.
         */
        fun reler() {
            val emCurso = releitura?.isActive == true
            releitura?.cancel()
            if (estadoIlegivel) {
                if (travaReleitura.isHeld) travaReleitura.release()
                return
            }
            if (!emCurso) inicioReleituraMs = SystemClock.elapsedRealtime()
            Log.d("VigiaService", "Agendando releitura do modo")
            releitura = escopo.launch {
                try {
                    var passado = 0L
                    for (instante in RELEITURAS_AO_TOCAR_MS) {
                        delay(instante - passado)
                        passado = instante
                        if (conectado) escrever(Soundcore.montar(Soundcore.PEDIR_ESTADO))
                    }
                    delay(ESPERA_RESPOSTA_RELEITURA_MS)
                } finally {
                    // Uma releitura substituída por outra deixa a trava para a nova.
                    if (releitura === coroutineContext.job && travaReleitura.isHeld) travaReleitura.release()
                }
            }
        }

        /**
         * Sinal indireto de que o fone mudou (um lado saiu/voltou ao ouvido, música voltou a tocar): relê o modo,
         * porque nessas horas ele às vezes troca de modo sem mandar o aviso `06 01`. Uma rajada de pistas adia a
         * releitura até a última, mas só até [ADIAMENTO_MAXIMO_MS] (pistas sem fim não seguram o processador).
         */
        fun pista(motivo: String) {
            if (!conectado || estadoIlegivel) return
            val agora = SystemClock.elapsedRealtime()
            if (releitura?.isActive == true && agora - inicioReleituraMs >= ADIAMENTO_MAXIMO_MS) return
            Log.d("VigiaService", "Pista ($motivo)")
            segurarParaReleitura()
            reler()
        }

        private suspend fun escrever(dados: ByteArray) {
            if (!conectado) return
            val s = socket ?: return
            ultimaEscritaMs = SystemClock.elapsedRealtime()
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
                        estadoLegivel = true
                        recebeu(m, "consulta")
                    } else if (!estadoIlegivel) {
                        estadoIlegivel = true
                        val trecho = p.corpo.copyOfRange(
                            minOf(115, p.corpo.size), minOf(130, p.corpo.size),
                        ).joinToString(" ") { "%02x".format(it) }
                        // Se a consulta nunca foi legível, ela só gasta bateria (do celular e do fone).
                        val pararDeConsultar = !estadoLegivel
                        if (pararDeConsultar) consulta?.cancel()
                        releitura?.cancel() // sem estado legível, reler não adianta
                        Painel.log(
                            "Estado com formato diferente (${p.corpo.size} bytes, [$trecho]); sigo só pelos avisos" +
                                if (pararDeConsultar) " e paro de consultar" else "",
                        )
                    }
                }
                Soundcore.DEFINIR_MODOS_SOM -> enviado?.let {
                    // O fone confirmou; nem sempre ele manda um aviso depois, então assume o que foi enviado.
                    enviado = null
                    recebeu(it, "confirmado")
                }
                else -> {
                    // Pacote que o fone mandou por conta própria (estado dos lados, bateria, estojo…): costuma
                    // vir quando um fone sai ou volta ao ouvido. O que chega logo após uma escrita é resposta.
                    val agora = SystemClock.elapsedRealtime()
                    if (agora - ultimaEscritaMs < JANELA_DE_RESPOSTA_MS) return
                    if (comandosVistos.add(p.comando)) {
                        Painel.log("Fone mandou ${p.comando} (${p.corpo.size} bytes); passo a reler o modo quando vier")
                    }
                    when (filtroDePistas.avaliar(p.comando, agora)) {
                        FiltroDePistas.Resultado.Vale -> pista("pacote ${p.comando}")
                        FiltroDePistas.Resultado.VirouRuido ->
                            Painel.log("Fone manda ${p.comando} o tempo todo; deixo de reler por ele nesta conexão")
                        FiltroDePistas.Resultado.Ruido -> Unit
                    }
                }
            }
        }

        private fun recebeu(m: ModosSom, origem: String) {
            if (m != ultimo) {
                Painel.modo(m)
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
            if (esperaMs <= ESPERA_CURTA_MS) {
                trava.acquire(esperaMs + FOLGA_DA_TRAVA_MS)
            } else if (trava.isHeld) {
                trava.release() // espera longa (pausa, freio): não segura o processador
            }
            correcao = escopo.launch {
                try {
                    delay(esperaMs)
                    val m = ultimo ?: return@launch
                    val agora = System.currentTimeMillis()
                    val d = guardiao.avaliar(m, config.nivel, agora, config.pausadoAteMs)
                    if (d !is Guardiao.Decisao.Freado) Painel.freado(0)
                    when (d) {
                        Guardiao.Decisao.JaEsta -> Unit
                        Guardiao.Decisao.Pausado -> agendar(config.pausadoAteMs - agora + 200)
                        is Guardiao.Decisao.Freado -> {
                            Painel.freado(d.ateMs)
                            Painel.log("O fone está insistindo em ${m.descricao()}; tento de novo às ${horaMinuto(d.ateMs)}")
                            agendar(d.ateMs - agora + 200)
                        }
                        is Guardiao.Decisao.Corrigir -> {
                            enviado = d.alvo
                            escrever(Soundcore.montar(Soundcore.DEFINIR_MODOS_SOM, d.alvo.bytes()))
                            guardiao.registrarCorrecao(agora)
                            Painel.contarCorrecao(m, d.alvo)
                            Painel.log("Corrigido: ${m.descricao()} → ${d.alvo.descricao()}")
                            if (!estadoIlegivel) {
                                delay(1_500)
                                escrever(Soundcore.montar(Soundcore.PEDIR_ESTADO))
                            }
                        }
                    }
                } finally {
                    // Só a correção vigente solta a trava; uma substituída deixa para a nova.
                    if (correcao === coroutineContext.job && trava.isHeld) trava.release()
                }
            }
        }
    }

    private fun notificacao(): Notification {
        val v = Painel.visao.value
        val pausado = System.currentTimeMillis() < config.pausadoAteMs
        val titulo = when {
            !v.conectado -> v.conexao
            pausado -> "Pausado até ${horaMinuto(config.pausadoAteMs)}"
            else -> "ANC travado no nível ${config.nivel}"
        }
        val texto = listOfNotNull(
            v.modo?.let { "Agora: ${it.descricao()}" },
            v.correcoes.takeIf { it > 0 }?.let { "$it correç${if (it == 1) "ão" else "ões"}" },
        ).joinToString(" · ")
        return NotificationCompat.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_fone)
            .setContentTitle(titulo)
            .setContentText(texto.ifEmpty { null })
            .setContentIntent(abrirApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                if (pausado) addAction(0, "Retomar", acaoRetomar)
                else addAction(0, "Pausar 15 min", acaoPausar)
                addAction(0, "Desligar", acaoParar)
            }
            .build()
    }

    private fun atualizarNotificacao() {
        getSystemService(NotificationManager::class.java).notify(ID_NOTIFICACAO, notificacao())
    }
}
