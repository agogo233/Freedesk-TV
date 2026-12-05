package com.freedesk.tv

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec

internal object MusicMetadataReader {
    fun read(context: Context, location: MusicLocation, path: String, url: String, fileName: String, fileRevision: String = ""): Media {
        val fallback = location.media(url, fileName, fileRevision)
        if (location.kind == "saf") {
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(context, Uri.parse(url))
                enrich(fallback, retriever).copy(fileRevision = fileRevision)
            } catch (_: Exception) { fallback }
            finally { runCatching { retriever.release() } }
        }
        if (android.os.Build.VERSION.SDK_INT < 23) return fallback
        val source = when (location.kind) {
            "smb" -> SmbDataSource(context, location.id, path)
            "webdav" -> WebDavDataSource(context, location.id, path, callTimeoutSeconds = 8)
            else -> return fallback
        }
        val data = RemoteMusicDataSource(source, url)
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(data)
            val revision = when (source) { is SmbDataSource -> source.fileRevision; is WebDavDataSource -> source.fileRevision; else -> "" }
            enrich(fallback, retriever).copy(fileRevision = fileRevision.ifBlank { revision })
        } catch (_: Exception) { fallback }
        finally { runCatching { retriever.release() }; data.close() }
    }

    fun enrich(fallback: Media, retriever: MediaMetadataRetriever): Media {
        val title = text(retriever, MediaMetadataRetriever.METADATA_KEY_TITLE) ?: fallback.title
        val artist = text(retriever, MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
        val album = text(retriever, MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
        return fallback.copy(title = title, summary = artist, remark = album, artist = artist, album = album,
            albumArtist = text(retriever, MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST).orEmpty(),
            durationMs = number(retriever, MediaMetadataRetriever.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0,
            discNumber = part(retriever, MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER),
            trackNumber = part(retriever, MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
            year = number(retriever, MediaMetadataRetriever.METADATA_KEY_YEAR)?.toInt()?.takeIf { it in 1..9999 } ?: 0,
            format = format(text(retriever, MediaMetadataRetriever.METADATA_KEY_MIMETYPE)))
    }

    private fun text(retriever: MediaMetadataRetriever, key: Int) = retriever.extractMetadata(key)?.trim()
        ?.takeIf { it.isNotEmpty() && it.length <= 500 && it.none(Char::isISOControl) }
    private fun number(retriever: MediaMetadataRetriever, key: Int) = text(retriever, key)?.toLongOrNull()
    private fun part(retriever: MediaMetadataRetriever, key: Int) = text(retriever, key)?.substringBefore('/')?.toIntOrNull()?.coerceAtLeast(0) ?: 0
    private fun format(mime: String?) = when (mime?.lowercase()) {
        "audio/mpeg" -> "MP3"; "audio/flac" -> "FLAC"; "audio/wav", "audio/x-wav" -> "WAV"
        "audio/mp4", "audio/aac", "audio/aacp" -> "AAC"; "audio/ogg" -> "OGG"; "audio/opus" -> "OPUS"
        else -> ""
    }
}

/** Lets the platform metadata parser seek over the existing authenticated SMB/WebDAV data sources. */
@androidx.annotation.RequiresApi(23)
internal class RemoteMusicDataSource(private val source: DataSource, private val url: String) : MediaDataSource() {
    private var position = -1L
    private var size = C.LENGTH_UNSET.toLong()
    private var budget = 8L * 1024 * 1024
    private val deadline = android.os.SystemClock.elapsedRealtime() + 12000
    private var opens = 0
    private fun checkDeadline() { if (android.os.SystemClock.elapsedRealtime() >= deadline) throw java.io.IOException("音乐标签探测超时") }

    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        checkDeadline()
        if (position < 0 || size == 0 || budget <= 0) return if (size == 0) 0 else -1
        ensureOpen(position)
        if (this.size >= 0 && position >= this.size) return -1
        val wanted = minOf(size.toLong(), budget).toInt()
        val read = source.read(buffer, offset, wanted)
        if (read == C.RESULT_END_OF_INPUT) return -1
        this.position += read; budget -= read
        return read
    }

    @Synchronized override fun getSize(): Long { ensureOpen(0); return size }

    @Synchronized private fun ensureOpen(at: Long) {
        checkDeadline()
        if (position == at) return
        if (++opens > 32) throw java.io.IOException("音乐标签随机读取次数过多")
        source.close()
        val remaining = source.open(DataSpec.Builder().setUri(Uri.parse(url)).setPosition(at).build())
        position = at
        if (remaining >= 0) size = at + remaining
    }

    // Cancellation must interrupt a blocked read before waiting for its monitor.
    fun cancel() { source.close() }
    override fun close() { cancel(); synchronized(this) { position = -1 } }
}
