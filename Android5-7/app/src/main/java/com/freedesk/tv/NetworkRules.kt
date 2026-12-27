package com.freedesk.tv

import android.content.Context
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class DohEndpoint(
    val name: String,
    val url: String,
    val ips: List<String> = emptyList(),
)

data class PlaybackRule(
    val name: String,
    val hosts: List<String>,
    val regex: List<String>,
    val script: List<String> = emptyList(),
)

data class NetworkRuleBundle(
    val hosts: Map<String, List<String>> = emptyMap(),
    val doh: List<DohEndpoint> = emptyList(),
    val rules: List<PlaybackRule> = emptyList(),
    val ads: Set<String> = emptySet(),
) {
    val isEmpty: Boolean
        get() = hosts.isEmpty() && doh.isEmpty() && rules.isEmpty() && ads.isEmpty()
}

internal object NetworkRuleParser {
    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun parse(root: JSONObject): NetworkRuleBundle {
        val hosts = linkedMapOf<String, MutableList<String>>()
        val rawHosts = root.optJSONArray("hosts")
        if (rawHosts != null) {
            for (i in 0 until minOf(rawHosts.length(), 1024)) {
                val entry = rawHosts.optString(i).trim()
                val eq = entry.indexOf('=')
                if (eq <= 0 || eq >= entry.length - 1) continue
                val key = entry.substring(0, eq).trim().lowercase()
                val target = entry.substring(eq + 1).trim()
                if (key.isEmpty() || target.isEmpty() || key.length > 255 || target.length > 255) continue
                if (key.any { it.isISOControl() } || target.any { it.isISOControl() }) continue
                hosts.getOrPut(key) { mutableListOf() }.let { list ->
                    if (target !in list && list.size < 8) list += target
                }
            }
        }

        val doh = mutableListOf<DohEndpoint>()
        val rawDoh = root.optJSONArray("doh")
        if (rawDoh != null) {
            for (i in 0 until minOf(rawDoh.length(), 32)) {
                val obj = rawDoh.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (!url.startsWith("https://", ignoreCase = true)) continue
                val name = obj.optString("name").trim().ifEmpty { runCatching { URI(url).host.orEmpty() }.getOrDefault("DoH") }
                val ips = mutableListOf<String>()
                obj.optJSONArray("ips")?.let { arr ->
                    for (j in 0 until minOf(arr.length(), 8)) {
                        val ip = arr.optString(j).trim()
                        if (isLiteralIp(ip) && ip !in ips) ips += ip
                    }
                }
                doh += DohEndpoint(name = name, url = url, ips = ips)
            }
        }

        val rules = mutableListOf<PlaybackRule>()
        val rawRules = root.optJSONArray("rules")
        if (rawRules != null) {
            for (i in 0 until minOf(rawRules.length(), 128)) {
                val obj = rawRules.optJSONObject(i) ?: continue
                val name = obj.optString("name").trim().ifEmpty { "rule-$i" }
                val ruleHosts = mutableListOf<String>()
                obj.optString("host").trim().takeIf { it.isNotEmpty() }?.let { ruleHosts += it }
                obj.optJSONArray("hosts")?.let { arr ->
                    for (j in 0 until minOf(arr.length(), 64)) {
                        val h = arr.optString(j).trim()
                        if (h.isNotEmpty() && h !in ruleHosts) ruleHosts += h
                    }
                }
                val regex = mutableListOf<String>()
                obj.optJSONArray("regex")?.let { arr ->
                    for (j in 0 until minOf(arr.length(), 64)) {
                        val r = arr.optString(j).trim()
                        if (r.isNotEmpty() && r.length <= 256 && r !in regex) regex += r
                    }
                }
                val script = mutableListOf<String>()
                obj.optJSONArray("script")?.let { arr ->
                    for (j in 0 until minOf(arr.length(), 16)) {
                        val s = arr.optString(j).trim()
                        if (s.isNotEmpty() && s.length <= 512) script += s
                    }
                }
                if (ruleHosts.isNotEmpty() && (regex.isNotEmpty() || script.isNotEmpty())) {
                    rules += PlaybackRule(name = name, hosts = ruleHosts, regex = regex, script = script)
                }
            }
        }

        val ads = linkedSetOf<String>()
        val rawAds = root.optJSONArray("ads")
        if (rawAds != null) {
            for (i in 0 until minOf(rawAds.length(), 2048)) {
                val host = rawAds.optString(i).trim().lowercase().removePrefix("*.")
                if (host.isNotEmpty() && host.length <= 255 && host.none { it.isWhitespace() || it.isISOControl() }) {
                    ads += host
                }
            }
        }

        return NetworkRuleBundle(hosts = hosts, doh = doh, rules = rules, ads = ads)
    }

    internal fun isLiteralIp(text: String): Boolean {
        val clean = text.trim().removePrefix("[").removeSuffix("]")
        if (clean.isBlank()) return false
        if (IPV4_REGEX.matches(clean)) {
            return clean.split('.').all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }
        }
        return clean.contains(':') && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }

    internal fun hostMatchesPattern(host: String, pattern: String): Boolean {
        val h = host.trim().lowercase().trimEnd('.')
        val p = pattern.trim().lowercase().trimEnd('.')
        if (h.isEmpty() || p.isEmpty()) return false
        if (p == "*" || h == p) return true
        if (p.startsWith("*.")) {
            val suffix = p.substring(2)
            return h == suffix || h.endsWith(".$suffix")
        }
        if ('*' in p) {
            val regex = Regex("^" + Regex.escape(p).replace("\\*", ".*") + "$", RegexOption.IGNORE_CASE)
            return regex.matches(h)
        }
        return h.endsWith(".$p") || h.contains(p)
    }
}

/**
 * 纯 Kotlin RFC 8484 Wire-Format DoH 解析器（零额外第三方依赖，API 21+ 兼容）。
 * 内置 Bootstrap IP 直接建连阿里 / 腾讯 DoH，彻底规避递归 DNS 解析死锁。
 */
internal object LightweightDohResolver {
    private val DNS_MESSAGE = "application/dns-message".toMediaType()
    private val DEFAULT_ENDPOINTS = listOf(
        DohEndpoint("AliDNS", "https://dns.alidns.com/dns-query", listOf("223.5.5.5", "223.6.6.6")),
        DohEndpoint("DNSPod", "https://doh.pub/dns-query", listOf("1.12.12.12", "120.53.53.53")),
    )
    private val STATIC_BOOTSTRAP: Map<String, List<String>> = mapOf(
        "dns.alidns.com" to listOf("223.5.5.5", "223.6.6.6"),
        "doh.pub" to listOf("1.12.12.12", "120.53.53.53"),
        "dns.pub" to listOf("1.12.12.12", "120.53.53.53"),
        "cloudflare-dns.com" to listOf("1.1.1.1", "1.0.0.1"),
        "dns.google" to listOf("8.8.8.8", "8.8.4.4"),
        "dns.quad9.net" to listOf("9.9.9.9", "149.112.112.112"),
    )

    @Volatile
    private var dynamicBootstrap: Map<String, List<String>> = emptyMap()

    private val bootstrapDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val key = hostname.lowercase()
            val literalIps = dynamicBootstrap[key].orEmpty().ifEmpty { STATIC_BOOTSTRAP[key].orEmpty() }
            if (literalIps.isNotEmpty()) {
                val parsed = literalIps.mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
                if (parsed.isNotEmpty()) return parsed
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    private const val ENDPOINT_COOLDOWN_MS = 300_000L

    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    private val raceExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "freedesk-doh-race").apply { isDaemon = true }
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
            .dns(bootstrapDns)
            .connectTimeout(1000, TimeUnit.MILLISECONDS)
            .readTimeout(1000, TimeUnit.MILLISECONDS)
            .callTimeout(1200, TimeUnit.MILLISECONDS)
            .build()
    }

    fun updateBootstrap(endpoints: List<DohEndpoint>) {
        val map = linkedMapOf<String, List<String>>()
        endpoints.forEach { ep ->
            val host = runCatching { URI(ep.url).host?.lowercase() }.getOrNull() ?: return@forEach
            if (ep.ips.isNotEmpty()) map[host] = ep.ips
        }
        dynamicBootstrap = map
    }

    fun resolve(hostname: String, configured: List<DohEndpoint>): List<InetAddress> {
        val cleanHost = hostname.trim().lowercase().trimEnd('.')
        if (cleanHost.isEmpty() || NetworkRuleParser.isLiteralIp(cleanHost) || cleanHost == "localhost") return emptyList()
        // 严禁对 DoH 自身主机名发起 DoH 查询，防止递归回环
        if (cleanHost in STATIC_BOOTSTRAP || cleanHost in dynamicBootstrap) return emptyList()

        val queryBytes = encodeDnsQueryA(cleanHost) ?: return emptyList()
        val now = System.currentTimeMillis()
        // 国内高速节点（阿里/DNSPod）始终排在订阅配置之前，避免被墙的国外 DoH 节点拖死解析链路
        val ordered = (DEFAULT_ENDPOINTS + configured).distinctBy { it.url }
        val active = ordered.filter { (cooldownUntil[it.url] ?: 0L) <= now }.ifEmpty { DEFAULT_ENDPOINTS }.take(2)
        if (active.size == 1) {
            return querySingle(active.first(), queryBytes, now)
        }

        // 双路并发竞速：谁先返回有效 IPv4 立刻采用，单次 DoH 兜底最坏耗时严格封顶 1.25s
        val winner = AtomicReference<List<InetAddress>>(emptyList())
        val done = CountDownLatch(active.size)
        val firstWin = CountDownLatch(1)
        val calls = java.util.Collections.newSetFromMap(ConcurrentHashMap<okhttp3.Call, Boolean>())
        for (ep in active) {
            raceExecutor.execute {
                try {
                    val res = querySingle(ep, queryBytes, now, calls)
                    if (res.isNotEmpty() && winner.compareAndSet(emptyList(), res)) {
                        firstWin.countDown()
                    }
                } finally {
                    done.countDown()
                    if (done.count == 0L) firstWin.countDown()
                }
            }
        }
        runCatching { firstWin.await(1300, TimeUnit.MILLISECONDS) }
        val result = winner.get()
        if (result.isNotEmpty()) {
            calls.forEach { runCatching { it.cancel() } }
        }
        return result
    }

    private fun querySingle(
        ep: DohEndpoint,
        queryBytes: ByteArray,
        now: Long,
        activeCalls: MutableSet<okhttp3.Call>? = null,
    ): List<InetAddress> {
        val req = Request.Builder()
            .url(ep.url)
            .header("Accept", "application/dns-message")
            .post(queryBytes.toRequestBody(DNS_MESSAGE))
            .build()
        val call = client.newCall(req)
        activeCalls?.add(call)
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    cooldownUntil[ep.url] = now + ENDPOINT_COOLDOWN_MS
                    return emptyList()
                }
                val body = resp.body?.bytes() ?: return emptyList()
                val addrs = decodeDnsResponseA(body)
                if (addrs.isNotEmpty()) cooldownUntil.remove(ep.url)
                addrs
            }
        } catch (_: Throwable) {
            if (!call.isCanceled()) {
                cooldownUntil[ep.url] = now + ENDPOINT_COOLDOWN_MS
            }
            emptyList()
        } finally {
            activeCalls?.remove(call)
        }
    }

    internal fun encodeDnsQueryA(hostname: String): ByteArray? {
        val labels = hostname.trimEnd('.').split('.')
        if (labels.isEmpty() || labels.any { it.isEmpty() || it.length > 63 }) return null
        val out = ByteArrayOutputStream(64)
        // Header: ID=0x0000, Flags=0x0100 (RD=1), QDCOUNT=1, AN/NS/AR=0
        out.write(0); out.write(0)
        out.write(0x01); out.write(0x00)
        out.write(0); out.write(1)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.size > 63) return null
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0) // root terminator
        out.write(0); out.write(1) // QTYPE = A (1)
        out.write(0); out.write(1) // QCLASS = IN (1)
        return out.toByteArray()
    }

    internal fun decodeDnsResponseA(packet: ByteArray): List<InetAddress> {
        if (packet.size < 12) return emptyList()
        val rcode = packet[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()
        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        val anCount = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
        if (anCount <= 0) return emptyList()

        var offset = 12
        repeat(qdCount) {
            offset = skipDnsName(packet, offset)
            if (offset < 0 || offset + 4 > packet.size) return emptyList()
            offset += 4
        }

        val addresses = mutableListOf<InetAddress>()
        repeat(anCount) {
            offset = skipDnsName(packet, offset)
            if (offset < 0 || offset + 10 > packet.size) return addresses
            val type = ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
            val rdLength = ((packet[offset + 8].toInt() and 0xFF) shl 8) or (packet[offset + 9].toInt() and 0xFF)
            offset += 10
            if (offset + rdLength > packet.size) return addresses
            if (type == 1 && rdLength == 4) {
                val ip = packet.copyOfRange(offset, offset + 4)
                // 过滤 0.0.0.0 污染黑洞
                if (!(ip[0].toInt() == 0 && ip[1].toInt() == 0 && ip[2].toInt() == 0 && ip[3].toInt() == 0)) {
                    runCatching { InetAddress.getByAddress(ip) }.getOrNull()?.let { addr ->
                        if (addr is Inet4Address) addresses += addr
                    }
                }
            }
            offset += rdLength
        }
        return addresses
    }

    private fun skipDnsName(packet: ByteArray, start: Int): Int {
        var idx = start
        var steps = 0
        while (idx < packet.size && steps++ < 128) {
            val len = packet[idx].toInt() and 0xFF
            if (len == 0) return idx + 1
            if ((len and 0xC0) == 0xC0) {
                return if (idx + 2 <= packet.size) idx + 2 else -1
            }
            idx += 1 + len
        }
        return -1
    }
}

/**
 * 主进程与 `:sources` 进程共享的原子网络规则存储（`filesDir/network-rules-v1.json`）。
 * 写入走临时文件原子替换，读取通过 `lastModified` 惰性热加载，毫秒级双进程同步。
 */
internal object NetworkRulesStore {
    private const val FILE_NAME = "network-rules-v1.json"

    @Volatile
    private var storageFile: File? = null

    @Volatile
    private var lastLoadedStamp: Long = -1L

    @Volatile
    private var lastCheckAtMs: Long = 0L

    @Volatile
    private var state: PersistedState = PersistedState()

    private val lock = Any()

    private data class PersistedState(
        val dohEnabled: Boolean = true,
        val byOrigin: Map<String, NetworkRuleBundle> = emptyMap(),
        val merged: NetworkRuleBundle = NetworkRuleBundle(),
    )

    fun init(context: Context) {
        storageFile = File(context.applicationContext.filesDir, FILE_NAME)
        reloadIfChanged()
    }

    /** 仅绑定文件路径（零磁盘 IO、零线程创建），由统一延迟低优预热或首次读取触发加载。 */
    fun bindOnly(context: Context) {
        storageFile = File(context.applicationContext.filesDir, FILE_NAME)
    }

    fun warmLoad() = reloadIfChanged()

    /** 冷启动专用：主线程仅绑定文件路径，在后台 IO 线程异步预热，避免阻塞首帧。 */
    fun initAsync(context: Context) {
        storageFile = File(context.applicationContext.filesDir, FILE_NAME)
        startupIoExecutor.execute { runCatching { reloadIfChanged() } }
    }

    private val startupIoExecutor: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "network-rules-init").apply { isDaemon = true }
        }
    }

    /** 供单元测试直接注入内存状态，不依赖 Android Context。 */
    internal fun setInMemoryForTest(bundle: NetworkRuleBundle, dohEnabled: Boolean = true) {
        storageFile = null
        state = PersistedState(dohEnabled = dohEnabled, byOrigin = mapOf("test" to bundle), merged = bundle)
        LightweightDohResolver.updateBootstrap(bundle.doh)
    }

    fun isDohEnabled(): Boolean {
        reloadIfChanged()
        return state.dohEnabled
    }

    fun setDohEnabled(enabled: Boolean) {
        synchronized(lock) {
            reloadIfChangedLocked()
            if (state.dohEnabled == enabled) return
            state = state.copy(dohEnabled = enabled)
            persistLocked()
            Ipv4FirstDns.clearCache()
        }
    }

    fun updateOrigin(origin: String, bundle: NetworkRuleBundle) {
        if (origin.isBlank()) return
        synchronized(lock) {
            reloadIfChangedLocked()
            val nextMap = state.byOrigin.toMutableMap()
            if (bundle.isEmpty) nextMap.remove(origin) else nextMap[origin] = bundle
            val merged = mergeAll(nextMap.values)
            state = state.copy(byOrigin = nextMap, merged = merged)
            LightweightDohResolver.updateBootstrap(merged.doh)
            persistLocked()
            Ipv4FirstDns.clearCache()
        }
    }

    fun removeOrigin(origin: String) {
        if (origin.isBlank()) return
        synchronized(lock) {
            reloadIfChangedLocked()
            if (origin !in state.byOrigin) return
            val nextMap = state.byOrigin.toMutableMap().apply { remove(origin) }
            val merged = mergeAll(nextMap.values)
            state = state.copy(byOrigin = nextMap, merged = merged)
            LightweightDohResolver.updateBootstrap(merged.doh)
            persistLocked()
            Ipv4FirstDns.clearCache()
        }
    }

    fun dohEndpoints(): List<DohEndpoint> {
        reloadIfChanged()
        return state.merged.doh
    }

    fun lookupHostMappings(hostname: String): List<String> {
        reloadIfChanged()
        val hosts = state.merged.hosts
        if (hosts.isEmpty()) return emptyList()
        val key = hostname.trim().lowercase().trimEnd('.')
        hosts[key]?.let { return it }
        // 通配符匹配（*.example.com）
        for ((pattern, targets) in hosts) {
            if (pattern.startsWith("*.")) {
                val suffix = pattern.substring(2)
                if (key == suffix || key.endsWith(".$suffix")) return targets
            }
        }
        return emptyList()
    }

    fun isAdHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        reloadIfChanged()
        val ads = state.merged.ads
        if (ads.isEmpty()) return false
        var current = host.trim().lowercase().trimEnd('.')
        while (current.isNotEmpty()) {
            if (current in ads) return true
            val dot = current.indexOf('.')
            if (dot < 0 || dot >= current.length - 1) break
            current = current.substring(dot + 1)
        }
        return false
    }

    fun rulesForHost(host: String?): List<PlaybackRule> {
        if (host.isNullOrBlank()) return emptyList()
        reloadIfChanged()
        val all = state.merged.rules
        if (all.isEmpty()) return emptyList()
        return all.filter { rule -> rule.hosts.any { NetworkRuleParser.hostMatchesPattern(host, it) } }
    }

    fun summary(): String {
        reloadIfChanged()
        val m = state.merged
        return "内置安全DoH(${if (state.dohEnabled) "开" else "关"}), 自定义DoH=${m.doh.size}, hosts=${m.hosts.size}, rules=${m.rules.size}, ads=${m.ads.size}"
    }

    private fun reloadIfChanged() {
        val file = storageFile ?: return
        val now = System.currentTimeMillis()
        if (lastLoadedStamp >= 0L && now - lastCheckAtMs < 3_000L) return
        lastCheckAtMs = now
        val stamp = if (file.exists()) file.lastModified() else 0L
        if (stamp == lastLoadedStamp) return
        synchronized(lock) {
            reloadIfChangedLocked()
        }
    }

    private fun reloadIfChangedLocked() {
        val file = storageFile ?: return
        val stamp = if (file.exists()) file.lastModified() else 0L
        if (stamp == lastLoadedStamp) return
        lastLoadedStamp = stamp
        if (!file.exists()) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val dohEnabled = root.optBoolean("dohEnabled", true)
            val originsObj = root.optJSONObject("origins") ?: JSONObject()
            val byOrigin = linkedMapOf<String, NetworkRuleBundle>()
            val keys = originsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val bundleObj = originsObj.optJSONObject(k) ?: continue
                byOrigin[k] = NetworkRuleParser.parse(bundleObj)
            }
            val merged = mergeAll(byOrigin.values)
            state = PersistedState(dohEnabled = dohEnabled, byOrigin = byOrigin, merged = merged)
            LightweightDohResolver.updateBootstrap(merged.doh)
        }
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val root = JSONObject().put("dohEnabled", state.dohEnabled)
            val originsObj = JSONObject()
            state.byOrigin.forEach { (origin, bundle) ->
                val obj = JSONObject()
                val hostsArr = JSONArray()
                bundle.hosts.forEach { (h, targets) -> targets.forEach { t -> hostsArr.put("$h=$t") } }
                obj.put("hosts", hostsArr)
                val dohArr = JSONArray()
                bundle.doh.forEach { ep ->
                    dohArr.put(JSONObject().put("name", ep.name).put("url", ep.url).put("ips", JSONArray(ep.ips)))
                }
                obj.put("doh", dohArr)
                val rulesArr = JSONArray()
                bundle.rules.forEach { r ->
                    rulesArr.put(JSONObject().put("name", r.name).put("hosts", JSONArray(r.hosts)).put("regex", JSONArray(r.regex)).put("script", JSONArray(r.script)))
                }
                obj.put("rules", rulesArr)
                obj.put("ads", JSONArray(bundle.ads.toList()))
                originsObj.put(origin, obj)
            }
            root.put("origins", originsObj)
            val tmp = File(file.parentFile, "$FILE_NAME.tmp.${android.os.Process.myPid()}")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
            lastLoadedStamp = file.lastModified()
        }
    }

    private fun mergeAll(bundles: Collection<NetworkRuleBundle>): NetworkRuleBundle {
        val hosts = linkedMapOf<String, MutableList<String>>()
        val doh = mutableListOf<DohEndpoint>()
        val rules = mutableListOf<PlaybackRule>()
        val ads = linkedSetOf<String>()
        bundles.forEach { b ->
            b.hosts.forEach { (k, v) ->
                val list = hosts.getOrPut(k) { mutableListOf() }
                v.forEach { target -> if (target !in list && list.size < 8) list += target }
            }
            b.doh.forEach { ep -> if (doh.none { it.url == ep.url }) doh += ep }
            rules += b.rules
            ads += b.ads
        }
        return NetworkRuleBundle(hosts = hosts, doh = doh, rules = rules, ads = ads)
    }
}
