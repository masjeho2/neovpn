package com.neovpn.dto

data class ProfileItem(
    var guid: String = "",
    var remarks: String = "",
    var configType: EConfigType = EConfigType.VMESS,
    var subid: String = "",
    var address: String = "",
    var port: Int = 443,
    var id: String = "",
    var alterId: Int = 0,
    var security: String = "auto",
    var network: String = "tcp",
    var headerType: String = "",
    var host: String = "",
    var mode: String = "",
    var path: String = "",
    var tls: String = "",
    var sni: String = "",
    var alpn: String = "",
    var allowInsecure: Boolean = false,
    var fingerprint: String = "",
    var flow: String = "",
    var encryption: String = "",
    var protocol: String = "",
    var protocolSettings: String = "",
    // Reality
    var publicKey: String = "",
    var shortId: String = "",
    var spiderX: String = "",
    // Subscription
    var subRemarks: String = "",
    var subUrl: String = "",
    // Stats
    var lastLatency: Int = 0,
    var lastSpeed: Long = 0,
    // Selected state
    var isSelected: Boolean = false
) {
    fun toUri(): String {
        return when (configType) {
            EConfigType.VMESS -> toVmessUri()
            EConfigType.VLESS -> toVlessUri()
            EConfigType.TROJAN -> toTrojanUri()
            EConfigType.SHADOWSOCKS -> toShadowsocksUri()
            else -> ""
        }
    }

    private fun toVmessUri(): String {
        val config = org.json.JSONObject().apply {
            put("v", "2")
            put("ps", remarks)
            put("add", address)
            put("port", port.toString())
            put("id", id)
            put("aid", alterId.toString())
            put("scy", security)
            put("net", network)
            put("type", headerType)
            put("host", host)
            put("path", path)
            put("tls", tls)
            put("sni", sni)
            put("alpn", alpn)
            put("fp", fingerprint)
        }
        return "vmess://" + android.util.Base64.encodeToString(
            config.toString().toByteArray(),
            android.util.Base64.NO_WRAP
        )
    }

    private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private fun hostPort(): String =
        if (address.contains(':') && !address.startsWith("[")) "[$address]:$port" else "$address:$port"

    private fun toVlessUri(): String {
        val params = mutableListOf<String>()
        params.add("encryption=" + enc(encryption.ifEmpty { "none" }))
        val sec = tls.ifEmpty { "none" }
        params.add("security=$sec")
        if (sni.isNotEmpty()) params.add("sni=" + enc(sni))
        if (fingerprint.isNotEmpty()) params.add("fp=" + enc(fingerprint))
        if (alpn.isNotEmpty()) params.add("alpn=" + enc(alpn))
        if (flow.isNotEmpty()) params.add("flow=" + enc(flow))
        if (publicKey.isNotEmpty()) params.add("pbk=" + enc(publicKey))
        if (shortId.isNotEmpty()) params.add("sid=" + enc(shortId))
        if (spiderX.isNotEmpty()) params.add("spx=" + enc(spiderX))
        params.add("type=$network")
        if (headerType.isNotEmpty()) params.add("headerType=" + enc(headerType))
        if (host.isNotEmpty()) params.add("host=" + enc(host))
        if (path.isNotEmpty()) params.add(if (network == "grpc") "serviceName=" + enc(path) else "path=" + enc(path))
        if (network == "grpc" && mode.isNotEmpty()) params.add("mode=" + enc(mode))
        if (allowInsecure) params.add("allowInsecure=1")
        return "vless://$id@${hostPort()}?" + params.joinToString("&") + "#" + enc(remarks)
    }

    private fun toTrojanUri(): String {
        val params = mutableListOf<String>()
        if (sni.isNotEmpty()) params.add("sni=" + enc(sni))
        if (alpn.isNotEmpty()) params.add("alpn=" + enc(alpn))
        if (fingerprint.isNotEmpty()) params.add("fp=" + enc(fingerprint))
        params.add("type=$network")
        if (host.isNotEmpty()) params.add("host=" + enc(host))
        if (path.isNotEmpty()) params.add(if (network == "grpc") "serviceName=" + enc(path) else "path=" + enc(path))
        if (allowInsecure) params.add("allowInsecure=1")
        return "trojan://" + enc(id) + "@${hostPort()}?" + params.joinToString("&") + "#" + enc(remarks)
    }

    private fun toShadowsocksUri(): String {
        val userInfo = android.util.Base64.encodeToString(
            "$protocol:$id".toByteArray(),
            android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING or android.util.Base64.URL_SAFE
        )
        return "ss://$userInfo@${hostPort()}#" + enc(remarks)
    }
}
