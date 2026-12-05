package com.freedesk.tv.youtube

internal val youtubeDramaTopics = linkedMapOf("全部" to "", "都市" to "都市", "爱情" to "爱情", "古装" to "古装", "重生" to "重生", "逆袭" to "逆袭", "悬疑" to "悬疑", "家庭" to "家庭", "喜剧" to "喜剧")
internal val youtubeDramaRegions = listOf("不限", "华语", "韩国", "日本", "英语", "泰国")
internal fun youtubeDramaQuery(topic: String, region: String, playlists: Boolean): String {
    require(topic in youtubeDramaTopics && region in youtubeDramaRegions)
    return listOf(if (region == "英语") "short drama" else "短剧", youtubeDramaTopics.getValue(topic),
        region.takeUnless { it == "不限" || it == "英语" }.orEmpty(), if (playlists) "合集" else "全集 完整版").filter { it.isNotBlank() }.joinToString(" ")
}
