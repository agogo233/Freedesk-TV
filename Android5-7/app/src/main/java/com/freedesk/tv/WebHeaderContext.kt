package com.freedesk.tv

import java.util.concurrent.atomic.AtomicBoolean

/** Per-task credentials. A main-frame origin change revokes them for the remainder of this task. */
internal class WebHeaderContext(private val initialUrl: String, private val configured: Map<String, String>,
                                forceTransport: Boolean = false) {
    private val privateAllowed = AtomicBoolean(true)
    val needsTransport = forceTransport || configured.keys.any { it != "user-agent" }
    private fun sameOrigin(url: String) = runCatching { SourceHttpRedirects.sameOrigin(initialUrl, url) }.getOrDefault(false)
    fun observeMainFrame(url: String) {
        if (!sameOrigin(url)) privateAllowed.set(false)
    }
    fun forUrl(url: String): Map<String, String> {
        val keepPrivate = privateAllowed.get() && sameOrigin(url)
        return configured.filterKeys { it in WebPlayback.publicHeaders || keepPrivate }
    }
    // The browser never owns explicitly configured credentials; the host scopes main GETs and media handoffs.
    fun browserHeaders(): MutableMap<String, String> = configured.filterKeys { it in WebPlayback.publicHeaders && it != "user-agent" }.toMutableMap()
}
