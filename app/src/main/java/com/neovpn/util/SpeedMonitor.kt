package com.neovpn.util

import android.net.TrafficStats
import android.os.Handler
import android.os.Looper
import android.os.Process

/**
 * Kecepatan diukur dari trafik UID aplikasi ini (koneksi xray ke server), bukan total
 * perangkat: total perangkat menghitung paket yang sama dua kali (tun + interface fisik).
 */
class SpeedMonitor(
    private val onUpdate: (uploadSpeed: Long, downloadSpeed: Long, totalUp: Long, totalDown: Long) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val uid = Process.myUid()
    private var baseUp = 0L
    private var baseDown = 0L
    private var lastUp = 0L
    private var lastDown = 0L
    private var isRunning = false

    private fun tx(): Long {
        val v = TrafficStats.getUidTxBytes(uid)
        return if (v == TrafficStats.UNSUPPORTED.toLong()) TrafficStats.getTotalTxBytes() else v
    }

    private fun rx(): Long {
        val v = TrafficStats.getUidRxBytes(uid)
        return if (v == TrafficStats.UNSUPPORTED.toLong()) TrafficStats.getTotalRxBytes() else v
    }

    private val runnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val up = tx()
            val down = rx()
            val upSpeed = (up - lastUp).coerceAtLeast(0L)
            val downSpeed = (down - lastDown).coerceAtLeast(0L)
            lastUp = up
            lastDown = down
            onUpdate(upSpeed, downSpeed, (up - baseUp).coerceAtLeast(0L), (down - baseDown).coerceAtLeast(0L))
            handler.postDelayed(this, 1000)
        }
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        baseUp = tx(); baseDown = rx()
        lastUp = baseUp; lastDown = baseDown
        handler.postDelayed(runnable, 1000)
    }

    fun stop() {
        isRunning = false
        handler.removeCallbacks(runnable)
    }

    companion object {
        fun formatSpeed(bytesPerSec: Long): String = formatBytes(bytesPerSec) + "/s"

        fun formatBytes(bytes: Long): String {
            return when {
                bytes < 1024 -> "$bytes B"
                bytes < 1024 * 1024 -> String.format("%.0f KB", bytes / 1024.0)
                bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
                else -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
            }
        }
    }
}
