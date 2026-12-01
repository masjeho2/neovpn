package com.neovpn.service

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.neovpn.NeoApplication
import com.neovpn.R
import com.neovpn.handler.MmkvManager
import com.neovpn.handler.SettingsManager
import com.neovpn.handler.XrayController
import com.neovpn.ui.MainActivity
import java.io.File
import java.util.concurrent.Executors

/**
 * Semua kerja berat (start/stop inti, JNI, establish) berjalan di SATU worker thread
 * berurutan milik companion. Dengan begitu connect/disconnect cepat berturut-turut
 * tidak saling tabrak, dan state tidak "nyangkut".
 */
class NeoVpnService : VpnService() {

    companion object {
        @Volatile var isRunning = false
            internal set
        @Volatile var isConnecting = false
            internal set
        @Volatile var lastError: String? = null
            private set

        const val ACTION_START = "com.neovpn.START_VPN"
        const val ACTION_STOP = "com.neovpn.STOP_VPN"
        const val ACTION_RESTART = "com.neovpn.RESTART_VPN"
        const val ACTION_STATE_CHANGED = "com.neovpn.VPN_STATE_CHANGED"
        const val EXTRA_STATE = "state"
        const val EXTRA_ERROR = "error"
        const val STATE_CONNECTED = "connected"
        const val STATE_CONNECTING = "connecting"
        const val STATE_DISCONNECTED = "disconnected"

        private const val NOTIF_ID = 1

        /** Status yang diinginkan user; dibaca worker untuk membatalkan start yang basi. */
        @Volatile private var desired = false
        @Volatile private var startQueued = false
        @Volatile private var current: NeoVpnService? = null

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "NeoVpn-worker").apply { isDaemon = true }
        }

        // Hanya disentuh dari worker thread.
        private var vpnInterface: ParcelFileDescriptor? = null
        private var tunnelStarted = false

        /**
         * Sambung ulang ke server terpilih yang baru, KALAU VPN sedang aktif/menyambung.
         * Dipanggil saat user berpindah server. Tidak melakukan apa-apa kalau VPN mati.
         */
        fun reconnectIfActive(context: Context): Boolean {
            if (!isRunning && !isConnecting) return false
            val intent = Intent(context, NeoVpnService::class.java).setAction(ACTION_RESTART)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                Log.w(NeoApplication.TAG, "reconnect failed: ${e.message}")
                false
            }
        }

        /**
         * Minta system re-bind TileService (QS tile refresh instan).
         * API 28+; di bawah itu tile tetap update via onStartListening.
         */
        fun notifyTileStateChanged(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    TileService.requestListeningState(
                        context,
                        ComponentName(context, NeoVpnTileService::class.java)
                    )
                } catch (e: Exception) {
                    Log.w(NeoApplication.TAG, "requestListeningState failed: ${e.message}")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        current = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startVpn()
            ACTION_STOP -> stopVpn()
            ACTION_RESTART -> restartVpn()
            // Restart sistem dengan intent null: wajib startForeground lalu berhenti,
            // kalau tidak crash "did not then call Service.startForeground()".
            else -> {
                try { startForeground(NOTIF_ID, createNotification("NeoVPN")) } catch (_: Throwable) {}
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ start

    private fun startVpn() {
        try {
            startForeground(NOTIF_ID, createNotification("Connecting..."))
        } catch (t: Throwable) {
            // Mis. ForegroundServiceStartNotAllowedException (Android 12+ dari background)
            Log.e(NeoApplication.TAG, "startForeground failed", t)
            lastError = "Tidak bisa menjalankan service foreground: ${t.message}"
            desired = false
            isConnecting = false
            isRunning = false
            broadcastState(STATE_DISCONNECTED)
            stopSelf()
            return
        }

        if (isRunning) { // sudah jalan: cukup segarkan notifikasi
            broadcastState(STATE_CONNECTED)
            return
        }
        desired = true
        isConnecting = true
        if (startQueued) return // start sebelumnya masih diproses
        startQueued = true
        lastError = null
        broadcastState(STATE_CONNECTING)
        worker.execute {
            try { doStart() } finally { startQueued = false }
        }
    }

    /** Ganti server tanpa menekan disconnect: putus sesi lama lalu sambung ke server terpilih. */
    private fun restartVpn() {
        try {
            startForeground(NOTIF_ID, createNotification("Switching server..."))
        } catch (t: Throwable) {
            Log.e(NeoApplication.TAG, "startForeground failed", t)
            lastError = "Tidak bisa menjalankan service foreground: ${t.message}"
            desired = false
            isConnecting = false
            isRunning = false
            broadcastState(STATE_DISCONNECTED)
            stopSelf()
            return
        }
        desired = true
        lastError = null
        // Status langsung "connecting" agar UI/tile tidak menampilkan server lama sebagai aktif.
        isRunning = false
        isConnecting = true
        broadcastState(STATE_CONNECTING)
        worker.execute {
            if (!desired) return@execute
            isRunning = false
            isConnecting = true
            teardown()
            doStart()
        }
    }

    private fun doStart() {
        if (!desired) return // stop datang sebelum start sempat jalan
        try {
            val profile = MmkvManager.getSelectedServer()
            if (profile == null) {
                failStart("Belum ada server yang dipilih")
                return
            }

            // Bersihkan sisa sesi sebelumnya (jaga-jaga)
            teardown()

            if (!XrayController.start(profile, applicationContext)) {
                failStart(XrayController.lastError ?: "Gagal menjalankan inti Xray")
                return
            }
            if (!desired) return

            val socksPort = SettingsManager.getSocksPort()
            val vpnDns = SettingsManager.getVpnDns().trim().ifEmpty { "8.8.8.8" }
            val mtu = SettingsManager.getVpnMtu()
            val hevLogLevel = SettingsManager.getHevLogLevel()
            val ipv6 = SettingsManager.isPreferIPv6()

            val configContent = buildString {
                appendLine("tunnel:")
                appendLine("  mtu: $mtu")
                appendLine("  ipv4: 10.0.0.2")
                if (ipv6) appendLine("  ipv6: 'fc00::1'")
                appendLine("socks5:")
                appendLine("  port: $socksPort")
                appendLine("  address: 127.0.0.1")
                appendLine("  udp: 'udp'")
                appendLine("misc:")
                appendLine("  tcp-read-write-timeout: 300000")
                appendLine("  udp-read-write-timeout: 60000")
                appendLine("  log-level: $hevLogLevel")
            }
            val configFile = File(filesDir, "hev-socks5-tunnel.yaml")
            configFile.writeText(configContent)

            val builder = Builder()
                .setSession("NeoVPN")
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(vpnDns)
                .setMtu(mtu)

            // Aplikasi ini sendiri tidak lewat VPN (cegah loop).
            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: Exception) {
                Log.w(NeoApplication.TAG, "Could not disallow own package: ${e.message}")
            }

            if (ipv6) {
                builder.addAddress("fc00::1", 128)
                builder.addRoute("::", 0)
                builder.addDnsServer("2001:4860:4860::8888")
            }

            val iface = builder.establish()
            if (iface == null) {
                failStart("Izin VPN belum diberikan")
                return
            }
            vpnInterface = iface

            if (!desired) return

            com.v2ray.ang.service.TProxyService.start(configFile.absolutePath, iface.fd)
            tunnelStarted = true

            if (!desired) return

            isConnecting = false
            isRunning = true
            updateNotification("Connected to ${profile.remarks}")
            broadcastState(STATE_CONNECTED)
            Log.d(NeoApplication.TAG, "VPN started successfully")
        } catch (t: Throwable) { // Throwable: UnsatisfiedLinkError / OOM tidak boleh mematikan app
            Log.e(NeoApplication.TAG, "Failed to start VPN", t)
            failStart(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun failStart(message: String) {
        lastError = message
        desired = false
        teardown()
        isConnecting = false
        isRunning = false
        broadcastState(STATE_DISCONNECTED)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------- stop

    private fun stopVpn() {
        desired = false
        // Flag langsung false agar UI/tile responsif; pekerjaan native di worker.
        isConnecting = false
        isRunning = false
        broadcastState(STATE_DISCONNECTED)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        worker.execute {
            teardown()
            // Jangan matikan service kalau sementara itu user sudah minta start lagi.
            if (!desired) stopSelf()
        }
    }

    /** Idempotent. Hanya dipanggil dari worker thread. */
    private fun teardown() {
        if (tunnelStarted) {
            try { com.v2ray.ang.service.TProxyService.stop() } catch (_: Throwable) {}
            tunnelStarted = false
        }
        try { XrayController.stop() } catch (_: Throwable) {}
        try { vpnInterface?.close() } catch (_: Throwable) {}
        vpnInterface = null
    }

    // ------------------------------------------------------------ housekeeping

    private fun broadcastState(state: String) {
        try {
            val intent = Intent(ACTION_STATE_CHANGED)
            intent.setPackage(packageName)
            intent.putExtra(EXTRA_STATE, state)
            // Error dikirim sekali saja, supaya tidak muncul toast ganda.
            val err = lastError
            if (err != null && state == STATE_DISCONNECTED) {
                intent.putExtra(EXTRA_ERROR, err)
                lastError = null
            }
            sendBroadcast(intent)
            notifyTileStateChanged(applicationContext)
        } catch (_: Exception) {}
    }

    private fun updateNotification(text: String) {
        try {
            startForeground(NOTIF_ID, createNotification(text))
        } catch (_: Throwable) {}
    }

    private fun createNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, NeoVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NeoApplication.CHANNEL_ID)
            .setContentTitle("NeoVPN")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentIntent(openIntent)
            .addAction(0, "Disconnect", stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Hanya bereaksi kalau ini instance aktif (hindari menimpa sesi baru).
        if (current === this) {
            current = null
            desired = false
            isConnecting = false
            isRunning = false
            worker.execute { teardown() }
            broadcastState(STATE_DISCONNECTED)
        }
    }

    override fun onRevoke() {
        super.onRevoke()
        stopVpn()
    }
}
