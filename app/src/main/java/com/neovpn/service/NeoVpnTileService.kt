package com.neovpn.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.neovpn.R
import com.neovpn.ui.TileVpnActivity

class NeoVpnTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    @SuppressLint("StartActivityAndCollapseInProgress")
    override fun onClick() {
        // Jangan start service langsung dari sini:
        // - Dialog izin VPN (VpnService.prepare()) hanya bisa dari Activity.
        // - Android 14+ memblokir VPN establish dari background.
        // Route via trampoline activity transparan sebagai gantinya.
        val intent = Intent(this, TileVpnActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // API 34+: versi Intent deprecated, wajib PendingIntent
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
    }

    /** Tile.setSubtitle baru ada di API 29; di bawahnya memanggilnya = NoSuchMethodError (crash). */
    private fun setSubtitleCompat(tile: Tile, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = text
    }

    private fun updateTile() {
        val tile = qsTile ?: return

        when {
            NeoVpnService.isRunning -> {
                tile.state = Tile.STATE_ACTIVE
                tile.icon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_tile_vpn_on)
                tile.label = "NeoVPN ON"
                setSubtitleCompat(tile, "Tersambung, ketuk untuk matikan")
            }
            NeoVpnService.isConnecting -> {
                // ACTIVE meski masih connecting — user langsung lihat
                // perubahan warna tile saat tap, bukan abu-abu diam.
                tile.state = Tile.STATE_ACTIVE
                tile.icon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_tile_vpn)
                tile.label = "NeoVPN…"
                setSubtitleCompat(tile, "Menghubungkan...")
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.icon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_tile_vpn)
                tile.label = "NeoVPN OFF"
                setSubtitleCompat(tile, "Ketuk untuk nyalakan")
            }
        }

        tile.updateTile()
    }
}
