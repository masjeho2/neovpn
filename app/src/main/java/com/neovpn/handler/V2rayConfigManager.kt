package com.neovpn.handler

import android.content.Context
import com.neovpn.dto.EConfigType
import com.neovpn.dto.ProfileItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object V2rayConfigManager {

    private const val MAX_LOG_BYTES = 512 * 1024L

    private val PRIVATE_CIDRS = listOf(
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16",
        "127.0.0.0/8", "100.64.0.0/10", "fc00::/7", "fe80::/10"
    )

    /** Folder log xray (selalu non-null; fallback ke filesDir kalau storage eksternal tidak ada). */
    fun logDir(context: Context): File = context.getExternalFilesDir(null) ?: context.filesDir

    fun generateConfig(context: Context, profile: ProfileItem): String {
        val config = JSONObject()

        val errorLog = File(logDir(context), "xray_error.log")
        // Jaga ukuran log supaya tidak menumpuk di HP lama.
        try {
            if (errorLog.exists() && errorLog.length() > MAX_LOG_BYTES) errorLog.delete()
        } catch (_: Exception) {
        }

        config.put("log", JSONObject().apply {
            put("loglevel", SettingsManager.getCoreLogLevel())
            put("access", "none") // access log tidak dipakai & memakan I/O
            put("error", errorLog.absolutePath)
        })

        config.put("inbounds", getInbounds())
        config.put("outbounds", getOutbounds(profile))
        config.put("dns", getDns())
        config.put("routing", getRouting(profile))

        return config.toString()
    }

    private fun getInbounds(): JSONArray {
        val socksPort = SettingsManager.getSocksPort()

        return JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "socks-in")
                put("protocol", "socks")
                put("listen", "127.0.0.1")
                put("port", socksPort)
                put("settings", JSONObject().apply {
                    put("auth", "noauth")
                    put("udp", true)
                    put("ip", "127.0.0.1")
                })
                if (SettingsManager.isSniffingEnabled()) {
                    put("sniffing", JSONObject().apply {
                        put("enabled", true)
                        put("destOverride", JSONArray().apply {
                            put("http")
                            put("tls")
                        })
                    })
                }
            })
        }
    }

    private fun getOutbounds(profile: ProfileItem): JSONArray {
        return JSONArray().apply {
            put(convertProfileToOutbound(profile))
            put(JSONObject().apply {
                put("tag", "direct")
                put("protocol", "freedom")
            })
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
            })
        }
    }

    /**
     * DNS sederhana tanpa geosite.dat / geoip.dat: memuat file geo (puluhan MB)
     * membuat start lambat dan boros RAM di HP lama.
     */
    private fun getDns(): JSONObject {
        val remoteDns = SettingsManager.getRemoteDns().trim().ifEmpty { "8.8.8.8" }
        val fallbackDns = SettingsManager.getDomesticDns().trim().ifEmpty { "localhost" }

        return JSONObject().apply {
            put("servers", JSONArray().apply {
                put(remoteDns)
                if (fallbackDns != remoteDns) put(fallbackDns)
            })
        }
    }

    private fun isIpAddress(addr: String): Boolean =
        addr.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")) || addr.contains(':')

    private fun getRouting(profile: ProfileItem): JSONObject {
        return JSONObject().apply {
            put("domainStrategy", "AsIs")
            put("rules", JSONArray().apply {
                // Alamat server selalu direct (cegah loop).
                put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "direct")
                    if (isIpAddress(profile.address)) {
                        put("ip", JSONArray().apply { put(profile.address) })
                    } else {
                        put("domain", JSONArray().apply { put("full:" + profile.address) })
                    }
                })
                // Bypass jaringan lokal (CIDR eksplisit, tanpa geoip.dat).
                if (SettingsManager.isBypassLan()) {
                    put(JSONObject().apply {
                        put("type", "field")
                        put("outboundTag", "direct")
                        put("ip", JSONArray().apply { PRIVATE_CIDRS.forEach { put(it) } })
                    })
                }
            })
        }
    }

    private fun convertProfileToOutbound(profile: ProfileItem): JSONObject {
        return when (profile.configType) {
            EConfigType.VMESS -> toVmessOutbound(profile)
            EConfigType.VLESS -> toVlessOutbound(profile)
            EConfigType.TROJAN -> toTrojanOutbound(profile)
            EConfigType.SHADOWSOCKS -> toShadowsocksOutbound(profile)
            else -> throw UnsupportedOperationException(
                "Protokol ${profile.configType.desc} belum didukung. Pilih server VMess/VLESS/Trojan/Shadowsocks."
            )
        }
    }

    // ==================== Stream settings (dipakai bersama) ====================

    private fun buildStreamSettings(profile: ProfileItem, securityOverride: String? = null): JSONObject {
        val stream = JSONObject()
        val network = when (profile.network) {
            "", "tcp", "raw" -> "tcp"
            else -> profile.network
        }
        stream.put("network", network)

        when (network) {
            "ws" -> stream.put("wsSettings", JSONObject().apply {
                put("path", profile.path.ifEmpty { "/" })
                if (profile.host.isNotEmpty()) {
                    put("headers", JSONObject().apply { put("Host", profile.host) })
                }
            })
            "grpc" -> stream.put("grpcSettings", JSONObject().apply {
                put("serviceName", profile.path)
                put("multiMode", profile.mode == "multi")
                put("idle_timeout", 60)
                put("health_check_timeout", 20)
            })
            "h2" -> stream.put("httpSettings", JSONObject().apply {
                put("path", profile.path.ifEmpty { "/" })
                if (profile.host.isNotEmpty()) {
                    put("host", JSONArray().apply { profile.host.split(",").forEach { put(it.trim()) } })
                }
            })
            "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject().apply {
                put("path", profile.path.ifEmpty { "/" })
                if (profile.host.isNotEmpty()) put("host", profile.host)
            })
            "xhttp" -> stream.put("xhttpSettings", JSONObject().apply {
                put("path", profile.path.ifEmpty { "/" })
                if (profile.host.isNotEmpty()) put("host", profile.host)
                if (profile.mode in listOf("auto", "packet-up", "stream-up", "stream-one")) put("mode", profile.mode)
            })
            "kcp" -> stream.put("kcpSettings", JSONObject().apply {
                put("header", JSONObject().apply { put("type", profile.headerType.ifEmpty { "none" }) })
                if (profile.path.isNotEmpty()) put("seed", profile.path)
            })
            "tcp" -> if (profile.headerType == "http") {
                stream.put("tcpSettings", JSONObject().apply {
                    put("header", JSONObject().apply {
                        put("type", "http")
                        put("request", JSONObject().apply {
                            put("path", JSONArray().apply { put(profile.path.ifEmpty { "/" }) })
                            if (profile.host.isNotEmpty()) {
                                put("headers", JSONObject().apply {
                                    put("Host", JSONArray().apply { profile.host.split(",").forEach { put(it.trim()) } })
                                })
                            }
                        })
                    })
                })
            }
        }

        val security = (securityOverride ?: profile.tls).lowercase()
        when (security) {
            "tls" -> {
                stream.put("security", "tls")
                stream.put("tlsSettings", JSONObject().apply {
                    // SNI kosong: pakai Host (CDN/ws) agar handshake tidak memakai IP.
                    val serverName = profile.sni.ifEmpty { profile.host.split(",").firstOrNull()?.trim().orEmpty() }
                    if (serverName.isNotEmpty()) put("serverName", serverName)
                    if (profile.fingerprint.isNotEmpty()) put("fingerprint", profile.fingerprint)
                    if (profile.alpn.isNotEmpty()) {
                        val list = profile.alpn.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        if (list.isNotEmpty()) put("alpn", JSONArray().apply { list.forEach { put(it) } })
                    }
                    if (SettingsManager.isAllowInsecure() || profile.allowInsecure) put("allowInsecure", true)
                })
            }
            "reality" -> {
                stream.put("security", "reality")
                stream.put("realitySettings", JSONObject().apply {
                    put("serverName", profile.sni)
                    put("fingerprint", profile.fingerprint.ifEmpty { "chrome" })
                    put("publicKey", profile.publicKey)
                    put("shortId", profile.shortId)
                    put("spiderX", profile.spiderX)
                })
            }
        }
        return stream
    }

    // ==================== Outbounds ====================

    private fun toVmessOutbound(profile: ProfileItem): JSONObject {
        val tlsMode = if (profile.tls == "tls") "tls" else "none"
        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vmess")
            put("settings", JSONObject().apply {
                put("vnext", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("users", JSONArray().apply {
                            put(JSONObject().apply {
                                put("id", profile.id)
                                put("alterId", profile.alterId)
                                put("security", profile.security.ifEmpty { "auto" })
                            })
                        })
                    })
                })
            })
            put("streamSettings", buildStreamSettings(profile, tlsMode))
        }
    }

    private fun toVlessOutbound(profile: ProfileItem): JSONObject {
        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vless")
            put("settings", JSONObject().apply {
                put("vnext", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("users", JSONArray().apply {
                            put(JSONObject().apply {
                                put("id", profile.id)
                                put("encryption", profile.encryption.ifEmpty { "none" })
                                if (profile.flow.isNotEmpty()) put("flow", profile.flow)
                            })
                        })
                    })
                })
            })
            put("streamSettings", buildStreamSettings(profile))
        }
    }

    private fun toTrojanOutbound(profile: ProfileItem): JSONObject {
        // Trojan: default TLS kecuali diset eksplisit.
        val sec = if (profile.tls.isEmpty()) "tls" else profile.tls
        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "trojan")
            put("settings", JSONObject().apply {
                put("servers", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("password", profile.id)
                    })
                })
            })
            put("streamSettings", buildStreamSettings(profile, sec))
        }
    }

    private fun toShadowsocksOutbound(profile: ProfileItem): JSONObject {
        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "shadowsocks")
            put("settings", JSONObject().apply {
                put("servers", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", profile.address)
                        put("port", profile.port)
                        put("method", profile.protocol)
                        put("password", profile.id)
                    })
                })
            })
        }
    }

    fun getSocksPort(): Int = SettingsManager.getSocksPort()
    fun getHttpPort(): Int = SettingsManager.getHttpPort()
}
