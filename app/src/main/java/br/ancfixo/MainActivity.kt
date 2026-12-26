package br.ancfixo

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val escuro = isSystemInDarkTheme()
            val cores = when {
                Build.VERSION.SDK_INT >= 31 && escuro -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this)
                escuro -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = cores) {
                Surface(Modifier.fillMaxSize()) { Tela() }
            }
        }
    }
}

/** Aparelho pareado; [audio] = fone/caixa (classe Bluetooth de áudio), que aparecem primeiro. */
private data class Fone(val nome: String, val mac: String, val audio: Boolean)

private fun permissoesNecessarias(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()

/** O que o cartão principal mostra, da situação mais urgente para a mais tranquila. */
private enum class Situacao { SemPermissao, Desligado, SemConexao, Pausado, Freado, Corrigindo, Travado }

@SuppressLint("MissingPermission", "BatteryLife")
@Composable
private fun Tela() {
    val ctx = LocalContext.current
    val haptico = LocalHapticFeedback.current
    val config = remember { Config(ctx) }
    val visao by Painel.visao.collectAsStateWithLifecycle()

    var temBt by remember { mutableStateOf(VigiaService.temPermissao(ctx)) }
    var ativo by remember { mutableStateOf(config.ativo) }
    var nivel by remember { mutableIntStateOf(config.nivel) }
    var mac by remember { mutableStateOf(config.mac) }
    var pausadoAte by remember { mutableLongStateOf(config.pausadoAteMs) }
    var fones by remember { mutableStateOf(emptyList<Fone>()) }
    var ignoraBateria by remember { mutableStateOf(true) }

    val pedir = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        temBt = VigiaService.temPermissao(ctx)
    }

    fun recarregar() {
        temBt = VigiaService.temPermissao(ctx)
        ativo = config.ativo
        pausadoAte = config.pausadoAteMs
        ignoraBateria = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
        if (temBt) {
            val ad = ctx.getSystemService(BluetoothManager::class.java)?.adapter
            fones = ad?.bondedDevices.orEmpty()
                .map {
                    val classe = it.bluetoothClass?.majorDeviceClass
                    Fone(it.name ?: it.address, it.address, classe == BluetoothClass.Device.Major.AUDIO_VIDEO)
                }
                .sortedWith(
                    compareByDescending<Fone> { it.nome.contains("liberty", true) }
                        .thenByDescending { it.audio }
                        .thenBy { it.nome.lowercase() },
                )
            if (mac == null) {
                fones.firstOrNull { it.nome.contains("liberty", true) }?.let {
                    mac = it.mac
                    config.mac = it.mac
                }
            }
        }
    }

    LifecycleResumeEffect(Unit) {
        recarregar()
        onPauseOrDispose { }
    }
    // Com o Bluetooth desligado a lista de pareados vem vazia: relê quando ele liga ou desliga.
    LaunchedEffect(visao.etapa == Etapa.BluetoothDesligado) { recarregar() }
    // O serviço também mexe nas preferências (pausa pela notificação, desligou sem permissão).
    DisposableEffect(config) {
        val cancelar = config.observar {
            ativo = config.ativo
            nivel = config.nivel
            pausadoAte = config.pausadoAteMs
        }
        onDispose { cancelar() }
    }
    // "Pausado" vira false sozinho quando a pausa acaba, sem esperar outra coisa redesenhar a tela.
    var pausado by remember { mutableStateOf(false) }
    LaunchedEffect(pausadoAte) {
        val falta = pausadoAte - System.currentTimeMillis()
        pausado = falta > 0
        if (pausado) {
            delay(falta)
            pausado = false
        }
    }
    LaunchedEffect(Unit) {
        if (permissoesNecessarias().any { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }) {
            pedir.launch(permissoesNecessarias())
        }
    }

    val situacao = when {
        !temBt -> Situacao.SemPermissao
        !ativo -> Situacao.Desligado
        !visao.conectado -> Situacao.SemConexao
        pausado -> Situacao.Pausado
        visao.freadoAteMs > 0 -> Situacao.Freado
        visao.modo?.travadoEm(nivel) == true -> Situacao.Travado
        else -> Situacao.Corrigindo
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            "ANC Fixo",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )

        CartaoPrincipal(
            situacao = situacao,
            nivel = nivel,
            conexao = visao.conexao,
            etapa = visao.etapa,
            modo = visao.modo,
            correcoes = visao.correcoes,
            ultimaCorrecao = visao.ultimaCorrecao,
            freadoAteMs = visao.freadoAteMs,
            pausadoAte = if (pausado) pausadoAte else 0,
            canalOcupado = visao.canalOcupado,
            ativo = ativo,
            podeLigar = temBt && mac != null,
            aoLigar = { liga ->
                haptico.performHapticFeedback(if (liga) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                ativo = liga
                if (liga) VigiaService.comando(ctx) else VigiaService.comando(ctx, VigiaService.ACAO_PARAR)
            },
            aoPausar = {
                VigiaService.comando(ctx, VigiaService.ACAO_PAUSAR)
                pausadoAte = System.currentTimeMillis() + VigiaService.PAUSA_MS
            },
            aoRetomar = {
                VigiaService.comando(ctx, VigiaService.ACAO_RETOMAR)
                pausadoAte = 0
            },
            aoReconectar = { VigiaService.comando(ctx, VigiaService.ACAO_RECONECTAR) },
            aoLigarBluetooth = {
                // O serviço já escuta o Bluetooth ligar e reconecta sozinho.
                runCatching { ctx.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                    .onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }
            },
            aoPermitir = { pedir.launch(permissoesNecessarias()) },
        )

        Secao("Nível do ANC", "1 é o mais leve, 5 o mais forte") {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                for (n in 1..5) {
                    SegmentedButton(
                        selected = nivel == n,
                        onClick = {
                            if (nivel == n) return@SegmentedButton
                            haptico.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            nivel = n
                            config.nivel = n
                            if (ativo) VigiaService.comando(ctx, VigiaService.ACAO_REAVALIAR)
                        },
                        shape = SegmentedButtonDefaults.itemShape(n - 1, 5),
                    ) { Text("$n") }
                }
            }
        }

        Secao("Fone") {
            SecaoFone(fones, mac, temBt) { escolhido ->
                if (escolhido == mac) return@SecaoFone
                mac = escolhido
                config.mac = escolhido
                if (ativo) VigiaService.comando(ctx, VigiaService.ACAO_RECONECTAR)
            }
        }

        if (ativo && !ignoraBateria) {
            AvisoBateria {
                ctx.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:${ctx.packageName}")),
                )
            }
        }

        Registro(visao.log)
    }
}

@Composable
private fun Secao(titulo: String, ajuda: String? = null, conteudo: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Text(titulo, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            if (ajuda != null) {
                Text(ajuda, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        conteudo()
    }
}

// Cada parte da tela é uma função com parâmetros simples: quando só uma linha do registro muda, o Compose
// pula o cartão principal e a lista de fones (parâmetros iguais), e vice-versa.

@Composable
private fun CartaoPrincipal(
    situacao: Situacao,
    nivel: Int,
    conexao: String,
    etapa: Etapa,
    modo: ModosSom?,
    correcoes: Int,
    ultimaCorrecao: String?,
    freadoAteMs: Long,
    pausadoAte: Long,
    canalOcupado: Boolean,
    ativo: Boolean,
    podeLigar: Boolean,
    aoLigar: (Boolean) -> Unit,
    aoPausar: () -> Unit,
    aoRetomar: () -> Unit,
    aoReconectar: () -> Unit,
    aoLigarBluetooth: () -> Unit,
    aoPermitir: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val (fundoAlvo, textoAlvo) = when (situacao) {
        Situacao.SemPermissao, Situacao.Freado -> cs.errorContainer to cs.onErrorContainer
        Situacao.Desligado -> cs.surfaceContainerHigh to cs.onSurface
        Situacao.SemConexao, Situacao.Corrigindo -> cs.secondaryContainer to cs.onSecondaryContainer
        Situacao.Pausado -> cs.tertiaryContainer to cs.onTertiaryContainer
        Situacao.Travado -> cs.primaryContainer to cs.onPrimaryContainer
    }
    val fundo by animateColorAsState(fundoAlvo, label = "fundo")
    val texto by animateColorAsState(textoAlvo, label = "texto")

    val titulo = when (situacao) {
        Situacao.SemPermissao -> "Falta a permissão de Bluetooth"
        Situacao.Desligado -> "Vigia desligado"
        Situacao.SemConexao -> when (etapa) {
            Etapa.Parado -> "Iniciando…"
            Etapa.BluetoothDesligado -> "Bluetooth desligado"
            Etapa.SemFone -> "Escolha o fone"
            else -> conexao
        }
        Situacao.Pausado -> "Pausado até ${horaMinuto(pausadoAte)}"
        Situacao.Freado -> "O fone está insistindo"
        Situacao.Corrigindo -> if (modo == null) "Lendo o fone…" else "Corrigindo para o nível $nivel…"
        Situacao.Travado -> "ANC travado no nível $nivel"
    }
    val subtitulo = when (situacao) {
        Situacao.SemPermissao -> "Preciso de “Dispositivos próximos” para falar com o fone."
        Situacao.Desligado ->
            if (podeLigar) "Ligue para manter o fone em ANC no nível $nivel." else "Escolha o fone abaixo para começar."
        Situacao.SemConexao -> when {
            etapa == Etapa.BluetoothDesligado -> "Ligue o Bluetooth para o vigia funcionar."
            etapa == Etapa.SemFone -> "Não achei o fone escolhido entre os pareados."
            canalOcupado -> "O canal está ocupado: pare o app soundcore, ou desligue o vigia no outro aparelho ligado ao fone."
            etapa == Etapa.NovaTentativa -> "Tento de novo daqui a pouco."
            etapa == Etapa.Conectando || etapa == Etapa.Parado -> "Abrindo o canal com o fone."
            else -> "Quando o fone conectar, o ANC fica travado sozinho."
        }
        Situacao.Pausado -> "Até lá o fone fica no modo que você escolher."
        Situacao.Freado -> "Tento de novo às ${horaMinuto(freadoAteMs)}. Um lado está fora do ouvido?"
        Situacao.Corrigindo -> modo?.let { "Agora: ${it.descricao()}" } ?: conexao
        Situacao.Travado -> conexao
    }
    val icone = when (situacao) {
        Situacao.SemPermissao, Situacao.Freado -> R.drawable.ic_aviso
        Situacao.Desligado -> R.drawable.ic_desligado
        Situacao.SemConexao -> R.drawable.ic_fone
        Situacao.Pausado -> R.drawable.ic_pausa
        Situacao.Corrigindo -> R.drawable.ic_sincronizar
        Situacao.Travado -> R.drawable.ic_check
    }

    Card(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = fundo, contentColor = texto),
    ) {
        Column(
            Modifier
                .animateContentSize()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Crossfade(icone, label = "icone") { id ->
                    Box(
                        Modifier
                            .size(48.dp)
                            .background(texto.copy(alpha = 0.12f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(id), contentDescription = null, Modifier.size(26.dp))
                    }
                }
                Spacer(Modifier.width(16.dp))
                // Leitor de tela anuncia as mudanças de situação sem precisar tocar no cartão.
                Column(
                    Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                ) {
                    Text(titulo, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(subtitulo, style = MaterialTheme.typography.bodyMedium, color = texto.copy(alpha = 0.8f))
                }
                if (situacao != Situacao.SemPermissao) {
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = ativo, enabled = podeLigar || ativo, onCheckedChange = aoLigar)
                }
            }

            if (pausadoAte > 0 && situacao != Situacao.Pausado) {
                Text(
                    "Pausado até ${horaMinuto(pausadoAte)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = texto.copy(alpha = 0.8f),
                )
            }
            if (ativo && correcoes > 0) {
                Text(
                    "$correcoes ${if (correcoes == 1) "correção" else "correções"} · última: ${ultimaCorrecao.orEmpty()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = texto.copy(alpha = 0.8f),
                )
            }

            val acoes = when (situacao) {
                Situacao.SemPermissao -> listOf(Acao("Permitir", principal = true, aoPermitir))
                Situacao.Desligado -> emptyList()
                Situacao.SemConexao -> listOfNotNull(
                    when (etapa) {
                        Etapa.BluetoothDesligado -> Acao("Ligar Bluetooth", principal = true, aoLigarBluetooth)
                        Etapa.Esperando -> Acao("Reconectar", principal = false, aoReconectar)
                        Etapa.NovaTentativa -> Acao("Tentar agora", principal = false, aoReconectar)
                        else -> null
                    },
                    if (pausadoAte > 0) Acao("Retomar", principal = false, aoRetomar) else null,
                )
                Situacao.Pausado -> listOf(Acao("Retomar agora", principal = true, aoRetomar))
                Situacao.Freado, Situacao.Corrigindo, Situacao.Travado ->
                    listOf(Acao("Pausar 15 min", principal = false, aoPausar))
            }
            if (acoes.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (a in acoes) {
                        if (a.principal) {
                            Button(
                                onClick = a.aoTocar,
                                colors = ButtonDefaults.buttonColors(containerColor = texto, contentColor = fundo),
                            ) { Text(a.rotulo) }
                        } else {
                            OutlinedButton(
                                onClick = a.aoTocar,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = texto),
                                border = BorderStroke(1.dp, texto.copy(alpha = 0.5f)),
                            ) { Text(a.rotulo) }
                        }
                    }
                }
            }
        }
    }
}

private class Acao(val rotulo: String, val principal: Boolean, val aoTocar: () -> Unit)

@Composable
private fun SecaoFone(fones: List<Fone>, mac: String?, temBt: Boolean, aoEscolher: (String) -> Unit) {
    var aberta by rememberSaveable { mutableStateOf(false) }
    var todos by rememberSaveable { mutableStateOf(false) }
    val escolhido = fones.firstOrNull { it.mac == mac }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.animateContentSize()) {
            when {
                !temBt -> TextoDoCartao("Permita o Bluetooth para ver os aparelhos pareados.")
                fones.isEmpty() -> TextoDoCartao("Nenhum aparelho pareado (ou o Bluetooth está desligado).")
                escolhido != null && !aberta -> Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(onClickLabel = "Trocar de fone") { aberta = true }
                        .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_fone), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                    Text(escolhido.nome, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { aberta = true }) { Text("Trocar") }
                }
                else -> {
                    val audio = fones.filter { it.audio }
                    val outros = fones.size - audio.size
                    val visiveis = if (todos || audio.isEmpty()) fones else audio
                    Column(Modifier.padding(vertical = 8.dp)) {
                        for (f in visiveis) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(selected = mac == f.mac, role = Role.RadioButton) {
                                        aoEscolher(f.mac)
                                        aberta = false
                                    }
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = mac == f.mac, onClick = null)
                                Spacer(Modifier.width(16.dp))
                                Text(f.nome, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                        if (!todos && audio.isNotEmpty() && outros > 0) {
                            TextButton(onClick = { todos = true }, Modifier.padding(horizontal = 8.dp)) {
                                Text("Mostrar outros aparelhos ($outros)")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TextoDoCartao(texto: String) {
    Text(texto, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun AvisoBateria(aoLiberar: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_aviso), contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
            Spacer(Modifier.width(16.dp))
            Text(
                "O Android pode encerrar o vigia para poupar bateria.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = aoLiberar) { Text("Liberar") }
        }
    }
}

private const val LINHAS_RECOLHIDO = 3

@Composable
private fun Registro(log: List<String>) {
    if (log.isEmpty()) return
    val ctx = LocalContext.current
    var aberto by rememberSaveable { mutableStateOf(false) }
    val giro by animateFloatAsState(if (aberto) 180f else 0f, label = "giro")

    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .animateContentSize()
                .padding(bottom = 12.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = if (aberto) "Recolher registro" else "Ver registro completo") { aberto = !aberto }
                    .padding(start = 16.dp, end = 12.dp, top = 4.dp, bottom = 4.dp)
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Registro",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                )
                if (aberto) TextButton(onClick = { copiar(ctx, log) }) { Text("Copiar") }
                Icon(
                    painterResource(R.drawable.ic_expandir),
                    contentDescription = null,
                    modifier = Modifier.rotate(giro),
                )
            }
            for (linha in if (aberto) log else log.take(LINHAS_RECOLHIDO)) {
                Text(
                    linha,
                    Modifier.padding(horizontal = 16.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!aberto && log.size > LINHAS_RECOLHIDO) {
                Text(
                    "+${log.size - LINHAS_RECOLHIDO} linhas",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** Copia o registro em ordem cronológica (na tela ele aparece do mais novo para o mais velho). */
private fun copiar(ctx: Context, log: List<String>) {
    val cm = ctx.getSystemService(ClipboardManager::class.java)
    cm.setPrimaryClip(ClipData.newPlainText("Registro do ANC Fixo", log.asReversed().joinToString("\n")))
    // A partir do Android 13 o próprio sistema mostra que copiou.
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "Registro copiado", Toast.LENGTH_SHORT).show()
}

