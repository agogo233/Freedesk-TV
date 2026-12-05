package com.freedesk.tv.youtube

import java.util.Locale

internal val youtubeLanguages by lazy { linkedMapOf("zh" to "中文", "en" to "英语", "ja" to "日语", "ko" to "韩语", "es" to "西班牙语", "fr" to "法语", "de" to "德语", "pt" to "葡萄牙语").apply {
    Locale.getISOLanguages().sorted().forEach { code -> putIfAbsent(tvLanguage(code), Locale.forLanguageTag(code).getDisplayLanguage(Locale.SIMPLIFIED_CHINESE)) }
} }
internal fun tvLanguage(value: String): String {
    val clean = value.trim().replace('_', '-').lowercase(Locale.ROOT)
    return if (clean.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8}){0,2}"))) Locale.forLanguageTag(clean).toLanguageTag().lowercase(Locale.ROOT) else clean
}
internal fun tvLanguageList(values: List<String>): List<String> = values.map(::tvLanguage).filter { it.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8}){0,2}")) }.distinct().take(8)
internal fun <T> tvPreferredLanguage(values: List<T>, languages: List<String>, language: (T) -> String): T? {
    for (wanted in tvLanguageList(languages)) {
        values.firstOrNull { tvLanguage(language(it)) == wanted }?.let { return it }
        values.firstOrNull { tvLanguage(language(it)).substringBefore('-') == wanted.substringBefore('-') }?.let { return it }
    }
    return null
}
internal fun tvPreferredCaption(values: List<TvCaption>, enabled: Boolean, languages: List<String>, allowAutomatic: Boolean): TvCaption? {
    if (!enabled) return null
    val allowed = values.filter { allowAutomatic || !it.automatic }
    return tvPreferredLanguage(allowed, languages) { it.language } ?: allowed.firstOrNull { !it.automatic } ?: allowed.firstOrNull()
}
internal fun tvMatchingCaption(values: List<TvCaption>, wanted: TvCaption?): TvCaption? = wanted?.let { original ->
    values.firstOrNull { it.id == original.id }
        ?: tvPreferredLanguage(values.filter { it.automatic == original.automatic }, listOf(original.language)) { it.language }
        ?: tvPreferredLanguage(values, listOf(original.language)) { it.language }
}
internal data class TvPlaybackPreference(val speed: Float = 1f, val captions: Boolean = false, val languages: List<String> = emptyList())
internal data class TvChannelPreference(val speed: Float? = null, val captions: Boolean? = null, val languages: List<String>? = null)
internal fun tvChannelPreference(global: TvPlaybackPreference, channel: TvChannelPreference) = TvPlaybackPreference(
    channel.speed ?: global.speed, channel.captions ?: global.captions, channel.languages ?: global.languages)

internal data class TvDefaultFormat(val height: Int = 720, val fps: Int = 30, val hdr: String = "", val codec: String = "avc1") {
    init { require(height in 1..2160 && fps in 1..120 && hdr in setOf("", "HDR10", "HLG") && codec in setOf("avc1", "vp09", "av01", "hvc1", "hev1")) }
    fun option() = TvStreamOption("default-preference", "", height, "", fps = fps, hdr = hdr, codecs = codec, width = (height * 16 / 9 + 1) / 2 * 2)
    companion object {
        fun parse(value: String): TvDefaultFormat? = runCatching { val parts = value.split('|'); require(parts.size == 4)
            TvDefaultFormat(parts[0].toInt(), parts[1].toInt(), parts[2], parts[3]) }.getOrNull()
    }
}

/** Carries public metadata across a transport/audio selection without retaining expired media addresses. */
internal fun TvPlayback.withInfoFrom(old: TvPlayback): TvPlayback = copy(videoId = old.videoId,
    captions = if (captions.isEmpty()) old.captions else captions, audioOptions = if (audioOptions.isEmpty()) old.audioOptions else audioOptions,
    chapters = if (chapters.isEmpty()) old.chapters else chapters, description = description.ifBlank { old.description },
    channelId = channelId.ifBlank { old.channelId }, channelTitle = channelTitle.ifBlank { old.channelTitle }, storyboard = storyboard ?: old.storyboard, live = old.live)
