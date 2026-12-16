package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import kotlinx.coroutines.flow.first

private val LibrarySelectionSaver = listSaver<SnapshotStateMap<String, Unit>, String>(
    save = { it.keys.toList() },
    restore = { ids -> mutableStateMapOf<String, Unit>().apply { ids.forEach { put(it, Unit) } } },
)

@Composable internal fun MyLibraryPage(state: AppState, model: AppModel, play: (Media, Episode) -> Unit) {
    var section by rememberSaveable { mutableStateOf("继续观看") }
    var domain by rememberSaveable { mutableStateOf("全部") }
    var sortByName by rememberSaveable { mutableStateOf(false) }
    var batch by rememberSaveable { mutableStateOf(false) }
    val chosen by rememberSaveable(stateSaver = LibrarySelectionSaver) { mutableStateOf(mutableStateMapOf<String, Unit>()) }
    var managing by remember { mutableStateOf<Media?>(null) }
    var removalFocus by remember(section, domain, sortByName) { mutableStateOf<LibraryRemovalFocus?>(null) }
    val sections = remember { listOf("继续观看", "收藏", "历史") }
    val sectionList = rememberLazyListState()
    val list = rememberLazyGridState(); val restore = remember { FocusRequester() }; val fallback = remember { FocusRequester() }
    val favorites = section == "收藏"
    val filter = myDomain(domain)
    val histories = if (favorites) emptyList() else remember(state.history, section, filter, sortByName) {
        val rows = state.history.filter {
            (filter.isEmpty() || it.media.domain == filter) &&
                (section != "继续观看" || it.duration <= 0 || it.position < it.duration - 5000)
        }
        if (sortByName) rows.sortedBy { it.media.title } else rows
    }
    val media = if (favorites) remember(state.favorites, filter, sortByName) {
        val rows = if (filter.isEmpty()) state.favorites else state.favorites.filter { it.domain == filter }
        if (sortByName) rows.sortedBy(Media::title) else rows
    } else remember(histories) { histories.map { it.media } }
    val artworkSlotRatio = remember(media, filter) {
        when {
            filter == "live" -> 16f / 9f
            filter == "music" -> 1f
            media.any { it.domain != "live" && it.domain != "music" } -> 2f / 3f
            media.any { it.domain == "music" } -> 1f
            else -> 16f / 9f
        }
    }
    var detailId by rememberSaveable { mutableStateOf("") }
    var detailIndex by rememberSaveable { mutableIntStateOf(0) }
    // The catalogue is remounted on return. Do not move focus while a detail is opening.
    var entering by remember { mutableStateOf(true) }
    val returnIndex = if (entering && detailId.isNotEmpty() && media.isNotEmpty()) {
        media.indexOfFirst { it.id == detailId }.takeIf { it >= 0 } ?: detailIndex.coerceIn(media.indices)
    } else -1
    val returnId = media.getOrNull(returnIndex)?.id
    val window = LocalWindowInfo.current
    suspend fun focusLibraryItem(index: Int, id: String?) {
        if (index >= 0 && id != null) {
            val ready = kotlinx.coroutines.withTimeoutOrNull(2500) {
                snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > index }
            } != null
            if (!ready) { runCatching { fallback.requestFocus() }; return }
            val viewport = list.layoutInfo
            val card = viewport.visibleItemsInfo.firstOrNull { it.key == id }
            if (card == null || card.offset.y < viewport.viewportStartOffset ||
                card.offset.y + card.size.height > viewport.viewportEndOffset) list.scrollToItem(index)
            val mounted = kotlinx.coroutines.withTimeoutOrNull(2500) {
                snapshotFlow { list.layoutInfo.visibleItemsInfo.any { it.key == id } }.first { it }
            } == true
            withFrameNanos { }
            if (mounted) runCatching { restore.requestFocus() } else runCatching { fallback.requestFocus() }
        } else {
            withFrameNanos { }
            runCatching { fallback.requestFocus() }
        }
    }
    LaunchedEffect(entering, returnId, returnIndex) {
        if (!entering) return@LaunchedEffect
        snapshotFlow { window.isWindowFocused }.first { it }
        focusLibraryItem(returnIndex, returnId)
        entering = false
        detailId = ""
    }
    fun open(item: Media, index: Int) {
        if (batch) {
            if (chosen.remove(item.id) == null) chosen[item.id] = Unit
            return
        }
        if (item.domain == "live") model.locateSource(item)
        else {
            val episode = if (item.domain == "music") item.lines.firstOrNull()?.episodes?.firstOrNull() else null
            if (episode != null) play(item, episode) else {
                detailId = item.id
                detailIndex = index
                model.detail(item)
            }
        }
    }
    fun remove(items: List<Media>, removedIds: Set<String>) {
        val removedId = items.firstOrNull()?.id ?: return
        removalFocus = LibraryRemovalFocus(removedId, libraryFocusAfterRemoval(media, removedIds))
        if (section == "收藏") model.removeFavorites(items) else model.removeHistory(items)
        managing = null
        chosen.clear()
        batch = false
    }
    removalFocus?.let { request ->
        // A surviving card can already exist in the old grid while SQLite is still deleting.
        if (LocalWindowInfo.current.isWindowFocused && media.none { it.id == request.removedId }) {
            val index = media.indexOfFirst { it.id == request.targetId }
            LaunchedEffect(request, index) {
                focusLibraryItem(index, request.targetId)
                removalFocus = null
            }
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text("我的", color = Ink, fontSize = 26.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, modifier = Modifier.padding(end = 6.dp))
            sections.forEach { name ->
                TvAction(name, if (name == section) Modifier.focusRequester(fallback) else Modifier,
                    glyph = if (name == "继续观看") ActionGlyph.PLAY else actionGlyph(name), selected = section == name, tabStyle = true, showIcon = true) {
                    section = name
                    chosen.clear()
                }
            }
            TvAction(if (sortByName) "名称排序" else "最近排序", categoryChip = true) { sortByName = !sortByName }
            TvAction(if (batch) "结束管理" else "批量管理", primary = batch, glyph = if (batch) ActionGlyph.CLOSE else ActionGlyph.EDIT, categoryChip = true) {
                batch = !batch
                chosen.clear()
            }
        }
        LazyRow(Modifier.focusRestorer(), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(libraryDomains, key = { it }, contentType = { "domain-tab" }) { name -> TvAction(name, selected = domain == name, tabStyle = true) {
                domain = name
                chosen.clear()
            } }
            item(key = "library-count", contentType = "badge") { TvBadgePill("共 ${media.size} 项", tint = Muted, modifier = Modifier.padding(start = 6.dp, top = 6.dp)) }
        }
        if (batch) TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                TvBadgePill("已选 ${chosen.size} / ${media.size}", tint = Amber, solidTint = true)
                TvAction("全选 ${media.size} 项", categoryChip = true) {
                    val selection = media.associateBy(keySelector = Media::id, valueTransform = { Unit })
                    Snapshot.withMutableSnapshot {
                        chosen.clear()
                        chosen.putAll(selection)
                    }
                }
                TvAction("删除所选 ${chosen.size} 项", enabled = chosen.isNotEmpty(), primary = chosen.isNotEmpty(), categoryChip = true) {
                    remove(media.filter { it.id in chosen }, chosen.keys)
                }
            }
        }
        if (media.isEmpty()) StatusPanel("暂无${section}，可前往影视、直播或音乐添加内容。")
        val display = LocalTvDisplay.current
        val gridColumns = remember(filter, display.layoutTextScale) {
            if (filter == "live") TvGridColumns(220.dp, 4)
            else TvGridColumns(televisionCardWidth(156f, display.layoutTextScale).dp, 6)
        }
        LazyVerticalGrid(gridColumns, Modifier.weight(1f), state = list,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(media, key = { _, item -> item.id }, contentType = { _, item -> item.domain }) { index, item ->
                val history = if (favorites) null else histories[index]
                val isSelectedInBatch = batch && item.id in chosen
                TvSurfaceCard(focused = false, selected = isSelectedInBatch, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                    Column(Modifier.fillMaxWidth().padding(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MediaCard(
                            item,
                            true,
                            Modifier.fillMaxWidth().then(
                                if (removalFocus?.targetId == item.id || returnId == item.id) Modifier.focusRequester(restore) else Modifier
                            ),
                            history = history,
                            poster = true,
                            librarySlotRatio = artworkSlotRatio,
                            uniformHeight = true,
                            frameless = true,
                            artworkModifier = Modifier.testTag("library-artwork:${item.id}"),
                        ) { open(item, index) }
                        if (batch) {
                            TvAction(
                                if (isSelectedInBatch) "已选中" else "选择此项",
                                Modifier.fillMaxWidth(),
                                selected = isSelectedInBatch,
                                showIcon = isSelectedInBatch,
                                glyph = ActionGlyph.CHECK,
                                uiScale = 0.88f,
                            ) { open(item, index) }
                        } else {
                            TvAction(
                                "管理此项",
                                Modifier.fillMaxWidth(),
                                showIcon = false,
                                uiScale = 0.88f,
                            ) { managing = item }
                        }
                    }
                }
            }
        }
    }
    managing?.let { item ->
        val cancel = remember { FocusRequester() }
        TvDialog({ managing = null }) {
            TvGlassDialogSurface(Modifier.widthIn(max = 560.dp)) {
                Column(Modifier.fillMaxWidth().padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(item.title, color = Ink, fontSize = 24.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    TvAction("打开", Modifier.fillMaxWidth(), primary = true) { managing = null; open(item, media.indexOfFirst { it.id == item.id }) }
                    TvAction("定位来源", Modifier.fillMaxWidth()) { managing = null; model.locateSource(item) }
                    TvAction("重新搜索", Modifier.fillMaxWidth()) { managing = null; model.relinkSearch(item.title) }
                    TvAction(if (section == "收藏") "移除收藏" else "删除记录", Modifier.fillMaxWidth()) { remove(listOf(item), setOf(item.id)) }
                    TvAction("取消", Modifier.fillMaxWidth().focusRequester(cancel)) { managing = null }
                }
            }
        }
        LaunchedEffect(Unit) { cancel.requestFocus() }
    }
}

private val libraryDomains = listOf("全部", "影视", "直播", "音乐")

private fun myDomain(tab: String) = when (tab) { "影视" -> "vod"; "直播" -> "live"; "音乐" -> "music"; else -> "" }
