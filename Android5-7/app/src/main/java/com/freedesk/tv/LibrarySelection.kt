package com.freedesk.tv

internal data class LibraryRemovalFocus(val removedId: String, val targetId: String)

internal fun libraryFocusAfterRemoval(visible: List<Media>, removedIds: Set<String>): String {
    var previousId = ""
    var passedRemoval = false
    for (row in visible) {
        if (row.id in removedIds) passedRemoval = true
        else if (passedRemoval) return row.id
        else previousId = row.id
    }
    return if (passedRemoval) previousId else visible.firstOrNull()?.id.orEmpty()
}
