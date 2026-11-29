package com.neovpn.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import com.neovpn.handler.MmkvManager
import com.neovpn.service.NeoVpnService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            if (!MmkvManager.getSettingBool("pref_auto_connect_boot", false)) return
            if (MmkvManager.getSelectedServer() == null) return
            // Izin VPN belum pernah diberikan: jangan start (butuh dialog dari Activity).
            if (VpnService.prepare(context) != null) return

            val serviceIntent = Intent(context, NeoVpnService::class.java)
            serviceIntent.action = NeoVpnService.ACTION_START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (_: Throwable) {
        }
    }
}
