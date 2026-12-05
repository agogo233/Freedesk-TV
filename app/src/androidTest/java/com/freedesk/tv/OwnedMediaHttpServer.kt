package com.freedesk.tv

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Owned HTTP/1.1 fixture with persistent connections and a measurable per-connection setup cost. */
internal class OwnedMediaHttpServer(private val setupMs: Long = 0, port: Int = 0, private val reply: (Request) -> Reply) : Closeable {
    data class Request(val method: String, val path: String, val headers: Map<String,String>, val body: String)
    data class Reply(val bytes: ByteArray, val code: Int = 200, val headers: Map<String,String> = emptyMap())
    private val server = ServerSocket(port, 20, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val connections = AtomicInteger()
    val requests = CopyOnWriteArrayList<Request>()
    val url = "http://127.0.0.1:${server.localPort}"
    private val worker = thread(isDaemon=true) {
        while (!server.isClosed) try {
            val socket = server.accept(); sockets += socket; connections.incrementAndGet()
            thread(isDaemon=true) {
                try { socket.use {
                    socket.soTimeout = 15_000
                    val input = socket.getInputStream().buffered()
                    fun readLine(): String? {
                        val bytes = java.io.ByteArrayOutputStream()
                        while (true) {
                            val value = input.read()
                            if (value < 0) { if (bytes.size() == 0) return null; error("Truncated header") }
                            if (value == 10) return bytes.toString("US-ASCII").removeSuffix("\r")
                            check(bytes.size() < 16 * 1024); bytes.write(value)
                        }
                    }
                    Thread.sleep(setupMs)
                    while (!socket.isClosed) {
                        val line = readLine() ?: break; if (line.isBlank()) break
                        val words = line.split(' ')
                        val headers = generateSequence { readLine()?.takeIf(String::isNotEmpty) }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        val length = headers["content-length"]?.toInt() ?: 0; check(length in 0..(2 * 1024 * 1024))
                        val body = ByteArray(length); var offset=0
                        while (offset < body.size) { val n=input.read(body,offset,body.size-offset); if(n<0) error("Truncated owned request"); offset+=n }
                        val request=Request(words[0],words[1],headers,body.toString(Charsets.UTF_8)); requests += request
                        val response=reply(request); var bytes=response.bytes; var code=response.code
                        val responseHeaders=response.headers.toMutableMap()
                        if(code==200 && headers["range"]?.startsWith("bytes=")==true) {
                            val range=headers.getValue("range").removePrefix("bytes="); val start=range.substringBefore('-').toInt()
                            if(start>=bytes.size) { code=416; responseHeaders["Content-Range"]="bytes */${bytes.size}"; bytes=byteArrayOf() }
                            else { val end=range.substringAfter('-').toIntOrNull()?.coerceAtMost(bytes.lastIndex) ?: bytes.lastIndex
                                responseHeaders["Content-Range"]="bytes $start-$end/${bytes.size}"; bytes=bytes.copyOfRange(start,end+1); code=206 }
                        }
                        val output=socket.getOutputStream()
                        output.write(("HTTP/1.1 $code Owned\r\nContent-Length: ${bytes.size}\r\nConnection: keep-alive\r\n"+
                            responseHeaders.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }+"\r\n").toByteArray())
                        if(request.method!="HEAD") output.write(bytes); output.flush()
                    }
                } } catch (_: Exception) { } finally { sockets.remove(socket) }
            }
        } catch (_: Exception) { }
    }
    override fun close() { server.close(); sockets.forEach { runCatching { it.close() } }; worker.join(1000) }
}
