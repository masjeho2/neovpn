package com.neovpn.ui

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.neovpn.service.NeoVpnService

/**
 * Trampoline activity transparan yang di-launch dari QS tile.
 *
 * Diperlukan karena:
 * 1. Dialog izin VPN (VpnService.prepare()) hanya bisa ditampilkan dari Activity.
 * 2. Android 14+ (targetSdk 34+) memblokir builder.establish() dari background —
 *    VPN hanya boleh didirikan saat app punya foreground presence.
 *
 * Pakai tema translucent (BUKAN Theme.NoDisplay): activity NoDisplay
 * di-finish sistem sebelum dialog izin bisa muncul atau hasilnya kembali.
 */
class TileVpnActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // Re-creation (rotasi/rebuild task) — jangan toggle ulang.
            finish()
            return
        }
        handleToggle()
    }

    private fun handleToggle() {
        if (NeoVpnService.isRunning || NeoVpnService.isConnecting) {
            requestStop()
            finish()
            return
        }

        // Cek izin VPN; kalau belum granted, tampilkan dialog sistem.
        val prepareIntent = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            null
        }

        if (prepareIntent != null) {
            startActivityForResult(prepareIntent, REQUEST_VPN_PERMISSION)
        } else {
            requestStart()
        }
    }

    private fun requestStart() {
        // Optimistic state supaya tile langsung responsif;
        // service akan broadcast state sebenarnya via requestListeningState.
        NeoVpnService.isConnecting = true
        NeoVpnService.notifyTileStateChanged(this)

        val intent = Intent(this, NeoVpnService::class.java)
        intent.action = NeoVpnService.ACTION_START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        finish()
    }

    private fun requestStop() {
        NeoVpnService.isRunning = false
        NeoVpnService.isConnecting = false
        NeoVpnService.notifyTileStateChanged(this)

        val intent = Intent(this, NeoVpnService::class.java)
        intent.action = NeoVpnService.ACTION_STOP
        startService(intent)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                requestStart()
            } else {
                NeoVpnService.isConnecting = false
                NeoVpnService.notifyTileStateChanged(this)
                Toast.makeText(this, "VPN permission denied", Toast.LENGTH_SHORT).show()
            }
        }
        if (!isFinishing) finish()
    }

    companion object {
        private const val REQUEST_VPN_PERMISSION = 2000
    }
}
