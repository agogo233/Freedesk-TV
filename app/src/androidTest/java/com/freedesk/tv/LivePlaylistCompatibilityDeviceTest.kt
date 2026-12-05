package com.freedesk.tv

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LivePlaylistCompatibilityDeviceTest {
    @Test fun declaredMirrorsFailOverToGzippedXmltvWithoutChangingChannelUrls() = runBlocking<Unit> {
        val xml = """<tv><channel id="cctv1"><display-name>CCTV1</display-name></channel><programme channel="cctv1" start="20261024100000 +0800" stop="20261024110000 +0800"><title>本地节目</title></programme></tv>""".toByteArray()
        val compressed = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(xml) } }.toByteArray()
        var base = ""
        OwnedMediaHttpServer { request -> OwnedMediaHttpServer.Reply(when (request.path) {
            "/list.m3u" -> "#EXTM3U x-tvg-url=\"$base/bad.xml,$base/good.xml.gz\"\n#EXTINF:-1 tvg-id=\"cctv1\",CCTV1\n$base/video.m3u8?token=fake%2Btoken&empty=".toByteArray()
            "/bad.xml" -> "<html>not xmltv</html>".toByteArray()
            "/good.xml.gz" -> compressed
            else -> error("Unexpected test request")
        }) }.use { server ->
            base = server.url
            val repo = CatalogRepository()
            val page = repo.page(Source("local-test", "本地假数据", "$base/list.m3u", -1))
            assertEquals(listOf("$base/bad.xml", "$base/good.xml.gz"), epgUrlCandidates(page.epgUrl))
            assertEquals("$base/video.m3u8?token=fake%2Btoken&empty=", page.media.single().lines.single().episodes.single().url)
            assertEquals("no-cache", server.requests.first().headers["cache-control"])
            val guide = repo.fetchEpg(page.epgUrl).guide
            assertEquals("本地节目", guide.schedule(page.media.single()).single().title)
            assertEquals(listOf("/list.m3u", "/bad.xml", "/good.xml.gz"), server.requests.map { it.path })
        }
    }

    @Test fun httpFailureStatusSurvivesMediaSessionExceptionSerialization() {
        val cause = HttpDataSource.InvalidResponseCodeException(660, null, null, emptyMap(),
            DataSpec.Builder().setUri("https://owned.example/live.m3u8?token=fake").build(), byteArrayOf())
        val error = PlaybackException("Source error", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertTrue(playbackFailureMessage(error).contains("HTTP 660"))
        val remote = PlaybackException.fromBundle(error.toBundle())
        assertTrue(playbackFailureMessage(remote).contains("HTTP 660"))
        assertFalse(playbackFailureMessage(remote).contains("token"))
    }
}
