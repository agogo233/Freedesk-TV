package com.freedesk.tv

import android.os.SystemClock
import okhttp3.Dns
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * 兼容实验模块专用的 IPv4 优先 DNS：与主包 [com.freedesk.tv.HostHttp] 中的实现保持同名接口，
 * 供拷贝自 app 的 Spider 代码引用；不依赖主包的网络规则/DoH 代码。
 */
internal object Ipv4FirstDns : Dns {
    private const val POSITIVE_TTL_MS = 300_000L
    private const val NEGATIVE_TTL_MS = 3_000L
    private data class CacheEntry(val addresses: List<InetAddress>, val expiresAt: Long, val failure: Throwable? = null)
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() {
        cache.clear()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.trim().lowercase().trimEnd('.')
        if (key.isEmpty()) return Dns.SYSTEM.lookup(hostname)
        val now = SystemClock.elapsedRealtime()
        cache[key]?.let { cached ->
            if (now < cached.expiresAt) {
                cached.failure?.let { throw it }
                return cached.addresses
            }
        }
        return try {
            val ordered = orderIpv4First(Dns.SYSTEM.lookup(hostname))
            if (cache.size > 256) cache.clear()
            cache[key] = CacheEntry(ordered, now + POSITIVE_TTL_MS)
            ordered
        } catch (error: Throwable) {
            if (cache.size > 256) cache.clear()
            cache[key] = CacheEntry(emptyList(), now + NEGATIVE_TTL_MS, error)
            throw error
        }
    }

    private fun orderIpv4First(all: List<InetAddress>): List<InetAddress> {
        if (all.size <= 1) return all
        val v4 = all.filterIsInstance<Inet4Address>()
        return if (v4.isEmpty() || v4.size == all.size) all else v4 + all.filterNot { it is Inet4Address }
    }
}
