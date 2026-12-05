package com.freedesk.tv

/** HLS URI lines and URI attributes (keys, maps, renditions and child playlists). */
internal object ProxyPlaylist {
    fun isHls(mime: String) = mime.substringBefore(';').lowercase(java.util.Locale.ROOT) in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl")
    private val attribute = Regex("(?<=[:,])URI=\"([^\"]*)\"")
    fun rewrite(text: String, resource: (String) -> String): String {
        require(text.removePrefix("\uFEFF").startsWith("#EXTM3U")) { "代理 HLS 清单无效" }
        return text.removePrefix("\uFEFF").lineSequence().joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith('#') -> attribute.replace(line) { "URI=\"${resource(it.groupValues[1])}\"" }
                else -> resource(line.trim())
            }
        }
    }
}
