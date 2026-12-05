package com.github.catvod

/** CatVod proxy ABI supporting loopback media leases and LAN-only plugin config pages. */
object Proxy {
    @Volatile private var port = 0
    @Volatile private var lanHost = ""
    @JvmStatic fun set(value: Int) { require(value in 0..65535); port = value }
    @JvmStatic fun setLanHost(value: String) { lanHost = value.trim() }
    @JvmStatic fun getLanHost(): String = lanHost
    @JvmStatic fun getPort(): Int = port
    @JvmStatic fun getUrl(): String = getUrl(true)
    @JvmStatic fun getUrl(local: Boolean): String {
        check(port > 0) { "Source proxy is not active" }
        val host = if (local || lanHost.isBlank()) "127.0.0.1" else lanHost
        return "http://$host:$port/proxy"
    }
}
