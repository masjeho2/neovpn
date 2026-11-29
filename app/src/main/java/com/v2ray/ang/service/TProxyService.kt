package com.v2ray.ang.service

import android.util.Log

/** JNI ke hev-socks5-tunnel. Nama paket/kelas harus tetap (terikat ke library native). */
object TProxyService {

    private const val TAG = "TProxyService"

    @JvmStatic
    private external fun TProxyStartService(configPath: String, fd: Int)

    @JvmStatic
    private external fun TProxyStopService()

    @JvmStatic
    private external fun TProxyGetStats(): LongArray?

    init {
        System.loadLibrary("hev-socks5-tunnel")
    }

    /** Melempar exception kalau gagal supaya service bisa menampilkan error. */
    fun start(configPath: String, fd: Int) {
        TProxyStartService(configPath, fd)
    }

    fun stop() {
        try {
            TProxyStopService()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to stop hev-socks5-tunnel", t)
        }
    }
}
