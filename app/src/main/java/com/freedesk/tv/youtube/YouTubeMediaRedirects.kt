package com.freedesk.tv.youtube

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

internal fun youtubeMediaRedirect(from: HttpUrl, location: String): HttpUrl? {
    val target = from.resolve(location) ?: return null
    if (target.scheme != "https" || target.port != 443 || target.username.isNotBlank() || target.password.isNotBlank()) return null
    fun stream(url: HttpUrl): Boolean = tvMediaUrl(url.toString()) != null &&
        ((url.host.endsWith(".googlevideo.com") || url.host == "googlevideo.com") && (url.encodedPath == "/videoplayback" || url.encodedPath.startsWith("/videoplayback/")) ||
            url.encodedPath.startsWith("/api/manifest/"))
    val allowed = if (stream(from)) stream(target)
    else if (from.host == "www.youtube.com" && from.encodedPath == "/api/timedtext") target.host == from.host && target.encodedPath == from.encodedPath
    else tvChannelAvatar(from.toString()).isNotBlank() && tvChannelAvatar(target.toString()).isNotBlank()
    return target.takeIf { allowed }
}

/** Preserve range requests, never carry private headers to a redirected media host. */
internal class YouTubeMediaRedirects : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        var response = chain.proceed(request)
        var count = 0
        while (response.code in listOf(301, 302, 303, 307, 308) && request.method in listOf("GET", "HEAD")) {
            val target = response.header("Location")?.let { youtubeMediaRedirect(request.url, it) }
            if (target == null || ++count > 5) { response.close(); throw IOException("YouTube 媒体重定向目标无效或次数过多") }
            response.close()
            request = request.newBuilder().url(target).removeHeader("Authorization").removeHeader("Cookie").build()
            response = chain.proceed(request)
        }
        return response
    }
}
