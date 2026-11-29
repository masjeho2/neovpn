package com.neovpn.handler

import android.content.Context
import android.util.Log
import com.neovpn.NeoApplication
import com.neovpn.dto.ProfileItem
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

/**
 * Pembungkus inti Xray. Semua pemanggilan start/stop dilakukan dari satu thread
 * (worker NeoVpnService) sehingga tidak perlu lock berat.
 */
object XrayController {

    @Volatile private var coreController: CoreController? = null
    @Volatile private var isRunning = false
    @Volatile var lastError: String? = null
        private set
    private var envReady = false

    private fun ensureInit(context: Context): Boolean {
        if (coreController != null) return true
        return try {
            if (!envReady) {
                Seq.setContext(context.applicationContext)
                Libv2ray.initCoreEnv(context.filesDir.absolutePath, "")
                envReady = true
            }
            coreController = Libv2ray.newCoreController(CoreCallback())
            true
        } catch (t: Throwable) { // termasuk UnsatisfiedLinkError / OOM di HP lama
            Log.e(NeoApplication.TAG, "Failed to init xray core", t)
            lastError = "Inti Xray gagal dimuat: ${t.message ?: t.javaClass.simpleName}"
            false
        }
    }

    fun start(profile: ProfileItem, context: Context): Boolean {
        lastError = null
        if (isRunning) stop() // sisa sesi sebelumnya
        if (!ensureInit(context)) return false

        return try {
            // Jangan log isi config: berisi UUID/password server.
            val config = V2rayConfigManager.generateConfig(context, profile)
            coreController?.startLoop(config)
            isRunning = true
            Log.d(NeoApplication.TAG, "Xray core started")
            true
        } catch (t: Throwable) {
            Log.e(NeoApplication.TAG, "Failed to start xray core: ${t.message}")
            lastError = t.message ?: t.javaClass.simpleName
            isRunning = false
            false
        }
    }

    fun stop(): Boolean {
        if (!isRunning) return false
        return try {
            coreController?.stopLoop()
            true
        } catch (t: Throwable) {
            Log.e(NeoApplication.TAG, "Failed to stop xray core", t)
            false
        } finally {
            isRunning = false
        }
    }

    fun isRunning(): Boolean = isRunning

    fun queryStats(tag: String, direct: String): Long {
        return try {
            coreController?.queryStats(tag, direct) ?: 0
        } catch (e: Throwable) {
            0
        }
    }

    /** Delay nyata lewat proxy yang sedang aktif; -1 kalau inti tidak berjalan / gagal. */
    fun measureDelay(url: String): Long {
        if (!isRunning) return -1
        return try {
            coreController?.measureDelay(url) ?: -1
        } catch (e: Throwable) {
            -1
        }
    }

    private class CoreCallback : CoreCallbackHandler {
        override fun startup(): Long = 0

        override fun shutdown(): Long {
            isRunning = false
            return 0
        }

        override fun onEmitStatus(p0: Long, p1: String?): Long = 0
    }
}
