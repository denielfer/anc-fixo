package br.ancfixo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Religa o vigia depois de reiniciar o celular ou atualizar o app, se ele estava ligado. */
class InicioReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (Config(context).ativo && VigiaService.temPermissao(context)) {
            runCatching { VigiaService.comando(context) }
        }
    }
}
