package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val LiveProgrammeDateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private val ProgrammeAnchorSaver = listSaver<Programme?, Any>(
    save = { row -> row?.let { listOf(it.channel, it.start, it.title) }.orEmpty() },
    restore = { fields -> if (fields.size == 3) Programme(fields[0] as String, fields[2] as String, fields[1] as Long, 0) else null })

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable fun LivePage(state: AppState, model: AppModel, controller: MediaController?, firstAction: FocusRequester, requestNotifications: () -> Unit, fullscreenReturnRevision: Int = 0, fullscreen: () -> Unit) {
    val contentSources = state.contentSources
    val sources = remember(contentSources) { contentSources.filter { it.enabled && it.kind == -1 } }
    // Page navigation clears selectedSource while the previous playlist is validated in the background.
    var lastSource by rememberSaveable { mutableStateOf("") }
    val sourceScope = state.selectedSource.ifBlank { lastSource }
    LaunchedEffect(state.selectedSource) { if (state.selectedSource.isNotBlank()) lastSource = state.selectedSource }
    var group by rememberSaveable(sourceScope, state.liveAnchor) { mutableStateOf("") }
    var selectedId by rememberSaveable(sourceScope, state.liveAnchor) { mutableStateOf(state.liveAnchor) }
    var hoveredChannelId by rememberSaveable(sourceScope, state.liveAnchor, group) { mutableStateOf("") }
    var hoveredChannelIndex by rememberSaveable(sourceScope, state.liveAnchor, group) { mutableIntStateOf(0) }
    var hoveredSourceId by rememberSaveable(sourceScope, state.liveAnchor) { mutableStateOf("") }
    var hoveredSourceIndex by rememberSaveable(sourceScope, state.liveAnchor) { mutableIntStateOf(0) }
    var hoveredGroup by rememberSaveable(sourceScope, state.liveAnchor) { mutableStateOf("") }
    var playingId by remember { mutableStateOf(playbackIdentity(controller?.currentMediaItem)?.mediaId.orEmpty()) }
    var previewPlayWhenReady by remember(controller) { mutableStateOf(controller?.playWhenReady == true) }
    var pendingPreviewId by remember(controller) { mutableStateOf("") }
    var playerError by remember { mutableStateOf("") }
    var playbackState by remember { mutableIntStateOf(Player.STATE_IDLE) }
    val largeText = LocalTvDisplay.current.largeText
    val routing by LiveRouting.state.collectAsState()
    var sourcesExpanded by rememberSaveable { mutableStateOf(false) }
    val sourceChoicesVisible = state.selectedSource.isBlank() || sourcesExpanded
    var onlyFavorites by rememberSaveable(sourceScope) { mutableStateOf(false) }
    val favoriteIds = remember(state.favorites) { state.favorites.asSequence().filter { it.domain == "live" }.map { it.id }.toSet() }
    var hoveredFavoriteFilter by rememberSaveable(sourceScope, state.liveAnchor) { mutableStateOf(false) }
    var guideOpen by remember(state.selectedSource) { mutableStateOf(false) }
    var guideSettings by rememberSaveable(sourceScope) { mutableStateOf(false) }
    var input by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<Programme?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val channelFocus = remember { FocusRequester() }
    val sourceFocus = remember { FocusRequester() }
    val groupFocus = remember { FocusRequester() }
    val previewFocus = remember { FocusRequester() }
    val speedFocus = remember { FocusRequester() }
    var lastPreviewAction by rememberSaveable { mutableStateOf("preview") }
    var speedOpen by remember(state.selectedSource, state.items) { mutableStateOf(false) }
    val programmeFocus = remember { FocusRequester() }
    val guideSettingsFocus = remember { FocusRequester() }
    val epgAddressFocus = remember { FocusRequester() }; val epgRefreshFocus = remember { FocusRequester() }; val epgDateFocus = remember { FocusRequester() }
    var focusRegion by rememberSaveable(sourceScope, state.liveAnchor) { mutableStateOf("channel") }
    var handledFullscreenReturn by rememberSaveable { mutableIntStateOf(fullscreenReturnRevision) }
    // 非 Snapshot 布尔数组引用：避免 KeyDown/KeyUp 每次按键触发 873 行三栏 LivePage 整页重组
    val navFlag = remember { booleanArrayOf(false) }
    val channelList = rememberLazyListState()
    val sourceList = rememberLazyListState()
    val groupList = rememberLazyListState()
    val programmeList = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val playbackPrefs = rememberPlaybackPreferences()
    val preferenceRevision by PlaybackPreferences.revision.collectAsState()
    val compatibilityOutput = remember(playbackPrefs, preferenceRevision) { playbackPrefs[PlaybackPreferences.compatibilityOutput] }
    val reminderStore = remember(context) { (context.applicationContext as FreedeskApplication).reminders }
    var reminders by remember { mutableStateOf(emptyList<ProgrammeReminder>()) }
    var remindersOpen by remember { mutableStateOf(false) }
    val remindersFocus = remember { FocusRequester() }
    var reminderBusy by remember { mutableStateOf(false) }
    var reminderError by remember { mutableStateOf("") }
    var detailOrigin by remember { mutableStateOf<FocusRequester?>(null) }
    var restoreReminderFocus by remember { mutableStateOf<FocusRequester?>(null) }
    fun changeReminder(after: () -> Unit = {}, action: () -> Unit) {
        if (reminderBusy) return
        reminderBusy = true; reminderError = ""
        scope.launch {
            try { reminders = withContext(Dispatchers.IO) { action(); reminderStore.all() }; after() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { reminderError = e.message ?: "预约操作失败" }
            finally { reminderBusy = false }
        }
    }
    val lifecycleOwner = LocalView.current.findViewTreeLifecycleOwner()
    val mappingPreferences = remember(context) { context.getSharedPreferences("epg-mapping", android.content.Context.MODE_PRIVATE) }
    val groups = remember(state.items) { state.items.map { it.remark.ifBlank { "默认分组" } }.distinct() }
    val showFavoriteFilter = state.items.isNotEmpty()
    val channels = remember(state.items, group, onlyFavorites, favoriteIds) {
        state.items.filter { if (onlyFavorites) it.id in favoriteIds else group.isBlank() || it.remark.ifBlank { "默认分组" } == group }
    }
    val channelIndexes = remember(channels) { channels.mapIndexed { index, media -> media.id to index }.toMap() }
    val channel = (channelIndexes[selectedId] ?: channelIndexes[playingId])?.let(channels::get) ?: channels.firstOrNull()
    val focusChannel = channelIndexes[hoveredChannelId]?.let(channels::get)
        ?: if (hoveredChannelId.isBlank()) channel else channels.getOrNull(hoveredChannelIndex.coerceIn(0, channels.lastIndex.coerceAtLeast(0)))
    val focusSource = sources.firstOrNull { it.id == hoveredSourceId }
        ?: if (hoveredSourceId.isBlank()) sources.firstOrNull { it.id == state.selectedSource } ?: sources.firstOrNull()
        else sources.getOrNull(hoveredSourceIndex.coerceIn(0, sources.lastIndex.coerceAtLeast(0)))
    val focusGroup = hoveredGroup.takeIf { it.isBlank() || it in groups } ?: group.takeIf { it in groups }.orEmpty()
    var priorMappingKey by rememberSaveable(sourceScope) { mutableStateOf("") }
    val mappingKey = if (channel == null) priorMappingKey else stableId(channel.id, state.epgUrl)
    LaunchedEffect(mappingKey, channel?.id) { if (channel != null) priorMappingKey = mappingKey }
    var manualId by remember(mappingKey) { mutableStateOf(mappingPreferences.getString(mappingKey, "").orEmpty()) }
    var mappingOpen by remember { mutableStateOf(false) }
    var restoreMappingFocus by remember { mutableStateOf(false) }
    val mappingFocus = remember { FocusRequester() }
    val schedule = remember(channel, state.epg, manualId) { channel?.let { state.epg?.schedule(it, manualId) }.orEmpty() }
    var dateText by rememberSaveable(mappingKey, manualId) { mutableStateOf("") }
    val requestedDate = remember(dateText) { runCatching { LocalDate.parse(dateText) }.getOrNull() }
    var savedProgramme by rememberSaveable(mappingKey, manualId, stateSaver = ProgrammeAnchorSaver) { mutableStateOf<Programme?>(null) }
    val programmeZone = ZoneId.systemDefault()
    val summaryTime = remember(programmeZone) { DateTimeFormatter.ofPattern("HH:mm").withZone(programmeZone) }
    val programmeIndex = remember(schedule, programmeZone) { ProgrammeCalendarIndex(schedule, programmeZone) }
    val calendar = remember(programmeIndex, now, requestedDate) { programmeIndex.calendar(now, requestedDate) }
    val shown = calendar.rows
    val programmeAddressIndex = 2
    val programmeHeaderCount = programmeAddressIndex + 1 + (if (state.epgUrl.isNotBlank()) 1 else 0) + (if (channel != null && state.epg != null) 1 else 0) + (if (calendar.day != null) 1 else 0)
    val programmeAnchor = shown.getOrNull(programmeFocusIndex(shown, savedProgramme, now))
    var savedScrollProgramme by rememberSaveable(mappingKey, manualId, stateSaver = ProgrammeAnchorSaver) { mutableStateOf<Programme?>(null) }
    var savedScrollIndex by rememberSaveable(mappingKey, manualId) { mutableIntStateOf(0) }
    var savedScrollOffset by rememberSaveable(mappingKey, manualId) { mutableIntStateOf(0) }
    var listRestored by remember(mappingKey, manualId) { mutableStateOf(false) }
    val latestRows by rememberUpdatedState(shown); val latestHeaderCount by rememberUpdatedState(programmeHeaderCount)
    LaunchedEffect(mappingKey, manualId, programmeList) {
        snapshotFlow {
            if (listRestored && latestRows.isNotEmpty()) Triple(programmeList.firstVisibleItemIndex, programmeList.firstVisibleItemScrollOffset,
                latestRows.getOrNull(programmeList.firstVisibleItemIndex - latestHeaderCount)) else null
        }.collect { position -> position?.let { savedScrollIndex = it.first; savedScrollOffset = it.second; savedScrollProgramme = it.third } }
    }
    fun select(media: Media) {
        selectedId = media.id
        hoveredChannelId = media.id; hoveredChannelIndex = channelIndexes[media.id] ?: 0; focusRegion = "channel"
        val (line, episode) = liveChannelEpisode(media) ?: return
        if (controller == null) { model.message("播放服务尚未就绪"); return }
        val mute = playbackPrefs[PlaybackPreferences.previewMute]
        controller.volume = if (mute) 0f else 1f
        if (playingId != media.id || controller.playerError != null || controller.playbackState in setOf(Player.STATE_IDLE, Player.STATE_ENDED)) {
            pendingPreviewId = media.id
            val prior = controller.currentMediaItem
            val previousEpisode = originalEpisode(prior)
            val previousLine = media.lines.firstOrNull { previousEpisode in it.episodes }
            controller.setMediaItem(if (playingId == media.id && previousLine != null) retryLiveItem(media, previousEpisode, previousLine.name)
                else livePlaybackItem(media, episode, line.name))
            controller.prepare()
        }
        controller.play()
    }
    fun enterFullscreen(media: Media) {
        select(media)
        if (controller != null) { controller.volume = 1f; fullscreen() }
    }
    fun confirmChannel(media: Media) {
        val ready = routing?.let { it.channelId == media.id && it.firstFrame } == true
        if (ready && playingId == media.id && previewPlayWhenReady && playbackState == Player.STATE_READY) enterFullscreen(media)
        else select(media)
    }
    suspend fun focus(target: FocusRequester, expectedRegion: String? = null) {
        if (expectedRegion != null && focusRegion != expectedRegion) return
        withFrameNanos { }
        if (expectedRegion != null && focusRegion != expectedRegion) return
        val listIndex = when (target) {
            sourceFocus -> (sources.indexOfFirst { it.id == hoveredSourceId }.takeIf { it >= 0 }
                ?: sources.indexOfFirst { it.id == focusSource?.id }).coerceAtLeast(0)
            channelFocus -> channelIndexes[hoveredChannelId] ?: channelIndexes[focusChannel?.id] ?: 0
            groupFocus -> when {
                showFavoriteFilter && hoveredFavoriteFilter -> 1
                focusGroup.isBlank() -> 0
                else -> groups.indexOf(focusGroup) + if (showFavoriteFilter) 2 else 1
            }
            else -> -1
        }
        val targetList = when (target) { sourceFocus -> sourceList.takeIf { sourceChoicesVisible }; channelFocus -> channelList; groupFocus -> groupList; else -> null }
        var scrolled = false
        if (targetList != null && listIndex in 0 until targetList.layoutInfo.totalItemsCount &&
            targetList.layoutInfo.visibleItemsInfo.none { it.index == listIndex }) {
            targetList.scrollToItem(listIndex)
            scrolled = true
        }
        val epgIndex = if (!guideSettings) -1 else when (target) {
            programmeFocus -> if (shown.isNotEmpty()) programmeHeaderCount + shown.indexOf(programmeAnchor).coerceAtLeast(0) else programmeAddressIndex
            epgAddressFocus -> programmeAddressIndex
            epgRefreshFocus -> programmeAddressIndex + 1
            mappingFocus -> programmeAddressIndex + 1 + if (state.epgUrl.isNotBlank()) 1 else 0
            epgDateFocus -> programmeHeaderCount - 1
            else -> -1
        }
        if (guideSettings && target == programmeFocus && shown.isNotEmpty() && !listRestored) {
            val restoredIndex = savedScrollProgramme?.let { programmeHeaderCount + programmeFocusIndex(shown, it, now) } ?: savedScrollIndex
            programmeList.scrollToItem(restoredIndex.coerceIn(0, programmeHeaderCount + shown.lastIndex), savedScrollOffset)
            scrolled = true
        }
        if (shown.isNotEmpty() && epgIndex >= 0) listRestored = true
        if (epgIndex >= 0 && programmeList.layoutInfo.visibleItemsInfo.none { it.index == epgIndex }) {
            programmeList.scrollToItem(epgIndex)
            scrolled = true
        }
        if (scrolled) withFrameNanos { }
        if (expectedRegion != null && focusRegion != expectedRegion) return
        focusRegion = when (target) { programmeFocus -> "programme"; guideSettingsFocus -> "guideSettings"; epgAddressFocus -> "address"; epgRefreshFocus -> "refresh"; epgDateFocus -> "date"; mappingFocus -> "mapping"; previewFocus -> "preview"; speedFocus -> "speed"; sourceFocus -> "source"; groupFocus -> "group"; remindersFocus -> "reminders"; else -> "channel" }
        if (guideSettings && target == programmeFocus && programmeAnchor != null) { savedProgramme = programmeAnchor; if (dateText.isBlank()) dateText = calendar.day.toString() }
        runCatching { target.requestFocus() }
    }
    fun sideways(target: FocusRequester, key: Key) = Modifier.onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.key == key) {
            // Record navigation before yielding a frame so a pending restore cannot reclaim focus.
            val region = when (target) { programmeFocus -> "programme"; previewFocus -> "preview"; speedFocus -> "speed"; sourceFocus -> "source"; groupFocus -> "group"; else -> "channel" }
            focusRegion = region
            scope.launch { focus(target, region) }
            true
        } else false
    }
    DisposableEffect(controller) {
        fun update(player: Player) {
            playingId = playbackIdentity(player.currentMediaItem)?.mediaId.orEmpty()
            previewPlayWhenReady = player.playWhenReady
            playbackState = player.playbackState
            if (pendingPreviewId == playingId || player.playerError != null) pendingPreviewId = ""
            playerError = player.playerError?.let(::playbackFailureMessage).orEmpty()
        }
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_PLAYER_ERROR,
                        Player.EVENT_VIDEO_SIZE_CHANGED,
                    )
                ) {
                    update(player)
                }
            }
        }
        controller?.let(::update)
        controller?.addListener(listener)
        onDispose { controller?.removeListener(listener) }
    }
    val tickLifecycleOwner = LocalView.current.findViewTreeLifecycleOwner()
    LaunchedEffect(tickLifecycleOwner) {
        if (tickLifecycleOwner == null) {
            while (true) { now = System.currentTimeMillis(); delay(30_000) }
        } else {
            tickLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) { now = System.currentTimeMillis(); delay(30_000) }
            }
        }
    }
    LaunchedEffect(state.selectedSource) { pendingPreviewId = "" }
    val activeRoutes = routing
    LaunchedEffect(state.items, activeRoutes?.channelId, activeRoutes?.routes, activeRoutes?.itemId) {
        val current = activeRoutes ?: return@LaunchedEffect
        val updated = state.items.firstOrNull { it.id == current.channelId } ?: return@LaunchedEffect
        if (liveRouteSet(updated) == current.routes) return@LaunchedEffect
        controller?.sendCustomCommand(androidx.media3.session.SessionCommand(LIVE_ROUTE_ACTION, android.os.Bundle.EMPTY),
            android.os.Bundle().apply {
                putString("channel", current.channelId); putString("routes", current.routes)
                putString("operation", "invalidate"); putString("itemId", current.itemId)
            })
    }
    LaunchedEffect(state.message) { if (state.message.startsWith("来源解析失败")) pendingPreviewId = "" }
    LaunchedEffect(fullscreenReturnRevision, channels, state.busy) {
        if (handledFullscreenReturn != fullscreenReturnRevision) {
            if (state.items.isEmpty()) {
                if (!state.busy) handledFullscreenReturn = fullscreenReturnRevision
                return@LaunchedEffect
            }
            val current = playbackIdentity(controller?.currentMediaItem)
            val actual = state.items.firstOrNull { it.id == current?.mediaId && it.sourceId == current.sourceId }
            if (actual != null && channels.none { it.id == actual.id }) { group = ""; onlyFavorites = false; selectedId = actual.id; return@LaunchedEffect }
            if (channels.isEmpty()) return@LaunchedEffect
            (actual ?: channel)?.let {
                selectedId = it.id; hoveredChannelId = it.id; hoveredChannelIndex = channelIndexes[it.id] ?: 0
            }
            focusRegion = "channel"
            focus(channelFocus, "channel")
            handledFullscreenReturn = fullscreenReturnRevision
        }
    }
    LaunchedEffect(channel?.id, playingId, previewPlayWhenReady, pendingPreviewId, handledFullscreenReturn, fullscreenReturnRevision, controller) {
        if (handledFullscreenReturn == fullscreenReturnRevision && pendingPreviewId.isBlank() && controller?.playWhenReady == true) {
            val current = playbackIdentity(controller.currentMediaItem)
            if (current?.domain == "live" && current.mediaId != channel?.id) controller.pause()
        }
    }
    LaunchedEffect(channels, state.busy) {
        if (!state.busy && channels.isNotEmpty() && hoveredChannelId.isBlank() && focusRegion == "channel") focus(channelFocus, "channel")
        else if (!state.busy && channels.isNotEmpty() && hoveredChannelId.isNotBlank()) {
            val index = channelIndexes[hoveredChannelId]
            if (index != null) hoveredChannelIndex = index
            else if (focusChannel != null) {
                hoveredChannelId = focusChannel.id; hoveredChannelIndex = channelIndexes[focusChannel.id] ?: 0
                if (focusRegion == "channel") focus(channelFocus, "channel")
            }
        }
    }
    LaunchedEffect(state.items.isEmpty(), state.busy, state.selectedSource) {
        if (!state.busy && state.items.isEmpty() && state.selectedSource.isNotBlank() && focusRegion in listOf("channel", "preview", "speed")) {
            val index = sources.indexOfFirst { it.id == state.selectedSource }
            if (index >= 0) {
                hoveredSourceId = state.selectedSource; hoveredSourceIndex = index; focusRegion = "source"
                focus(sourceFocus, "source")
            }
        }
    }
    LaunchedEffect(groups, state.busy) {
        if (!state.busy && state.items.isNotEmpty()) {
            if (group.isNotBlank() && group !in groups) group = ""
            if (hoveredGroup.isNotBlank() && hoveredGroup !in groups) {
                hoveredGroup = group.takeIf { it in groups }.orEmpty()
                if (focusRegion == "group") focus(groupFocus, "group")
            }
        }
    }
    LaunchedEffect(sources) {
        if (sources.isNotEmpty() && hoveredSourceId.isNotBlank()) {
            val index = sources.indexOfFirst { it.id == hoveredSourceId }
            if (index >= 0) hoveredSourceIndex = index
            else if (focusSource != null) {
                hoveredSourceId = focusSource.id; hoveredSourceIndex = sources.indexOf(focusSource)
                if (focusRegion == "source") focus(sourceFocus, "source")
            }
        }
    }
    LaunchedEffect(now, remindersOpen, details) { reminders = withContext(Dispatchers.IO) { reminderStore.all() }; reminderError = "" }
    LaunchedEffect(restoreReminderFocus) { restoreReminderFocus?.let { if (it == programmeFocus) focus(it, "programme") else { withFrameNanos { }; it.requestFocus() }; restoreReminderFocus = null } }
    LaunchedEffect(calendar.day) { if (dateText.isNotBlank() && calendar.day != null && dateText != calendar.day.toString()) dateText = calendar.day.toString() }
    LaunchedEffect(shown, programmeHeaderCount, state.busy, state.epgRefreshing, guideSettings) {
        if (!guideSettings) return@LaunchedEffect
        if (focusRegion == "programme" && (shown.isNotEmpty() || !state.busy && !state.epgRefreshing)) focus(programmeFocus, "programme")
        else if (focusRegion == "date") {
            if (calendar.day != null && !listRestored) focus(epgDateFocus, "date")
            else if (calendar.day == null && !state.busy && !state.epgRefreshing) focus(epgAddressFocus, "date")
        }
    }
    LaunchedEffect(state.epgUrl, lifecycleOwner) {
        lifecycleOwner?.lifecycle?.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { model.ensureEpgFresh(); delay(60_000) }
        }
    }
    LaunchedEffect(state.selectedSource, state.liveAnchor, state.items.isNotEmpty()) {
        if (channels.isNotEmpty()) {
            if (state.liveAnchor.isNotBlank() && channels.none { it.id == state.liveAnchor }) model.message("预约频道已从来源移除或标识改变，请重新选择频道")
            when (focusRegion) {
                "programme" -> Unit
                "guideSettings" -> if (!guideSettings) focus(guideSettingsFocus, "guideSettings")
                "date" -> if (guideSettings && calendar.day != null) focus(epgDateFocus, "date")
                "refresh" -> if (guideSettings && state.epgUrl.isNotBlank()) focus(epgRefreshFocus, "refresh")
                "address" -> if (guideSettings) focus(epgAddressFocus, "address")
                "mapping" -> if (guideSettings && state.epg != null) focus(mappingFocus, "mapping")
                "preview" -> focus(previewFocus, "preview")
                "speed" -> focus(speedFocus, "speed")
                "source" -> focus(sourceFocus, "source")
                "group" -> focus(groupFocus, "group")
                "reminders" -> focus(remindersFocus, "reminders")
                else -> focus(channelFocus)
            }
        }
    }
    LaunchedEffect(state.selectedSource, sources.size, sourceChoicesVisible) { if (sourceChoicesVisible && sources.isNotEmpty() && hoveredSourceId.isBlank()) sourceList.scrollToItem(sources.indexOfFirst { it.id == state.selectedSource }.coerceAtLeast(0)) }
    LaunchedEffect(mappingOpen) { if (!mappingOpen && restoreMappingFocus) { withFrameNanos { }; mappingFocus.requestFocus(); restoreMappingFocus = false } }
    fun closeGuideSettings() {
        guideSettings = false
        focusRegion = "guideSettings"
        scope.launch { focus(guideSettingsFocus, "guideSettings") }
    }
    BackHandler(guideSettings, ::closeGuideSettings)
    @Composable fun previewPanel(modifier: Modifier, maxPreviewWidth: Dp = Dp.Infinity) {
        TvSurfaceCard(focused = false, modifier = modifier, cornerRadius = 14.dp) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(channel?.title ?: "暂无频道", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (channel != null && channel.remark.isNotBlank()) {
                        Text(
                            channel.remark,
                            Modifier.background(SelectedSurface, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                            color = Amber,
                            fontSize = 13.sp,
                            maxLines = 1,
                        )
                    }
                }
                val keepPreviewAwake = controller != null && channel?.id == playingId &&
                    previewPlayWhenReady && playerError.isBlank() &&
                    (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING)
                KeepScreenOnEffect(keepPreviewAwake)
                Box(Modifier.align(Alignment.CenterHorizontally).widthIn(max = maxPreviewWidth).fillMaxWidth()
                    .aspectRatio(16f / 9).clip(RoundedCornerShape(12.dp)).background(Color.Black)
                    .border(1.dp, SubtleOutline, RoundedCornerShape(12.dp))
                    .pointerInput(channel) {
                        detectTapGestures { channel?.let(::enterFullscreen) }
                    }, contentAlignment = Alignment.Center) {
                    if (controller != null && channel?.id == playingId) key(compatibilityOutput) { AndroidView(
                        factory = { context -> videoPlayerView(context, compatibilityOutput).apply { useController = false; isFocusable = false; keepScreenOn = keepPreviewAwake; descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS; player = controller } },
                        modifier = Modifier.fillMaxSize(), update = { if (it.keepScreenOn != keepPreviewAwake) it.keepScreenOn = keepPreviewAwake; it.player = controller }, onRelease = { it.keepScreenOn = false; it.player = null }) }
                    else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ActionIcon(ActionGlyph.LIVE, Muted, Modifier.size(32.dp))
                        Text(if (LocalTvDisplay.current.television) "确认左侧频道开始预览" else "点击左侧频道开始预览", color = Muted, fontSize = 15.sp)
                    }
                }
                val route = routing?.takeIf { it.channelId == channel?.id }
                val lineIndex = route?.lines?.indexOfFirst { it.current } ?: -1
                val line = route?.lines?.getOrNull(lineIndex)
                val routeLabel = if (lineIndex < 0) "" else listOfNotNull(
                    if (route?.locked == true) "手动锁定" else route?.strategy?.label,
                    "线路 ${lineIndex + 1}", line?.height?.takeIf { it > 0 }?.let { "${it}p" }
                ).joinToString(" · ")
                val previewIsError = playerError.isNotBlank()
                val previewReady = !previewIsError && channel?.id == playingId && playbackState == Player.STATE_READY
                val previewMessage = playerError.ifBlank { when {
                    pendingPreviewId.isNotBlank() -> "正在解析频道…"
                    channel?.id == playingId && playbackState == Player.STATE_BUFFERING -> route?.message?.takeIf { it.startsWith("正在恢复") } ?: "正在连接频道…"
                    channel?.id == playingId && playbackState == Player.STATE_IDLE -> route?.message.orEmpty()
                    previewReady -> routeLabel.ifBlank { if (LocalTvDisplay.current.television) "频道已就绪 · 确认进入全屏" else "频道已就绪 · 点击画面进入全屏" }
                    else -> ""
                } }
                if (previewMessage.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(when {
                            previewIsError -> ErrorText
                            previewReady -> Success
                            else -> Amber
                        }))
                        Text(previewMessage, color = if (previewIsError) ErrorText else Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvAction("进入全屏", Modifier.widthIn(min = 148.dp).focusRequester(previewFocus).onFocusChanged {
                        if (it.isFocused && navFlag[0]) { focusRegion = "preview"; lastPreviewAction = "preview" }
                    }.then(if (channels.isNotEmpty()) sideways(channelFocus, Key.DirectionLeft) else Modifier)
                        .then(if (channel != null) sideways(if (guideSettings) programmeFocus else speedFocus, Key.DirectionRight) else Modifier), enabled = channel != null, primary = true) {
                        channel?.let(::enterFullscreen)
                    }
                    if (channel != null) TvAction("线路", Modifier.widthIn(min = 128.dp).focusRequester(speedFocus).onFocusChanged {
                        if (it.isFocused && navFlag[0]) { focusRegion = "speed"; lastPreviewAction = "speed" }
                    }.then(sideways(previewFocus, Key.DirectionLeft)).then(sideways(programmeFocus, Key.DirectionRight))) {
                        focusRegion = "speed"; lastPreviewAction = "speed"; speedOpen = true
                    }
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().onPreviewKeyEvent { navFlag[0] = it.type == KeyEventType.KeyDown; false }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
          Text("直播", if (largeText) Modifier.fillMaxWidth() else Modifier.weight(1f), fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Ink)
          if (sources.isNotEmpty()) TvAction("播放源", Modifier
              .then(if (!sourceChoicesVisible) Modifier.focusRequester(firstAction).focusRequester(sourceFocus) else Modifier)
              .onFocusChanged { if (it.isFocused && navFlag[0]) focusRegion = "source" },
              primary = state.selectedSource.isBlank()) {
              if (state.selectedSource.isNotBlank()) sourcesExpanded = !sourcesExpanded
              else scope.launch { focus(sourceFocus, "source") }
          }
          TvAction("预约列表", Modifier.focusRequester(remindersFocus).onFocusChanged { if (it.isFocused && navFlag[0]) focusRegion = "reminders" }) { focusRegion = "reminders"; reminderError = ""; remindersOpen = true }
        }
        if (sourceChoicesVisible && state.selectedSource.isNotBlank()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          LazyRow(Modifier.weight(1f).then(sideways(groupFocus, Key.DirectionDown)), state = sourceList, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sources, key = { it.id }) { source -> TvAction(cleanSourceTitleForDisplay(source.name),
                (if (source == sources.first()) Modifier.focusRequester(firstAction) else Modifier)
                    .then(if (source.id == focusSource?.id) Modifier.focusRequester(sourceFocus) else Modifier)
                    .onFocusChanged { if (it.isFocused && navFlag[0]) { hoveredSourceId = source.id; hoveredSourceIndex = sources.indexOf(source); focusRegion = "source" } },
                selected = state.selectedSource == source.id,
                tabStyle = true) {
                    if (state.selectedSource != source.id) { focusRegion = "channel"; sourcesExpanded = false; model.browse(source) }
                    else { focusRegion = "channel"; sourcesExpanded = false; scope.launch { focus(channelFocus, "channel") } }
                } }
          }
          // 直播地址常带短时效令牌：播放失败时可在这里直接重抓，不必删除仓库重新导入。
          TvAction("重新抓取") {
              sources.firstOrNull { it.id == state.selectedSource }?.let { model.browse(it, refresh = true) }
          }
        }
        if (state.selectedSource.isBlank()) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val twoPane = sources.isNotEmpty() && maxWidth >= 720.dp && !largeText
                if (twoPane) {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        TvSurfaceCard(focused = false, modifier = Modifier.width(276.dp).fillMaxHeight(), cornerRadius = 16.dp) {
                            Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("直播来源", color = Ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                                    TvBadgePill("${sources.size}", tint = Amber, solidTint = true)
                                }
                                LazyColumn(Modifier.weight(1f), state = sourceList, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(sources, key = { it.id }) { source ->
                                        TvAction(
                                            cleanSourceTitleForDisplay(source.name),
                                            Modifier.fillMaxWidth()
                                                .then(if (source == sources.first()) Modifier.focusRequester(firstAction) else Modifier)
                                                .then(if (source.id == focusSource?.id) Modifier.focusRequester(sourceFocus) else Modifier)
                                                .onFocusChanged {
                                                    if (it.isFocused && navFlag[0]) {
                                                        hoveredSourceId = source.id; hoveredSourceIndex = sources.indexOf(source); focusRegion = "source"
                                                    }
                                                },
                                            selected = state.selectedSource == source.id,
                                            glyph = ActionGlyph.LIVE,
                                            listRow = true,
                                            contentAlignment = Alignment.CenterStart,
                                        ) {
                                            focusRegion = "channel"; sourcesExpanded = false; model.browse(source)
                                        }
                                    }
                                }
                            }
                        }
                        TvSurfaceCard(focused = false, modifier = Modifier.weight(1f).fillMaxHeight(), cornerRadius = 16.dp) {
                            Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    Box(
                                        Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(SelectedSurface),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        ActionIcon(ActionGlyph.LIVE, Amber, Modifier.size(34.dp))
                                    }
                                    Text("请选择左侧直播来源开始观看", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "当前已启用 ${sources.size} 个直播来源 · 支持 M3U / TXT 多线路自动测速、实时预览与 XMLTV 节目单预约。",
                                        color = Muted,
                                        fontSize = 15.sp,
                                    )
                                    TvAction("打开首个直播源", primary = true, glyph = ActionGlyph.PLAY) {
                                        sources.firstOrNull()?.let { focusRegion = "channel"; sourcesExpanded = false; model.browse(it) }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    TvSurfaceCard(focused = false, modifier = Modifier.fillMaxSize(), cornerRadius = 16.dp) {
                        Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Box(
                                    Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(SelectedSurface),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    ActionIcon(ActionGlyph.LIVE, Amber, Modifier.size(34.dp))
                                }
                                Text(
                                    if (sources.isEmpty()) "尚未导入直播源" else "请选择直播来源开始观看",
                                    color = Ink,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    if (sources.isEmpty()) "支持 M3U / TXT 直播列表与 XMLTV 节目单，可在「来源」页通过链接或手机扫码导入。"
                                    else "当前已启用 ${sources.size} 个直播来源；确认后将展开频道分组、实时预览与节目单。",
                                    color = Muted,
                                    fontSize = 15.sp,
                                )
                                if (sources.isNotEmpty()) {
                                    TvAction("打开首个直播源", Modifier.focusRequester(firstAction), primary = true, glyph = ActionGlyph.PLAY) {
                                        sources.firstOrNull()?.let { focusRegion = "channel"; sourcesExpanded = false; model.browse(it) }
                                    }
                                } else {
                                    TvAction("导入直播源", Modifier.focusRequester(firstAction), primary = true, glyph = ActionGlyph.IMPORT) { model.page("来源") }
                                }
                            }
                        }
                    }
                }
            }
        }
        else BoxWithConstraints(Modifier.weight(1f)) {
            val showGuideColumn = !largeText && maxWidth >= 760.dp
            val stacked = !showGuideColumn && maxHeight >= 280.dp && (maxWidth < 520.dp || largeText && maxWidth < 720.dp)
            val paneGap = if (stacked) 10.dp else 18.dp
            val paneWidth = (maxWidth - paneGap * if (showGuideColumn) 2 else 1).coerceAtLeast(0.dp)
            val channelWidth = if (stacked) maxWidth else paneWidth * if (showGuideColumn) .26f else .40f
            val middleWidth = if (showGuideColumn) paneWidth * .48f else 0.dp
            val guideWidth = if (stacked) maxWidth else paneWidth - channelWidth - middleWidth
            val guideX = if (stacked) 0.dp else channelWidth + paneGap + if (showGuideColumn) middleWidth + paneGap else 0.dp
            val channelHeight = if (stacked) (maxHeight - paneGap) * .46f else maxHeight
            val guideY = if (stacked) channelHeight + paneGap else 0.dp
            val previewHeight = maxHeight - guideY
            val maxPreviewWidth = if (stacked) previewHeight * 8f / 9f else Dp.Infinity
            Box(Modifier.fillMaxSize()) {
                TvSurfaceCard(focused = false, modifier = Modifier.size(channelWidth, channelHeight), cornerRadius = 14.dp) {
                Column(Modifier.fillMaxSize().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("频道", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                        Text("${channels.size}", Modifier.background(SelectedSurface, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 2.dp), color = Amber, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    fun hoverGroup(name: String, favorites: Boolean = false) {
                        hoveredGroup = name; hoveredFavoriteFilter = favorites; focusRegion = "group"
                    }
                    LazyRow(Modifier.then(if (sources.isNotEmpty()) sideways(sourceFocus, Key.DirectionUp) else Modifier).then(if (channels.isNotEmpty()) sideways(channelFocus, Key.DirectionDown) else Modifier), state = groupList, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        item { TvAction("全部", Modifier.then(if (focusGroup.isBlank() && !hoveredFavoriteFilter) Modifier.focusRequester(groupFocus) else Modifier)
                            .onFocusChanged { if (it.isFocused && navFlag[0]) hoverGroup("") }, selected = group.isBlank() && !onlyFavorites,
                            showIcon = false, categoryChip = true, focusBorder = FocusOutline) { group = ""; onlyFavorites = false; hoverGroup("") } }
                        if (showFavoriteFilter) item { TvAction("收藏", Modifier.then(if (hoveredFavoriteFilter) Modifier.focusRequester(groupFocus) else Modifier)
                            .onFocusChanged { if (it.isFocused && navFlag[0]) hoverGroup("", favorites = true) }, selected = onlyFavorites,
                            showIcon = false, categoryChip = true, focusBorder = FocusOutline) { group = ""; onlyFavorites = true; hoverGroup("", favorites = true) } }
                        items(groups) { name -> TvAction(name, Modifier.then(if (focusGroup == name && !hoveredFavoriteFilter) Modifier.focusRequester(groupFocus) else Modifier)
                            .onFocusChanged { if (it.isFocused && navFlag[0]) hoverGroup(name) }, selected = group == name && !onlyFavorites,
                            showIcon = false, categoryChip = true, focusBorder = FocusOutline) {
                            group = name; onlyFavorites = false; hoverGroup(name)
                            if (channel?.remark?.ifBlank { "默认分组" } != name && controller?.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "live") controller.pause()
                        } }
                    }
                    LazyColumn(Modifier.weight(1f).then(if (channel != null) sideways(previewFocus, Key.DirectionRight) else Modifier), state = channelList, verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (channels.isEmpty() && !state.busy) item { Text(if (onlyFavorites) "暂无收藏频道" else "这组暂无频道", color = Muted, fontSize = 15.sp) }
                        itemsIndexed(channels, key = { _, item -> item.id }) { index, item ->
                            val status = when {
                                item.id != playingId -> ""
                                routing?.channelId == item.id && routing?.playing == true && routing?.firstFrame == true -> "正在播放"
                                else -> "当前频道"
                            }
                            TvAction(item.title,
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (item.id == focusChannel?.id) Modifier.focusRequester(channelFocus) else Modifier)
                                .then(if (index == 0) sideways(groupFocus, Key.DirectionUp) else Modifier)
                                .onPreviewKeyEvent { event ->
                                    event.type == KeyEventType.KeyDown && event.key in listOf(Key.DirectionCenter, Key.Enter) && event.nativeKeyEvent.repeatCount > 0
                                }.onFocusChanged { if (it.isFocused && navFlag[0]) { hoveredChannelId = item.id; hoveredChannelIndex = index; focusRegion = "channel" } },
                            selected = item.id == playingId,
                            endLabel = status.takeUnless { largeText }, supportingText = if (largeText) status else "",
                            showIcon = false, contentAlignment = Alignment.CenterStart, focusBorder = FocusOutline, listRow = true) { confirmChannel(item) }
                        }
                    }
                }
                }
                if (showGuideColumn) previewPanel(Modifier.offset(x = channelWidth + paneGap).width(middleWidth)
                    .heightIn(max = previewHeight).verticalScroll(rememberScrollState()))
                val backToPreview = if (!guideSettings && lastPreviewAction == "speed" && channel != null) speedFocus else previewFocus
                Column(Modifier.offset(x = guideX, y = guideY).width(guideWidth).height(previewHeight)
                    .then(if (showGuideColumn && channel != null) sideways(backToPreview, Key.DirectionLeft) else Modifier), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                  if (!guideSettings) TvSurfaceCard(focused = false, modifier = Modifier.fillMaxSize(), cornerRadius = 14.dp) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!showGuideColumn) previewPanel(Modifier.fillMaxWidth(), maxPreviewWidth)
                    Text("节目单", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    if (showGuideColumn) {
                        val summary = remember(schedule, now) {
                            val current = schedule.firstOrNull { it.current(now) }
                            val upcoming = schedule.asSequence().filter { it.start > now }.take(if (current == null) 3 else 2)
                            listOfNotNull(current) + upcoming
                        }
                        summary.forEachIndexed { index, programme ->
                            val isCurrent = programme.current(now)
                            val progProgress = if (isCurrent && programme.end > programme.start) {
                                watchProgress(now - programme.start, programme.end - programme.start)
                            } else null
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isCurrent) SelectedSurface else Color.Transparent)
                                    .padding(horizontal = if (isCurrent) 10.dp else 2.dp, vertical = if (isCurrent) 8.dp else 4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                val label = when {
                                    isCurrent -> "正在播"
                                    index == 0 || index == 1 && summary[0].current(now) -> "接下来"
                                    else -> ""
                                }
                                if (label.isNotBlank()) Text(label, Modifier.background(if (isCurrent) Amber.copy(alpha = 0.20f) else Raised, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
                                    color = if (isCurrent) Amber else Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Text(programme.title, color = Ink, fontSize = 17.sp, fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val start = Instant.ofEpochMilli(programme.start)
                                val end = Instant.ofEpochMilli(programme.end)
                                val sameDay = start.atZone(programmeZone).toLocalDate() == end.atZone(programmeZone).toLocalDate()
                                val times = if (sameDay) "${summaryTime.format(start)} – ${summaryTime.format(end)}"
                                    else "${programmeTime(programme.start, programmeZone)} – ${programmeTime(programme.end, programmeZone)}"
                                Text(times, color = Muted, fontSize = 13.sp)
                                if (progProgress != null) {
                                    Box(Modifier.fillMaxWidth().height(3.5.dp).clip(RoundedCornerShape(2.dp)).background(ControlOutline.copy(alpha = 0.65f))) {
                                        Box(Modifier.fillMaxWidth(progProgress.coerceAtLeast(0.03f)).fillMaxHeight().background(Amber))
                                    }
                                }
                            }
                        }
                        if (summary.isEmpty()) Text(if (state.epgRefreshing) "正在读取节目单…" else "暂无节目", color = Muted, fontSize = 15.sp)
                    }
                    TvAction("查看节目单", Modifier.fillMaxWidth().focusRequester(programmeFocus)
                        .then(if (!showGuideColumn && channel != null) sideways(backToPreview, Key.DirectionLeft) else Modifier)
                        .onFocusChanged { if (it.isFocused && navFlag[0]) focusRegion = "programme" }, enabled = channel != null,
                        contentAlignment = Alignment.CenterStart, focusBorder = FocusOutline) { guideOpen = true }
                    TvAction("节目单设置", Modifier.fillMaxWidth().focusRequester(guideSettingsFocus).onFocusChanged {
                        if (it.isFocused && navFlag[0]) focusRegion = "guideSettings"
                    }) {
                        guideSettings = true; focusRegion = "address"
                        scope.launch { focus(epgAddressFocus, "address") }
                    }
                    channel?.let { item -> TvAction(if (item.id in favoriteIds) "取消收藏频道" else "收藏频道", Modifier.fillMaxWidth()) { model.favorite(item) } }
                  }
                  } else
                  LazyColumn(Modifier.fillMaxSize(), state = programmeList, verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    item("title") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (!showGuideColumn) previewPanel(Modifier.fillMaxWidth(), maxPreviewWidth)
                            Text("节目单", fontSize = 22.sp)
                        }
                    }
                    item("status") { Text("${state.epgMessage}\n时区：${programmeZone.id}", fontSize = 16.sp, color = Muted) }
                    item("address") { TvAction("节目单地址", Modifier.focusRequester(epgAddressFocus).then(if (shown.isEmpty()) Modifier.focusRequester(programmeFocus) else Modifier).onFocusChanged { if (it.isFocused && navFlag[0]) focusRegion = "address" }) { focusRegion = "address"; input = true } }
                    if (state.epgUrl.isNotBlank()) item("refresh") { TvAction("刷新节目单", Modifier.focusRequester(epgRefreshFocus).onFocusChanged { if (it.isFocused && navFlag[0]) focusRegion = "refresh" }) { focusRegion = "refresh"; model.refreshEpg() } }
                    if (channel != null && state.epg != null) item("mapping") { TvAction(if (manualId.isBlank()) "匹配频道" else "匹配频道 · 手动", Modifier.focusRequester(mappingFocus).onFocusChanged { if (it.isFocused && navFlag[0]) focusRegion = "mapping" }) { focusRegion = "mapping"; mappingOpen = true } }
                    if (calendar.day != null) item("date") { ProgrammeDateSelector(calendar, programmeZone, Modifier.focusRequester(epgDateFocus).onFocusChanged { if (it.isFocused && navFlag[0]) { focusRegion = "date"; listRestored = true } }, onOpen = { navFlag[0] = false; focusRegion = "date"; listRestored = true }) { dateText = it.toString(); savedProgramme = null } }
                    if (shown.isEmpty()) item("empty") { Text(when {
                        manualId.isNotBlank() -> "手动匹配的频道暂无节目，可重新匹配"
                        channel?.liveIdentityConflict == true -> "同名线路的节目单标识冲突，请手动匹配频道"
                        channel != null && (state.epg?.matchingChannels(channel)?.size ?: 0) > 1 -> "频道名称匹配不唯一，请选择匹配频道"
                        else -> "暂无匹配节目，频道仍可播放"
                    }, color = Muted) }
                        items(shown, key = { "${it.channel}|${it.start}|${it.end}|${it.title}" }, contentType = { "live-programme" }) { programme ->
                            val rowFocus = remember { FocusRequester() }
                            val booked = channel?.let { media -> reminders.any { it.id == ProgrammeReminder.id(media, programme) && it.status == "pending" } } == true
                            val time = remember(programme.start) { LiveProgrammeDateFormatter.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(programme.start)) }
                            TvAction("$time ${if (programme.current(now)) "正在播 · " else ""}${programme.title}${if (booked) " · 已预约" else ""}",
                                Modifier.fillMaxWidth().focusRequester(rowFocus).then(if (programme == programmeAnchor) Modifier.focusRequester(programmeFocus) else Modifier).onFocusChanged {
                                    if (it.isFocused && navFlag[0]) { listRestored = true; savedProgramme = programme; focusRegion = "programme"; if (dateText.isBlank()) dateText = calendar.day.toString() }
                                }, programme.current(now)) {
                                navFlag[0] = false; savedProgramme = programme; focusRegion = "programme"; if (dateText.isBlank()) dateText = calendar.day.toString()
                                if (programme.current(now)) channel?.let(::enterFullscreen) else { detailOrigin = programmeFocus; reminderError = ""; details = programme }
                            }
                        }
                    item("summary") { TvAction("返回节目摘要", Modifier.fillMaxWidth(), onClick = ::closeGuideSettings) }
                  }
                }
            }
        }
    }
    if (input) TextDialog("XMLTV 节目单地址（多个用逗号分隔）", "https://…/epg.xml.gz", { input = false }, { input = false; model.configureEpg(it) }, initial = state.epgUrl, action = "保存并读取", keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
    if (mappingOpen && channel != null && state.epg != null) EpgMappingDialog(channel, state.epg, manualId,
        close = { restoreMappingFocus = true; mappingOpen = false }, save = { value ->
            val saved = withContext(Dispatchers.IO) {
                val edit = mappingPreferences.edit()
                if (value.isBlank()) edit.remove(mappingKey) else edit.putString(mappingKey, value)
                edit.commit()
            }
            check(saved) { "匹配保存失败，请重试" }
            manualId = value; restoreMappingFocus = true; mappingOpen = false
        })
    fun closeDetails() { if (!reminderBusy) { restoreReminderFocus = detailOrigin; details = null } }
    details?.let { programme ->
        val id = channel?.let { ProgrammeReminder.id(it, programme) }
        val booked = reminders.any { it.id == id && it.status == "pending" }
        ProgrammeDetailsDialog(programme, now, booked, reminderBusy, reminderError, channel != null, ::closeDetails) {
            channel?.let { media ->
                if (booked) changeReminder { reminderStore.cancel(id!!) }
                else if (!reminderStore.canNotify()) requestNotifications()
                else changeReminder { reminderStore.book(media, programme) }
            }
        }
    }
    if (guideOpen && channel != null) key(channel.id) {
        LiveProgrammePanel(channel, {
            guideOpen = false; scope.launch { withFrameNanos { }; programmeFocus.requestFocus() }
        }, requestNotifications, state.epgUrl, state.epg, initialProgrammeIndex = programmeIndex)
    }
    if (speedOpen && channel != null) key(channel.id, sources.firstOrNull { it.id == state.selectedSource }) {
        LiveRoutesPanel(channel, sources.firstOrNull { it.id == state.selectedSource }, controller, close = {
            speedOpen = false; scope.launch { withFrameNanos { }; speedFocus.requestFocus() }
        }, startLine = if (controller != null) { line, episode ->
            pendingPreviewId = channel.id
            controller.setMediaItem(livePlaybackItem(channel, episode, line.name, automatic = false))
            controller.prepare(); controller.play()
        } else null)
    }
    if (remindersOpen) TvDialog(onDismissRequest = { if (!reminderBusy) { remindersOpen = false; restoreReminderFocus = remindersFocus } }) {
        val close = remember { FocusRequester() }
        TvGlassDialogSurface(Modifier.widthIn(max = 720.dp).heightIn(max = 540.dp)) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("节目预约", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Text("系统可能延迟提醒；点击通知后需确认频道播放。", color = Muted, fontSize = 15.sp)
            if (reminders.isEmpty()) Text("暂无预约，可在未来节目详情中添加", color = Muted)
            if (reminderBusy || reminderError.isNotBlank()) Text(if (reminderBusy) "正在保存…" else reminderError, color = Amber)
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(reminders, key = { it.id }) { item ->
                    val status = when (item.status) { "pending" -> "待提醒"; "delivered" -> "已发送"; "missed" -> "已错过"; "blocked" -> "通知未开启"; else -> "发送失败" }
                    val time = remember(item.start) { LiveProgrammeDateFormatter.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(item.start)) }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("$time ${item.channel} · $status", color = Muted, fontSize = 14.sp)
                        TvAction("${if (item.status == "pending") "取消预约" else "移除记录"} · ${item.title}", Modifier.fillMaxWidth()) {
                            changeReminder(after = { close.requestFocus() }) { reminderStore.cancel(item.id) }
                        }
                    }
                }
            }
            TvAction("关闭", Modifier.focusRequester(close), primary = true) { if (!reminderBusy) { remindersOpen = false; restoreReminderFocus = remindersFocus } }
        }
        }
        LaunchedEffect(Unit) { close.requestFocus() }
    }
}

@Composable private fun EpgMappingDialog(media: Media, guide: EpgGuide, manualId: String, close: () -> Unit, save: suspend (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val autoFocus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    val firstResult = remember { FocusRequester() }
    val resultsList = rememberLazyListState()
    val matches = remember(guide, media, query) { guide.channelChoices(media, query) }
    fun choose(id: String) {
        if (saving) return
        saving = true; error = ""
        scope.launch {
            try { save(id) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "匹配保存失败" }
            finally { saving = false }
        }
    }
    TvDialog(onDismissRequest = { if (!saving) close() }) {
        TvGlassDialogSurface(Modifier.widthIn(max = 720.dp).heightIn(max = 540.dp)) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("匹配节目单频道 · ${media.title}", fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
            Text("按节目单频道名称或标识搜索；相同名称请核对标识。", color = Muted, fontSize = 15.sp)
            TvAction("恢复自动匹配", Modifier.focusRequester(autoFocus), manualId.isBlank()) { choose("") }
            InputField(query, { query = it }, "查找节目单频道", Modifier.fillMaxWidth().focusRequester(searchFocus).onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown && matches.isNotEmpty()) {
                    scope.launch { resultsList.scrollToItem(0); withFrameNanos { }; firstResult.requestFocus() }; true
                } else false
            })
            Text(if (saving) "正在保存…" else error.ifBlank { "${matches.size} 个匹配频道" }, color = Muted, fontSize = 15.sp)
            LazyColumn(Modifier.weight(1f, fill = false), state = resultsList, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(matches, key = { it }) { id -> TvAction("${guide.names[id]?.firstOrNull().orEmpty().ifBlank { "未命名频道" }} · $id",
                    Modifier.fillMaxWidth().then(if (id == matches.firstOrNull()) Modifier.focusRequester(firstResult).onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown && it.key == Key.DirectionUp) { searchFocus.requestFocus(); true } else false
                    } else Modifier), manualId == id) { choose(id) } }
            }
            TvAction("取消") { if (!saving) close() }
        }
        }
        LaunchedEffect(Unit) { autoFocus.requestFocus() }
    }
}
