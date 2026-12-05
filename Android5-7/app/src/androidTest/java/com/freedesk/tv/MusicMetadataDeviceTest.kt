package com.freedesk.tv

import android.media.MediaMetadataRetriever
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer

class MusicMetadataDeviceTest {
    @Test fun stalledRemoteMetadataHasNetworkDeadlineAndKeepsFileNameFallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val socket = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            try { server.accept().also { socket.set(it) }.use { client ->
                client.soTimeout = 15000
                val input = client.getInputStream()
                while (input.read() >= 0) { }
                cancelled.countDown()
            } } catch (_: Exception) { }
        }
        val registry = MusicLocations(context); val location = registry.add("webdav", "自有标签超时")
        try {
            registry.settings(location.id).save(NasCredentials("http://127.0.0.1:${server.localPort}/dav/"))
            val profile = registry.get(location.id)
            val start = android.os.SystemClock.elapsedRealtime()
            val media = MusicMetadataReader.read(context, profile, "stalled.mp3", profile.resolve("stalled.mp3"), "stalled.mp3")
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            assertTrue("Metadata probe must have a bounded network deadline: $elapsed", elapsed < 12000)
            assertTrue(cancelled.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("stalled", media.title); assertEquals(0L, media.durationMs)
            java.io.File(context.filesDir, "music-metadata-deadline-verification.json").writeText(org.json.JSONObject().put("status", "passed")
                .put("ownedStalledHeaderOnly", true).put("elapsedMs", elapsed).put("networkRequestCancelled", true).put("fileNameFallbackRetained", true).toString(2))
        } finally { registry.delete(location.id); socket.get()?.close(); server.close(); worker.join(1000) }
    }

    @Test fun sevenToEightMigrationPreservesIndexedTracksAndAddsMetadataColumns() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "music-metadata-migration.db"
        context.deleteDatabase(name)
        LibraryStore(context, name).use { old ->
            old.writableDatabase.execSQL("INSERT INTO music_tracks(id,location_id,path,title,payload,available,generation) VALUES('kept','location','song.wav','旧索引','{}',1,'old')")
            old.prepareLegacySchema(7)
        }
        val store = LibraryStore(context, name)
        try {
            assertEquals(13, store.readableDatabase.version)
            val columns = store.readableDatabase.rawQuery("PRAGMA table_info(music_tracks)", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(1)) } }
            assertTrue(columns.containsAll(setOf("artist", "album", "album_artist", "duration", "disc", "track", "year", "format")))
            store.readableDatabase.rawQuery("SELECT id,title,artist,duration FROM music_tracks", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals("kept", c.getString(0)); assertEquals("旧索引", c.getString(1)); assertEquals("", c.getString(2)); assertEquals(0, c.getLong(3))
            }
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun ownedTaggedWebDavFileUsesPlatformMetadataThroughAuthenticatedRanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = taggedMp3()
        val direct = java.io.File(context.cacheDir, "owned-tagged.mp3").apply { writeBytes(bytes) }
        val platform = MediaMetadataRetriever()
        try {
            platform.setDataSource(direct.path)
            assertEquals("Owned Title", platform.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE))
            assertEquals("Owned Artist", platform.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST))
            assertEquals("Owned Album", platform.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM))
        } finally { platform.release(); direct.delete() }

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val first = reader.readLine(); val headers = mutableMapOf<String, String>()
                while (true) { val line = reader.readLine() ?: break; if (line.isBlank()) break; headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim() }
                val start = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                val body = bytes.copyOfRange(start.coerceAtMost(bytes.size), bytes.size)
                val code = if (start > 0) 206 else 200
                val range = if (start > 0) "Content-Range: bytes $start-${bytes.size - 1}/${bytes.size}\r\n" else ""
                socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Length: ${body.size}\r\nContent-Type: audio/mpeg\r\n${range}Connection: close\r\n\r\n".toByteArray()); write(body); flush() }
                check(first.startsWith("GET "))
            } } catch (_: Exception) { }
        }
        val registry = MusicLocations(context)
        val location = registry.add("webdav", "元数据范围样本")
        try {
            val root = "http://127.0.0.1:${server.localPort}/dav/"
            registry.settings(location.id).save(NasCredentials(root))
            val current = registry.get(location.id)
            val media = MusicMetadataReader.read(context, current, "tagged.mp3", current.resolve("tagged.mp3"), "tagged.mp3")
            assertEquals("Owned Title", media.title); assertEquals("Owned Artist", media.artist); assertEquals("Owned Album", media.album)
            assertTrue(media.durationMs > 0); assertEquals("MP3", media.format)
            java.io.File(context.filesDir, "music-metadata-verification.json").writeText(org.json.JSONObject().put("status", "passed")
                .put("platformTags", true).put("authenticatedRangeDataSource", true).put("title", media.title).put("artist", media.artist)
                .put("album", media.album).put("durationMs", media.durationMs).put("format", media.format).toString(2))
        } finally { registry.delete(location.id); server.close(); worker.join(1000) }
    }

    private fun taggedMp3(): ByteArray {
        fun frame(id: String, value: String): ByteArray {
            val payload = byteArrayOf(0) + value.toByteArray(Charsets.ISO_8859_1)
            return id.toByteArray() + ByteBuffer.allocate(4).putInt(payload.size).array() + byteArrayOf(0, 0) + payload
        }
        val tags = frame("TIT2", "Owned Title") + frame("TPE1", "Owned Artist") + frame("TALB", "Owned Album") +
            frame("TPE2", "Owned Album Artist") + frame("TRCK", "7/12") + frame("TPOS", "2/2") + frame("TYER", "2024")
        val size = byteArrayOf((tags.size shr 21 and 0x7f).toByte(), (tags.size shr 14 and 0x7f).toByte(),
            (tags.size shr 7 and 0x7f).toByte(), (tags.size and 0x7f).toByte())
        val audio = ByteArrayOutputStream().apply {
            repeat(120) {
                val mp3 = ByteArray(417)
                mp3[0] = 0xff.toByte(); mp3[1] = 0xfb.toByte(); mp3[2] = 0x90.toByte(); mp3[3] = 0x64
                write(mp3)
            }
        }.toByteArray()
        return "ID3".toByteArray() + byteArrayOf(3, 0, 0) + size + tags + audio
    }
}
