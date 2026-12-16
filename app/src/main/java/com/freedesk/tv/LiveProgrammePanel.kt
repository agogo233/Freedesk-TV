package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import kotlinx.coroutines.*
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable internal fun ProgrammeDetailsDialog(programme: Programme, now: Long, booked: Boolean, busy: Boolean, message: String,
    canBook: Boolean, close: () -> Unit, catchupUrl: String? = null, onPlayCatchup: (() -> Unit)? = null, toggleBooking: () -> Unit) {
    val closeFocus = remember { FocusRequester() }; val bodyFocus = remember { FocusRequester() }
    val scroll = rememberScrollState(); val scope = rememberCoroutineScope(); val density = LocalDensity.current
    TvDialog({ if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            TvGlassDialogSurface(Modifier.fillMaxWidth(0.8f).widthIn(max = 720.dp).fillMaxHeight(0.9f)) {
            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("节目详情", fontSize = 25.sp, color = Ink)
                Column(Modifier.weight(1f).fillMaxWidth().focusRequester(bodyFocus).onPreviewKeyEvent { event ->
                    if (event.key !in listOf(Key.DirectionUp, Key.DirectionDown)) false else {
                        if (event.type == KeyEventType.KeyDown) {
                            if (event.key == Key.DirectionUp && !scroll.canScrollBackward || event.key == Key.DirectionDown && !scroll.canScrollForward) closeFocus.requestFocus()
                            else scope.launch { scroll.animateScrollTo((scroll.value + if (event.key == Key.DirectionUp) -(120 * density.density).toInt() else (120 * density.density).toInt()).coerceIn(0, scroll.maxValue)) }
                        }; true
                    }
                }.semantics { contentDescription = "节目详情正文" }.focusable().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(programme.title, fontSize = 23.sp, color = Ink)
                    Text(programmeTime(programme.start, showOffset = true) + if (programme.end > programme.start) " — ${programmeTime(programme.end, showOffset = true)}" else " · 结束时间未知", color = Muted)
                    Text("时区：${ZoneId.systemDefault().id}", color = Muted)
                    Text(programme.description.ifBlank { "暂无节目简介" }, color = Ink)
                    Text(when {
                        programme.start > now -> "节目尚未开始"
                        !catchupUrl.isNullOrBlank() -> "此历史节目支持 EPG 回看点播"
                        else -> "来源未提供此节目的回看地址"
                    }, color = if (!catchupUrl.isNullOrBlank()) Amber else Muted)
                    Text("系统可能延迟提醒；不自动切台或唤醒屏幕。", color = Muted)
                }
                if (busy || message.isNotBlank()) Text(if (busy) "正在保存…" else message, color = Amber, maxLines = 2)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!catchupUrl.isNullOrBlank() && onPlayCatchup != null) {
                        TvAction("▶ 立即回看", primary = true) { if (!busy) onPlayCatchup() }
                    }
                    if (canBook && programme.start > now) TvAction(if (booked) "取消预约" else "预约提醒") { if (!busy) toggleBooking() }
                    TvAction("关闭", Modifier.focusRequester(closeFocus)) { if (!busy) close() }
                    TvAction("阅读详情") { bodyFocus.requestFocus() }
                }
            }
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; closeFocus.requestFocus() }
    }
}

@Composable internal fun LiveProgrammePanel(media: Media?, close: () -> Unit, requestNotifications: () -> Unit,
    initialUrl: String = "", initialGuide: EpgGuide? = null, inPlayer: Boolean = false,
    initialProgrammeIndex: ProgrammeCalendarIndex? = null,
    onPlayCatchup: ((Programme, String) -> Unit)? = null) {
    val context = LocalContext.current; val app = context.applicationContext as FreedeskApplication
    val scope = rememberCoroutineScope(); val inputMode = LocalInputModeManager.current.inputMode
    val cache = remember { app.epgCache }
    var source by remember(media?.sourceId) { mutableStateOf<Source?>(null) }
    var guide by remember(media?.id, initialUrl) { mutableStateOf(initialGuide) }; var message by remember { mutableStateOf("") }
    var bookingMessage by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }; var busy by remember { mutableStateOf(false) }; var loading by remember { mutableStateOf(true) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }; var details by remember { mutableStateOf<Programme?>(null) }
    var selected by remember { mutableStateOf<Programme?>(null) }; var reminders by remember { mutableStateOf(emptyList<ProgrammeReminder>()) }
    var detailRequest by remember { mutableStateOf<Job?>(null) }
    val closeFocus = remember { FocusRequester() }; val rowFocus = remember { FocusRequester() }
    val bookingFocus = remember { FocusRequester() }
    var focusRegion by remember { mutableStateOf("initial") }
    var userNavigating by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    suspend fun readSource(): Source? = withContext(Dispatchers.IO) { media?.let { app.library.source(it.sourceId) } }
    fun matchesSource(expected: Source?, current: Source?): Boolean =
        expected != null && expected.kind == -1 && expected.enabled && media?.domain == "live" &&
            current?.copy(health = "", checkedAt = 0) == expected.copy(health = "", checkedAt = 0)
    suspend fun valid(expected: Source?): Boolean = expected != null && matchesSource(expected, readSource())
    var url by remember(media?.sourceId, initialUrl) { mutableStateOf(initialUrl) }
    val mapping = remember(media?.id, url) { context.getSharedPreferences("epg-mapping", android.content.Context.MODE_PRIVATE).getString(stableId(media?.id.orEmpty(), url), "").orEmpty() }
    var requestedDate by remember(media?.id, url, mapping) { mutableStateOf<LocalDate?>(null) }
    val zone = ZoneId.systemDefault()
    val clock = remember(zone) { DateTimeFormatter.ofPattern("HH:mm").withZone(zone) }
    val schedule = remember(guide, media, mapping) { guide?.let { data -> media?.let { data.schedule(it, mapping) } }.orEmpty() }
    val programmeIndex = remember(schedule, zone, initialProgrammeIndex) {
        initialProgrammeIndex?.takeIf { it.matches(schedule, zone) } ?: ProgrammeCalendarIndex(schedule, zone)
    }
    val calendar = remember(programmeIndex, now, requestedDate) { programmeIndex.calendar(now, requestedDate) }
    val shown = calendar.rows
    LaunchedEffect(media?.id, media?.sourceId, retry) {
        detailRequest?.cancel()
        message = ""; details = null; loading = true
        try {
            val current = readSource()
            val expected = source ?: current.also { source = it; if (url.isBlank()) url = it?.epgUrl.orEmpty() }
            require(matchesSource(expected, current)) { "来源已变化，请返回频道列表" }
            if (retry == 0 && initialGuide != null && url.isNotBlank()) return@LaunchedEffect
            if (url.isBlank()) {
                val cachedPage = LiveCatalogCache.peek(requireNotNull(expected))
                val discovered = if (cachedPage != null && cachedPage.epgUrl.isNotBlank()) {
                    cachedPage.epgUrl
                } else {
                    withTimeout(20_000) { CatalogRepository(context).page(requireNotNull(expected)).epgUrl }
                }
                require(valid(expected)); url = discovered
            }
            if (url.isBlank()) { message = "未配置节目单，可在直播频道页设置XMLTV地址"; return@LaunchedEffect }
            val cached = withContext(Dispatchers.IO) { cache.read(url) }
            require(valid(expected))
            if (cached != null && guide == null) { guide = cached.guide; message = "节目单缓存 · ${programmeTime(cached.fetchedAt)}" }
            if (retry == 0 && cached != null && EpgCache.fresh(cached.fetchedAt, System.currentTimeMillis())) return@LaunchedEffect
            val loaded = CatalogRepository(context).fetchEpg(url)
            require(valid(expected))
            val saved = withContext(Dispatchers.IO) { runCatching { cache.write(url, loaded) }.isSuccess }
            require(valid(expected)); guide = loaded.guide; message = "节目单已更新" + if (saved) "" else " · 缓存保存失败"
        } catch (cancelled: CancellationException) {
            if (cancelled is TimeoutCancellationException) message = "节目单读取超时，频道仍可播放" else throw cancelled
        }
        catch (_: Exception) { message = if (!valid(source)) "来源已变化，请返回频道列表" else if (guide != null) "刷新失败，继续使用缓存；频道仍可播放" else "节目单读取失败，频道仍可播放" }
        finally { loading = false }
    }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); reminders = withContext(Dispatchers.IO) { app.reminders.all() }; delay(30_000) } }
    fun changeBooking(programme: Programme) {
        if (busy || media == null) return
        val expected = source
        val id = ProgrammeReminder.id(media, programme); val booked = reminders.any { it.id == id && it.status == "pending" }
        busy = true; bookingMessage = ""
        scope.launch {
            try {
                if (!valid(expected)) { bookingMessage = "来源已变化，请返回频道列表"; return@launch }
                if (!booked && !withContext(Dispatchers.IO) { app.reminders.canNotify() }) {
                    requestNotifications(); bookingMessage = "请允许节目通知后再次预约"; return@launch
                }
                reminders = withContext(NonCancellable + Dispatchers.IO) {
                    require(valid(expected))
                    if (booked) app.reminders.cancel(id) else {
                        app.reminders.book(media, programme)
                        if (!valid(expected)) { app.reminders.cancel(id); error("来源已变化") }
                    }
                    app.reminders.all()
                }
                bookingMessage = if (booked) "已取消预约" else "已预约提醒"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { bookingMessage = "预约保存失败，请核对来源及通知设置后重试" }
            finally { busy = false }
        }
    }
    fun openDetails(row: Programme, origin: String) {
        val expected = source
        detailRequest?.cancel()
        detailRequest = scope.launch {
            if (valid(expected)) {
                userNavigating = false; focusRegion = origin; selected = row; bookingMessage = ""; details = row
            } else message = "来源已变化，请返回频道列表"
        }
    }
    val programme = details
    if (programme != null) {
        val liveUrl = media?.lines?.firstOrNull()?.episodes?.firstOrNull()?.url.orEmpty()
        val catchupSpec = media?.let { LiveCatchupAndProtocol.CatchupSpec(it.catchup, it.catchupSource, it.catchupDays) }
        val catchupUrl = if (programme.start < now && !programme.current(now) && catchupSpec != null && onPlayCatchup != null) {
            LiveCatchupAndProtocol.buildCatchupUrl(liveUrl, catchupSpec, programme.start, programme.end)
        } else null
        ProgrammeDetailsDialog(
            programme = programme,
            now = now,
            booked = media?.let { m -> reminders.any { it.id == ProgrammeReminder.id(m, programme) && it.status == "pending" } } == true,
            busy = busy,
            message = bookingMessage,
            canBook = media != null,
            catchupUrl = catchupUrl,
            onPlayCatchup = if (!catchupUrl.isNullOrBlank() && onPlayCatchup != null) {
                {
                    details = null
                    onPlayCatchup(programme, catchupUrl)
                }
            } else null,
            close = { if (!busy) details = null },
            toggleBooking = { changeBooking(programme) },
        )
    }
    else LiveSidePanel(media?.title.orEmpty(), inPlayer, { if (!busy) close() }, .45f) {
        val display = LocalTvDisplay.current
        Column(Modifier.fillMaxSize().onPreviewKeyEvent {
            userNavigating = it.type == KeyEventType.KeyDown
            if (it.type == KeyEventType.KeyDown && focusRegion == "initial") focusRegion = "close"
            false
        }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("节目单", fontSize = 28.sp, color = Ink)
            Text(media?.title.orEmpty(), fontSize = 16.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (loading || message.isNotBlank()) Text(if (loading) "正在读取节目单…" else message, fontSize = 14.sp, color = Muted, maxLines = 2)
            if (calendar.day != null) {
                val dayIndex = calendar.days.indexOf(calendar.day)
                fun selectDate(day: LocalDate) { focusRegion = "date"; requestedDate = day; selected = null }
                val quickDates = inPlayer && !display.largeText && calendar.days.size > 1
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (quickDates) TvAction("上一节目日期", enabled = dayIndex > 0, compact = true) {
                        calendar.days.getOrNull(dayIndex - 1)?.let(::selectDate)
                    }
                    ProgrammeDateSelector(calendar, zone, Modifier.weight(1f).onFocusChanged { if (it.isFocused && userNavigating) focusRegion = "date" },
                        onOpen = { userNavigating = false; focusRegion = "date" },
                        today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().takeIf { inPlayer }, select = ::selectDate)
                    if (quickDates) TvAction("下一节目日期", enabled = dayIndex < calendar.days.lastIndex, compact = true) {
                        calendar.days.getOrNull(dayIndex + 1)?.let(::selectDate)
                    }
                }
            }
            val target = programmeFocusIndex(shown, selected, now)
            LaunchedEffect(calendar.day) {
                if (requestedDate != null && calendar.day != null && requestedDate != calendar.day) requestedDate = calendar.day
                if (focusRegion == "date" && shown.isNotEmpty()) list.scrollToItem(target)
            }
            LaunchedEffect(shown, inputMode, loading) {
                if (shown.isEmpty() && !loading && focusRegion in setOf("initial", "row", "date", "booking")) { focusRegion = "close"; withFrameNanos { }; closeFocus.requestFocus() }
                else if (focusRegion == "booking" && inputMode == InputMode.Keyboard && shown.any { it.start > now }) {
                    withFrameNanos { }; bookingFocus.requestFocus()
                }
                else if (focusRegion == "initial" || focusRegion == "row" && inputMode == InputMode.Keyboard) {
                    if (shown.isNotEmpty()) {
                        withFrameNanos { }
                        if (focusRegion in setOf("initial", "row")) {
                            if (list.layoutInfo.visibleItemsInfo.none { it.index == target }) list.scrollToItem(target)
                            withFrameNanos { }; if (focusRegion in setOf("initial", "row")) {
                                selected = shown[target]; focusRegion = "row"; if (requestedDate == null) requestedDate = calendar.day
                                rowFocus.requestFocus()
                            }
                        }
                    }
                    else if (focusRegion == "initial") { withFrameNanos { }; closeFocus.requestFocus() }
                }
            }
            val next = shown.firstOrNull { it.start > now }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(shown, key = { _, row -> stableId(row.channel, row.start.toString(), row.end.toString(), row.title, row.description) }) { index, row ->
                    val booked = media?.let { m -> reminders.any { it.id == ProgrammeReminder.id(m, row) && it.status == "pending" } } == true
                    val current = row.current(now)
                    val catchupSpec = media?.let { LiveCatchupAndProtocol.CatchupSpec(it.catchup, it.catchupSource, it.catchupDays) }
                    val canCatchup = !current && row.start < now && onPlayCatchup != null && catchupSpec?.supported == true
                    val status = when {
                        current -> "正在播"
                        canCatchup -> "▶ 回看"
                        booked -> "已预约"
                        row == next -> "接下来"
                        else -> ""
                    }
                    TvAction(row.title, Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .then(if (index == target) Modifier.focusRequester(rowFocus) else Modifier).onFocusChanged {
                            if (it.isFocused && userNavigating) { selected = row; focusRegion = "row"; if (requestedDate == null) requestedDate = calendar.day }
                        }, supportingText = if (display.largeText) listOf(programmeTime(row.start), status).filter(String::isNotBlank).joinToString(" · ") else "",
                        endLabel = status.takeUnless { display.largeText }, contentAlignment = Alignment.CenterStart, showIcon = false,
                        leadingText = if (display.largeText) "" else clock.format(Instant.ofEpochMilli(row.start)), listRow = true,
                        progress = if (current) watchProgress(now - row.start, row.end - row.start) else null) { openDetails(row, "row") }
                }
                if (!loading && shown.isEmpty() && guide != null) item { Text("暂无匹配节目；可在直播频道页匹配频道，播放保持不变", color = Muted) }
                if (url.isNotBlank()) item("refresh") { TvAction("刷新节目单", Modifier.onFocusChanged { if (it.isFocused && userNavigating) focusRegion = "refresh" }) {
                    focusRegion = "refresh"; if (!loading && !busy) retry++
                } }
            }
            val upcoming = selected?.takeIf { it.start > now && it in shown } ?: next
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (inPlayer && upcoming != null) TvAction("预约节目", Modifier.focusRequester(bookingFocus)
                    .onFocusChanged { if (it.isFocused && userNavigating) focusRegion = "booking" }) {
                    openDetails(upcoming, "booking")
                }
                if (!display.television || inputMode == InputMode.Touch || shown.isEmpty())
                    TvAction("关闭节目单", Modifier.focusRequester(closeFocus).onFocusChanged { if (it.isFocused && userNavigating) focusRegion = "close" }) { if (!busy) close() }
                else Text("返回键关闭", Modifier.align(Alignment.CenterVertically), fontSize = 14.sp, color = Muted)
            }
        }
    }
}
