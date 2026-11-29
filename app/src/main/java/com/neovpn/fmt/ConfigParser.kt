package com.neovpn.fmt

import android.util.Base64
import com.neovpn.dto.EConfigType
import com.neovpn.dto.ProfileItem
import org.json.JSONObject
import java.net.URLDecoder
import java.util.UUID

object ConfigParser {

    private val SCHEMES = listOf("vmess://", "vless://", "trojan://", "ss://", "hy2://", "hysteria2://")

    fun parse(configStr: String): ProfileItem? {
        val str = configStr.trim()
        return try {
            when {
                str.startsWith("vmess://", true) -> parseVmess(str)
                str.startsWith("vless://", true) -> parseVless(str)
                str.startsWith("trojan://", true) -> parseTrojan(str)
                str.startsWith("ss://", true) -> parseShadowsocks(str)
                str.startsWith("hy2://", true) || str.startsWith("hysteria2://", true) -> parseHysteria2(str)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    fun isConfigUri(text: String): Boolean {
        val t = text.trim()
        return SCHEMES.any { t.startsWith(it, true) }
    }

    fun parseBatch(configs: String): List<ProfileItem> {
        val results = mutableListOf<ProfileItem>()
        for (line in configs.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty()) {
                parse(trimmed)?.let { results.add(it) }
            }
        }
        return results
    }

    /**
     * Isi subscription bisa berupa base64 (standar / URL-safe, dengan/tanpa padding)
     * atau teks biasa berisi satu URI per baris.
     */
    fun parseBase64Content(content: String): List<ProfileItem> {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return emptyList()
        // Teks biasa: sudah berisi URI.
        if (trimmed.contains("://")) {
            val direct = parseBatch(trimmed)
            if (direct.isNotEmpty()) return direct
        }
        val decoded = decodeBase64(trimmed) ?: return emptyList()
        return parseBatch(decoded)
    }

    // ==================== Helpers ====================

    /** Decode base64 yang toleran: URL-safe, tanpa padding, ada spasi/newline. */
    internal fun decodeBase64(input: String): String? {
        val clean = input.trim().replace("\n", "").replace("\r", "").replace(" ", "")
        if (clean.isEmpty()) return null
        val flagsList = intArrayOf(
            Base64.DEFAULT,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        for (flags in flagsList) {
            try {
                val padded = if (flags and Base64.NO_PADDING != 0) clean.trimEnd('=') else clean
                return String(Base64.decode(padded, flags), Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun urlDecode(s: String): String =
        try {
            URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            s
        }

    private fun parseQueryString(query: String): Map<String, String> {
        val params = HashMap<String, String>()
        if (query.isEmpty()) return params
        for (param in query.split("&")) {
            val parts = param.split("=", limit = 2)
            if (parts.size == 2 && parts[0].isNotEmpty()) {
                params[urlDecode(parts[0])] = urlDecode(parts[1])
            }
        }
        return params
    }

    private class UriParts(
        val userInfo: String,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val remark: String,
    )

    /** Pecah `user@host:port?query#remark`; mendukung IPv6 `[::1]:443`. */
    private fun splitUri(body: String, defaultRemark: String): UriParts {
        val hashIndex = body.indexOf('#')
        val remark = if (hashIndex >= 0) urlDecode(body.substring(hashIndex + 1)).ifBlank { defaultRemark } else defaultRemark
        val noFrag = if (hashIndex >= 0) body.substring(0, hashIndex) else body

        val queryIndex = noFrag.indexOf('?')
        val query = if (queryIndex >= 0) parseQueryString(noFrag.substring(queryIndex + 1)) else emptyMap()
        var main = if (queryIndex >= 0) noFrag.substring(0, queryIndex) else noFrag
        main = main.trimEnd('/')

        val atIndex = main.lastIndexOf('@')
        val userInfo = if (atIndex >= 0) urlDecode(main.substring(0, atIndex)) else ""
        val hostPort = if (atIndex >= 0) main.substring(atIndex + 1) else main

        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            host = hostPort.substring(1, if (end > 0) end else hostPort.length)
            port = if (end > 0 && hostPort.length > end + 2 && hostPort[end + 1] == ':')
                hostPort.substring(end + 2).toIntOrNull() ?: 443 else 443
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon > 0) {
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1).toIntOrNull() ?: 443
            } else {
                host = hostPort
                port = 443
            }
        }
        return UriParts(userInfo, host, port, query, remark)
    }

    private fun normalizeNetwork(raw: String?): String {
        val n = (raw ?: "").trim().lowercase()
        return when (n) {
            "", "tcp", "raw" -> "tcp"
            "h2", "http" -> "h2"
            "mkcp" -> "kcp"
            "splithttp" -> "xhttp"
            else -> n
        }
    }

    // ==================== VMess ====================

    private fun parseVmess(uri: String): ProfileItem? {
        val base64Config = uri.substring("vmess://".length).substringBefore('#')
        val jsonStr = decodeBase64(base64Config) ?: return null
        val json = JSONObject(jsonStr)

        val address = json.optString("add", "")
        if (address.isEmpty()) return null

        return ProfileItem(
            guid = UUID.randomUUID().toString(),
            remarks = json.optString("ps", "").ifBlank { "VMess Server" },
            configType = EConfigType.VMESS,
            address = address,
            port = json.optString("port", "443").toIntOrNull() ?: 443,
            id = json.optString("id", ""),
            alterId = json.optString("aid", "0").toIntOrNull() ?: 0,
            security = json.optString("scy", "").ifEmpty { "auto" },
            network = normalizeNetwork(json.optString("net", "tcp")),
            headerType = json.optString("type", ""),
            host = json.optString("host", ""),
            path = json.optString("path", "").ifEmpty { json.optString("serviceName", "") },
            tls = if (json.optString("tls", "").equals("tls", true)) "tls" else "",
            sni = json.optString("sni", ""),
            alpn = json.optString("alpn", ""),
            fingerprint = json.optString("fp", ""),
            allowInsecure = json.optString("allowInsecure", "") == "1" || json.optBoolean("allowInsecure", false)
        )
    }

    // ==================== VLESS ====================

    private fun parseVless(uri: String): ProfileItem? {
        val p = splitUri(uri.substring("vless://".length), "VLESS Server")
        if (p.host.isEmpty() || p.userInfo.isEmpty()) return null
        val q = p.query

        // Tanpa parameter security => tanpa TLS (sebelumnya salah dianggap "tls").
        val security = (q["security"] ?: "").lowercase().let { if (it == "none") "" else it }
        val network = normalizeNetwork(q["type"])

        return ProfileItem(
            guid = UUID.randomUUID().toString(),
            remarks = p.remark,
            configType = EConfigType.VLESS,
            address = p.host,
            port = p.port,
            id = p.userInfo,
            security = security,
            network = network,
            headerType = q["headerType"] ?: "",
            mode = q["mode"] ?: "",
            host = q["host"] ?: q["authority"] ?: "",
            path = q["path"] ?: q["serviceName"] ?: q["seed"] ?: "",
            tls = security,
            sni = q["sni"] ?: q["peer"] ?: "",
            alpn = q["alpn"] ?: "",
            fingerprint = q["fp"] ?: "",
            flow = q["flow"] ?: "",
            encryption = q["encryption"] ?: "none",
            publicKey = q["pbk"] ?: "",
            shortId = q["sid"] ?: "",
            spiderX = q["spx"] ?: "",
            allowInsecure = q["allowInsecure"] == "1" || q["allowInsecure"] == "true" || q["insecure"] == "1"
        )
    }

    // ==================== Trojan ====================

    private fun parseTrojan(uri: String): ProfileItem? {
        val p = splitUri(uri.substring("trojan://".length), "Trojan Server")
        if (p.host.isEmpty() || p.userInfo.isEmpty()) return null
        val q = p.query
        val security = (q["security"] ?: "tls").lowercase().ifEmpty { "tls" }

        return ProfileItem(
            guid = UUID.randomUUID().toString(),
            remarks = p.remark,
            configType = EConfigType.TROJAN,
            address = p.host,
            port = p.port,
            id = p.userInfo,
            security = security,
            network = normalizeNetwork(q["type"]),
            headerType = q["headerType"] ?: "",
            mode = q["mode"] ?: "",
            host = q["host"] ?: "",
            path = q["path"] ?: q["serviceName"] ?: "",
            tls = security,
            sni = q["sni"] ?: q["peer"] ?: "",
            alpn = q["alpn"] ?: "",
            fingerprint = q["fp"] ?: "",
            publicKey = q["pbk"] ?: "",
            shortId = q["sid"] ?: "",
            spiderX = q["spx"] ?: "",
            allowInsecure = q["allowInsecure"] == "1" || q["allowInsecure"] == "true" || q["insecure"] == "1"
        )
    }

    // ==================== Shadowsocks ====================

    private fun parseShadowsocks(uri: String): ProfileItem? {
        var body = uri.substring("ss://".length)
        val hashIndex = body.indexOf('#')
        val remark = if (hashIndex >= 0) urlDecode(body.substring(hashIndex + 1)).ifBlank { "SS Server" } else "SS Server"
        if (hashIndex >= 0) body = body.substring(0, hashIndex)
        // Buang plugin/query: tidak didukung, tapi jangan merusak parsing port.
        val queryIndex = body.indexOf('?')
        if (queryIndex >= 0) body = body.substring(0, queryIndex)
        body = body.trimEnd('/')

        val method: String
        val password: String
        val server: String
        val atIndex = body.lastIndexOf('@')
        if (atIndex > 0) {
            // SIP002: base64(method:password)@host:port   atau   method:password@host:port
            val userInfoRaw = body.substring(0, atIndex)
            server = body.substring(atIndex + 1)
            val decoded = if (userInfoRaw.contains(':')) urlDecode(userInfoRaw) else (decodeBase64(userInfoRaw) ?: userInfoRaw)
            val colon = decoded.indexOf(':')
            if (colon <= 0) return null
            method = decoded.substring(0, colon)
            password = decoded.substring(colon + 1)
        } else {
            // Legacy: base64(method:password@host:port)
            val decoded = decodeBase64(body) ?: return null
            val at = decoded.lastIndexOf('@')
            if (at <= 0) return null
            val ui = decoded.substring(0, at)
            server = decoded.substring(at + 1)
            val colon = ui.indexOf(':')
            if (colon <= 0) return null
            method = ui.substring(0, colon)
            password = ui.substring(colon + 1)
        }

        val hp = splitUri(server, remark)
        if (hp.host.isEmpty()) return null

        return ProfileItem(
            guid = UUID.randomUUID().toString(),
            remarks = remark,
            configType = EConfigType.SHADOWSOCKS,
            address = hp.host,
            port = hp.port,
            id = password,
            protocol = method,
            security = method
        )
    }

    // ==================== Hysteria2 ====================

    private fun parseHysteria2(uri: String): ProfileItem? {
        val body = uri.substringAfter("://")
        val p = splitUri(body, "Hysteria2 Server")
        if (p.host.isEmpty()) return null
        val q = p.query
        return ProfileItem(
            guid = UUID.randomUUID().toString(),
            remarks = p.remark,
            configType = EConfigType.HYSTERIA2,
            address = p.host,
            port = p.port,
            id = p.userInfo,
            security = "tls",
            tls = "tls",
            sni = q["sni"] ?: "",
            allowInsecure = q["insecure"] == "1" || q["insecure"] == "true"
        )
    }
}
