package br.ancfixo

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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

private data class Fone(val nome: String, val mac: String)

private fun permissoesNecessarias(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()

@SuppressLint("MissingPermission", "BatteryLife")
@Composable
private fun Tela() {
    val ctx = LocalContext.current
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
                .map { Fone(it.name ?: it.address, it.address) }
                .sortedWith(compareByDescending<Fone> { it.nome.contains("liberty", true) }.thenBy { it.nome })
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

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("ANC Fixo", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)

        if (!temBt) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Preciso da permissão de dispositivos próximos (Bluetooth) para falar com o fone.")
                    Button(onClick = { pedir.launch(permissoesNecessarias()) }) { Text("Permitir") }
                }
            }
        }

        CartaoEstado(visao.conexao, visao.modoAtual, visao.correcoes, pausado)

        // Liga/desliga
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Manter o ANC travado", style = MaterialTheme.typography.titleMedium)
                Text("Roda em segundo plano, com uma notificação fixa", style = MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = ativo,
                enabled = temBt && mac != null,
                onCheckedChange = { liga ->
                    ativo = liga
                    if (liga) VigiaService.comando(ctx) else VigiaService.comando(ctx, VigiaService.ACAO_PARAR)
                },
            )
        }

        // Nível
        Text("Nível do ANC", style = MaterialTheme.typography.titleMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for (n in 1..5) {
                SegmentedButton(
                    selected = nivel == n,
                    onClick = {
                        nivel = n
                        config.nivel = n
                        if (ativo) VigiaService.comando(ctx, VigiaService.ACAO_REAVALIAR)
                    },
                    shape = SegmentedButtonDefaults.itemShape(n - 1, 5),
                ) { Text("$n") }
            }
        }

        // Pausa
        if (ativo) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (pausado) {
                    Button(onClick = {
                        VigiaService.comando(ctx, VigiaService.ACAO_RETOMAR)
                        pausadoAte = 0
                    }) { Text("Retomar agora") }
                } else {
                    OutlinedButton(onClick = {
                        VigiaService.comando(ctx, VigiaService.ACAO_PAUSAR)
                        pausadoAte = System.currentTimeMillis() + VigiaService.PAUSA_MS
                    }) { Text("Pausar 15 min") }
                }
                OutlinedButton(onClick = { VigiaService.comando(ctx, VigiaService.ACAO_RECONECTAR) }) {
                    Text("Reconectar")
                }
            }
        }

        // Fone
        Text("Fone", style = MaterialTheme.typography.titleMedium)
        if (temBt && fones.isEmpty()) Text("Nenhum aparelho pareado (ou Bluetooth desligado).")
        ListaFones(fones, mac) { escolhido ->
            mac = escolhido
            config.mac = escolhido
            if (ativo) VigiaService.comando(ctx, VigiaService.ACAO_RECONECTAR)
        }

        if (!ignoraBateria) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("A otimização de bateria pode matar o vigia depois de um tempo.")
                    OutlinedButton(onClick = {
                        ctx.startActivity(
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                .setData(Uri.parse("package:${ctx.packageName}")),
                        )
                    }) { Text("Liberar da otimização") }
                }
            }
        }

        Text(
            "Se não conectar, force a parada do app soundcore — só um app costuma conseguir abrir o canal do fone.",
            style = MaterialTheme.typography.bodySmall,
        )

        Registro(visao.log)
    }
}

// As partes que dependem do painel do serviço ficam em funções próprias: quando só uma linha do registro
// muda, o Compose pula o cartão de estado e a lista de fones (parâmetros iguais), e vice-versa.

@Composable
private fun CartaoEstado(conexao: String, modoAtual: String?, correcoes: Int, pausado: Boolean) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(conexao, style = MaterialTheme.typography.titleMedium)
            Text(
                modoAtual?.let { "Modo agora: $it" } ?: "Modo agora: —",
                style = MaterialTheme.typography.bodyLarge,
            )
            if (correcoes > 0) Text("Correções nesta sessão: $correcoes")
            if (pausado) {
                Text(
                    "Pausado (o fone pode ficar no transparente até acabar a pausa)",
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}

@Composable
private fun ListaFones(fones: List<Fone>, mac: String?, aoEscolher: (String) -> Unit) {
    for (f in fones) {
        Row(
            Modifier
                .fillMaxWidth()
                .selectable(selected = mac == f.mac, onClick = { aoEscolher(f.mac) }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = mac == f.mac, onClick = null)
            Spacer(Modifier.width(8.dp))
            Text(f.nome)
        }
    }
}

@Composable
private fun Registro(log: List<String>) {
    if (log.isEmpty()) return
    Text("Registro", style = MaterialTheme.typography.titleMedium)
    for (linha in log) {
        Text(linha, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp)
    }
}
