package com.freedesk.tv

import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class DlnaCastTarget(
    val uri: String,
    val title: String,
)

internal data class DlnaTransportSnapshot(
    val state: String = "STOPPED", // PLAYING / PAUSED_PLAYBACK / STOPPED / TRANSITIONING
    val currentUri: String = "",
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val volumePercent: Int = 50,
    val muted: Boolean = false,
)

/**
 * 轻量纯 Kotlin DLNA / UPnP MediaRenderer 投屏接收端（模块 3b，零第三方依赖）：
 * - SSDP UDP 多播发现（239.255.255.250:1900）+ 标准 HTTP/SOAP AVTransport & RenderingControl；
 * - 默认关闭，仅在用户开启「DLNA 投屏接收」时按需启动；关闭即刻释放全部 Socket 与线程，0 后台残留。
 */
internal class DlnaReceiver(
    private val deviceName: String = "Freedesk-TV",
    private val udn: String = "uuid:${UUID.nameUUIDFromBytes("freedesk-tv-dlna-dmr-v1".toByteArray())}",
) {
    private val running = AtomicBoolean(false)
    @Volatile private var httpServer: ServerSocket? = null
    @Volatile private var ssdpSocket: MulticastSocket? = null
    @Volatile private var lanIp: String = ""
    @Volatile private var httpPort: Int = 0
    @Volatile private var lastCastUri: String = ""

    @Volatile var onPlayUri: ((uri: String, title: String) -> Unit)? = null
    @Volatile var onControl: ((action: String, arg: Long) -> Unit)? = null
    @Volatile var stateProvider: (() -> DlnaTransportSnapshot)? = null

    val isRunning: Boolean get() = running.get()
    val endpointSummary: String
        get() = if (isRunning && lanIp.isNotBlank() && httpPort > 0) "$deviceName · $lanIp:$httpPort" else "未开启"

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        val ip = PairingServer().lanAddress()
        if (ip.isBlank()) {
            Log.w(TAG, "DLNA start skipped: no LAN IPv4 available")
            return false
        }
        val server = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
        }.getOrNull() ?: return false
        httpServer = server
        httpPort = server.localPort
        lanIp = ip
        running.set(true)

        Thread({ serveHttpLoop(server) }, "freedesk-dlna-http").apply { isDaemon = true; start() }
        Thread({ serveSsdpLoop() }, "freedesk-dlna-ssdp").apply { isDaemon = true; start() }
        Log.i(TAG, "DLNA DMR started name=$deviceName addr=$lanIp:$httpPort udn=$udn")
        return true
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { ssdpSocket?.close() }
        ssdpSocket = null
        runCatching { httpServer?.close() }
        httpServer = null
        httpPort = 0
        Log.i(TAG, "DLNA DMR stopped")
    }

    private fun serveSsdpLoop() {
        val group = runCatching { InetAddress.getByName(SSDP_ADDR) }.getOrNull() ?: return
        val sock = runCatching {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(SSDP_PORT))
                timeToLive = 4
                runCatching { joinGroup(group) }
            }
        }.getOrNull() ?: return
        ssdpSocket = sock
        runCatching { sendSsdpAlive(sock, group) }

        val buf = ByteArray(4096)
        while (running.get() && !sock.isClosed) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                if (!msg.startsWith("M-SEARCH", ignoreCase = true)) continue
                val st = extractHeader(msg, "ST") ?: continue
                if (!matchesSsdpSearchTarget(st)) continue
                val replySt = if (st.equals("ssdp:all", true)) MEDIA_RENDERER_TYPE else st
                val resp = buildSsdpSearchResponse(
                    location = "http://$lanIp:$httpPort/description.xml",
                    st = replySt,
                    usn = if (replySt == udn) udn else "$udn::$replySt",
                ).toByteArray(StandardCharsets.UTF_8)
                sock.send(DatagramPacket(resp, resp.size, packet.address, packet.port))
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun sendSsdpAlive(sock: MulticastSocket, group: InetAddress) {
        val location = "http://$lanIp:$httpPort/description.xml"
        val targets = listOf("upnp:rootdevice", udn, MEDIA_RENDERER_TYPE, AV_TRANSPORT_TYPE, RENDERING_CONTROL_TYPE)
        for (nt in targets) {
            val usn = if (nt == udn) udn else "$udn::$nt"
            val notify = (
                "NOTIFY * HTTP/1.1\r\n" +
                    "HOST: $SSDP_ADDR:$SSDP_PORT\r\n" +
                    "CACHE-CONTROL: max-age=1800\r\n" +
                    "LOCATION: $location\r\n" +
                    "NT: $nt\r\n" +
                    "NTS: ssdp:alive\r\n" +
                    "SERVER: Android/11 UPnP/1.0 Freedesk-TV/1.0\r\n" +
                    "USN: $usn\r\n\r\n"
                ).toByteArray(StandardCharsets.UTF_8)
            sock.send(DatagramPacket(notify, notify.size, group, SSDP_PORT))
        }
    }

    private fun serveHttpLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val conn = runCatching { server.accept() }.getOrNull() ?: break
            Thread({
                conn.use { socket ->
                    runCatching { handleHttp(socket) }
                }
            }, "freedesk-dlna-req").apply { isDaemon = true; start() }
        }
    }

    private fun handleHttp(socket: Socket) {
        socket.soTimeout = 8_000
        val input = socket.getInputStream()
        val headerBuf = ByteArrayOutputStream()
        var prev = 0
        var crlfCount = 0
        while (headerBuf.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return
            headerBuf.write(b)
            if (b == '\n'.code && prev == '\r'.code) {
                crlfCount++
                if (crlfCount == 2) break
            } else if (b != '\r'.code) {
                crlfCount = 0
            }
            prev = b
        }
        val headText = headerBuf.toString("UTF-8")
        val lines = headText.split("\r\n")
        val reqLine = lines.firstOrNull()?.split(' ') ?: return
        if (reqLine.size < 2) return
        val method = reqLine[0].uppercase()
        val path = reqLine[1].substringBefore('?')
        val headers = linkedMapOf<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 256 * 1024) ?: 0
        val bodyBytes = ByteArray(contentLen)
        var read = 0
        while (read < contentLen) {
            val n = input.read(bodyBytes, read, contentLen - read)
            if (n <= 0) break
            read += n
        }
        val body = String(bodyBytes, 0, read, StandardCharsets.UTF_8)

        when {
            method == "GET" && path == "/description.xml" ->
                writeHttp(socket, 200, "text/xml; charset=\"utf-8\"", deviceDescriptionXml())
            method == "GET" && path == "/avtransport.xml" ->
                writeHttp(socket, 200, "text/xml; charset=\"utf-8\"", AV_TRANSPORT_SCPD)
            method == "GET" && path == "/renderingcontrol.xml" ->
                writeHttp(socket, 200, "text/xml; charset=\"utf-8\"", RENDERING_CONTROL_SCPD)
            method == "POST" && path == "/upnp/control/avtransport" -> {
                val action = headers["soapaction"].orEmpty().trim('"').substringAfterLast('#')
                val respXml = handleAvTransportSoap(action, body)
                writeHttp(socket, 200, "text/xml; charset=\"utf-8\"", respXml)
            }
            method == "POST" && path == "/upnp/control/renderingcontrol" -> {
                val action = headers["soapaction"].orEmpty().trim('"').substringAfterLast('#')
                val respXml = handleRenderingControlSoap(action, body)
                writeHttp(socket, 200, "text/xml; charset=\"utf-8\"", respXml)
            }
            else -> writeHttp(socket, 404, "text/plain; charset=utf-8", "Not Found")
        }
    }

    private fun handleAvTransportSoap(action: String, body: String): String {
        val snap = runCatching { stateProvider?.invoke() }.getOrNull() ?: DlnaTransportSnapshot()
        return when (action) {
            "SetAVTransportURI" -> {
                val parsed = parseDlnaSetUriSoap(body)
                if (parsed != null) {
                    lastCastUri = parsed.uri
                    Log.i(TAG, "DLNA SetAVTransportURI title=${parsed.title.take(40)}")
                    runCatching { onPlayUri?.invoke(parsed.uri, parsed.title) }
                }
                soapEnvelope(AV_TRANSPORT_TYPE, "SetAVTransportURIResponse", "")
            }
            "Play" -> {
                runCatching { onControl?.invoke("PLAY", 0L) }
                soapEnvelope(AV_TRANSPORT_TYPE, "PlayResponse", "")
            }
            "Pause" -> {
                runCatching { onControl?.invoke("PAUSE", 0L) }
                soapEnvelope(AV_TRANSPORT_TYPE, "PauseResponse", "")
            }
            "Stop" -> {
                runCatching { onControl?.invoke("STOP", 0L) }
                soapEnvelope(AV_TRANSPORT_TYPE, "StopResponse", "")
            }
            "Seek" -> {
                val target = extractXmlTag(body, "Target").orEmpty()
                val ms = parseDlnaTimeToMs(target)
                if (ms >= 0L) runCatching { onControl?.invoke("SEEK", ms) }
                soapEnvelope(AV_TRANSPORT_TYPE, "SeekResponse", "")
            }
            "GetTransportInfo" -> soapEnvelope(
                AV_TRANSPORT_TYPE,
                "GetTransportInfoResponse",
                "<CurrentTransportState>${snap.state}</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>",
            )
            "GetPositionInfo" -> {
                val dur = formatDlnaTime(snap.durationMs)
                val rel = formatDlnaTime(snap.positionMs)
                val uri = escapeXml(snap.currentUri.ifBlank { lastCastUri })
                soapEnvelope(
                    AV_TRANSPORT_TYPE,
                    "GetPositionInfoResponse",
                    "<Track>1</Track><TrackDuration>$dur</TrackDuration><TrackMetaData></TrackMetaData><TrackURI>$uri</TrackURI><RelTime>$rel</RelTime><AbsTime>$rel</AbsTime><RelCount>2147483647</RelCount><AbsCount>2147483647</AbsCount>",
                )
            }
            "GetMediaInfo" -> {
                val dur = formatDlnaTime(snap.durationMs)
                val uri = escapeXml(snap.currentUri.ifBlank { lastCastUri })
                soapEnvelope(
                    AV_TRANSPORT_TYPE,
                    "GetMediaInfoResponse",
                    "<NrTracks>1</NrTracks><MediaDuration>$dur</MediaDuration><CurrentURI>$uri</CurrentURI><CurrentURIMetaData></CurrentURIMetaData><NextURI></NextURI><NextURIMetaData></NextURIMetaData><PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium><WriteStatus>NOT_IMPLEMENTED</WriteStatus>",
                )
            }
            else -> soapEnvelope(AV_TRANSPORT_TYPE, "${action.ifBlank { "Action" }}Response", "")
        }
    }

    private fun handleRenderingControlSoap(action: String, body: String): String {
        val snap = runCatching { stateProvider?.invoke() }.getOrNull() ?: DlnaTransportSnapshot()
        return when (action) {
            "GetVolume" -> soapEnvelope(RENDERING_CONTROL_TYPE, "GetVolumeResponse", "<CurrentVolume>${snap.volumePercent}</CurrentVolume>")
            "SetVolume" -> {
                val vol = extractXmlTag(body, "DesiredVolume")?.toIntOrNull()?.coerceIn(0, 100)
                if (vol != null) runCatching { onControl?.invoke("VOLUME", vol.toLong()) }
                soapEnvelope(RENDERING_CONTROL_TYPE, "SetVolumeResponse", "")
            }
            "GetMute" -> soapEnvelope(RENDERING_CONTROL_TYPE, "GetMuteResponse", "<CurrentMute>${if (snap.muted) 1 else 0}</CurrentMute>")
            "SetMute" -> {
                val mute = extractXmlTag(body, "DesiredMute").orEmpty().lowercase() in setOf("1", "true")
                runCatching { onControl?.invoke("MUTE", if (mute) 1L else 0L) }
                soapEnvelope(RENDERING_CONTROL_TYPE, "SetMuteResponse", "")
            }
            else -> soapEnvelope(RENDERING_CONTROL_TYPE, "${action.ifBlank { "Action" }}Response", "")
        }
    }

    private fun writeHttp(socket: Socket, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val statusText = if (code == 200) "OK" else "Not Found"
        val head = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "EXT:\r\n" +
            "Server: Android/11 UPnP/1.0 Freedesk-TV/1.0\r\n" +
            "Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray(StandardCharsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    private fun deviceDescriptionXml(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <specVersion><major>1</major><minor>0</minor></specVersion>
          <device>
            <deviceType>$MEDIA_RENDERER_TYPE</deviceType>
            <friendlyName>${escapeXml(deviceName)}</friendlyName>
            <manufacturer>Freedesk</manufacturer>
            <modelName>Freedesk-TV</modelName>
            <UDN>$udn</UDN>
            <serviceList>
              <service>
                <serviceType>$AV_TRANSPORT_TYPE</serviceType>
                <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                <SCPDURL>/avtransport.xml</SCPDURL>
                <controlURL>/upnp/control/avtransport</controlURL>
                <eventSubURL>/upnp/event/avtransport</eventSubURL>
              </service>
              <service>
                <serviceType>$RENDERING_CONTROL_TYPE</serviceType>
                <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
                <SCPDURL>/renderingcontrol.xml</SCPDURL>
                <controlURL>/upnp/control/renderingcontrol</controlURL>
                <eventSubURL>/upnp/event/renderingcontrol</eventSubURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    companion object {
        private const val TAG = "FreedeskDlna"
        private const val SSDP_ADDR = "239.255.255.250"
        private const val SSDP_PORT = 1900
        internal const val MEDIA_RENDERER_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1"
        internal const val AV_TRANSPORT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"
        internal const val RENDERING_CONTROL_TYPE = "urn:schemas-upnp-org:service:RenderingControl:1"

        private val AV_TRANSPORT_SCPD = """
            <?xml version="1.0" encoding="utf-8"?>
            <scpd xmlns="urn:schemas-upnp-org:service-1-0">
              <specVersion><major>1</major><minor>0</minor></specVersion>
              <actionList>
                <action><name>SetAVTransportURI</name></action>
                <action><name>Play</name></action>
                <action><name>Pause</name></action>
                <action><name>Stop</name></action>
                <action><name>Seek</name></action>
                <action><name>GetTransportInfo</name></action>
                <action><name>GetPositionInfo</name></action>
                <action><name>GetMediaInfo</name></action>
              </actionList>
            </scpd>
        """.trimIndent()

        private val RENDERING_CONTROL_SCPD = """
            <?xml version="1.0" encoding="utf-8"?>
            <scpd xmlns="urn:schemas-upnp-org:service-1-0">
              <specVersion><major>1</major><minor>0</minor></specVersion>
              <actionList>
                <action><name>GetVolume</name></action>
                <action><name>SetVolume</name></action>
                <action><name>GetMute</name></action>
                <action><name>SetMute</name></action>
              </actionList>
            </scpd>
        """.trimIndent()

        internal fun matchesSsdpSearchTarget(st: String): Boolean {
            val clean = st.trim()
            return clean.equals("ssdp:all", true) ||
                clean.equals("upnp:rootdevice", true) ||
                clean.equals(MEDIA_RENDERER_TYPE, true) ||
                clean.equals(AV_TRANSPORT_TYPE, true) ||
                clean.equals(RENDERING_CONTROL_TYPE, true)
        }

        internal fun buildSsdpSearchResponse(location: String, st: String, usn: String): String =
            "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=1800\r\n" +
                "EXT:\r\n" +
                "LOCATION: $location\r\n" +
                "SERVER: Android/11 UPnP/1.0 Freedesk-TV/1.0\r\n" +
                "ST: $st\r\n" +
                "USN: $usn\r\n\r\n"

        internal fun parseDlnaSetUriSoap(xml: String): DlnaCastTarget? {
            val rawUri = extractXmlTag(xml, "CurrentURI")?.let(::unescapeXml)?.trim().orEmpty()
            if (rawUri.isBlank() || !(rawUri.startsWith("http://", true) || rawUri.startsWith("https://", true) || rawUri.startsWith("rtmp://", true) || rawUri.startsWith("rtsp://", true))) {
                return null
            }
            val meta = extractXmlTag(xml, "CurrentURIMetaData")?.let(::unescapeXml).orEmpty()
            val title = extractXmlTag(meta, "dc:title")?.let(::unescapeXml)?.trim().orEmpty()
                .ifBlank { extractXmlTag(meta, "title")?.let(::unescapeXml)?.trim().orEmpty() }
                .ifBlank { "DLNA 投屏视频" }
            return DlnaCastTarget(uri = rawUri, title = title.take(80))
        }

        internal fun parseDlnaTimeToMs(raw: String): Long {
            val parts = raw.trim().substringBefore('.').split(':')
            if (parts.size != 3) return -1L
            val h = parts[0].toLongOrNull() ?: return -1L
            val m = parts[1].toLongOrNull() ?: return -1L
            val s = parts[2].toLongOrNull() ?: return -1L
            if (h < 0 || m !in 0..59 || s !in 0..59) return -1L
            return ((h * 3600L) + (m * 60L) + s) * 1000L
        }

        internal fun formatDlnaTime(ms: Long): String {
            val totalSec = (ms.coerceAtLeast(0L) / 1000L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return String.format("%02d:%02d:%02d", h, m, s)
        }

        private fun extractHeader(msg: String, name: String): String? =
            msg.lineSequence().firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()

        private fun extractXmlTag(xml: String, tag: String): String? {
            val pattern = Regex("<(?:[A-Za-z0-9_-]+:)?${Regex.escape(tag)}(?:\\s[^>]*)?>([\\s\\S]*?)</(?:[A-Za-z0-9_-]+:)?${Regex.escape(tag)}>", RegexOption.IGNORE_CASE)
            return pattern.find(xml)?.groupValues?.getOrNull(1)
        }

        private fun soapEnvelope(serviceType: String, responseTag: String, inner: String): String =
            """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$responseTag xmlns:u="$serviceType">$inner</u:$responseTag></s:Body></s:Envelope>"""

        private fun unescapeXml(s: String): String = s
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")

        private fun escapeXml(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
