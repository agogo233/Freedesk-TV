package com.freedesk.tv

import android.content.Context
import android.net.Uri
import android.util.Xml
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object WebDav {
    val client = OkHttpClient.Builder().dns(Ipv4FirstDns).followRedirects(false).followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    fun settings(context: Context) = MusicLocations(context).settings("webdav", "webdav")
    fun location(text: String): URI {
        val uri = URI(text.trim())
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.rawQuery == null && uri.fragment == null &&
            (uri.port == -1 || uri.port in 1..65535)) { "请输入不含凭证或查询参数的 HTTP／HTTPS WebDAV 地址" }
        require(uri.path.orEmpty().startsWith('/') && uri.path.split('/').none { it in setOf(".", "..") || '\\' in it || '\u0000' in it } &&
            !Regex("%2f|%5c", RegexOption.IGNORE_CASE).containsMatchIn(uri.rawPath)) { "WebDAV 路径无效" }
        return uri
    }
    fun contains(root: URI, target: URI): Boolean {
        fun port(uri: URI) = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
        return root.scheme == target.scheme && root.host.equals(target.host, true) && port(root) == port(target) &&
            (target.path.trimEnd('/') == root.path.trimEnd('/') || target.path.startsWith(root.path.trimEnd('/') + "/"))
    }
    fun mediaUrl(uri: URI) = "webdav+" + uri.toASCIIString()
    fun httpUrl(text: String) = location(text.removePrefix("webdav+"))
    fun request(credentials: NasCredentials, uri: URI): Request.Builder {
        require(contains(location(credentials.address), uri)) { "WebDAV 文件超出授权目录" }
        return Request.Builder().url(uri.toASCIIString()).apply {
            if (credentials.username.isNotEmpty()) header("Authorization", Credentials.basic(credentials.username, credentials.password, Charsets.UTF_8))
        }
    }
    fun status(code: Int) = when (code) {
        401 -> "WebDAV 账号或密码验证失败"
        403 -> "WebDAV 当前账号没有读取权限"
        in 300..399 -> "WebDAV 地址发生重定向，请直接配置最终地址"
        else -> "WebDAV 请求失败（HTTP $code）"
    }
    fun revision(length: String, modified: String, etag: String): String = when {
        etag.isNotBlank() -> stableId("etag", etag)
        modified.isNotBlank() -> stableId("modified", modified, length)
        else -> ""
    }
    suspend fun list(credentials: NasCredentials, current: URI, includeAssets: Boolean = false): List<WebDavEntry> = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request(credentials, current).header("Depth", "1").header("Content-Type", "application/xml; charset=utf-8")
            .method("PROPFIND", "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:displayname/><d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:getetag/></d:prop></d:propfind>".toRequestBody()).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(IOException("WebDAV 网络读取失败，请检查连接")) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val rows = response.use {
                        require(it.code == 207) { status(it.code) }
                        val body = it.body ?: error("WebDAV 返回空响应")
                        require(body.contentLength() <= 4 * 1024 * 1024) { "WebDAV 目录响应过大" }
                        val bytes = body.byteStream().use { input -> input.readBytesBounded(4 * 1024 * 1024) }
                        parse(bytes, location(credentials.address), current, includeAssets)
                    }
                    if (continuation.isActive) continuation.resume(rows)
                } catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
            }
        })
    }
    fun parse(bytes: ByteArray, root: URI, current: URI, includeAssets: Boolean = false): List<WebDavEntry> {
        require(!Regex("<!ENTITY|<!DOCTYPE", RegexOption.IGNORE_CASE).containsMatchIn(bytes.toString(Charsets.UTF_8))) { "WebDAV 不允许自定义 XML 实体" }
        val parser = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false); setInput(bytes.inputStream(), null) }
        val rows = linkedMapOf<String, WebDavEntry>()
        var href = ""; var name = ""; var directory = false; var count = 0; var valid = false
        var propName = ""; var propDirectory = false; var propStatus = ""; var inProp = false
        var revision = ""; var propLength = ""; var propModified = ""; var propEtag = ""
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            require(parser.depth <= 32) { "WebDAV XML 层级过深" }
            if (parser.eventType == XmlPullParser.START_TAG && parser.depth == 1)
                require(parser.namespace == "DAV:" && parser.name == "multistatus") { "WebDAV 响应不是目录清单" }
            if (parser.eventType == XmlPullParser.START_TAG && parser.namespace == "DAV:") when (parser.name) {
                "multistatus" -> require(parser.depth == 1) { "WebDAV 响应结构无效" }
                "response" -> { require(++count <= 5001) { "WebDAV 当前目录超过 5000 项" }; href = ""; name = ""; directory = false; valid = false; revision = "" }
                "href" -> href = parser.nextText().trim()
                "propstat" -> { propName = ""; propDirectory = false; propStatus = ""; propLength = ""; propModified = ""; propEtag = ""; inProp = true }
                "displayname" -> if (inProp) propName = parser.nextText()
                "collection" -> if (inProp) propDirectory = true
                "status" -> if (inProp) propStatus = parser.nextText()
                "getcontentlength" -> if (inProp) propLength = parser.nextText().take(1000)
                "getlastmodified" -> if (inProp) propModified = parser.nextText().take(1000)
                "getetag" -> if (inProp) propEtag = parser.nextText().take(1000)
            }
            if (parser.eventType == XmlPullParser.END_TAG && parser.namespace == "DAV:") when (parser.name) {
                "propstat" -> { if (Regex("HTTP/\\S+ 2[0-9]{2}(?: .*|$)").matches(propStatus.trim())) { if (propName.isNotBlank()) name = propName; directory = directory || propDirectory; valid = true; WebDav.revision(propLength, propModified, propEtag).takeIf(String::isNotBlank)?.let { revision = it } }; inProp = false }
                "response" -> {
                    val uri = runCatching { location(current.resolve(href).toASCIIString()) }.getOrNull()
                    if (valid && href.isNotBlank() && uri != null && contains(root, uri) && uri.path.trimEnd('/') != current.path.trimEnd('/')) {
                        val suffix = uri.path.removePrefix(current.path.trimEnd('/') + "/").trimEnd('/')
                        if (uri.path.startsWith(current.path.trimEnd('/') + "/") && suffix.isNotEmpty() && '/' !in suffix) {
                            val entry = WebDavEntry(if (directory) location(uri.toASCIIString().trimEnd('/') + "/") else uri, name.ifBlank { suffix }.take(1000), directory, revision)
                            if (directory || isMusicFile(uri.path) || isCueFile(uri.path) || includeAssets && isMusicAssetFile(uri.path)) rows[uri.toASCIIString()] = entry
                        }
                    }
                }
            }
            parser.next()
        }
        require(count > 0) { "WebDAV 没有返回可确认的目录结果" }
        return rows.values.sortedWith(compareBy<WebDavEntry> { !it.directory }.thenBy { it.name.lowercase() })
    }
}
internal data class WebDavEntry(val uri: URI, val name: String, val directory: Boolean, val revision: String = "") {
    fun media(): Media {
        val url = WebDav.mediaUrl(uri)
        return Media(stableId("webdav", url), "webdav", url, name.substringBeforeLast('.'), domain = "music",
            lines = listOf(PlayLine("WebDAV", listOf(Episode(name, url)))), fileRevision = revision)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class WebDavDataSource(private val context: Context, private val locationId: String = "webdav", private val relativePath: String? = null,
                               private val callTimeoutSeconds: Long = 0) : BaseDataSource(true), java.io.Closeable {
    internal var fileRevision = ""; private set
    @Volatile private var call: Call? = null
    private var response: Response? = null
    private var stream: InputStream? = null
    private var current: Uri? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            val (saved, rebound) = MusicLocations(context).playback(locationId, "webdav", relativePath)
            val credentials = saved ?: error("WebDAV 凭证缺失，请重新连接")
            val request = WebDav.request(credentials, WebDav.httpUrl(rebound ?: dataSpec.uri.toString()))
            val end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) "" else Math.addExact(dataSpec.position, dataSpec.length - 1).toString()
            if (dataSpec.position > 0 || end.isNotEmpty()) request.header("Range", "bytes=${dataSpec.position}-$end")
            request.header("Accept-Encoding", "identity")
            val active = WebDav.client.newBuilder().callTimeout(callTimeoutSeconds, TimeUnit.SECONDS).build().newCall(request.build()).also { call = it }
            val result = active.execute().also { response = it }
            if (result.code !in setOf(200, 206)) throw WebDavHttpException(result.code)
            if (dataSpec.position > 0) require(result.code == 206) { "WebDAV 服务器不支持 Range，无法跳转；请从头播放" }
            if (result.code == 206) {
                val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)").matchEntire(result.header("Content-Range").orEmpty()) ?: error("WebDAV Range 响应无效")
                require(range.groupValues[1].toLong() == dataSpec.position && range.groupValues[2].toLong() >= dataSpec.position) { "WebDAV 返回了错误的跳转位置" }
            }
            val body = result.body ?: error("WebDAV 文件响应为空")
            fileRevision = WebDav.revision(if (result.code == 206) result.header("Content-Range").orEmpty().substringAfterLast('/') else body.contentLength().toString(), result.header("Last-Modified").orEmpty(), result.header("ETag").orEmpty())
            remaining = body.contentLength().let { if (dataSpec.length == C.LENGTH_UNSET.toLong()) it else if (it < 0) dataSpec.length else minOf(it, dataSpec.length) }
            stream = body.byteStream(); current = dataSpec.uri; opened = true; transferStarted(dataSpec)
            return remaining
        } catch (failure: Exception) { close(); if (failure is WebDavHttpException) throw failure; throw IOException(failure.message?.takeIf { it.startsWith("WebDAV") } ?: "WebDAV 文件读取失败", failure) }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val n = stream!!.read(buffer, offset, if (remaining < 0) length else minOf(length.toLong(), remaining).toInt())
        if (n < 0) { if (remaining > 0) throw IOException("WebDAV 文件提前结束"); return C.RESULT_END_OF_INPUT }
        if (remaining > 0) remaining -= n
        bytesTransferred(n); return n
    }
    override fun getUri(): Uri? = current
    override fun close() {
        call?.cancel(); call = null
        runCatching { stream?.close() }; stream = null
        response?.close(); response = null; current = null
        if (opened) { opened = false; transferEnded() }
    }
}

internal class WebDavHttpException(val code: Int) : IOException(WebDav.status(code))
