package com.freedesk.tv

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LemonMiguRootCauseDeviceTest {
    @Test fun currentPlaylistChannelManifestStatus() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("lemonMiguRootCause") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val playlistUrl = args.getString("playlistUrl").orEmpty()
        assumeTrue(playlistUrl.isNotBlank())
        val result = JSONObject()
            .put("checkedAt", System.currentTimeMillis())
            .put("appVersion", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
            .put("playlistUrl", playlistUrl)
            .put("thirdPartyCodeExecuted", false)

        try {
            val response = CatalogRepository(context).fetchResponse(playlistUrl, limit = 16 * 1024 * 1024)
            val channels = CatalogParser.live(response.text, "lemon-migu-root-cause", response.url)
            check(channels.isNotEmpty()) { "M3U returned no parseable channels" }
            val episode = channels.first().lines.first().episodes.first()
            val uri = Uri.parse(episode.url)
            val timestamp = uri.getQueryParameter("timestamp")?.let { raw ->
                runCatching {
                    SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT).apply {
                        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
                    }.parse(raw)?.time
                }.getOrNull()
            }
            result.put("playlistStatus", 200)
                .put("playlistCharacters", response.text.length)
                .put("parsedChannelCount", channels.size)
                .put("explicitUaOrRefererDirectives", response.text.lineSequence().count {
                    it.contains("http-user-agent", true) || it.contains("http-referer", true)
                })
                .put("sampleChannelHost", uri.host)
                .put("sampleChannelUrlSha256", java.security.MessageDigest.getInstance("SHA-256")
                    .digest(episode.url.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) })
                .put("sampleChannelPathSuffix", uri.path.orEmpty().substringAfterLast('/').take(40))
                .put("signatureAgeMinutes", timestamp?.let { (System.currentTimeMillis() - it) / 60_000 } ?: JSONObject.NULL)
                .put("signatureValuesRecorded", false)

            val attempts = org.json.JSONArray()
            val factories = listOf(
                "Freedesk-OkHttp" to HostHttp.playbackFactory(episode.url, emptyMap()),
                "ExoPlayer-UA-OkHttp" to HostHttp.playbackFactory(episode.url, mapOf("User-Agent" to "ExoPlayer")),
                "lemonTV-DefaultHttp" to DefaultHttpDataSource.Factory().setUserAgent("ExoPlayer")
                    .setConnectTimeoutMs(15000).setReadTimeoutMs(15000).setAllowCrossProtocolRedirects(true)
            )
            for ((transport, factory) in factories) {
            val dataSource = factory.createDataSource()
            var responseCode: Int? = null
            var bytesRead = 0
            var m3uBody = false
            var failureType = ""
            try {
                withContext(Dispatchers.IO) {
                    dataSource.open(DataSpec.Builder().setUri(Uri.parse(episode.url)).build())
                    responseCode = 200
                    val bytes = ByteArray(512)
                    val count = dataSource.read(bytes, 0, bytes.size).coerceAtLeast(0)
                    bytesRead = count
                    m3uBody = bytes.copyOf(count).toString(Charsets.UTF_8).contains("#EXTM3U")
                }
            } catch (failure: Throwable) {
                val httpFailure = generateSequence(failure) { it.cause }
                    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                responseCode = httpFailure?.responseCode
                failureType = if (httpFailure != null) "InvalidResponseCodeException" else failure.javaClass.simpleName
            } finally {
                withContext(Dispatchers.IO) { runCatching { dataSource.close() } }
            }
            attempts.put(JSONObject().put("transport", transport).put("channelManifestStatus", responseCode ?: JSONObject.NULL)
                .put("channelManifestBytesRead", bytesRead)
                .put("manifestStartsAsM3u", m3uBody)
                .put("failureType", failureType)
                .put("queryOrSignedUrlRecorded", false))
            }
            result.put("attempts", attempts)
            val header = response.text.lineSequence().firstOrNull { it.trimStart().startsWith("#EXTM3U") }.orEmpty()
            val declared = Regex("(?:url-tvg|x-tvg-url)=\"([^\"]+)\"").find(header)?.groupValues?.get(1).orEmpty()
            val epgUrls = epgUrlCandidates(declared, response.url)
            result.put("declaredEpgMirrorCount", epgUrls.size)
            try {
                val guide = CatalogRepository(context).fetchEpg(epgUrls.joinToString(",")).guide
                result.put("epgStatus", "loaded")
                    .put("epgChannelsWithProgrammes", guide.programmes.size)
                    .put("sampleChannelProgrammes", guide.schedule(channels.first()).size)
            } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
            catch (_: Exception) { result.put("epgStatus", "all-mirrors-failed-or-timed-out") }
        } catch (failure: Throwable) {
            result.put("status", "diagnostic-failed")
                .put("failureType", failure.javaClass.simpleName)
                .put("message", failure.message?.take(160) ?: "")
            File(context.filesDir, "lemon-migu-rootcause-current.json").writeText(result.toString(2))
            throw failure
        }
        result.put("status", "observed")
        File(context.filesDir, "lemon-migu-rootcause-current.json").writeText(result.toString(2))
    }
}
