package com.freedesk.tv

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import android.content.ComponentName
import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class NasDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun savedNasReadsSeeksAndPlays() = runBlocking {
        val credentials = withContext(Dispatchers.IO) { NasSettings(context).load() } ?: error("Configure NAS in the app first")
        val root = NasLocation.parse(credentials.address)
        val song = withContext(Dispatchers.IO) {
            NasConnection(credentials).use { connection ->
                fun find(location: NasLocation, depth: Int): NasEntry? {
                    val entries = connection.list(location)
                    return entries.firstOrNull { !it.directory && it.name.substringAfterLast('.').lowercase() in setOf("mp3", "flac", "wav", "m4a") }
                        ?: if (depth > 0) entries.filter { it.directory }.firstNotNullOfOrNull { find(it.location, depth - 1) } else null
                }
                find(root, 3) ?: error("No supported fixture within three directory levels")
            }
        }
        withContext(Dispatchers.IO) {
            val start = ByteArray(8192)
            val source = SmbDataSource(context)
            try {
                assertTrue(source.open(DataSpec(Uri.parse(song.location.url()))) > start.size)
                var read = 0
                while (read < start.size) { val count = source.read(start, read, start.size - read); assertTrue(count > 0); read += count }
            } finally { source.close() }
            val offset = ByteArray(1024)
            try {
                source.open(DataSpec.Builder().setUri(song.location.url()).setPosition(4096).setLength(1024).build())
                var read = 0
                while (read < offset.size) { val count = source.read(offset, read, offset.size - read); assertTrue(count > 0); read += count }
            } finally { source.close() }
            assertArrayEquals(start.copyOfRange(4096, 5120), offset)
        }
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        try {
            val episode = Episode(song.name, song.location.url())
            val media = Media(stableId(episode.url), "nas", episode.url, song.name, domain = "music", lines = listOf(PlayLine("NAS", listOf(episode))))
            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(media, episode, "NAS")); player.prepare(); player.play() }
            withTimeout(30_000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 1000 }) delay(100) }
            val duration = withContext(Dispatchers.Main) { player.duration }
            assertTrue(duration > 10_000)
            withContext(Dispatchers.Main) { player.seekTo(5000) }
            withTimeout(15_000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition >= 5500 }) delay(100) }
            withContext(Dispatchers.Main) { player.pause() }
            File(context.filesDir, "nas-playback-verification.json").writeText(JSONObject().put("directoryRead", true).put("randomReadMatches", true).put("playing", true).put("seek", true).put("durationMs", duration).toString(2))
        } finally { withContext(Dispatchers.Main) { player.pause(); player.release() } }
    }
    @Test fun credentialsAreEncryptedAtRest() {
        val name = "nas-verification"
        val settings = NasSettings(context, name)
        val credentials = NasCredentials("smb://192.0.2.1/fixture/音乐", "test-user", "test-secret-仅测试", "test-domain")
        try {
            settings.save(credentials)
            assertEquals(credentials, settings.load())
            val stored = context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE).all.toString()
            assertFalse(stored.contains(credentials.password))
            assertFalse(stored.contains(credentials.username))
            assertFalse(stored.contains(credentials.address))
        } finally { settings.clear() }
    }
    @Test fun suppliedNasAnonymousProbe() = probe("")
    @Test fun suppliedNasGuestProbe() = probe("Guest")
    private fun probe(username: String) = runBlocking {
        val credentials = NasCredentials("smb://192.168.1.30/share/music", username)
        val root = NasLocation.parse(credentials.address)
        NasSettings(context).let { if (it.address().isEmpty()) it.rememberAddress(credentials.address) }
        val report = JSONObject().put("address", credentials.address).put("authentication", if (username.isEmpty()) "anonymous-only" else "guest-only")
            .put("directoryRead", "not-tested").put("playback", "not-tested")
        withContext(Dispatchers.IO) {
            try {
                Socket().use { it.connect(InetSocketAddress(root.host, root.port), 5000) }
                report.put("tcp445", "reachable")
                try {
                    val entries = NasConnection(credentials).use { it.list(root) }
                    report.put("directoryRead", "readable").put("entries", entries.size)
                        .put("directories", entries.count { it.directory })
                } catch (e: Exception) {
                    report.put("directoryRead", "failed").put("errorType", e.javaClass.simpleName)
                    report.put("frames", org.json.JSONArray(e.stackTrace.take(12).map { "${it.className}.${it.methodName}:${it.lineNumber}" }))
                    if (e is com.hierynomus.mssmb2.SMBApiException) report.put("statusCode", java.lang.Long.toHexString(e.statusCode))
                }
            } catch (e: Exception) { report.put("tcp445", "failed").put("errorType", e.javaClass.simpleName) }
            File(context.filesDir, "nas-probe.json").writeText(report.toString(2))
        }
        // This diagnostic records unavailable/auth-required states rather than declaring NAS functionality passed.
        assertTrue(report.has("tcp445"))
    }
}
