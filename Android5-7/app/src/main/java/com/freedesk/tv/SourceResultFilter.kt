package com.freedesk.tv

internal enum class SourceResultFilter(val label: String) {
    ALL("全部状态"), READABLE("目录可读"), APPROVAL("待批准"), UNSUPPORTED("不兼容"), RETRY("需要复测"), DISABLED("已停用"), UNCHECKED("未检查或已变化");

    val usesResults get() = this != ALL && this != DISABLED
}
internal fun filterSourceResults(sources: List<Source>, results: Map<String, SourceCheckResult>, query: String,
    filter: SourceResultFilter, origin: String? = null): List<Source> {
    val term = query.trim()
    if (filter == SourceResultFilter.ALL && origin == null && term.isEmpty()) return sources
    return sources.filter { source ->
        if (origin != null && source.origin != origin ||
            term.isNotEmpty() && !source.name.contains(term, ignoreCase = true) && !source.siteKey.contains(term, ignoreCase = true)) return@filter false
        val result = if (filter.usesResults) results[source.id] else null
        val matches = when (filter) {
            SourceResultFilter.ALL -> return@filter true
            SourceResultFilter.DISABLED -> return@filter !source.enabled
            SourceResultFilter.UNCHECKED -> return@filter result?.appliesTo(source) != true
            SourceResultFilter.READABLE -> result?.state == SourceCheckState.DIRECTORY_OK
            SourceResultFilter.APPROVAL -> result?.state == SourceCheckState.NEEDS_APPROVAL
            SourceResultFilter.UNSUPPORTED -> result?.state == SourceCheckState.UNSUPPORTED
            SourceResultFilter.RETRY -> result?.state == SourceCheckState.EMPTY || result?.state == SourceCheckState.NETWORK_ERROR
        }
        matches && result?.appliesTo(source) == true
    }
}
