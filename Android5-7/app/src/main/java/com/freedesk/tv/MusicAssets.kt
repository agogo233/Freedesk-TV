package com.freedesk.tv

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.metadata.id3.ApicFrame
import androidx.media3.extractor.metadata.id3.BinaryFrame
import androidx.media3.extractor.metadata.id3.Id3Decoder
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class MusicAssetResult(val cover: String = "", val coverStatus: String = "暂无封面", val lyrics: Lyrics? = null, val lyricsStatus: String = "暂无歌词，可手工选择本地 LRC")

internal class MusicAssets(private val context: Context) {
    private val lyricsSettings = context.getSharedPreferences("lyrics", Context.MODE_PRIVATE)
    private val covers = context.getSharedPreferences("music-artwork", Context.MODE_PRIVATE)
    private val cache = File(context.cacheDir, "music-assets-v1").apply { mkdirs() }

    fun stamp(media: Media) = Access(media).stamp
    fun manualCover(media: Media) = covers.contains(media.id)

    suspend fun bindCover(media: Media, uri: Uri, expected: String = stamp(media), candidate: JSONObject? = null) = withContext(Dispatchers.IO) {
        val access = Access(media); require(access.stamp == expected) { "音乐文件已改变，请重新选择封面" }
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytesBounded(5 * 1024 * 1024) } ?: error("封面不可读")
        val image = decodeCover(bytes)
        val key = stableId(android.util.Base64.encodeToString(image, android.util.Base64.NO_WRAP))
        access.check(); access.verifyRemoteRevision()
        val previous = covers.getString(media.id, "").orEmpty()
        save(access, "cover-manual:$key", image, "手工封面")
        check(covers.edit().putString("previous:${media.id}", previous).putString(media.id, JSONObject().put("uri", uri.toString()).put("stamp", expected).put("key", key).put("candidate", candidate).toString()).commit())
        cleanOnlineCovers()
    }

    suspend fun bindCoverCandidate(media: Media, preview: ArtworkPreview, expected: String) = withContext(Dispatchers.IO) {
        val access = Access(media); require(access.stamp == expected) { "音乐文件已改变，请重新搜索封面" }; access.check()
        require(MusicArtworkOnline.validId(preview.release.id))
        val bytes = preview.file.inputStream().use { it.readBytesBounded(5 * 1024 * 1024) }; require(MusicArtworkOnline.contentDigest(bytes) == preview.digest) { "封面内容已改变，请重新预览" }
        val decoded = decodeCover(bytes)
        val directory = File(context.filesDir, "music-manual-artwork").apply { mkdirs() }; cleanOnlineCovers()
        val target = File(directory, "${stableId(expected, preview.provenance().toString())}.png")
        require(target.isFile || directory.listFiles().orEmpty().sumOf { it.length() } + decoded.size <= 64L * 1024 * 1024) { "手工封面存储已满，请移除不需要的绑定" }
        val temp = File(directory, "${java.util.UUID.randomUUID()}.tmp"); pendingCovers.add(Uri.fromFile(target).toString())
        try {
            temp.writeBytes(decoded); access.check(); check(temp.renameTo(target))
            bindCover(media, Uri.fromFile(target), expected, preview.provenance())
        } finally { temp.delete(); pendingCovers.remove(Uri.fromFile(target).toString()) }
    }

    suspend fun bindLyrics(media: Media, uri: Uri, expected: String = stamp(media), candidate: JSONObject? = null) = withContext(Dispatchers.IO) {
        val access = Access(media); require(access.stamp == expected) { "音乐文件已改变，请重新选择歌词" }
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytesBounded(1024 * 1024) } ?: error("歌词不可读")
        checkedLyrics(bytes); access.check(); access.verifyRemoteRevision()
        val old = lyricBinding(media.id)
        val key = stableId(android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
        save(access, "lyrics-manual:$key", bytes, "手工歌词")
        check(lyricsSettings.edit().putString("previous:${media.id}", old.toString()).putString(media.id, uri.toString()).putString("stamp:${media.id}", expected).putString("key:${media.id}", key).apply {
            if (candidate == null) remove("candidate:${media.id}") else {
                putString("candidate:${media.id}", candidate.toString())
                if (media.segment != null) putString("cueTimeBase:${media.id}", "track")
            }
        }.commit())
        cleanOnlineLyrics()
    }

    suspend fun bindCandidate(media: Media, candidate: LyricsCandidate, expected: String) = withContext(Dispatchers.IO) {
        require(candidate.provider == "lrclib" && candidate.id.toLongOrNull()?.let { it > 0 } == true && !candidate.instrumental) { "此候选没有可绑定歌词" }
        val bytes = candidate.text.toByteArray(Charsets.UTF_8); checkedLyrics(bytes)
        val access = Access(media); require(access.stamp == expected) { "音乐文件已改变，请重新搜索" }; access.check()
        val directory = File(context.filesDir, "music-manual-lyrics").apply { mkdirs() }
        cleanOnlineLyrics()
        val file = File(directory, "${stableId(expected, candidate.revision)}.lrc")
        require(file.isFile || directory.listFiles().orEmpty().sumOf { it.length() } + bytes.size <= 64L * 1024 * 1024) { "手工歌词存储已满，请移除不需要的绑定" }
        val temp = File(directory, "${java.util.UUID.randomUUID()}.tmp")
        pendingLyrics.add(Uri.fromFile(file).toString())
        try {
            temp.writeBytes(bytes); access.check()
            check(temp.renameTo(file)) { "歌词保存失败" }
            bindLyrics(media, Uri.fromFile(file), expected, candidate.provenance())
        } finally { temp.delete(); pendingLyrics.remove(Uri.fromFile(file).toString()) }
    }

    private fun cleanOnlineLyrics() {
        cleanManualAssets("music-manual-lyrics", lyricsSettings, "lrc", pendingLyrics)
    }
    private fun cleanOnlineCovers() { cleanManualAssets("music-manual-artwork", covers, "png", pendingCovers) }
    private fun cleanManualAssets(folder: String, preferences: android.content.SharedPreferences, extension: String, pending: Set<String>) {
        val directory = File(context.filesDir, folder)
        val references = preferences.all.mapNotNull { (_, value) ->
            val raw = value as? String ?: return@mapNotNull null
            if (raw.startsWith("file:")) raw else runCatching { JSONObject(raw).optString("uri") }.getOrNull()
        }.toSet()
        directory.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{64}\\.$extension")) && Uri.fromFile(it).toString() !in references && Uri.fromFile(it).toString() !in pending }.forEach { it.delete() }
    }

    fun removeCover(media: Media) {
        covers.getString(media.id, null)?.let { check(covers.edit().putString("previous:${media.id}", it).remove(media.id).commit()) }
        cleanOnlineCovers()
    }
    fun undoCover(media: Media) {
        val old = covers.getString("previous:${media.id}", null) ?: return
        val current = covers.getString(media.id, "").orEmpty()
        check(covers.edit().putString("previous:${media.id}", current).apply { if (old.isBlank()) remove(media.id) else putString(media.id, old) }.commit())
        cleanOnlineCovers()
    }
    fun removeLyrics(media: Media) {
        if (!lyricsSettings.contains(media.id)) return
        val old = lyricBinding(media.id)
        check(lyricsSettings.edit().putString("previous:${media.id}", old.toString()).remove(media.id).remove("stamp:${media.id}").remove("key:${media.id}").remove("candidate:${media.id}").commit())
        cleanOnlineLyrics()
    }
    fun undoLyrics(media: Media) {
        val old = lyricsSettings.getString("previous:${media.id}", null)?.let(::JSONObject) ?: return
        val current = lyricBinding(media.id)
        check(lyricsSettings.edit().putString("previous:${media.id}", current.toString()).apply {
            if (old.optString("uri").isBlank()) { remove(media.id); remove("stamp:${media.id}"); remove("key:${media.id}"); remove("candidate:${media.id}") }
            else { putString(media.id, old.getString("uri")); putString("stamp:${media.id}", old.optString("stamp")); putString("key:${media.id}", old.optString("key"))
                if (old.optString("candidate").isBlank()) remove("candidate:${media.id}") else putString("candidate:${media.id}", old.optString("candidate"))
            }
            if (old.has("timeBase")) putString("cueTimeBase:${media.id}", old.optString("timeBase", "file"))
        }.commit())
        cleanOnlineLyrics()
    }
    private fun lyricBinding(id: String) = JSONObject().put("uri", lyricsSettings.getString(id, "")).put("stamp", lyricsSettings.getString("stamp:$id", "")).put("key", lyricsSettings.getString("key:$id", ""))
        .put("candidate", lyricsSettings.getString("candidate:$id", "")).put("timeBase", lyricsSettings.getString("cueTimeBase:$id", "file"))

    suspend fun load(media: Media, refresh: String = "", onLyrics: (suspend (Lyrics?, String) -> Unit)? = null): MusicAssetResult = withContext(Dispatchers.IO) {
        val access = Access(media)
        access.check()
        access.verifyRemoteRevision()
        var cover = ""; var coverStatus = "暂无封面"; var lyrics: Lyrics? = null; var lyricStatus = "暂无歌词，可手工选择本地 LRC"
        val manualLyric = lyricsSettings.getString(media.id, null)
        val manualArt = covers.getString(media.id, null)
        val refreshLyrics = refresh in setOf("all", "lyrics")
        val refreshCover = refresh in setOf("all", "cover")
        val missingLyrics = !refreshLyrics && cached(access, "lyrics") == null && cached(access, "lyrics-missing") != null
        val missingCover = !refreshCover && cached(access, "cover") == null && cached(access, "cover-missing") != null
        var lyricFailed = false; var artFailed = false
        suspend fun lyric(block: suspend () -> Pair<ByteArray, String>?) {
            try { block()?.let { lyrics = checkedLyrics(it.first); lyricStatus = it.second } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { lyricFailed = true; lyricStatus = "歌词读取失败，可重试或重新绑定" }
        }
        suspend fun art(block: suspend () -> Pair<File, String>?) {
            try { block()?.let { cover = Uri.fromFile(it.first).toString(); coverStatus = it.second } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { artFailed = true; coverStatus = "封面读取失败，可重试或重新绑定" }
        }
        if (manualLyric != null) lyric {
            val binding = lyricsSettings.getString("stamp:${media.id}", "").orEmpty()
            require(binding.isBlank() || binding == access.stamp) { "手工歌词关联已变化" }
            val key = lyricsSettings.getString("key:${media.id}", "").orEmpty().ifBlank { manualLyric }
            val bytes = cached(access, "lyrics-manual:$key")?.first?.readBytes() ?: access.localUri(Uri.parse(manualLyric), 1024 * 1024).also {
                checkedLyrics(it)
                require(key == manualLyric || key == stableId(android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP))) { "绑定歌词内容已改变" }
                save(access, "lyrics-manual:$key", it, "手工歌词")
            }
            val candidate = lyricsSettings.getString("candidate:${media.id}", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
            bytes to if (candidate == null) "手工歌词" else "${candidate.optString("provider").uppercase()} · 人工确认 · ${candidate.optString("title")}" 
        }
        if (manualArt != null) art {
            val binding = JSONObject(manualArt); require(binding.getString("stamp") == access.stamp) { "手工封面关联已变化" }
            val uri = binding.getString("uri")
            val key = binding.optString("key").ifBlank { uri }
            val file = cached(access, "cover-manual:$key")?.first ?: run {
                val decoded = decodeCover(access.localUri(Uri.parse(uri), 5 * 1024 * 1024))
                require(key == uri || key == stableId(android.util.Base64.encodeToString(decoded, android.util.Base64.NO_WRAP))) { "绑定封面内容已改变" }
                save(access, "cover-manual:$key", decoded, "手工封面")
            }
            val candidate = binding.optJSONObject("candidate")
            file to if (candidate == null) "手工封面" else "MusicBrainz／CAA · 人工确认 · ${candidate.optString("title")}" 
        }
        if (manualLyric == null && !missingLyrics) lyric {
            if (!refreshLyrics) cached(access, "lyrics")?.let { return@lyric it.first.readBytes() to it.second }
            val path = access.audioName.substringBeforeLast('.') + ".lrc"
            access.sibling(path, 1024 * 1024)?.let { checkedLyrics(it); save(access, "lyrics", it, "同目录歌词"); it to "同目录歌词" }
        }
        if (manualArt == null && !refreshCover) art { cached(access, "cover") }
        access.check(); onLyrics?.invoke(lyrics, lyricStatus)
        if ((manualArt == null && !missingCover && cover.isBlank()) || (manualLyric == null && !missingLyrics && lyrics == null)) {
            var embedded: Pair<ByteArray?, ByteArray?> = null to null
            try { embedded = access.id3() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { lyricFailed = true; artFailed = true }
            if (manualLyric == null && !missingLyrics && lyrics == null) lyric {
                embedded.second?.let { checkedLyrics(it); save(access, "lyrics", it, "内嵌歌词"); it to "内嵌歌词" }
            }
            access.check(); onLyrics?.invoke(lyrics, lyricStatus)
            if (manualArt == null && !missingCover && cover.isBlank()) art {
                if (!refreshCover) cached(access, "cover")?.let { return@art it }
                val picture = embedded.first ?: try { access.platformPicture() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { artFailed = true; null }
                if (picture != null) return@art save(access, "cover", decodeCover(picture), "内嵌封面") to "内嵌封面"
                for (name in listOf("cover.jpg", "folder.jpg", "cover.png", "folder.png", "cover.webp", "folder.webp")) {
                    access.sibling(name, 5 * 1024 * 1024)?.let { return@art save(access, "cover", decodeCover(it), "同目录封面") to "同目录封面" }
                }
                null
            }
        }
        if (manualLyric == null && lyrics == null && !missingLyrics && !lyricFailed) save(access, "lyrics-missing", byteArrayOf(), "暂未找到本地歌词")
        if (manualArt == null && cover.isBlank() && !missingCover && !artFailed) save(access, "cover-missing", byteArrayOf(), "暂未找到本地封面")
        access.check(); MusicAssetResult(cover, coverStatus, lyrics, lyricStatus)
    }

    private fun checkedLyrics(bytes: ByteArray) = LyricsParser.parse(bytes).also { require(it.lines.isNotEmpty() || it.plain.isNotBlank()) { "歌词为空" } }
    internal fun decodeCover(bytes: ByteArray): ByteArray {
        require(bytes.size <= 5 * 1024 * 1024) { "封面超过 5 MiB" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..16384 && bounds.outHeight in 1..16384 && bounds.outWidth.toLong() * bounds.outHeight <= 64_000_000) { "封面尺寸无效或过大" }
        var sample = 1; while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("封面解码失败")
        return try { java.io.ByteArrayOutputStream().apply { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, this)) }.toByteArray() }
        finally { bitmap.recycle() }
    }

    private fun cached(access: Access, kind: String): Pair<File, String>? {
        val base = stableId(access.stamp, kind)
        val file = File(cache, "$base.bin"); val record = File(cache, "$base.json")
        if (!file.isFile || !record.isFile || file.length() > if (kind.startsWith("lyrics")) 1024 * 1024 else 5 * 1024 * 1024) return null
        val data = runCatching { JSONObject(record.inputStream().use { it.readBytesBounded(4096).toString(Charsets.UTF_8) }) }.getOrNull() ?: return null
        val age = System.currentTimeMillis() - data.optLong("savedAt")
        val ttl = if (kind.endsWith("-missing")) 15L * 60 * 1000 else 30L * 24 * 60 * 60 * 1000
        if (age !in 0 until ttl) return null
        return file to data.optString("origin", "有效缓存")
    }
    private suspend fun save(access: Access, kind: String, bytes: ByteArray, origin: String): File {
        currentCoroutineContext().ensureActive(); access.check()
        check(cache.isDirectory || cache.mkdirs()) { "音乐资源缓存目录无法创建" }
        val base = stableId(access.stamp, kind); val file = File(cache, "$base.bin")
        val temp = File(cache, "$base-${java.util.UUID.randomUUID()}.tmp")
        try {
            temp.writeBytes(bytes); currentCoroutineContext().ensureActive(); access.check()
            synchronized(cacheLock) {
                check(temp.renameTo(file)) { "资产缓存写入失败" }
                File(cache, "$base.json").writeText(JSONObject().put("savedAt", System.currentTimeMillis()).put("origin", origin).toString())
                var total = cache.listFiles().orEmpty().sumOf { it.length() }
                cache.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{64}\\.(bin|json)")) && it.name != "$base.bin" && it.name != "$base.json" }
                    .sortedBy { it.lastModified() }.forEach { old -> if (total > 64L * 1024 * 1024) { val size = old.length(); if (old.delete()) total -= size } }
            }
        } finally { temp.delete() }
        return file
    }

    private inner class Access(val media: Media) {
        val url = media.lines.firstOrNull()?.episodes?.firstOrNull()?.url.orEmpty()
        val location = if (media.sourceId == "local") null else runCatching { MusicLocations(context).get(media.sourceId) }.getOrNull()
        val path = if (location != null) media.locationPath.ifBlank { location.relative(url) } else ""
        val audioName = if (path.isNotBlank()) path.substringAfterLast('/') else Uri.parse(url).lastPathSegment.orEmpty().substringAfterLast('/')
        val stamp = stableId(media.id, media.fileRevision, media.segment?.revision.orEmpty(), location?.root.orEmpty(), location?.revision.toString(), url, media.musicDirectory)
        private var localRows: List<LocalEntry>? = null
        suspend fun check() {
            currentCoroutineContext().ensureActive()
            if (location != null && MusicLocations(context).get(location.id) != location) throw CancellationException("音乐来源已改变")
            if (media.sourceId == "local" && media.fileRevision.isNotBlank()) {
                val actual = localMusicRevision(context, Uri.parse(url))
                require(actual.isBlank() || actual == media.fileRevision) { "音乐文件已改变，请刷新曲库并重新确认资源绑定" }
            }
        }
        fun dataSource(): DataSource = when (location?.kind) {
            "smb" -> SmbDataSource(context, location.id, path)
            "webdav" -> WebDavDataSource(context, location.id, path, callTimeoutSeconds = 5)
            "saf" -> androidx.media3.datasource.ContentDataSource(context)
            else -> error("此音乐地址不能自动读取相邻资产")
        }
        suspend fun verifyRemoteRevision() {
            if (location == null || media.fileRevision.isBlank()) return
            var mismatch = false
            try {
                val source = dataSource()
                read(source, url, 10) { input ->
                    (input as DataSourceInputStream).open()
                    val actual = when (source) { is SmbDataSource -> source.fileRevision; is WebDavDataSource -> source.fileRevision; else -> "" }
                    mismatch = actual.isNotBlank() && actual != media.fileRevision
                    byteArrayOf()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Offline success assets remain usable; failures are never recorded as missing. */ }
            require(!mismatch) { "音乐文件已改变，请刷新曲库并重新确认资源绑定" }
        }
        suspend fun localUri(uri: Uri, limit: Int) = read(null, uri.toString(), limit)
        private suspend fun read(source: DataSource?, target: String, limit: Int, consume: suspend (InputStream) -> ByteArray = { it.readBytesBounded(limit) }): ByteArray = coroutineScope {
            val stream = AtomicReference<InputStream?>()
            suspendCancellableCoroutine { continuation ->
                val worker = launch(Dispatchers.IO) {
                    try {
                        check()
                        val input = if (source == null) context.contentResolver.openInputStream(Uri.parse(target)) ?: error("文件不可读")
                            else DataSourceInputStream(source, DataSpec.Builder().setUri(Uri.parse(target)).build())
                        stream.set(input)
                        val bytes = input.use { consume(it) }; check()
                        if (continuation.isActive) continuation.resume(bytes)
                    } catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
                    finally { stream.getAndSet(null)?.let { runCatching { it.close() } }; source?.close() }
                }
                continuation.invokeOnCancellation {
                    worker.cancel()
                    CoroutineScope(NonCancellable + Dispatchers.IO).launch { runCatching { source?.close() }; runCatching { stream.getAndSet(null)?.close() } }
                }
            }
        }
        suspend fun sibling(name: String, limit: Int): ByteArray? {
            check(); require('/' !in name && '\\' !in name)
            if (location != null) {
                val sibling = listOf(path.substringBeforeLast('/', ""), name).filter(String::isNotBlank).joinToString("/")
                val source = if (location.kind == "smb") SmbDataSource(context, location.id, sibling) else WebDavDataSource(context, location.id, sibling, callTimeoutSeconds = 5)
                return try { read(source, location.resolve(sibling), limit) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    val missing = generateSequence<Throwable>(failure) { it.cause }.any { it is WebDavHttpException && it.code == 404 || it is com.hierynomus.mssmb2.SMBApiException && it.statusCode in setOf(0xc0000034L, 0xc000003aL) }
                    if (missing) null else throw failure
                }
            }
            if (media.musicDirectory.isBlank()) return null
            val audio = Uri.parse(url); val folder = Uri.parse(media.musicDirectory)
            require(compatIsTreeUri(audio) && compatIsTreeUri(folder) && audio.authority == folder.authority && DocumentsContract.getTreeDocumentId(audio) == DocumentsContract.getTreeDocumentId(folder)) { "资产目录超出音乐授权" }
            val root = DocumentsContract.buildTreeDocumentUri(audio.authority, DocumentsContract.getTreeDocumentId(audio)).toString()
            val rows = localRows ?: LocalFolders(context).list(root, media.musicDirectory, includeAssets = true).also { localRows = it }
            val entry = rows.filter { !it.directory && it.name == name }.singleOrNull() ?: return null
            return localUri(Uri.parse(entry.uri), limit)
        }
        suspend fun id3(): Pair<ByteArray?, ByteArray?> {
            if (url.isBlank()) return null to null
            // Read the tag only; an untagged audio file is never downloaded just to find lyrics.
            val source = if (location == null) null else dataSource()
            val bytes = readPrefix(source, 1024 * 1024)
            if (bytes.size < 10 || !bytes.copyOfRange(0, 3).contentEquals("ID3".toByteArray())) return null to null
            val metadata = Id3Decoder().decode(bytes, bytes.size) ?: return null to null
            var picture: ByteArray? = null; var text: ByteArray? = null
            repeat(metadata.length()) { index -> when (val entry = metadata[index]) {
                is ApicFrame -> if (picture == null || entry.pictureType == 3) picture = entry.pictureData
                is BinaryFrame -> if (entry.id in setOf("USLT", "ULT")) text = uslt(entry.data)
            } }
            return picture to text
        }
        private suspend fun readPrefix(source: DataSource?, limit: Int): ByteArray = read(source, url, limit) {
                val header = ByteArray(10); var count = 0
                while (count < 10) { val n = it.read(header, count, 10 - count); if (n < 0) return@read byteArrayOf(); count += n }
                if (!header.copyOfRange(0, 3).contentEquals("ID3".toByteArray())) return@read byteArrayOf()
                require((6..9).all { index -> header[index].toInt() and 0x80 == 0 })
                val size = (6..9).fold(0) { value, index -> (value shl 7) or header[index].toInt() }
                require(size <= limit - 10) { "内嵌标签超过上限" }
                val tag = ByteArray(size); var offset = 0
                while (offset < size) { check(); val n = it.read(tag, offset, size - offset); if (n < 0) error("标签提前结束"); offset += n }
                check(); header + tag
        }
        suspend fun platformPicture(): ByteArray? = coroutineScope {
            val input = AtomicReference<Any?>()
            suspendCancellableCoroutine { continuation ->
                val worker = launch(Dispatchers.IO) {
                    val retriever = MediaMetadataRetriever()
                    try {
                        check()
                        if (location == null) retriever.setDataSource(context, Uri.parse(url))
                        else if (android.os.Build.VERSION.SDK_INT >= 23) {
                            val remote = RemoteMusicDataSource(dataSource(), url)
                            input.set(remote); check(); retriever.setDataSource(remote)
                        } else {
                            if (continuation.isActive) continuation.resume(null)
                            return@launch
                        }
                        val picture = retriever.embeddedPicture?.also { require(it.size <= 5 * 1024 * 1024) }
                        check(); if (continuation.isActive) continuation.resume(picture)
                    } catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
                    finally {
                        runCatching { retriever.release() }
                        if (android.os.Build.VERSION.SDK_INT >= 23) (input.getAndSet(null) as? RemoteMusicDataSource)?.close()
                    }
                }
                continuation.invokeOnCancellation {
                    worker.cancel()
                    CoroutineScope(NonCancellable + Dispatchers.IO).launch {
                        if (android.os.Build.VERSION.SDK_INT >= 23) runCatching { (input.get() as? RemoteMusicDataSource)?.cancel() }
                    }
                }
            }
        }
    }

    companion object {
        private val cacheLock = Any()
        private val pendingLyrics = compatConcurrentSet<String>()
        private val pendingCovers = compatConcurrentSet<String>()
        internal fun uslt(data: ByteArray): ByteArray? {
            if (data.size < 5) return null
            val encoding = data[0].toInt() and 255
            val width = if (encoding in 1..2) 2 else 1
            val charset = when (encoding) { 0 -> Charsets.ISO_8859_1; 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> return null }
            var end = 4
            while (end + width <= data.size && !(data[end] == 0.toByte() && (width == 1 || data[end + 1] == 0.toByte()))) end += width
            if (end + width > data.size) return null
            return data.copyOfRange(end + width, data.size).toString(charset).removePrefix("\uFEFF").toByteArray(Charsets.UTF_8)
        }
    }
}
