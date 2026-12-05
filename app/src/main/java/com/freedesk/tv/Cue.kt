package com.freedesk.tv

import org.json.JSONObject

data class CueSegment(val cueIdentity: String, val revision: String, val startMs: Long, val endMs: Long) {
    init { require(cueIdentity.isNotBlank() && revision.isNotBlank() && startMs >= 0 && endMs > startMs) { "CUE 片段边界无效" } }
    fun json() = JSONObject().put("cueIdentity", cueIdentity).put("revision", revision).put("startMs", startMs).put("endMs", endMs)
    companion object { fun from(value: JSONObject) = CueSegment(value.getString("cueIdentity"), value.getString("revision"), value.getLong("startMs"), value.getLong("endMs")) }
}

internal data class CueTrack(val number: Int, val file: String, val title: String, val artist: String, val startMs: Long)
internal data class CueSheet(val title: String, val artist: String, val tracks: List<CueTrack>, val revision: String) {
    fun media(cueIdentity: String, files: Map<String, Media>): List<Media> {
        val closed = mutableSetOf<String>()
        tracks.zipWithNext().forEach { (a, b) ->
            if (a.file != b.file) { closed += a.file; require(b.file !in closed) { "CUE 音频文件不能交错重复" } }
        }
        return tracks.mapIndexed { index, track ->
            val file = files[track.file] ?: error("CUE 引用的音频文件不可读")
            require(file.durationMs > 0) { "无法确认 CUE 音频实际时长，请检查格式或连接" }
            val next = tracks.getOrNull(index + 1)?.takeIf { it.file == track.file }?.startMs ?: file.durationMs
            require(track.startMs < next && next <= file.durationMs) { "CUE 片段超出音频实际时长" }
            file.copy(id = stableId(cueIdentity, track.number.toString(), track.file, track.startMs.toString(), next.toString()),
                title = track.title.ifBlank { "第 ${track.number} 曲" }, artist = track.artist.ifBlank { artist }.ifBlank { file.artist },
                album = title.ifBlank { file.album }, albumArtist = artist.ifBlank { file.albumArtist },
                trackNumber = track.number, durationMs = next - track.startMs,
                segment = CueSegment(cueIdentity, revision, track.startMs, next))
        }
    }
}

internal object CueParser {
    fun parse(bytes: ByteArray): CueSheet {
        val text = decodeMusicText(bytes)
        var album = ""; var artist = ""; var file = ""; var number = 0; var title = ""; var performer = ""; var start: Long? = null
        val tracks = mutableListOf<CueTrack>()
        val completedFiles = mutableSetOf<String>()
        fun finish() {
            if (number == 0) return
            val position = start ?: error("CUE 曲目缺少 INDEX 01")
            require(tracks.size < 500) { "CUE 超过 500 首" }
            tracks.lastOrNull()?.let { previous ->
                require(number > previous.number) { "CUE 曲号必须递增" }
                if (file == previous.file) require(position > previous.startMs) { "CUE 同一文件的片段必须递增" }
                else { completedFiles += previous.file; require(file !in completedFiles) { "CUE 音频文件不能交错重复" } }
            }
            tracks += CueTrack(number, file, title, performer, position)
        }
        text.lineSequence().forEach { raw ->
            val line = raw.trim(); val word = line.takeWhile { !it.isWhitespace() }; val command = word.uppercase(); val rest = line.drop(word.length).trim()
            fun value() = (if (rest.startsWith('"')) { require(rest.endsWith('"') && rest.length > 1); rest.substring(1, rest.length - 1) } else rest)
                .also { require(it.length <= 500 && it.none(Char::isISOControl)) { "CUE 标签过长或含控制字符" } }
            when (command) {
                "FILE" -> {
                    finish(); number = 0; start = null
                    val match = Regex("\"([^\"]+)\"\\s+(WAVE|MP3|AIFF|BINARY)|([^\\s]+)\\s+(WAVE|MP3|AIFF|BINARY)", RegexOption.IGNORE_CASE).matchEntire(rest)
                        ?: error("CUE FILE 格式无效")
                    file = match.groupValues[1].ifBlank { match.groupValues[3] }
                    require(file.length <= 1000 && file.none(Char::isISOControl)) { "CUE 文件名无效" }
                }
                "TRACK" -> {
                    finish(); require(file.isNotBlank()) { "CUE TRACK 前缺少 FILE" }
                    val match = Regex("([0-9]{1,3})\\s+AUDIO", RegexOption.IGNORE_CASE).matchEntire(rest) ?: error("CUE 仅支持 AUDIO 曲目")
                    number = match.groupValues[1].toInt(); require(number > 0); title = ""; performer = ""; start = null
                }
                "TITLE" -> if (number == 0) album = value() else title = value()
                "PERFORMER" -> if (number == 0) artist = value() else performer = value()
                "INDEX" -> {
                    require(number > 0) { "CUE INDEX 前缺少 TRACK" }
                    val match = Regex("([0-9]{2})\\s+([0-9]{1,5}):([0-9]{2}):([0-9]{2})").matchEntire(rest) ?: error("CUE INDEX 时间无效")
                    val seconds = match.groupValues[3].toInt(); val frames = match.groupValues[4].toInt()
                    require(seconds < 60 && frames < 75) { "CUE 时间必须按每秒 75 帧填写" }
                    if (match.groupValues[1] == "01") {
                        require(start == null) { "CUE INDEX 01 重复" }
                        start = match.groupValues[2].toLong() * 60000 + seconds * 1000 + frames * 1000 / 75
                    }
                }
                "PREGAP", "POSTGAP" -> error("当前不支持生成 CUE 虚拟间隙，请使用包含间隙的音频和 INDEX")
                "", "REM", "CATALOG", "CDTEXTFILE", "ISRC", "FLAGS", "SONGWRITER" -> Unit
                else -> error("CUE 包含未支持的指令")
            }
        }
        finish(); require(tracks.isNotEmpty()) { "CUE 没有音频曲目" }
        require(tracks.map { it.file }.distinct().size <= 64) { "CUE 引用文件过多" }
        return CueSheet(album, artist, tracks, stableId(text))
    }

    fun resolvePath(cuePath: String, reference: String): String {
        require(cuePath.isNotBlank() && cuePath.none(Char::isISOControl)) { "CUE 路径无效" }
        val ref = reference.replace('\\', '/')
        require(ref.isNotBlank() && !ref.startsWith('/') && ':' !in ref && ref.none(Char::isISOControl)) { "CUE 仅允许授权目录内相对文件路径" }
        val parts = mutableListOf<String>()
        for (part in (cuePath.substringBeforeLast('/', "") + "/" + ref).split('/')) when (part) {
            "", "." -> Unit
            ".." -> { require(parts.isNotEmpty()) { "CUE 文件超出授权根目录" }; parts.removeAt(parts.lastIndex) }
            else -> parts.add(part)
        }
        require(parts.isNotEmpty() && parts.size <= 32) { "CUE 路径无效或层级过深" }
        return parts.joinToString("/")
    }
}

fun musicLyricPosition(positionMs: Long, segment: CueSegment?, timeBase: String): Long =
    positionMs + if (segment != null && timeBase == "file") segment.startMs else 0L
