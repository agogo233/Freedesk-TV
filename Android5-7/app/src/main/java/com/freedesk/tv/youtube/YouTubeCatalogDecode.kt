package com.freedesk.tv.youtube

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal suspend fun decodeCancellableYouTubeCatalog(json: JSONObject, parser: (JSONObject, () -> Unit) -> YouTubePage): YouTubePage =
    withContext(Dispatchers.Default) {
        ensureActive()
        val page = parser(json) { ensureActive() }
        ensureActive()
        page
    }

/** Only pure response traversal runs here; provider state and UI callbacks stay with their owner. */
internal suspend fun decodeYouTubeCatalog(json: JSONObject, parser: (JSONObject) -> YouTubePage): YouTubePage =
    withContext(Dispatchers.Default) {
        ensureActive()
        val page = parser(json)
        ensureActive()
        page
    }
