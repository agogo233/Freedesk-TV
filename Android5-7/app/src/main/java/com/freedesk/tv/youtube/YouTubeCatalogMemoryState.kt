package com.freedesk.tv.youtube

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** YouTube-only transient data retained by the host composition across module navigation. */
internal class YouTubeCatalogMemoryState {
    val rows: MutableState<String> = mutableStateOf("[]")
    val parents: MutableState<List<String>> = mutableStateOf(emptyList())
    var routeLoaded: Boolean = false
    var focusedItemKey by mutableStateOf<String?>(null)
    var restoreFocusKey by mutableStateOf<String?>(null)
}
