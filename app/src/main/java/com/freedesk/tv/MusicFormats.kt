package com.freedesk.tv

import java.net.URI
import java.util.Locale

private fun musicExtension(value: String) = (if ("://" in value) runCatching { URI(value).path }.getOrNull() ?: value else value)
    .substringAfterLast('.', "").lowercase(Locale.ROOT)

fun isMusicFile(value: String) = musicExtension(value) in
    setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "amr", "aif", "aiff", "ape", "wma", "dsf", "dff", "iso")

fun isCueFile(value: String) = musicExtension(value) == "cue"
fun isMusicAssetFile(value: String) = musicExtension(value) in setOf("lrc", "jpg", "jpeg", "png", "webp")

fun isMusicPlaybackUrl(value: String): Boolean = runCatching {
    when (URI(value).scheme) {
        "content" -> true
        "smb" -> { NasLocation.parse(value); true }
        "http", "https" -> { CatalogParser.httpUrl(value); true }
        "webdav+http", "webdav+https" -> { WebDav.httpUrl(value); true }
        else -> false
    }
}.getOrDefault(false)

fun musicFormatIssue(value: String): String? = when (val extension = musicExtension(value)) {
    "wma" -> "已识别 WMA／ASF，当前播放器尚不支持此封装"
    "aif", "aiff", "ape", "dsf", "dff", "iso" -> "已识别 ${extension.uppercase(Locale.ROOT)}，尚未接入对应解复用／解码路径"
    else -> null // A recognised extension never proves that the device can decode the actual samples.
}
