package com.neovpn.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.neovpn.dto.SubscriptionItem
import com.neovpn.fmt.ConfigParser
import com.neovpn.handler.MmkvManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.neovpn.handler.SettingsManager
import com.neovpn.service.NeoVpnService
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Satu-satunya tempat mengambil & menerapkan subscription (sebelumnya duplikat di
 * MainActivity dan SubscriptionActivity, dan menghapus server lama SEBELUM parse sukses).
 */
object SubscriptionFetcher {

    private const val MAX_BYTES = 4 * 1024 * 1024

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    class FetchException(message: String) : Exception(message)

    /** Jaringan fisik (bukan VPN), supaya unduhan tidak ikut terseret ke tunnel. */
    private fun physicalNetwork(context: Context): Network? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val candidates = cm.allNetworks.mapNotNull { n ->
                val c = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) n to c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) else null
            }
            (candidates.firstOrNull { it.second } ?: candidates.firstOrNull())?.first
        } catch (e: Exception) {
            null
        }
    }

    private fun fetchWith(c: OkHttpClient, url: String): String {
        val req = try {
            Request.Builder().url(url).header("User-Agent", "v2rayNG").build()
        } catch (e: IllegalArgumentException) {
            throw FetchException("URL tidak valid")
        }
        return c.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw FetchException("HTTP ${resp.code}")
            val body = resp.body ?: throw FetchException("Respons kosong")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw FetchException("Respons terlalu besar")
                }
            }
            out.toString("UTF-8")
        }
    }

    private fun friendly(e: IOException?, url: String): String {
        val host = try { java.net.URL(url).host } catch (_: Exception) { url }
        return when (e) {
            null -> "Gagal terhubung"
            is UnknownHostException -> "Domain $host tidak ditemukan (DNS)"
            is SocketTimeoutException -> "Timeout menghubungi $host"
            is ConnectException -> "Koneksi ke $host ditolak / tidak terjangkau (${e.message ?: "refused"})"
            else -> "${e.javaClass.simpleName}: ${e.message ?: "gagal"}"
        }
    }

    /**
     * Unduh isi subscription sebagai teks, mencoba beberapa jalur berurutan:
     * - VPN aktif : 1) lewat tunnel (proxy SOCKS lokal), 2) langsung lewat jaringan fisik.
     * - VPN mati  : langsung lewat jaringan fisik.
     * Jalur berikutnya hanya dicoba bila jalur sebelumnya gagal koneksi (bukan karena HTTP error).
     */
    suspend fun download(context: Context, url: String): String = withContext(Dispatchers.IO) {
        val direct: OkHttpClient
        val net = physicalNetwork(context)
        direct = if (net != null) {
            client.newBuilder()
                .socketFactory(net.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<java.net.InetAddress> =
                        net.getAllByName(hostname).toList()
                })
                .build()
        } else {
            client
        }

        // Urutan jalur: VPN aktif -> lewat tunnel dulu (via proxy SOCKS lokal), lalu langsung.
        // VPN mati -> langsung saja.
        val attempts = ArrayList<Pair<String, OkHttpClient>>()
        if (NeoVpnService.isRunning) {
            attempts.add(
                "via VPN" to client.newBuilder()
                    .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SettingsManager.getSocksPort())))
                    .build()
            )
        }
        attempts.add("langsung" to direct)

        val errors = ArrayList<String>()
        var last: IOException? = null
        for ((label, c) in attempts) {
            try {
                return@withContext fetchWith(c, url)
            } catch (e: FetchException) {
                throw e
            } catch (e: IOException) {
                last = e
                errors.add("$label: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        // Tampilkan semua jalur yang dicoba supaya penyebab (DNS / diblokir / ditolak) terlihat.
        throw FetchException(friendly(last, url) + "\n" + errors.joinToString("\n"))
    }

    /**
     * Unduh + parse + terapkan. Server lama baru diganti kalau hasil parse TIDAK kosong.
     * @return jumlah server
     */
    suspend fun refresh(context: Context, sub: SubscriptionItem): Int {
        val content = download(context.applicationContext, sub.url)
        val profiles = withContext(Dispatchers.Default) { ConfigParser.parseBase64Content(content) }
        if (profiles.isEmpty()) throw FetchException("Tidak ada server valid di subscription")
        withContext(Dispatchers.IO) {
            MmkvManager.replaceSubscriptionServers(sub.guid, profiles)
            sub.serverCount = profiles.size
            sub.lastUpdate = System.currentTimeMillis()
            MmkvManager.saveSubscription(sub)
        }
        return profiles.size
    }

    /** Nama subscription dari URL: format panel `/UUID/username/sub` -> `username`. */
    fun nameFromUrl(url: String): String {
        return try {
            val segs = java.net.URL(url).path.split('/').filter { it.isNotEmpty() }
            val cleaned = if (segs.isNotEmpty() && segs.last().equals("sub", true)) segs.dropLast(1) else segs
            cleaned.lastOrNull()?.takeIf { it.isNotBlank() }
                ?: java.net.URL(url).host.ifEmpty { null }
                ?: "Sub ${System.currentTimeMillis() % 10000}"
        } catch (e: Exception) {
            "Sub ${System.currentTimeMillis() % 10000}"
        }
    }

    /** Pastikan nama unik di antara subscription yang ada. */
    fun uniqueName(base: String): String {
        val names = MmkvManager.getSubscriptionList().map { it.second.remarks }.toSet()
        if (base !in names) return base
        var i = 2
        while ("$base ($i)" in names) i++
        return "$base ($i)"
    }
}
