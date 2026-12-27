package com.freedesk.tv

import kotlin.coroutines.coroutineContext
import android.app.Application
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val HOME_HISTORY_PREVIEW_DELAY_MS = 150L

/** Compose 强稳定列表快照包装：防止 List 参数导致 MediaGrid 等重组件失去 Skippable 能力。 */
@androidx.compose.runtime.Immutable
data class StableList<T>(val items: List<T> = emptyList()) : List<T> by items

@androidx.compose.runtime.Immutable
data class NavigationUiState(
    val page: String = "首页",
    val detail: Media? = null,
    val activeRepository: String? = null,
    val enabledRepositories: Set<String>? = null,
    val repositories: List<LibraryStore.RepositoryChoice> = emptyList(),
    val sources: List<Source> = emptyList(),
)

@androidx.compose.runtime.Immutable
data class CatalogUiState(
    val selectedSource: String = "",
    val selectedSourceDigest: String = "",
    val categories: List<Category> = emptyList(),
    val category: String = "",
    val items: List<Media> = emptyList(),
    val sourceFilters: Map<String, List<CatalogFilter>> = emptyMap(),
    val selectedFilters: Map<String, String> = emptyMap(),
    val catalogColumns: Int = 4,
    val catalogNextPage: Int = 1,
    val catalogHasMore: Boolean = false,
    val catalogLoadingMore: Boolean = false,
    val catalogRestoring: Boolean = false,
    val catalogAppendError: String = "",
    val catalogRoute: String = "",
    val catalogAnchor: String = "",
    val catalogAnchorIndex: Int = -1,
    val catalogAnchorSource: String = "",
    val catalogAnchorGroupIndex: Int = -1,
    val pageNumber: Int = 1,
    val pageCount: Int = 1,
    val pageCountKnown: Boolean = true,
    val catalogPaginated: Boolean = true,
)

@androidx.compose.runtime.Immutable
data class PersonalUiState(
    val favorites: List<Media> = emptyList(),
    val history: List<History> = emptyList(),
    val music: List<Media> = emptyList(),
    val searches: List<String> = emptyList(),
    val searchText: String = "",
    val searchStatuses: List<SearchSourceStatus> = emptyList(),
)

@androidx.compose.runtime.Immutable
data class LiveUiState(
    val epg: EpgGuide? = null,
    val epgUrl: String = "",
    val epgMessage: String = "未配置节目单",
    val epgFetchedAt: Long = 0L,
    val epgLastAttempt: Long = 0L,
    val epgRefreshing: Boolean = false,
    val liveAnchor: String = "",
    val reminderNavigation: Int = 0,
)

@androidx.compose.runtime.Immutable
data class OverlayDialogState(
    val importPreview: ImportResult? = null,
    val importReturnTarget: String = "",
    val importHasParent: Boolean = false,
    val importChain: List<String> = emptyList(),
    val repositoryDeletion: LibraryStore.RepositoryDeletion? = null,
    val revisionHistory: LibraryStore.RevisionHistory? = null,
    val revisionRestore: LibraryStore.RevisionRestore? = null,
    val runtimePreview: Pair<String, RuntimeInspection>? = null,
    val runtimeBatchPreflight: RuntimeBatchPreflightState? = null,
    val migrationPreview: MigrationPreview? = null,
    val migrationUndoPreview: MigrationUndoPreview? = null,
    val panConfigPrompt: PanConfigRequest? = null,
    val actionQrDialog: Pair<String, String>? = null,
)

@androidx.compose.runtime.Immutable
data class ChromeStatusState(
    val busy: Boolean = false,
    val message: String = "",
    val sourceBatch: SourceBatchProgress? = null,
    val batchUndoCount: Int = 0,
    val sourceBatchHistoryPhase: SourceBatchHistoryPhase = SourceBatchHistoryPhase.READY,
    val migrationUndoAvailable: Boolean = false,
    val updateProgress: Int = -1,
    val updateReady: Pair<String, String>? = null,
    val updateOffer: UpdateOffer? = null,
)

@androidx.compose.runtime.Immutable
data class AppState(
    val page: String = "首页", val sources: List<Source> = emptyList(), val selectedSource: String = "",
    val activeRepository: String? = null,
    val enabledRepositories: Set<String>? = null,
    val repositories: List<LibraryStore.RepositoryChoice> = emptyList(),
    val categories: List<Category> = emptyList(), val category: String = "", val items: List<Media> = emptyList(),
    val sourceFilters: Map<String, List<CatalogFilter>> = emptyMap(), val selectedFilters: Map<String, String> = emptyMap(),
    val selectedSourceDigest: String = "",
    val catalogColumns: Int = 4, val catalogNextPage: Int = 1,
    val catalogHasMore: Boolean = false, val catalogLoadingMore: Boolean = false, val catalogRestoring: Boolean = false,
    val catalogAppendError: String = "", val catalogRoute: String = "",
    val catalogAnchor: String = "",
    val catalogAnchorIndex: Int = -1,
    val catalogAnchorSource: String = "", val catalogAnchorGroupIndex: Int = -1,
    val detail: Media? = null, val favorites: List<Media> = emptyList(), val history: List<History> = emptyList(),
    val music: List<Media> = emptyList(), val searches: List<String> = emptyList(),
    val busy: Boolean = false, val message: String = "", val pageNumber: Int = 1, val pageCount: Int = 1,
    val pageCountKnown: Boolean = true, val catalogPaginated: Boolean = true,
    val importPreview: ImportResult? = null, val importReturnTarget: String = "", val importHasParent: Boolean = false, val searchText: String = "",
    val repositoryDeletion: LibraryStore.RepositoryDeletion? = null,
    val revisionHistory: LibraryStore.RevisionHistory? = null,
    val revisionRestore: LibraryStore.RevisionRestore? = null,
    val searchStatuses: List<SearchSourceStatus> = emptyList(),
    val runtimePreview: Pair<String, RuntimeInspection>? = null,
    val runtimeBatchPreflight: RuntimeBatchPreflightState? = null,
    val sourceBatch: SourceBatchProgress? = null, val batchUndoCount: Int = 0,
    val sourceBatchHistoryPhase: SourceBatchHistoryPhase = SourceBatchHistoryPhase.READY,
    val epg: EpgGuide? = null, val epgUrl: String = "", val epgMessage: String = "未配置节目单",
    val epgFetchedAt: Long = 0, val epgLastAttempt: Long = 0, val epgRefreshing: Boolean = false,     val liveAnchor: String = "", val reminderNavigation: Int = 0,
    val importChain: List<String> = emptyList(), val revisions: Map<String, Int> = emptyMap(),
    val migrationPreview: MigrationPreview? = null, val migrationUndoPreview: MigrationUndoPreview? = null,
    val migrationUndoAvailable: Boolean = false, val updateProgress: Int = -1, val updateReady: Pair<String, String>? = null, val updateOffer: UpdateOffer? = null,
    val panConfigPrompt: PanConfigRequest? = null,
    val actionQrDialog: Pair<String, String>? = null
) {
    val enabledRepositoryOrigins: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        enabledRepositories ?: listOfNotNull(activeRepository).toSet()
    }
    val contentSources: List<Source> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        sources.filter { it.origin in enabledRepositoryOrigins }
    }
}

@androidx.compose.runtime.Immutable
data class RuntimeBatchGroup(
    val key: String,
    val packageUrl: String,
    val displayName: String,
    val profile: Profile,
    val sha256: String,
    val bytes: Int,
    val tierLabel: String,
    val riskHint: String,
    val nativeSummary: String,
    val executableSources: List<Source>,
    val alreadyApprovedCount: Int,
    val incompatibleSources: List<Pair<Source, String>>,
    val networkError: String = "",
) {
    val pendingApproveSources: List<Source> get() = executableSources.filter {
        !(it.runtimeApproved && it.runtimeSha256 == sha256)
    }
}

@androidx.compose.runtime.Immutable
data class RuntimeBatchPreflightState(
    val running: Boolean = false,
    val totalPackages: Int = 0,
    val completedPackages: Int = 0,
    val totalDynamicSources: Int = 0,
    val currentScopeOnly: Boolean = false,
    val groups: List<RuntimeBatchGroup> = emptyList(),
    val showDialog: Boolean = false,
    val cancelled: Boolean = false,
)

/** 为无法持久授权的本地导入文件生成确定性私有文件名，使用 SHA-256 避免 32 位哈希冲突。 */
internal fun stagedLocalImportFileName(uriText: String, content: String): String {
    val trimmed = content.removePrefix("\uFEFF").trimStart()
    val ext = when {
        trimmed.startsWith("{") || trimmed.startsWith("//") || trimmed.startsWith("/*") -> "json"
        trimmed.startsWith("#EXTM3U", ignoreCase = true) || trimmed.contains("#EXTINF", ignoreCase = true) -> "m3u"
        else -> "txt"
    }
    return "${stableId(uriText)}.$ext"
}

/** Preserve source order within each group, giving the current repository priority for the same media type. */
internal fun homeBrowseSource(available: List<Source>, activeRepository: String?): Source? =
    available.firstOrNull { it.kind != -1 && it.origin == activeRepository }
        ?: available.firstOrNull { it.kind != -1 }
        ?: available.firstOrNull { it.origin == activeRepository }
        ?: available.firstOrNull()

class AppModel internal constructor(application: Application, private val store: LibraryStore,
    private val repositoryPreferences: android.content.SharedPreferences,
    private val vodPreferences: android.content.SharedPreferences = application.getSharedPreferences("vod-page", android.content.Context.MODE_PRIVATE)) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, (application as FreedeskApplication).library,
        application.getSharedPreferences("repository-scope", android.content.Context.MODE_PRIVATE))
    private val repository by lazy(LazyThreadSafetyMode.PUBLICATION) { CatalogRepository(application) }
    private val catalogPageCache = CatalogPageCache()
    private val runtimeSessionCache = RuntimeCatalogSessionCache()
    private val detailSessionCache = VodDetailSessionCache()
    private val catalogDiskCache by lazy(LazyThreadSafetyMode.PUBLICATION) { VodCatalogDiskCache(java.io.File(application.cacheDir, "vod-catalog-swr-v1")) }
    private val runtimeDiskCache by lazy(LazyThreadSafetyMode.PUBLICATION) { RuntimeCatalogDiskCache(java.io.File(application.cacheDir, "runtime-catalog-swr-v1")) }
    private val initialRepository = repositoryPreferences.getString("origin", null)
    private val initialEnabledRepositories = repositoryPreferences.getStringSet("enabled_origins", null)?.toSet()
        ?: listOfNotNull(initialRepository).toSet()
    private var runtimePending: Pair<Source, RuntimeInspection>? = null
    private var runtimeRequest: Job? = null
    private var runtimeBatchJob: Job? = null
    private var pendingImport: Triple<String, String, String>? = null // origin, repository name, raw text
    private var pendingLocalFile: Pair<java.io.File, ByteArray>? = null
    private val importResolved = mutableMapOf<String, String>()
    private data class ImportFrame(val pending: Triple<String, String, String>, val preview: ImportResult,
                                   val chain: List<String>, val resolved: Map<String, String>, val entryUrl: String)
    private val importParents = mutableListOf<ImportFrame>()
    private fun clearImportContext() { pendingImport = null; pendingLocalFile = null; importResolved.clear(); importParents.clear() }
    fun backImport() {
        if (mutable.value.busy) return
        if (importParents.isEmpty()) { dismissImport(); return }
        cancel()
        val parent = importParents.removeAt(importParents.lastIndex)
        pendingImport = parent.pending
        importResolved.clear(); importResolved.putAll(parent.resolved)
        mutable.update { it.copy(importPreview = parent.preview, importChain = parent.chain,
            importReturnTarget = parent.entryUrl, importHasParent = importParents.isNotEmpty(), message = "") }
    }
    private var pendingMigration: String? = null
    private val epgCache by lazy(LazyThreadSafetyMode.PUBLICATION) { (application as FreedeskApplication).epgCache }
    private val mutable = MutableStateFlow(AppState(activeRepository = initialRepository, enabledRepositories = initialEnabledRepositories))
    val state = mutable.asStateFlow()

    /** 6 域不可变派生 StateFlow：保持内部单一原子更新源零状态撕裂，同时为按域订阅页面提供 distinctUntilChanged 重组隔离。 */
    val navigationState: StateFlow<NavigationUiState> by lazy {
        state.map {
            NavigationUiState(it.page, it.detail, it.activeRepository, it.enabledRepositories, it.repositories, it.sources)
        }.distinctUntilChanged().stateIn(
            viewModelScope, SharingStarted.Eagerly,
            mutable.value.let { NavigationUiState(it.page, it.detail, it.activeRepository, it.enabledRepositories, it.repositories, it.sources) },
        )
    }
    val catalogState: StateFlow<CatalogUiState> by lazy {
        state.map {
            CatalogUiState(
                it.selectedSource, it.selectedSourceDigest, it.categories, it.category, it.items,
                it.sourceFilters, it.selectedFilters, it.catalogColumns, it.catalogNextPage,
                it.catalogHasMore, it.catalogLoadingMore, it.catalogRestoring, it.catalogAppendError,
                it.catalogRoute, it.catalogAnchor, it.catalogAnchorIndex, it.catalogAnchorSource,
                it.catalogAnchorGroupIndex, it.pageNumber, it.pageCount, it.pageCountKnown, it.catalogPaginated,
            )
        }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, CatalogUiState())
    }
    val personalState: StateFlow<PersonalUiState> by lazy {
        state.map {
            PersonalUiState(it.favorites, it.history, it.music, it.searches, it.searchText, it.searchStatuses)
        }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, PersonalUiState())
    }
    val liveState: StateFlow<LiveUiState> by lazy {
        state.map {
            LiveUiState(it.epg, it.epgUrl, it.epgMessage, it.epgFetchedAt, it.epgLastAttempt, it.epgRefreshing, it.liveAnchor, it.reminderNavigation)
        }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, LiveUiState())
    }
    val overlayState: StateFlow<OverlayDialogState> by lazy {
        state.map {
            OverlayDialogState(
                it.importPreview, it.importReturnTarget, it.importHasParent, it.importChain,
                it.repositoryDeletion, it.revisionHistory, it.revisionRestore, it.runtimePreview,
                it.runtimeBatchPreflight, it.migrationPreview, it.migrationUndoPreview,
                it.panConfigPrompt, it.actionQrDialog,
            )
        }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, OverlayDialogState())
    }
    val chromeState: StateFlow<ChromeStatusState> by lazy {
        state.map {
            ChromeStatusState(
                it.busy, it.message, it.sourceBatch, it.batchUndoCount, it.sourceBatchHistoryPhase,
                it.migrationUndoAvailable, it.updateProgress, it.updateReady, it.updateOffer,
            )
        }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, ChromeStatusState())
    }
    private var request: Job? = null
    private var detailJob: Job? = null
    private var detailGeneration = 0L
    private var updateJob: Job? = null
    private var updateGeneration = 0L
    private var vodRestoreRequest: Job? = null
    private var sourceBatchJob: Job? = null
    private var sourceBatchGeneration = 0L
    private var batchMutationJob: Job? = null
    private var generation = 0L
    private var libraryGeneration = 0L
    private data class SourceRefreshKey(val version: Long, val origin: String?, val enabledOrigins: Set<String>?)
    private var sourceRequest: Job? = null
    private var loadedSourceKey: SourceRefreshKey? = null
    private var requestedSourceKey: SourceRefreshKey? = null
    private var sourceBatchRestore: Job? = null
    private var loadedSourceBatchVersion: Long? = null
    private var requestedSourceBatchVersion: Long? = null
    private var personalGeneration = 0L
    private var personalRequest: Job? = null
    private var requestedPersonalVersion: PersonalDataVersion? = null
    private var loadedPersonalVersion: PersonalDataVersion? = null
    private var musicGeneration = 0L
    private var musicRequest: Job? = null
    private var requestedMusicVersion: Long? = null
    private var loadedMusicVersion: Long? = null
    private var catalogLoadedAt = 0L
    private var catalogFocus = "" to -1
    fun catalogFocused(id: String, index: Int) { catalogFocus = id to index }
    private fun rememberCatalogBrowse() {
        val state = mutable.value
        if (state.page != "影视" || state.busy || state.catalogLoadingMore || state.catalogAppendError.isNotBlank()) return
        val source = state.sources.firstOrNull { it.id == state.selectedSource && it.configDigest == state.selectedSourceDigest } ?: return
        val focus = catalogFocus.takeIf { pair -> state.items.any { it.id == pair.first } } ?: (state.catalogAnchor to state.catalogAnchorIndex)
        val snapshot = CatalogBrowseSnapshot(source, state.enabledRepositoryOrigins.toSet(), state.category,
            state.selectedFilters.toMap(), CatalogPage(state.categories, state.items, state.pageNumber, state.pageCount,
                sourceFilters = state.sourceFilters, pageCountKnown = state.pageCountKnown), state.catalogNextPage, state.catalogHasMore, state.catalogRoute,
            focus.first, focus.second, catalogLoadedAt)
        if (source.kind == 3) runtimeSessionCache.rememberBrowse(snapshot)
        else catalogPageCache.rememberBrowse(snapshot)
    }
    private data class LiveBrowseSnapshot(val source: Source, val items: List<Media>, val epgUrl: String, val anchor: String)
    private var liveBrowse: LiveBrowseSnapshot? = null
    private fun rememberLiveBrowse() {
        val current = mutable.value
        if (current.page != "直播") return
        val source = current.sources.firstOrNull { it.id == current.selectedSource && it.kind == -1 && it.enabled && it.origin in current.enabledRepositoryOrigins && it.configDigest == current.selectedSourceDigest }
        if (source == null || source.epgUrl.isNotBlank() && current.epgUrl.isNotBlank() && source.epgUrl != current.epgUrl) { liveBrowse = null; return }
        liveBrowse = LiveBrowseSnapshot(source, current.items, current.epgUrl, current.liveAnchor)
    }
    private fun restoreLiveBrowse() {
        val saved = liveBrowse ?: return
        val token = generation
        viewModelScope.launch {
        val current = withContext(Dispatchers.IO) { store.source(saved.source.id) }
        if (token != generation || mutable.value.page != "直播") return@launch
        if (current == null || current.kind != -1 || !current.enabled || current.origin !in mutable.value.enabledRepositoryOrigins || current.copy(health = "", checkedAt = 0) != saved.source.copy(health = "", checkedAt = 0)) {
            liveBrowse = null; return@launch
        }
        if (saved.items.isEmpty()) { browse(current, liveAnchor = saved.anchor); return@launch }
        mutable.update { it.copy(selectedSource = current.id, selectedSourceDigest = current.configDigest, items = saved.items,
            epgUrl = saved.epgUrl, epg = null, epgFetchedAt = 0, epgLastAttempt = 0,
            epgMessage = if (saved.epgUrl.isBlank()) "未配置节目单" else "正在恢复节目单…", liveAnchor = saved.anchor) }
        if (saved.epgUrl.isNotBlank()) runRequest { token -> loadEpg(saved.epgUrl, token) }
        }
    }
    init {
        refreshSources()
        refreshPersonal()
        viewModelScope.launch { restorePlaybackRoute() }
        // 延迟恢复预约与预热动态源，避免冷启动首帧期间抢占 SQLite 锁与 ARMv7 CPU。
        viewModelScope.launch(Dispatchers.IO) {
            delay(700L)
            runCatching { (application as FreedeskApplication).reminders.restore() }
        }
        // 首页首帧稳定后延迟 1000ms 后台静默预热 :sources 进程及当前仓共用保护壳（避免首次切入 4K 子源冷启卡顿）
        viewModelScope.launch {
            delay(1_000L)
            val dynamicSources = mutable.value.contentSources.filter { it.enabled && it.kind == 3 && it.runtimeApproved }
            if (dynamicSources.isNotEmpty()) {
                val preferred = dynamicSources.firstOrNull { !isPanConfigSource(it) && it.name.contains("4k", ignoreCase = true) }
                    ?: dynamicSources.firstOrNull { !isPanConfigSource(it) }
                    ?: dynamicSources.first()
                (application as FreedeskApplication).sourceRuntime.warmup(preferred)
            }
        }
    }

    private suspend fun restorePlaybackRoute() {
        val app = getApplication<Application>()
        val saved = withContext(Dispatchers.IO) {
            val snapshot = PlaybackRestoreStore.snapshot(app)?.takeIf { it.fresh() } ?: return@withContext null
            val route = PlaybackRestoreStore.route(app) ?: return@withContext null
            val history = store.history(snapshot.mediaId) ?: return@withContext null
            if (history.episode != snapshot.episodeName || history.line != snapshot.lineName || snapshot.episode(history.media) == null) return@withContext null
            if (snapshot.sourceId !in setOf("local", "nas", "webdav")) {
                val source = store.source(snapshot.sourceId) ?: return@withContext null
                if (!source.enabled || !source.supported || source.configDigest != snapshot.sourceDigest) return@withContext null
                val enabled = repositoryPreferences.getStringSet("enabled_origins", null)
                if (enabled != null && source.origin !in enabled) return@withContext null
                if (enabled == null) repositoryPreferences.edit().putStringSet("enabled_origins", setOf(source.origin)).commit()
            }
            val routeSource = route.sourceId.takeIf(String::isNotBlank)?.let(store::source)
            val validRouteSource = routeSource?.takeIf { it.enabled && it.supported && it.configDigest == route.sourceDigest }
            Triple(route, validRouteSource, store.preferredRepository())
        } ?: return

        val (route, source, preferred) = saved
        if (mutable.value.page != "首页" || mutable.value.selectedSource.isNotBlank()) return
        val activeRepository = source?.origin ?: preferred ?: mutable.value.activeRepository
        if (source != null) repositoryPreferences.edit().putString("origin", source.origin).apply()
        mutable.update { current -> current.copy(page = route.page, activeRepository = activeRepository,
            sourceBatchHistoryPhase = sourceBatchPhaseOnEntry(route.page, current),
            enabledRepositories = repositoryPreferences.getStringSet("enabled_origins", null)?.toSet() ?: current.enabledRepositoryOrigins,
            selectedSource = source?.id.orEmpty(), selectedSourceDigest = source?.configDigest.orEmpty(),
            category = if (source?.kind == -1) "" else route.category,
            pageNumber = if (source?.kind == -1) 1 else route.pageNumber,
            liveAnchor = route.liveAnchor, detail = null, items = emptyList(), categories = emptyList(),
            sourceFilters = emptyMap(), selectedFilters = emptyMap(), epg = null, epgUrl = "", epgMessage = "未配置节目单") }
        if (route.page == "来源") refreshSources(force = false)
        if (source != null && route.page in setOf("影视", "直播")) {
            browse(source, if (source.kind == -1) "" else route.category,
                if (source.kind == -1) 1 else route.pageNumber, liveAnchor = route.liveAnchor, restoreCategory = true)
        }
    }

    fun refresh() { refreshSources(); refreshPersonal(); refreshMusic() }
    private fun sourceRefreshKey() = SourceRefreshKey(store.sourceDataVersion, repositoryPreferences.getString("origin", null),
        repositoryPreferences.getStringSet("enabled_origins", null)?.toSet())

    private fun refreshSources(force: Boolean = true) {
        val key = sourceRefreshKey()
        if (!force && loadedSourceKey == key) {
            restoreSourceBatch()
            return
        }
        if (!force && sourceRequest?.isActive == true && requestedSourceKey == key) return
        sourceRequest?.cancel()
        val revision = ++libraryGeneration
        requestedSourceKey = key
        sourceRequest = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val sources = store.sources()
                val choices = store.repositoryChoices(sources)
                val preferred = store.preferredRepository(choices)
                val knownOrigins = choices.mapTo(mutableSetOf()) { it.origin }
                val fallback = key.origin?.takeIf { it in knownOrigins } ?: preferred
                val enabled = (key.enabledOrigins ?: setOfNotNull(fallback)).intersect(knownOrigins)
                AppState(sources = sources, enabledRepositories = enabled,
                    revisions = store.revisions(), migrationUndoAvailable = MigrationUndo.available(store),
                    activeRepository = fallback, repositories = choices)
            }
            if (revision != libraryGeneration) return@launch
            if (key != sourceRefreshKey()) {
                refreshSources(force = false)
                return@launch
            }
            val enabled = loaded.enabledRepositoryOrigins
            if (key.enabledOrigins != enabled) repositoryPreferences.edit().putStringSet("enabled_origins", enabled).apply()
            loadedSourceKey = key.copy(enabledOrigins = enabled)
            val current = mutable.value
            val selected = loaded.sources.firstOrNull { it.id == current.selectedSource }
            val changed = current.selectedSource.isNotBlank() && current.selectedSourceDigest.isNotBlank() &&
                (selected == null || !selected.enabled || !selected.supported || selected.origin !in enabled || selected.configDigest != current.selectedSourceDigest)
            if (changed) cancel()
            mutable.update { state ->
                // A source reload publishes only source fields.
                val next = state.copy(sources = loaded.sources,
                    revisions = loaded.revisions, migrationUndoAvailable = loaded.migrationUndoAvailable,
                    activeRepository = loaded.activeRepository, enabledRepositories = enabled, repositories = loaded.repositories)
                if (!changed) next else next.copy(selectedSource = "", selectedSourceDigest = "", categories = emptyList(), category = "", items = emptyList(),
                    sourceFilters = emptyMap(), selectedFilters = emptyMap(), detail = null, catalogAnchor = "", catalogAnchorIndex = -1,
                    pageNumber = 1, pageCount = 1, pageCountKnown = true, catalogPaginated = true, epg = null, epgUrl = "", epgMessage = "未配置节目单", epgFetchedAt = 0, epgLastAttempt = 0, liveAnchor = "")
            }
            restoreSourceBatch()
        }
    }
    private fun restoreSourceBatch() {
        val current = mutable.value
        val version = loadedSourceKey?.version ?: return
        if (current.page != "来源" || current.sourceBatch?.running == true || store.sourceDataVersion != version) return
        if (loadedSourceBatchVersion == version ||
            (sourceBatchRestore?.isActive == true && requestedSourceBatchVersion == version)) return
        sourceBatchRestore?.cancel()
        requestedSourceBatchVersion = version
        mutable.update { it.copy(sourceBatchHistoryPhase = SourceBatchHistoryPhase.LOADING) }
        sourceBatchRestore = viewModelScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    val sourcesById = current.sources.associateBy { it.id }
                    store.sourceBatchProgress(sourcesById) to store.sourceBatchUndo(sourcesById).size
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (mutable.value.sourceBatch?.running == true) return@launch
            if (store.sourceDataVersion != version) {
                if (mutable.value.page == "来源") refreshSources(force = false)
                return@launch
            }
            if (loaded == null) {
                if (mutable.value.page == "来源") mutable.update { it.copy(sourceBatchHistoryPhase = SourceBatchHistoryPhase.FAILED) }
                return@launch
            }
            loadedSourceBatchVersion = version
            mutable.update { it.copy(sourceBatch = loaded.first, batchUndoCount = loaded.second,
                sourceBatchHistoryPhase = SourceBatchHistoryPhase.READY) }
        }
    }
    private fun sourceBatchPhaseOnEntry(page: String, state: AppState): SourceBatchHistoryPhase =
        if (page == "来源" && state.sourceBatch?.running != true && loadedSourceBatchVersion != store.sourceDataVersion)
            SourceBatchHistoryPhase.LOADING else SourceBatchHistoryPhase.READY

    fun retrySourceBatchHistory() { refreshSources(force = false) }
    private fun refreshMusic() {
        val version = store.musicDataVersion
        if (loadedMusicVersion == version ||
            (musicRequest?.isActive == true && requestedMusicVersion == version)) return
        musicRequest?.cancel()
        val revision = ++musicGeneration
        requestedMusicVersion = version
        musicRequest = viewModelScope.launch {
            val rows = withContext(Dispatchers.IO) { store.music() }
            if (revision == musicGeneration) {
                loadedMusicVersion = version
                mutable.update { it.copy(music = rows) }
            }
        }
    }
    internal suspend fun observePersonalChanges() {
        store.personalDataChanges.collect { refreshPersonal() }
    }
    fun refreshPersonal() {
        val version = store.personalDataChanges.value
        val previous = loadedPersonalVersion
        if (previous == version ||
            (personalRequest?.isActive == true && requestedPersonalVersion == version)) return
        val initialRead = personalRequest == null
        personalRequest?.cancel()
        val revision = ++personalGeneration
        requestedPersonalVersion = version
        personalRequest = viewModelScope.launch {
            val (favorites, history, searches) = withContext(Dispatchers.IO) {
                val initialHistory = if (initialRead) store.history() else null
                val preview = initialHistory?.takeIf { rows -> rows.any { it.media.domain == "vod" } }?.let { rows ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        // Start the coalescing window as soon as history is available, even during the first layout.
                        delay(HOME_HISTORY_PREVIEW_DELAY_MS)
                        withContext(Dispatchers.Main) {
                            if (revision == personalGeneration && store.personalDataChanges.value == version &&
                                mutable.value.page == "首页" && mutable.value.history.isEmpty()) {
                                mutable.update { it.copy(history = rows) }
                            }
                        }
                    }
                }
                try {
                    Triple(
                        if (version.favorites != previous?.favorites) store.favorites() else null,
                        initialHistory ?: if (version.history != previous?.history) store.history() else null,
                        if (version.searches != previous?.searches) store.searches() else null,
                    )
                } finally {
                    preview?.cancel()
                }
            }
            if (revision != personalGeneration) return@launch
            if (store.personalDataChanges.value != version) {
                refreshPersonal()
                return@launch
            }
            loadedPersonalVersion = version
            mutable.update {
                it.copy(favorites = favorites ?: it.favorites, history = history ?: it.history,
                    searches = searches ?: it.searches)
            }
            // A replacement read after a concurrent commit still finishes before startup music parsing.
            if (previous == null) refreshMusic()
        }
    }
    fun selectRepository(origin: String) {
        val current = mutable.value
        if (current.repositories.none { it.origin == origin } && current.sources.none { it.origin == origin }) return message("此仓库已不存在，请选择其他仓库")
        val enabled = current.enabledRepositoryOrigins + origin
        repositoryPreferences.edit().putString("origin", origin).putStringSet("enabled_origins", enabled).apply()
        val directory = mutable.value.repositories.any { it.origin == origin && it.warehouses > 0 && it.sources == 0 }
        if (current.activeRepository == origin) {
            mutable.update { it.copy(enabledRepositories = enabled) }
            if (directory) openSavedRepository()
            return
        }
        liveBrowse = null
        cancel()
        clearImportContext()
        mutable.update { it.copy(importPreview = null, importChain = emptyList(), importReturnTarget = "", importHasParent = false) }
        mutable.update { it.copy(activeRepository = origin, enabledRepositories = enabled, selectedSource = "", selectedSourceDigest = "", categories = emptyList(),
            category = "", items = emptyList(), detail = null, sourceFilters = emptyMap(), selectedFilters = emptyMap(),
            catalogAnchor = "", catalogAnchorIndex = -1, catalogAnchorSource = "", catalogAnchorGroupIndex = -1,
            searchStatuses = emptyList(), pageNumber = 1, pageCount = 1, pageCountKnown = true, catalogPaginated = true, epg = null, epgUrl = "", epgMessage = "未配置节目单",
            epgFetchedAt = 0, epgLastAttempt = 0, liveAnchor = "", revisionHistory = null, revisionRestore = null, repositoryDeletion = null, message = "") }
        if (directory) openSavedRepository()
    }
    fun toggleRepository(origin: String) {
        val current = mutable.value
        if (current.repositories.none { it.origin == origin } && current.sources.none { it.origin == origin }) return message("此仓库已不存在，请刷新仓库列表")
        val wasEnabled = origin in current.enabledRepositoryOrigins
        val enabled = if (wasEnabled) current.enabledRepositoryOrigins - origin else current.enabledRepositoryOrigins + origin
        repositoryPreferences.edit().putStringSet("enabled_origins", enabled).apply()
        if (wasEnabled) {
            val selectedOrigin = current.sources.firstOrNull { it.id == current.selectedSource }?.origin
            val selectedSearchOrigins = current.searchStatuses.mapNotNull { status ->
                current.sources.firstOrNull { it.id == status.sourceId }?.origin
            }.toSet()
            if (selectedOrigin == origin || origin in selectedSearchOrigins || current.detail?.sourceId?.let { id -> current.sources.firstOrNull { it.id == id }?.origin == origin } == true) {
                liveBrowse = null
                cancel()
                mutable.update { it.copy(enabledRepositories = enabled, selectedSource = "", selectedSourceDigest = "", categories = emptyList(),
                    category = "", items = emptyList(), detail = null, sourceFilters = emptyMap(), selectedFilters = emptyMap(),
                    searchStatuses = emptyList(), catalogAnchor = "", catalogAnchorIndex = -1, catalogAnchorSource = "", catalogAnchorGroupIndex = -1,
                    pageNumber = 1, pageCount = 1, pageCountKnown = true, catalogPaginated = true, epg = null, epgUrl = "", epgMessage = "未配置节目单", epgFetchedAt = 0,
                    epgLastAttempt = 0, liveAnchor = "", message = "") }
                return
            }
        }
        mutable.update { it.copy(enabledRepositories = enabled, message = "") }
    }
    fun toggleActiveRepository() {
        val origin = mutable.value.activeRepository ?: return message("请先选择仓库")
        toggleRepository(origin)
    }
    fun page(name: String) {
        if (mutable.value.page == name) return
        rememberLiveBrowse()
        rememberCatalogBrowse()
        cancel()
        clearImportContext()
        val saved = if (name == "影视") cachedVodPage() else null
        if (saved != null) {
            catalogLoadedAt = saved.loadedAt
            catalogFocus = saved.anchor to saved.anchorIndex
        }
        mutable.update { it.copy(importPreview = null, importReturnTarget = "", importHasParent = false, page = name, detail = null,
            sourceBatchHistoryPhase = sourceBatchPhaseOnEntry(name, it),
            items = saved?.page?.media ?: emptyList(),
            catalogAnchor = saved?.anchor ?: "",
            catalogAnchorIndex = saved?.anchorIndex ?: -1,
            catalogRestoring = saved != null,
            categories = saved?.page?.categories ?: emptyList(),
            sourceFilters = saved?.page?.sourceFilters ?: emptyMap(),
            selectedFilters = saved?.filters ?: emptyMap(),
            category = saved?.category ?: "",
            selectedSource = saved?.source?.id ?: "",
            selectedSourceDigest = saved?.source?.configDigest ?: "",
            pageNumber = saved?.page?.page ?: 1,
            pageCount = saved?.page?.pageCount ?: 1,
            pageCountKnown = saved?.page?.pageCountKnown ?: true,
            catalogPaginated = saved?.let { isCatalogPaginated(it.source, it.category) } ?: true,
            catalogNextPage = saved?.nextPage ?: 2,
            catalogHasMore = saved?.hasMore ?: false,
            catalogRoute = saved?.route ?: "",
            catalogAppendError = "",
            catalogLoadingMore = false,
            message = "", epg = null, epgUrl = "", epgMessage = "未配置节目单", searchStatuses = emptyList(), importChain = emptyList(),
            revisionHistory = null, revisionRestore = null, repositoryDeletion = null) }
        when (name) {
            "首页", "我的", "搜索" -> refreshPersonal()
            "来源" -> refreshSources(force = false)
            "音乐" -> { refreshMusic(); refreshPersonal() }
            "影视" -> saved?.let(::restoreCachedVodPage)
        }
        if (name == "直播") restoreLiveBrowse()
    }
    fun message(text: String) { mutable.update { it.copy(message = text) } }
    fun cancel() {
        generation++
        request?.cancel()
        detailGeneration++
        detailJob?.cancel()
        detailJob = null
        vodRestoreRequest?.cancel()
        vodRestoreRequest = null
        mutable.update { it.copy(busy = false, epgRefreshing = false, catalogLoadingMore = false, catalogRestoring = false) }
    }
    private fun runDetailRequest(block: suspend (Long) -> Unit) {
        val token = ++detailGeneration
        detailJob?.cancel()
        mutable.update { it.copy(busy = true, message = "") }
        detailJob = viewModelScope.launch {
            try { block(token) }
            catch (e: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                if (detailGeneration == token) message("详情读取超时，请重试")
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (detailGeneration == token) message(e.message?.substringBefore("http")?.take(240)?.ifBlank { "详情加载失败，请重试" } ?: "详情加载失败") }
            finally { if (detailGeneration == token) mutable.update { it.copy(busy = false) } }
        }
    }
    private fun runUpdateRequest(block: suspend (Long) -> Unit) {
        val token = ++updateGeneration
        updateJob?.cancel()
        mutable.update { it.copy(busy = true, message = "") }
        updateJob = viewModelScope.launch {
            try { block(token) }
            catch (e: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                if (updateGeneration == token) message("更新请求超时，请重试")
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (updateGeneration == token) message(e.message?.substringBefore("http")?.take(240)?.ifBlank { "更新操作失败" } ?: "更新操作失败") }
            finally { if (updateGeneration == token) mutable.update { it.copy(busy = false) } }
        }
    }
    private fun runRequest(showBusy: Boolean = true, block: suspend (Long) -> Unit) {
        cancel()
        val token = generation
        mutable.update { it.copy(busy = if (showBusy) true else it.busy, message = if (showBusy) "" else it.message) }
        request = viewModelScope.launch {
            try { block(token) }
            catch (e: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                if (generation == token) message("请求超时，请重试或切换来源")
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == token) message(e.message?.substringBefore("http")?.take(240)?.ifBlank { "请求失败，请检查网络或换来源" } ?: "请求失败") }
            finally { if (generation == token && showBusy) mutable.update { it.copy(busy = false) } }
        }
    }
    private fun isCatalogPaginated(source: Source, category: String): Boolean = when (source.kind) {
        -1 -> false
        3, 4 -> category.isNotBlank()
        else -> true
    }
    private fun computeCatalogHasMore(source: Source, category: String, page: Int, result: CatalogPage): Boolean {
        if (!isCatalogPaginated(source, category) || result.media.isEmpty()) return false
        return if (result.pageCountKnown) page < result.pageCount else true
    }
    fun browse(source: Source, category: String = "", page: Int = 1, liveAnchor: String = "", filters: Map<String, String>? = null, restoreCategory: Boolean = false, refresh: Boolean = false) {
        if (refresh) { catalogPageCache.clear(); runtimeSessionCache.clear(); detailSessionCache.clear(); catalogDiskCache.clear(); runtimeDiskCache.clear() }
        catalogFocus = "" to -1
        val previous = mutable.value
        val sameSource = previous.selectedSource == source.id && previous.selectedSourceDigest == source.configDigest
        // 直播源的频道是每次加载实时抓取的，不落库。重复点选同一源时保留旧列表可以避免闪烁，
        // 但直播地址常带短时效令牌，用户必须能主动丢弃旧列表重新抓取（刷新参数绕过这里）。
        val retainLive = sameSource && source.kind == -1 && !refresh
        val chosen = filters ?: if (sameSource && previous.category == category) previous.selectedFilters else emptyMap()
        val route = stableId(source.id, source.configDigest, category, org.json.JSONObject(chosen.toSortedMap()).toString(), previous.enabledRepositoryOrigins.sorted().toString())
        // A fresh request supersedes any complete browse snapshot, even if it fails or returns empty.
        catalogPageCache.forgetBrowse(route)
        runtimeSessionCache.forgetBrowse(route)
        val cachedPage = if (!refresh) (catalogPageCache.get(source, category, page, chosen) ?: runtimeSessionCache.get(source, category, page, chosen)) else null
        val cachedRuntimeMeta = if (!refresh && source.kind == 3) runtimeSessionCache.getCategories(source) else null
        val resolvedCategories = cachedPage?.categories?.takeIf { rows -> rows.isNotEmpty() }
            ?: if (sameSource && previous.categories.isNotEmpty()) previous.categories
            else cachedRuntimeMeta?.first.orEmpty()
        val resolvedFilters = cachedPage?.sourceFilters?.takeIf { rows -> rows.isNotEmpty() }
            ?: if (sameSource && previous.sourceFilters.isNotEmpty()) previous.sourceFilters
            else cachedRuntimeMeta?.second.orEmpty()
        val sameCategory = sameSource && previous.category == category && previous.selectedFilters == chosen
        val initialPaginated = isCatalogPaginated(source, category)
        mutable.update { it.copy(selectedSource = source.id, selectedSourceDigest = source.configDigest, category = category, detail = null,
            message = "",
            catalogRoute = route, catalogNextPage = page, catalogHasMore = false, catalogAppendError = "",
            items = cachedPage?.media ?: if (retainLive) it.items else emptyList(), catalogAnchor = "", catalogAnchorIndex = -1,
            categories = resolvedCategories,
            sourceFilters = resolvedFilters,
            pageNumber = cachedPage?.page ?: if (sameCategory) it.pageNumber else 1,
            pageCount = cachedPage?.pageCount ?: if (sameCategory) it.pageCount else 1,
            pageCountKnown = cachedPage?.pageCountKnown ?: if (sameCategory) it.pageCountKnown else false,
            catalogPaginated = initialPaginated,
            selectedFilters = chosen, epg = if (retainLive) it.epg else null, epgUrl = if (retainLive) it.epgUrl else "",
            epgMessage = if (retainLive) it.epgMessage else "未配置节目单", epgFetchedAt = if (retainLive) it.epgFetchedAt else 0,
            epgLastAttempt = if (retainLive) it.epgLastAttempt else 0, liveAnchor = if (retainLive && liveAnchor.isBlank()) it.liveAnchor else liveAnchor) }
        // 已批准动态源命中短期会话缓存且已有分类上下文时直接秒开，避免切分类/返回重复爬外网。
        val dynamicFastHit = cachedPage != null && source.kind == 3 && !refresh && (category.isBlank() || resolvedCategories.isNotEmpty())
        if (dynamicFastHit) {
            cancel()
            catalogLoadedAt = android.os.SystemClock.elapsedRealtime()
            mutable.update {
                it.copy(
                    pageCountKnown = cachedPage.pageCountKnown,
                    catalogPaginated = initialPaginated,
                    catalogNextPage = page + 1,
                    catalogHasMore = computeCatalogHasMore(source, category, page, cachedPage),
                )
            }
            vodPreferences.edit()
                .putString("sourceId", source.id).putString("digest", source.configDigest).putString("category", category).putInt("page", cachedPage!!.page)
                .putString("filters", org.json.JSONObject(chosen).toString()).apply()
            return
        }
        runRequest { token ->
            coroutineScope {
                // 若内存未命中且为首屏请求，先用磁盘 SWR 快照 <30ms 秒开旧目录（含静态源与已批准动态源）；
                // 对 4K 等慢速动态源，若磁盘快照在 5 分钟内刚新鲜拉取过，则直接交付并不发多余后台爬虫与用户详情页抢占 :sources 锁。
                val timedRuntimeDisk = if (!refresh && cachedPage == null && page == 1 && chosen.isEmpty() && source.kind == 3) {
                    withContext(Dispatchers.IO) { runtimeDiskCache.readTimed(source, category) }
                } else null
                val diskSwr = timedRuntimeDisk?.page ?: if (!refresh && cachedPage == null && page == 1 && chosen.isEmpty() && source.kind in setOf(0, 1, 4)) {
                    withContext(Dispatchers.IO) { catalogDiskCache.read(source, category) }
                } else null
                if (diskSwr != null && generation == token) {
                    if (source.kind == 3 && (diskSwr.categories.isNotEmpty() || diskSwr.sourceFilters.isNotEmpty())) {
                        runtimeSessionCache.putCategories(source, diskSwr.categories, diskSwr.sourceFilters)
                    }
                    mutable.update {
                        it.copy(
                            busy = false,
                            items = diskSwr.media,
                            categories = diskSwr.categories.ifEmpty { it.categories },
                            sourceFilters = if (diskSwr.sourceFilters.isNotEmpty()) diskSwr.sourceFilters else it.sourceFilters,
                            pageNumber = diskSwr.page,
                            pageCount = diskSwr.pageCount,
                            pageCountKnown = diskSwr.pageCountKnown,
                            catalogPaginated = isCatalogPaginated(source, category),
                            catalogNextPage = diskSwr.page + 1,
                            catalogHasMore = computeCatalogHasMore(source, category, diskSwr.page, diskSwr),
                        )
                    }
                    val freshDynamicDisk = timedRuntimeDisk != null &&
                        (System.currentTimeMillis() - timedRuntimeDisk.savedAt) in 0..600_000L &&
                        diskSwr.media.isNotEmpty() &&
                        (category.isBlank() || diskSwr.categories.isNotEmpty() || resolvedCategories.isNotEmpty())
                    if (freshDynamicDisk) {
                        catalogLoadedAt = android.os.SystemClock.elapsedRealtime()
                        runtimeSessionCache.put(source, category, diskSwr.page, chosen, diskSwr)
                        vodPreferences.edit()
                            .putString("sourceId", source.id).putString("digest", source.configDigest).putString("category", category).putInt("page", diskSwr.page)
                            .putString("filters", org.json.JSONObject(chosen).toString()).apply()
                        return@coroutineScope
                    }
                }
                val cachedCategories = if (resolvedCategories.isNotEmpty()) resolvedCategories else diskSwr?.categories.orEmpty()
                val diskFilters = diskSwr?.sourceFilters.orEmpty()
                // Restoring a category must first recover this source's declarations, never another source's menus.
                val home = if (cachedCategories.isEmpty() && category.isNotBlank() && (source.kind in listOf(0, 1, 3, 4) || restoreCategory)) repository.page(source) else null
                if (home != null && source.kind == 3 && (home.categories.isNotEmpty() || home.sourceFilters.isNotEmpty())) {
                    runtimeSessionCache.putCategories(source, home.categories, home.sourceFilters)
                }
                val removedCategory = restoreCategory && home?.categoriesProvided == true && home.categories.none { it.id == category }
                val declaredCategories = home?.categories ?: cachedCategories
                var targetCategory = if (removedCategory) "" else if (source.kind in listOf(0, 1)) cmsCategoryTarget(declaredCategories, category) else category
                val menus = home?.sourceFilters ?: if (resolvedFilters.isNotEmpty()) resolvedFilters else diskFilters
                val valid = if (removedCategory) emptyMap() else chosen.filter { (key, value) -> menus[targetCategory].orEmpty().any { it.key == key && it.options.any { option -> option.value == value } } }
                fun AppState.withFirstPage(first: CatalogPage, effectiveCategory: String = targetCategory) = copy(
                    items = first.media, pageNumber = first.page, pageCount = first.pageCount,
                    pageCountKnown = first.pageCountKnown, catalogPaginated = isCatalogPaginated(source, effectiveCategory),
                    catalogNextPage = page + 1, catalogHasMore = computeCatalogHasMore(source, effectiveCategory, page, first))
                var earlyBatch: Job? = null
                var result = if (removedCategory) home!! else repository.page(source, targetCategory, page, filters = valid,
                    bypassLiveCache = refresh,
                    onRowsBeforeCategories = { available ->
                        if (generation == token) {
                            mutable.update { it.withFirstPage(available) }
                            val initialTarget = CatalogBatch.initialTarget(mutable.value.catalogColumns)
                            if (mutable.value.catalogHasMore && available.media.size < initialTarget) {
                                earlyBatch = launch(start = CoroutineStart.UNDISPATCHED) {
                                    appendCatalogBatch(source, targetCategory, valid, token, initialTarget, pagesAlreadyLoaded = 1, maxPages = CatalogBatch.INITIAL_MAX_PAGES)
                                }
                            }
                        }
                    })
                coroutineContext.ensureActive()
                // 兼容仅在 homeContent 返回分类表、推荐 list 为空的动态源（如 App99 / Douyu）：
                // 自动顺次尝试前 2 个有效分类的第 1 页内容填充首屏，避免进入来源停留在空白「全部」页。
                if (source.kind == 3 && targetCategory.isBlank() && page == 1 && valid.isEmpty() &&
                    result.media.isEmpty() && result.categories.isNotEmpty()
                ) {
                    val candidates = result.categories.filter { it.id.isNotBlank() }.take(2)
                    for (candidate in candidates) {
                        val catPage = runCatching { repository.page(source, candidate.id, 1) }.getOrNull()
                        coroutineContext.ensureActive()
                        if (catPage != null && catPage.media.isNotEmpty()) {
                            targetCategory = candidate.id
                            result = catPage.copy(
                                categories = result.categories,
                                categoriesProvided = true,
                                sourceFilters = if (result.sourceFilters.isNotEmpty()) result.sourceFilters else catPage.sourceFilters,
                                filtersProvided = result.filtersProvided || catPage.filtersProvided,
                                notice = result.notice.ifBlank { catPage.notice },
                            )
                            break
                        }
                    }
                }
                catalogPageCache.put(source, targetCategory, result.page, valid, result)
                runtimeSessionCache.put(source, targetCategory, result.page, valid, result)
                if (source.kind == 3) {
                    val effectiveCategories = if (result.categoriesProvided && (targetCategory.isBlank() || result.categories.isNotEmpty())) result.categories else declaredCategories
                    val effectiveFilters = if (result.filtersProvided) result.sourceFilters else menus
                    if (effectiveCategories.isNotEmpty() || effectiveFilters.isNotEmpty()) {
                        runtimeSessionCache.putCategories(source, effectiveCategories, effectiveFilters)
                    }
                }
                if (result.page == 1 && valid.isEmpty()) {
                    if (source.kind in setOf(0, 1, 4)) {
                        launch(Dispatchers.IO) { catalogDiskCache.write(source, targetCategory, result) }
                    } else if (source.kind == 3) {
                        val effectiveCategories = if (result.categoriesProvided && (targetCategory.isBlank() || result.categories.isNotEmpty())) result.categories else declaredCategories
                        val effectiveFilters = if (result.filtersProvided) result.sourceFilters else menus
                        val diskPage = result.copy(
                            categories = effectiveCategories,
                            categoriesProvided = effectiveCategories.isNotEmpty(),
                            sourceFilters = effectiveFilters,
                            filtersProvided = effectiveFilters.isNotEmpty(),
                        )
                        launch(Dispatchers.IO) { runtimeDiskCache.write(source, targetCategory, diskPage) }
                    }
                }
                if (generation == token) {
                    catalogLoadedAt = android.os.SystemClock.elapsedRealtime()
                    val paging = earlyBatch
                    val emptyDynamicRefresh = source.kind == 3 && result.media.isEmpty() && result.categories.isEmpty()
                    val keepCachedOnEmpty = emptyDynamicRefresh && diskSwr != null && diskSwr.media.isNotEmpty()
                    if (keepCachedOnEmpty) {
                        // 上游瞬时波动空响时静默保留上次缓存，不弹冗余提示窗打扰浏览。
                    } else {
                        mutable.update {
                            val epgChanged = source.kind == -1 && it.epgUrl != result.epgUrl
                            val catalogue = if (paging == null) it.withFirstPage(result) else it
                            catalogue.copy(category = targetCategory,
                                categories = if (result.categoriesProvided && (targetCategory.isBlank() || result.categories.isNotEmpty())) result.categories else home?.categories ?: it.categories,
                                sourceFilters = if (result.filtersProvided) result.sourceFilters else menus, selectedFilters = valid,
                                epgUrl = result.epgUrl,
                                epg = if (epgChanged) null else it.epg, epgFetchedAt = if (epgChanged) 0 else it.epgFetchedAt,
                                epgLastAttempt = if (epgChanged) 0 else it.epgLastAttempt,
                                epgMessage = if (epgChanged) (if (result.epgUrl.isBlank()) "未配置节目单" else "正在读取节目单…") else it.epgMessage) }
                        if (emptyDynamicRefresh) {
                            message("此来源当前未返回数据，可稍后重试或切换其他子源")
                        }
                    }
                    if (source.kind != -1) vodPreferences.edit()
                        .putString("sourceId", source.id).putString("digest", source.configDigest).putString("category", targetCategory).putInt("page", result.page)
                        .putString("filters", org.json.JSONObject(valid).toString()).apply()
                    if (source.kind != -1) {
                        paging?.join()
                        val current = mutable.value
                        // 动态爬虫源（如 4K 子源）单次请求耗时高：第 1 页已有内容即直接交付首屏，
                        // 不再强行发起第 2 次连接追拉下一页，等用户滚到底部再按需翻页，彻底消除多次连接与卡顿。
                        if (source.kind != 3) {
                            val initialTarget = CatalogBatch.initialTarget(current.catalogColumns)
                            if (paging == null && current.catalogHasMore && current.catalogAppendError.isBlank() && current.items.size < initialTarget)
                                appendCatalogBatch(source, targetCategory, valid, token, initialTarget, pagesAlreadyLoaded = 1, maxPages = CatalogBatch.INITIAL_MAX_PAGES)
                        }
                    }
                    if (source.kind == -1 && result.epgUrl.isNotBlank()) {
                        viewModelScope.launch { runCatching { loadEpg(result.epgUrl, token) } }
                    }
                    // 不再弹出非致命目录切换/常规刷新成功浮窗；仅直播刷新返回空频道时给出明确异常提示。
                    if (refresh && source.kind == -1 && result.media.isEmpty()) {
                        message("重新抓取完成，未取到频道；请确认直播源地址仍有效")
                    }
                    if (generation == token) recordHealth(source, if (result.media.isEmpty()) "L0 · 接口返回空目录" else "L1 · 目录可读取；播放需另验")
                }
            }
        }
    }
    fun catalogColumns(columns: Int) {
        val count = columns.coerceIn(1, 20)
        mutable.update { if (it.catalogColumns == count) it else it.copy(catalogColumns = count) }
    }
    fun loadMoreCatalog() {
        val current = mutable.value
        if (current.page != "影视" || current.detail != null || current.busy || current.catalogLoadingMore || !current.catalogHasMore) return
        val source = current.sources.firstOrNull { it.id == current.selectedSource && it.enabled && it.configDigest == current.selectedSourceDigest && it.origin in current.enabledRepositoryOrigins } ?: return
        val isDynamic = source.kind == 3
        val target = if (isDynamic) current.items.size + 1 else current.items.size + CatalogBatch.initialTarget(current.catalogColumns)
        val budget = if (isDynamic) 1 else 2
        // 续页静默拉取不置全屏 busy=true，动态源每次只按需加载 1 页避免触发秒播站频率限制或阻塞切分类。
        runRequest(showBusy = false) { token -> appendCatalogBatch(source, current.category, current.selectedFilters, token, target, maxPages = budget) }
    }
    private suspend fun appendCatalogBatch(source: Source, category: String, filters: Map<String, String>, token: Long, target: Int, pagesAlreadyLoaded: Int = 0, maxPages: Int = CatalogBatch.MAX_PAGES) {
        if (generation != token) return
        mutable.update { it.copy(catalogLoadingMore = true, catalogAppendError = "") }
        try {
            val current = mutable.value
            CatalogBatch.append(CatalogBatch.Progress(current.items, current.catalogNextPage, current.pageCount, current.catalogHasMore,
                pageCountKnown = current.pageCountKnown, loadedPages = current.pageNumber),
                target = { if (pagesAlreadyLoaded > 0) target else target },
                pageBudget = (maxPages - pagesAlreadyLoaded).coerceAtLeast(1),
                load = { requested ->
                    (catalogPageCache.get(source, category, requested, filters)
                        ?: runtimeSessionCache.get(source, category, requested, filters)
                        ?: repository.page(source, category, requested, filters = filters))
                        .also { result ->
                            coroutineContext.ensureActive()
                            catalogPageCache.put(source, category, requested, filters, result)
                            runtimeSessionCache.put(source, category, requested, filters, result)
                        }
                }, publish = { progress ->
                    check(generation == token) { "目录请求已变化" }
                    mutable.update { it.copy(items = progress.items, pageNumber = progress.loadedPages, pageCount = progress.pageCount,
                        pageCountKnown = progress.pageCountKnown,
                        catalogNextPage = progress.nextPage, catalogHasMore = progress.hasMore,
                        catalogAppendError = if (progress.repeated) "来源重复返回相同内容，已停止自动翻页" else "") }
                })
        } catch (cancelled: CancellationException) {
            if (cancelled is TimeoutCancellationException) {
                coroutineContext.ensureActive()
                if (generation == token) mutable.update { it.copy(catalogAppendError = "继续加载超时，确认重试") }
            } else throw cancelled
        } catch (_: Exception) {
            if (generation == token) mutable.update { it.copy(catalogAppendError = "继续加载失败，确认重试") }
        } finally {
            if (generation == token) mutable.update { it.copy(catalogLoadingMore = false) }
        }
    }
    fun applySourceFilters(filters: Map<String, String>) {
        val current = mutable.value
        val source = current.sources.find { it.id == current.selectedSource } ?: return
        val menus = current.sourceFilters[current.category].orEmpty()
        if (current.busy || source.kind !in listOf(3, 4) || current.category.isBlank() ||
            filters.any { (key, value) -> menus.none { it.key == key && it.options.any { option -> option.value == value } } }) {
            message("来源筛选已变化或正在加载，请重新选择"); return
        }
        browse(source, current.category, filters = filters)
    }
    private suspend fun loadEpg(url: String, token: Long, force: Boolean = false) {
        val windowNow = System.currentTimeMillis()
        val epgWindow = (windowNow - 48L * 3_600_000L) to (windowNow + 72L * 3_600_000L)
        val cached = withContext(Dispatchers.IO) { epgCache.read(url, windowNow, epgWindow) }
        fun label(time: Long) = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(time))
        if (generation != token) return
        val now = System.currentTimeMillis()
        if (mutable.value.epgFetchedAt <= 0 || now - mutable.value.epgFetchedAt !in 0..EpgCache.MAX_STALE_MS)
            mutable.update { it.copy(epg = null, epgFetchedAt = 0) }
        if (cached != null) mutable.update { it.copy(epg = cached.guide, epgFetchedAt = cached.fetchedAt, epgMessage = "节目单缓存 · ${label(cached.fetchedAt)}") }
        if (!force && cached != null && EpgCache.fresh(cached.fetchedAt, System.currentTimeMillis())) return
        mutable.update { it.copy(epgRefreshing = true, epgLastAttempt = System.currentTimeMillis(), epgMessage = if (it.epg == null) "正在读取节目单…" else "更新节目单中 · 保留已有节目") }
        try {
            val parsed = repository.fetchEpg(url, epgWindow)
            val fetchedAt = System.currentTimeMillis()
            val saved = withContext(Dispatchers.IO) { runCatching { epgCache.write(url, parsed, fetchedAt) }.isSuccess }
            if (generation == token) mutable.update { it.copy(epg = parsed.guide, epgFetchedAt = fetchedAt,
                epgMessage = "节目单已更新 · ${label(fetchedAt)}" + if (saved) "" else " · 缓存保存失败") }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (generation == token) mutable.update { it.copy(epgMessage = if (it.epg != null) "刷新失败 · 使用缓存 ${label(it.epgFetchedAt)}" else "节目单读取失败，频道仍可播放") } }
        finally { if (generation == token) mutable.update { it.copy(epgRefreshing = false) } }
    }
    fun configureEpg(value: String) = runRequest { token ->
        val source = mutable.value.sources.find { it.id == mutable.value.selectedSource } ?: error("请先选择直播来源")
        val url = epgUrlCandidates(value).joinToString(",")
        require(value.isBlank() || url.isNotBlank()) { "请输入有效的 HTTP(S) 节目单地址；多个地址用逗号分隔" }
        withContext(Dispatchers.IO) { store.saveSources(listOf(source.copy(epgUrl = url))) }
        if (generation == token) mutable.update { it.copy(sources = it.sources.map { row -> if (row.id == source.id) row.copy(epgUrl = url) else row }, epg = null, epgUrl = url, epgMessage = "未配置节目单", epgFetchedAt = 0, epgLastAttempt = 0) }
        if (url.isNotBlank()) loadEpg(url, token, force = true)
    }
    fun refreshEpg() { val url = mutable.value.epgUrl; if (url.isNotBlank()) runRequest { token -> loadEpg(url, token, force = true) } }
    fun ensureEpgFresh(now: Long = System.currentTimeMillis()) {
        val current = mutable.value
        if (current.page != "直播" || current.epgUrl.isBlank() || current.busy || current.epgRefreshing) return
        if (EpgCache.fresh(current.epgFetchedAt, now) || now - current.epgLastAttempt in 0 until EpgCache.RETRY_MS) return
        if (current.epgFetchedAt > 0 && now - current.epgFetchedAt > EpgCache.MAX_STALE_MS) mutable.update { it.copy(epg = null, epgFetchedAt = 0) }
        runRequest { token -> loadEpg(current.epgUrl, token, force = true) }
    }
    fun openPanConfigCenter(
        source: Source? = null,
        initialProvider: String = "quark",
        autoStartQr: Boolean = false,
        fallbackWebUrl: String = "",
    ) {
        val target = source ?: findPanConfigSource(mutable.value.sources, preferredOrigin = mutable.value.activeRepository.orEmpty())
        if (target == null) {
            message("当前仓库未找到已批准的网盘配置中心，请先在「来源」页启用配置中心")
            return
        }
        mutable.update {
            it.copy(
                panConfigPrompt = PanConfigRequest(
                    source = target,
                    initialProvider = initialProvider,
                    autoStartQr = autoStartQr,
                    fallbackWebUrl = fallbackWebUrl,
                )
            )
        }
    }

    fun closePanConfigCenter(loggedInChanged: Boolean = false) {
        mutable.update { it.copy(panConfigPrompt = null) }
        if (loggedInChanged) {
            val current = mutable.value
            val selected = current.sources.firstOrNull { it.id == current.selectedSource }
            if (selected != null && isPanConfigSource(selected)) {
                browse(selected, category = current.category, page = 1, refresh = true)
            }
        }
    }

    fun closeActionQr() {
        mutable.update { it.copy(actionQrDialog = null) }
    }

    fun detail(media: Media, catalogIndex: Int? = null) {
        if (media.sourceId != "local") {
            val source = mutable.value.sources.find { it.id == media.sourceId }
            if (source != null && source.kind == 3 && isPanConfigSource(source) && media.domain != "live") {
                val categoryName = mutable.value.categories.firstOrNull { it.id == mutable.value.category }?.name.orEmpty()
                val provider = inferInitialPanProvider(media.title, categoryName)
                val autoQr = provider != PAN_TAB_PROXY && provider != PAN_TAB_WEB && shouldAutoStartPanQr(media.title)
                val fallbackUrl = extractLocalConfigUrl(media.remark) ?: extractLocalConfigUrl(media.summary) ?: ""
                openPanConfigCenter(
                    source = source,
                    initialProvider = provider,
                    autoStartQr = autoQr,
                    fallbackWebUrl = fallbackUrl,
                )
                return
            }
            if (source != null && source.kind == 3 && media.vodTag.equals("action", ignoreCase = true)) {
                runDetailRequest { token ->
                    val raw = repository.action(source, media.remoteId)
                    if (detailGeneration != token) return@runDetailRequest
                    val outcome = parseSpiderActionOutcome(raw, fallbackTitle = media.title)
                    when {
                        outcome.openPanConfig -> openPanConfigCenter(
                            source = if (isPanConfigSource(source)) source else null,
                            initialProvider = inferInitialPanProvider(media.title),
                            fallbackWebUrl = outcome.configUrl.orEmpty(),
                        )
                        outcome.qrText.isNotBlank() -> mutable.update {
                            it.copy(actionQrDialog = (outcome.qrTitle.ifBlank { media.title }) to outcome.qrText)
                        }
                        outcome.configUrl != null -> mutable.update {
                            it.copy(actionQrDialog = media.title to outcome.configUrl)
                        }
                        outcome.message.isNotBlank() -> message(outcome.message)
                        else -> message("")
                    }
                }
                return
            }
        }
        mutable.update {
            val index = it.items.indexOfFirst { row -> row.id == media.id }
            // Route to the detail shell immediately; authoritative metadata replaces this
            // catalog preview only when the current request generation completes.
            it.copy(detail = media, catalogAnchor = media.id.takeIf { index >= 0 }.orEmpty(), catalogAnchorIndex = if (index < 0) -1 else catalogIndex?.takeIf { value -> value >= 0 } ?: index,
                catalogAnchorSource = media.sourceId.takeIf { index >= 0 }.orEmpty(), catalogAnchorGroupIndex = if (index < 0) -1 else it.items.filter { row -> row.sourceId == media.sourceId }.indexOfFirst { row -> row.id == media.id })
        }
        if (media.sourceId == "local") { mutable.update { it.copy(detail = media) }; return }
        val source = mutable.value.sources.find { it.id == media.sourceId } ?: return message("原来源已移除，请重新添加")
        // CMS ac=detail 列表接口常已返回完整线路、剧集与简介，无需再强制等待一次网络请求。
        val alreadyComplete = media.domain != "live" && source.kind in setOf(0, 1) &&
            media.lines.any { it.episodes.isNotEmpty() }
        if (alreadyComplete) {
            media.lines.firstOrNull()?.episodes?.firstOrNull()?.url?.let(HostHttp::prefetchDns)
            return
        }
        // 命中进程内短期详情缓存时 0ms 瞬开完整播放线路与剧集列表，避免反复爬网盘分享页等待。
        if (media.domain != "live") {
            detailSessionCache.get(source, media.remoteId)?.let { cachedDetail ->
                detailGeneration++
                detailJob?.cancel()
                detailJob = null
                cachedDetail.lines.firstOrNull()?.episodes?.firstOrNull()?.url?.let(HostHttp::prefetchDns)
                mutable.update { it.copy(detail = cachedDetail, busy = false) }
                return
            }
        }
        runDetailRequest { token ->
            if (media.domain != "live" && isAggregateSearchMedia(source, media)) {
                val query = aggregateSearchQuery(media)
                val hasSearchable = mutable.value.contentSources.any { it.enabled && it.supported && it.searchable && it.id != source.id }
                if (hasSearchable && query.isNotBlank()) {
                    searchMediaAcrossSources(query, preferredOrigin = source.origin, completionPrefix = "「${source.name}」为推荐榜单源")
                } else {
                    message("「${source.name}」仅提供推荐榜单，不直接提供播放线路；请在「来源」页启用其他可搜索影视源")
                }
                return@runDetailRequest
            }
            val page = repository.page(source, detail = if (media.domain == "live") "" else media.remoteId)
            if (page.detailUnsupported) {
                if (detailGeneration != token) return@runDetailRequest
                val query = aggregateSearchQuery(media)
                val hasSearchable = mutable.value.contentSources.any { it.enabled && it.supported && it.searchable && it.id != source.id }
                if (hasSearchable && query.isNotBlank()) {
                    searchMediaAcrossSources(query, preferredOrigin = source.origin, completionPrefix = "「${source.name}」为推荐榜单源")
                } else {
                    message("「${source.name}」仅提供推荐榜单，不直接提供播放线路；请在「来源」页启用其他可搜索影视源")
                }
                return@runDetailRequest
            }
            val matched = page.media.firstOrNull { it.remoteId == media.remoteId }
                ?: page.media.singleOrNull()?.takeIf { it.lines.any { line -> line.episodes.isNotEmpty() } }?.let { single ->
                    single.copy(
                        id = media.id,
                        remoteId = media.remoteId,
                        title = single.title.takeIf { t -> t.isNotBlank() && t != "未命名" } ?: media.title,
                        poster = single.poster.ifBlank { media.poster },
                        remark = single.remark.ifBlank { media.remark },
                    )
                }
                ?: error("来源未返回此内容，可能已经下架或频道标识改变")
            if (media.domain != "live") detailSessionCache.put(source, media.remoteId, matched)
            matched.lines.firstOrNull()?.episodes?.firstOrNull()?.url?.let(HostHttp::prefetchDns)
            if (detailGeneration == token) mutable.update { it.copy(detail = matched) }
        }
    }
    fun closeDetail() {
        detailGeneration++
        detailJob?.cancel()
        detailJob = null
        mutable.update { it.copy(detail = null, busy = false) }
    }
    fun openReminder(id: String) { viewModelScope.launch {
        val pair = withContext(Dispatchers.IO) {
            val reminder = (getApplication<Application>() as FreedeskApplication).reminders.all().firstOrNull { it.id == id }
            reminder to reminder?.sourceId?.let { store.source(it) }?.takeIf { it.enabled }
        }
        val (reminder, source) = pair
        if (reminder == null || source == null) message("预约记录或原来源已移除／停用")
        else { selectRepository(source.origin); page("直播"); mutable.update { it.copy(reminderNavigation = it.reminderNavigation + 1) }; browse(source, liveAnchor = reminder.channelId) }
    } }
    fun cancelSearch() {
        cancel()
        mutable.update { it.copy(searchStatuses = it.searchStatuses.map { row -> if (row.state == "pending") row.copy(state = "cancelled") else row },
            message = "") }
    }
    fun searchMediaAcrossSources(query: String, preferredOrigin: String = "", completionPrefix: String = "") {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return message("片名为空，无法发起全站搜索")
        val hasSearchable = mutable.value.contentSources.any { it.enabled && it.supported && it.searchable }
        if (!hasSearchable) return message("没有已启用且支持搜索的影视来源，请在「来源」页启用后再试")
        if (mutable.value.page != "搜索") page("搜索") else closeDetail()
        search(trimmed, preferredOrigin = preferredOrigin, completionPrefix = completionPrefix)
    }
    fun search(query: String, preferredOrigin: String = "", completionPrefix: String = "") {
        if (query.isBlank()) return message("请输入搜索词")
        val prefs = PlaybackPreferences(getApplication())
        val disabledIds = SearchEnhancements.parseDisabledSourceIds(prefs[PlaybackPreferences.disabledSearchSourceIds])
        val allSearchable = mutable.value.contentSources.filter { it.enabled && it.supported && it.searchable }
        if (allSearchable.isEmpty()) return message("没有已启用且支持搜索的影视来源")
        val rawTargets = SearchEnhancements.filterEnabledSearchSources(allSearchable, disabledIds)
        if (rawTargets.isEmpty()) return message("所有搜索源均已被屏蔽，请点击「搜索源」重新勾选")
        val targets = SourceSearchScheduler.prioritize(rawTargets, preferredOrigin = preferredOrigin)
        val concurrency = prefs[PlaybackPreferences.searchConcurrency].coerceIn(2, 12)
        mutable.update { it.copy(searchText = query, items = emptyList(), catalogAnchor = "", catalogAnchorIndex = -1, searchStatuses = targets.map { source -> SearchSourceStatus(source.id, source.name) }) }
        runRequest { token ->
            withContext(Dispatchers.IO) { store.rememberSearch(query) }
            val semaphore = kotlinx.coroutines.sync.Semaphore(concurrency)
            val collector = SearchResultCollector()
            val publication = Mutex()
            val failed = java.util.concurrent.atomic.AtomicInteger(0)
            coroutineScope {
                targets.map { source -> launch {
                    semaphore.acquire()
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    try {
                        val result = withTimeout(10_000) { repository.page(source, query = query) }
                        SourceSearchScheduler.recordSuccess(source.id, android.os.SystemClock.elapsedRealtime() - startedAt)
                        publication.withLock {
                            val items = withContext(Dispatchers.Default) { collector.append(result.media) }
                            if (generation == token) mutable.update { state -> state.copy(
                                items = items,
                                searchStatuses = state.searchStatuses.map { row -> if (row.sourceId == source.id) row.copy(state = "done", count = result.media.size) else row }) }
                        }
                    } catch (e: TimeoutCancellationException) {
                        coroutineContext.ensureActive()
                        SourceSearchScheduler.recordFailure(source.id)
                        failed.incrementAndGet()
                        if (generation == token) mutable.update { state -> state.copy(searchStatuses = state.searchStatuses.map { row ->
                            if (row.sourceId == source.id) row.copy(state = "failed", error = "来源搜索超时(10s)") else row }) }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        SourceSearchScheduler.recordFailure(source.id)
                        failed.incrementAndGet()
                        if (generation == token) mutable.update { state -> state.copy(searchStatuses = state.searchStatuses.map { row ->
                            if (row.sourceId == source.id) row.copy(state = "failed", error = e.message?.substringBefore("http")?.take(80)?.ifBlank { "请求失败" } ?: "请求失败") else row }) }
                    }
                    finally { semaphore.release() }
                } }.joinAll()
            }
            if (generation == token) {
                val itemCount = mutable.value.items.size
                val failedCount = failed.get()
                if (itemCount == 0 && failedCount > 0) {
                    val summary = "未找到匹配结果（$failedCount 个来源请求失败）"
                    message(if (completionPrefix.isNotBlank()) "$completionPrefix · $summary" else summary)
                } else if (completionPrefix.isNotBlank()) {
                    message(completionPrefix)
                }
            }
            refreshPersonal()
        }
    }
    fun importUrl(url: String, name: String = "") = loadImport(url, name, emptyList())
    fun openWarehouse(name: String, url: String) {
        if (mutable.value.busy) return
        val preview = mutable.value.importPreview ?: return message("仓库预览已关闭，请重新打开")
        val chain = mutable.value.importChain
        if ((name to url) !in preview.warehouses) return message("子仓引用已变化，请重新打开目录")
        if (importSeen(url, chain)) return message("仓库循环引用，已停止读取")
        if (chain.size >= 3) return message("仓库引用深度已达 3 层上限")
        val pending = pendingImport ?: return message("导入预览已失效，请重新读取配置")
        loadImport(url, name, chain, ImportFrame(pending, preview, chain, importResolved.toMap(), url))
    }
    fun openSavedRepository() {
        val origin = mutable.value.activeRepository ?: return message("尚无当前仓库")
        runRequest { token ->
            val snapshot = withContext(Dispatchers.IO) { store.readSnapshot(origin, store.activeRevision(origin)) } ?: error("当前仓库没有已保存配置")
            val preview = CatalogParser.import(snapshot.raw, origin, snapshot.base)
            require(preview.warehouses.isNotEmpty()) { "此仓库没有子仓引用" }
            if (generation == token) {
                clearImportContext()
                pendingImport = Triple(origin, "", snapshot.raw)
                importResolved.clear(); importResolved[origin] = snapshot.base
                mutable.update { it.copy(importReturnTarget = "", importHasParent = false, importChain = listOf(origin), importPreview = preview.copy(
                    warnings = preview.warnings + "已保存修订 ${snapshot.revision}：目录在本地读取；打开子仓时才读取网络，子仓需单独预览确认。")) }
            }
        }
    }
    private fun importSeen(url: String, chain: List<String>): Boolean = chain.any {
        it.substringBefore('#') == url.substringBefore('#') || importResolved[it]?.substringBefore('#') == url.substringBefore('#')
    }
    private fun loadImport(url: String, name: String, chain: List<String>, parent: ImportFrame? = null) = runRequest { token ->
        val normalized = CatalogParser.httpUrl(url)
        require(!importSeen(normalized, chain) && chain.size < 3) { "仓库引用循环或深度超限" }
        val response = repository.fetchConfiguration(normalized)
        require(!importSeen(response.url, chain)) { "仓库重定向到已访问的目录，已停止循环引用" }
        val preview = CatalogParser.import(response.text, normalized, response.url)
        val diff = withContext(Dispatchers.IO) { store.snapshotDiff(normalized, preview.sources, newWarehouses = preview.warehouses, newRaw = response.text) }
        if (generation == token) {
            if (parent == null) clearImportContext() else importParents.add(parent)
            importResolved[normalized] = response.url
            pendingImport = Triple(normalized, name, response.text)
            mutable.update { it.copy(importReturnTarget = "", importHasParent = importParents.isNotEmpty(), importChain = chain + normalized, importPreview = preview.copy(revisionDiff = diff)) }
        }
    }
    fun importFile(uri: Uri) = importFile(uri, null)
    fun importFile(uri: Uri, onReadFailure: (() -> Unit)?) = runRequest { token ->
        val bytes = try { withContext(Dispatchers.IO) {
            getApplication<Application>().contentResolver.openInputStream(uri)?.use {
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= 4 * 1024 * 1024) { "配置超过 4 MB（首版上限），请拆分后导入" }
                    output.write(buffer, 0, count)
                }
                val data = output.toByteArray()
                require(data.size <= 4 * 1024 * 1024) { "配置超过 4 MB（首版上限），请拆分后导入" }
                data
            } ?: error("无法读取文件")
        } } catch (failure: SecurityException) {
            if (generation == token) {
                message("文件管理器未授予读取权限，${if (onReadFailure != null) "已改用" else "请改用"}应用内浏览。请从应用配置目录或已授权目录选择文件。")
                onReadFailure?.invoke()
            }
            return@runRequest
        } catch (failure: java.io.IOException) {
            if (generation == token) {
                message("所选文件无法读取，请检查文件是否仍存在，或从应用配置目录重新选择。")
                onReadFailure?.invoke()
            }
            return@runRequest
        }
        val text = bytes.toString(Charsets.UTF_8)
        // picker 给的 content:// 授权可能在重启后失效，预览阶段只解析确定性路径，确认导入时再落盘。
        val (origin, stagedTarget) = withContext(Dispatchers.IO) { resolveImportOrigin(uri, text) }
        val preview = CatalogParser.import(text, origin)
        val diff = withContext(Dispatchers.IO) { store.snapshotDiff(preview.origin, preview.sources, newWarehouses = preview.warehouses, newRaw = text) }
        if (generation == token) {
            clearImportContext(); importResolved[preview.origin] = preview.configBase
            pendingImport = Triple(preview.origin, "", text)
            pendingLocalFile = stagedTarget?.let { it to bytes }
            mutable.update { it.copy(importReturnTarget = "", importHasParent = false, importChain = listOf(preview.origin), importPreview = preview.copy(revisionDiff = diff)) }
        }
    }

    /** file:// 直接沿用；content:// 先申请持久读权限，拿不到则在确认导入时原子写入应用私有 live 目录。 */
    private fun resolveImportOrigin(uri: Uri, content: String): Pair<String, java.io.File?> {
        if (uri.scheme == "file") return uri.toString() to null
        val resolver = getApplication<Application>().contentResolver
        val persisted = runCatching {
            resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
        if (persisted) return uri.toString() to null
        val dir = java.io.File(getApplication<Application>().filesDir, "live")
        val target = java.io.File(dir, stagedLocalImportFileName(uri.toString(), content))
        return Uri.fromFile(target).toString() to target
    }

    fun dismissImport() { cancel(); clearImportContext(); mutable.update { it.copy(importPreview = null, importChain = emptyList(), importReturnTarget = "", importHasParent = false) } }
    private fun clearRuntimePreview() {
        runtimeRequest = null; runtimePending = null; mutable.update { it.copy(runtimePreview = null) }
    }
    fun dismissRuntime() {
        runtimeRequest?.let { task -> if (request === task) cancel() else task.cancel() }
        clearRuntimePreview()
    }
    fun inspectRuntime(source: Source) {
        dismissRuntime()
        runRequest { token ->
            val reference = RuntimeReference.from(source)
            val bytes = repository.fetchRuntime(source, reference).bytes
            val result = withContext(Dispatchers.Default) {
                when (reference.profile) { Profile.JS -> JsPackage.inspect(bytes, reference); Profile.DEX -> RuntimePackage.inspect(bytes, reference) }
            }
            if (generation != token) return@runRequest
            RuntimeAudit.record(source, "inspect", if (result.executable) "PROFILE_READY" else "PROFILE_UNSUPPORTED", result.sha256)
            var changed = false
            val reviewedSource = try { withContext(Dispatchers.IO) {
                store.updateSource(source.id) { current ->
                    coroutineContext.ensureActive()
                    require(current.configDigest == source.configDigest) { "配置已变化，请重新预检" }
                    if (current.runtimeApproved && current.runtimeSha256 != result.sha256) {
                        require(current.runtimeSha256 == source.runtimeSha256 && current.runtimeApprovedAt == source.runtimeApprovedAt) {
                            "执行批准已变化，请重新预检"
                        }
                        changed = true
                        current.copy(runtimeSha256 = "", runtimeConfigDigest = "", runtimeApprovedAt = 0, webParseApproved = false)
                    } else current
                } ?: error("站点已移除")
            } } finally {
                // A cancelled preview must still stop sessions after a committed revocation.
                if (changed) {
                    (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
                    refresh()
                }
            }
            if (result.executable) withContext(Dispatchers.IO) { RuntimeArtifacts(getApplication()).stage(source, bytes) }
            if (generation == token) {
                recordHealth(reviewedSource, "L0 · ${result.summary}")
                if (generation == token) {
                    runtimePending = reviewedSource to result
                    mutable.update { it.copy(runtimePreview = source.name to result) }
                    if (changed) message("运行包摘要已变化，旧执行和网页解析批准已失效；请重新核查")
                }
            }
        }
        runtimeRequest = request
    }
    fun approveRuntime() {
        val (source, inspection) = runtimePending ?: return
        runRequest {
            require(inspection.executable) { "该包还没有可执行档案" }
            withContext(Dispatchers.IO) {
                RuntimeArtifacts(getApplication()).checkedFile(inspection.sha256, inspection.profile)
                store.updateSource(source.id) { current ->
                    coroutineContext.ensureActive()
                    require(current.configDigest == source.configDigest) { "配置已变化，请重新预检" }
                    require(current.runtimeSha256 == source.runtimeSha256 && current.runtimeApprovedAt == source.runtimeApprovedAt) {
                        "执行批准已变化，请重新预检"
                    }
                    current.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = current.configDigest, runtimeApprovedAt = System.currentTimeMillis())
                } ?: error("站点已移除")
            }
            clearRuntimePreview(); refresh()
        }
        runtimeRequest = request
    }
    fun preflightAllRuntimes(
        currentRepositoryOnly: Boolean = false,
        targetOrigin: String? = null,
        autoApproveCompatible: Boolean = false,
        openDialogWhenDone: Boolean = true,
        preloadedTargets: List<Source>? = null,
    ) {
        if (runtimeBatchJob?.isActive == true) return
        val activeRepo = targetOrigin ?: mutable.value.activeRepository
        val targets = preloadedTargets ?: mutable.value.sources.filter { source ->
            source.kind == 3 && (
                (targetOrigin != null && source.origin == targetOrigin) ||
                    (targetOrigin == null && (!currentRepositoryOnly || activeRepo == null || source.origin == activeRepo))
                )
        }
        if (targets.isEmpty()) {
            if (!autoApproveCompatible) message(if (currentRepositoryOnly) "当前仓没有需要预检的安卓／JS 动态源" else "没有需要预检的安卓／JS 动态源")
            return
        }

        val validPairs = mutableListOf<Pair<Source, RuntimeReference>>()
        val invalidSources = mutableListOf<Pair<Source, String>>()
        for (source in targets) {
            runCatching { RuntimeReference.from(source) }
                .onSuccess { validPairs += source to it }
                .onFailure { invalidSources += source to (it.message ?: "运行包声明格式无效") }
        }
        val grouped = validPairs.groupBy { (source, ref) ->
            stableId(ref.url, ref.profile.name, source.headers.toSortedMap().toString())
        }.entries.toList()

        val initialGroups = mutableListOf<RuntimeBatchGroup>()
        if (invalidSources.isNotEmpty()) {
            initialGroups += RuntimeBatchGroup(
                key = "invalid-declarations",
                packageUrl = "",
                displayName = "运行包声明格式无效",
                profile = Profile.DEX,
                sha256 = "",
                bytes = 0,
                tierLabel = "配置错误",
                riskHint = "",
                nativeSummary = "",
                executableSources = emptyList(),
                alreadyApprovedCount = 0,
                incompatibleSources = invalidSources,
            )
        }

        mutable.update {
            it.copy(
                runtimeBatchPreflight = RuntimeBatchPreflightState(
                    running = grouped.isNotEmpty(),
                    totalPackages = grouped.size,
                    completedPackages = 0,
                    totalDynamicSources = targets.size,
                    currentScopeOnly = currentRepositoryOnly || targetOrigin != null,
                    groups = initialGroups,
                    showDialog = grouped.isEmpty() && openDialogWhenDone,
                    cancelled = false,
                ),
            )
        }
        if (grouped.isEmpty()) {
            if (autoApproveCompatible && invalidSources.isNotEmpty()) {
                message("已导入配置，但 ${invalidSources.size} 个动态源运行包声明无效（可在来源页查看）")
            }
            return
        }

        runtimeBatchJob = viewModelScope.launch {
            val artifacts = RuntimeArtifacts(getApplication())
            val deviceAbi = NativeRuntimeFiles.processAbis().firstOrNull()
            val pageSize = runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
            val autoApprovedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val alreadyApprovedTotal = java.util.concurrent.atomic.AtomicInteger(0)
            val incompatibleTotal = java.util.concurrent.atomic.AtomicInteger(invalidSources.size)
            var revokedAny = false
            var cancelled = false
            try {
                val semaphore = kotlinx.coroutines.sync.Semaphore(4)
                coroutineScope {
                    grouped.map { (groupKey, entries) ->
                        async(Dispatchers.IO) {
                            semaphore.acquire()
                            try {
                            ensureActive()
                            val sampleSource = entries.first().first
                            val sampleRef = entries.first().second
                            val displayName = sampleRef.url.substringAfterLast('/').substringBefore('?').ifBlank { sampleRef.url }
                            val groupResult = try {
                                val bytes = repository.fetchRuntime(sampleSource, sampleRef).bytes
                                val inspections: Map<RuntimeReference, RuntimeInspection> = when (sampleRef.profile) {
                                    Profile.JS -> entries.map { it.second }.distinct().associateWith { JsPackage.inspect(bytes, it) }
                                    Profile.DEX -> RuntimePackage.inspectBatch(bytes, entries.map { it.second }.distinct())
                                }
                                val firstInspection = inspections.values.first()
                                val nativeOk = if (firstInspection.nativeLibraries.isEmpty()) true else {
                                    val matching = firstInspection.nativeLibraries.filter { it.abi == deviceAbi }
                                    matching.isNotEmpty() && (pageSize != 16384L || matching.all { it.aligned16kb })
                                }
                                val nativeReason = when {
                                    firstInspection.nativeLibraries.isEmpty() -> ""
                                    deviceAbi == null || firstInspection.nativeLibraries.none { it.abi == deviceAbi } ->
                                        "缺少本机架构 ${deviceAbi ?: "未知"} 原生库（包内仅有 ${firstInspection.nativeAbis.joinToString("/")}）"
                                    pageSize == 16384L && firstInspection.nativeLibraries.filter { it.abi == deviceAbi }.any { !it.aligned16kb } ->
                                        "当前 16KB 内存页设备要求原生库 ELF 16KB 对齐"
                                    else -> ""
                                }

                                val executableList = mutableListOf<Source>()
                                val incompatibleList = mutableListOf<Pair<Source, String>>()
                                var approvedCount = 0

                                for ((src, ref) in entries) {
                                    val ins = inspections.getValue(ref)
                                    // 若已批准源的运行包 SHA-256 已变，则自动撤销旧批准防止错配执行。
                                    val refreshedSrc = if (src.runtimeApproved && src.runtimeSha256 != ins.sha256) {
                                        revokedAny = true
                                        store.updateSource(src.id) { current ->
                                            if (current.configDigest == src.configDigest) {
                                                current.copy(runtimeSha256 = "", runtimeConfigDigest = "", runtimeApprovedAt = 0, webParseApproved = false)
                                            } else current
                                        } ?: src
                                    } else src

                                    val extraValidationError = when {
                                        !nativeOk -> nativeReason
                                        !ins.executable -> ins.rejectionReason.ifBlank { "不支持的运行包结构" }
                                        ins.restrictedDexExecutable -> runCatching { RestrictedDexProfiles.validate(refreshedSrc, ins) }.exceptionOrNull()?.message.orEmpty()
                                        ins.protectedDexExecutable -> runCatching { ProtectedDexProfiles.validate(refreshedSrc, ins) }.exceptionOrNull()?.message.orEmpty()
                                        ins.eggpDexExecutable -> runCatching { EggpDexProfile.validate(refreshedSrc, ins) }.exceptionOrNull()?.message.orEmpty()
                                        else -> ""
                                    }

                                    if (extraValidationError.isEmpty()) {
                                        executableList += refreshedSrc
                                        if (refreshedSrc.runtimeApproved && refreshedSrc.runtimeSha256 == ins.sha256) approvedCount++
                                        if (!autoApproveCompatible) {
                                            store.updateSourceHealth(refreshedSrc, "L0 · ${ins.tierLabel}，${if (refreshedSrc.runtimeApproved && refreshedSrc.runtimeSha256 == ins.sha256) "已批准" else "待批准"}")
                                        }
                                    } else {
                                        incompatibleList += refreshedSrc to extraValidationError
                                        store.updateSourceHealth(refreshedSrc, "L0 · 不兼容：$extraValidationError")
                                    }
                                }

                                var finalExecutableList: List<Source> = executableList
                                if (executableList.isNotEmpty()) {
                                    artifacts.stageVerifiedBytes(firstInspection.sha256, sampleRef.profile, bytes)
                                    if (autoApproveCompatible) {
                                        val pendingToApprove = executableList.filter { !it.runtimeApproved || it.runtimeSha256 != firstInspection.sha256 }
                                        alreadyApprovedTotal.addAndGet(executableList.size - pendingToApprove.size)
                                        if (pendingToApprove.isNotEmpty()) {
                                            artifacts.checkedFile(firstInspection.sha256, sampleRef.profile)
                                            val approvedNow = store.approveSourcesBatch(pendingToApprove, firstInspection.sha256)
                                            autoApprovedCount.addAndGet(approvedNow)
                                            val nowTs = System.currentTimeMillis()
                                            finalExecutableList = executableList.map { s ->
                                                s.copy(
                                                    runtimeSha256 = firstInspection.sha256,
                                                    runtimeConfigDigest = s.configDigest,
                                                    runtimeApprovedAt = if (s.runtimeApprovedAt > 0) s.runtimeApprovedAt else nowTs,
                                                )
                                            }
                                            approvedCount = finalExecutableList.size
                                            finalExecutableList.forEach { s ->
                                                val ins = entries.firstOrNull { it.first.id == s.id }?.second?.let(inspections::get) ?: firstInspection
                                                store.updateSourceHealth(s, "L0 · ${ins.tierLabel}，已自动批准")
                                            }
                                        }
                                    }
                                }
                                incompatibleTotal.addAndGet(incompatibleList.size)

                                val tierLabel = when {
                                    finalExecutableList.isEmpty() -> "不兼容"
                                    else -> inspections.values.firstOrNull { it.executable }?.tierLabel ?: firstInspection.tierLabel
                                }
                                val riskHint = when {
                                    firstInspection.protectedPayload -> "含加密保护载荷与原生库，运行时由包内原生库解出二级代码；独立 :sources 进程共享应用权限。"
                                    firstInspection.remoteProtectedDexExecutable -> "一级轻量引导保护壳，运行时按本机 ABI 加载远程加密载荷与原生解密库；独立 :sources 进程共享应用权限。"
                                    firstInspection.nativeLibraries.isNotEmpty() -> "含原生 .so 库（${firstInspection.nativeAbis.joinToString("/")}）；仅在信任来源时批准。"
                                    firstInspection.profile == Profile.JS -> "运行于受限 QuickJS 沙箱，仅暴露白名单宿主 API。"
                                    else -> "独立 :sources 进程运行，授权绑定当前 SHA-256，包更新后自动失效。"
                                }
                                val nativeSummary = when {
                                    firstInspection.remoteProtectedDexExecutable -> "运行时按本机 ${deviceAbi ?: ""} 自动拉取匹配原生解密库"
                                    firstInspection.nativeAbis.isEmpty() -> "纯字节码/脚本（无原生库）"
                                    else -> "原生架构：${firstInspection.nativeAbis.joinToString("/")} · ${if (nativeOk) "本机 ${deviceAbi ?: ""} 适配正常" else nativeReason}"
                                }

                                RuntimeBatchGroup(
                                    key = groupKey,
                                    packageUrl = sampleRef.url,
                                    displayName = displayName,
                                    profile = sampleRef.profile,
                                    sha256 = firstInspection.sha256,
                                    bytes = firstInspection.bytes,
                                    tierLabel = tierLabel,
                                    riskHint = riskHint,
                                    nativeSummary = nativeSummary,
                                    executableSources = finalExecutableList,
                                    alreadyApprovedCount = approvedCount,
                                    incompatibleSources = incompatibleList,
                                )
                            } catch (ce: CancellationException) {
                                if (ce !is TimeoutCancellationException) throw ce
                                coroutineContext.ensureActive()
                                val reason = "下载超时（上游节点较慢，请稍后重试）"
                                entries.forEach { (src, _) -> store.updateSourceHealth(src, "L0 · 预检失败：$reason") }
                                incompatibleTotal.addAndGet(entries.size)
                                RuntimeBatchGroup(
                                    key = groupKey,
                                    packageUrl = sampleRef.url,
                                    displayName = displayName,
                                    profile = sampleRef.profile,
                                    sha256 = "",
                                    bytes = 0,
                                    tierLabel = "下载/解析失败",
                                    riskHint = "",
                                    nativeSummary = "",
                                    executableSources = emptyList(),
                                    alreadyApprovedCount = 0,
                                    incompatibleSources = entries.map { it.first to reason },
                                    networkError = reason,
                                )
                            } catch (e: Exception) {
                                val rawMsg = e.message.orEmpty()
                                val reason = when {
                                    e is java.net.SocketTimeoutException || rawMsg.equals("timeout", true) || rawMsg.contains("timed out", true) ->
                                        "下载超时（上游节点较慢，请稍后重试）"
                                    else -> rawMsg.take(120).ifBlank { "下载或解析失败" }
                                }
                                entries.forEach { (src, _) -> store.updateSourceHealth(src, "L0 · 预检失败：$reason") }
                                incompatibleTotal.addAndGet(entries.size)
                                RuntimeBatchGroup(
                                    key = groupKey,
                                    packageUrl = sampleRef.url,
                                    displayName = displayName,
                                    profile = sampleRef.profile,
                                    sha256 = "",
                                    bytes = 0,
                                    tierLabel = "下载/解析失败",
                                    riskHint = "",
                                    nativeSummary = "",
                                    executableSources = emptyList(),
                                    alreadyApprovedCount = 0,
                                    incompatibleSources = entries.map { it.first to reason },
                                    networkError = reason,
                                )
                            }
                                mutable.update { state ->
                                    val prev = state.runtimeBatchPreflight ?: return@update state
                                    state.copy(
                                        runtimeBatchPreflight = prev.copy(
                                            completedPackages = prev.completedPackages + 1,
                                            groups = prev.groups + groupResult,
                                        ),
                                    )
                                }
                            } finally {
                                semaphore.release()
                            }
                        }
                    }.awaitAll()
                }
            } catch (ce: CancellationException) {
                cancelled = true
                throw ce
            } finally {
                if (revokedAny) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
                mutable.update { state ->
                    val prev = state.runtimeBatchPreflight ?: return@update state
                    state.copy(
                        runtimeBatchPreflight = prev.copy(
                            running = false,
                            cancelled = cancelled,
                            showDialog = !cancelled && openDialogWhenDone,
                        ),
                    )
                }
                refresh()
                if (autoApproveCompatible && !cancelled) {
                    val readyCount = autoApprovedCount.get() + alreadyApprovedTotal.get()
                    val badCount = incompatibleTotal.get()
                    if (badCount > 0) {
                        message(
                            if (readyCount > 0) "已启用 $readyCount 个兼容动态源，另有 $badCount 个不兼容（可在来源页查看）"
                            else "自动预检完成，但 $badCount 个动态源未通过兼容检查（可在来源页查看原因）",
                        )
                    }
                }
            }
        }
    }
    fun cancelRuntimeBatchPreflight() { runtimeBatchJob?.cancel() }
    fun openRuntimeBatchPreflight() {
        mutable.update { state ->
            val prev = state.runtimeBatchPreflight ?: return@update state
            state.copy(runtimeBatchPreflight = prev.copy(showDialog = true))
        }
    }
    fun dismissRuntimeBatchPreflight() {
        mutable.update { state ->
            val prev = state.runtimeBatchPreflight ?: return@update state
            state.copy(runtimeBatchPreflight = prev.copy(showDialog = false))
        }
    }
    fun approveRuntimeBatchGroup(groupKey: String) {
        val preflight = mutable.value.runtimeBatchPreflight ?: return
        val group = preflight.groups.firstOrNull { it.key == groupKey } ?: return
        val pending = group.pendingApproveSources
        if (pending.isEmpty() || group.sha256.isBlank()) return message("该运行包没有待批准的子源")
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) {
                RuntimeArtifacts(getApplication()).checkedFile(group.sha256, group.profile)
                store.approveSourcesBatch(pending, group.sha256)
            }
            refresh()
            mutable.update { state ->
                val cur = state.runtimeBatchPreflight ?: return@update state
                val updatedGroups = cur.groups.map { g ->
                    if (g.key != groupKey) g else {
                        val now = System.currentTimeMillis()
                        val updatedSources = g.executableSources.map { s ->
                            s.copy(runtimeSha256 = g.sha256, runtimeConfigDigest = s.configDigest, runtimeApprovedAt = if (s.runtimeApprovedAt > 0) s.runtimeApprovedAt else now)
                        }
                        g.copy(executableSources = updatedSources, alreadyApprovedCount = updatedSources.size)
                    }
                }
                state.copy(runtimeBatchPreflight = cur.copy(groups = updatedGroups))
            }
        }
    }
    fun approveAllCompatibleRuntimeGroups() {
        val preflight = mutable.value.runtimeBatchPreflight ?: return
        val targetGroups = preflight.groups.filter { it.sha256.isNotBlank() && it.pendingApproveSources.isNotEmpty() }
        if (targetGroups.isEmpty()) return message("所有兼容运行包均已批准")
        viewModelScope.launch {
            var totalApproved = 0
            withContext(Dispatchers.IO) {
                val artifacts = RuntimeArtifacts(getApplication())
                for (group in targetGroups) {
                    artifacts.checkedFile(group.sha256, group.profile)
                    totalApproved += store.approveSourcesBatch(group.pendingApproveSources, group.sha256)
                }
            }
            refresh()
            mutable.update { state ->
                val cur = state.runtimeBatchPreflight ?: return@update state
                val now = System.currentTimeMillis()
                val updatedGroups = cur.groups.map { g ->
                    if (g.sha256.isBlank() || g.executableSources.isEmpty()) g else {
                        val updatedSources = g.executableSources.map { s ->
                            s.copy(runtimeSha256 = g.sha256, runtimeConfigDigest = s.configDigest, runtimeApprovedAt = if (s.runtimeApprovedAt > 0) s.runtimeApprovedAt else now)
                        }
                        g.copy(executableSources = updatedSources, alreadyApprovedCount = updatedSources.size)
                    }
                }
                state.copy(runtimeBatchPreflight = cur.copy(groups = updatedGroups, showDialog = false))
            }
        }
    }
    fun revokeRuntime(source: Source) { viewModelScope.launch {
        withContext(Dispatchers.IO) {
            store.updateSource(source.id) { it.copy(runtimeSha256 = "", runtimeConfigDigest = "", runtimeApprovedAt = 0, webParseApproved = false) }
            WebSessions.clear(getApplication(), source.id)
        }
        runtimeSessionCache.clear(); detailSessionCache.clear()
        (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
        refresh()
    } }
    fun toggleWebParse(source: Source) { viewModelScope.launch {
        val enabled = !source.webParseApproved
        val updated = withContext(Dispatchers.IO) {
            store.updateSource(source.id) { current ->
                if (current.configDigest != source.configDigest || current.runtimeSha256 != source.runtimeSha256 || current.runtimeApprovedAt != source.runtimeApprovedAt || enabled && (!current.enabled || current.kind != 4 && !current.runtimeApproved)) null
                else current.copy(webParseApproved = enabled)
            }
        }
        if (updated == null) { refresh(); message("配置或执行批准已变化，请刷新来源后重试"); return@launch }
        if (!enabled) {
            withContext(Dispatchers.IO) { WebSessions.clear(getApplication(), source.id) }
            (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
        }
        refresh()
    } }
    private suspend fun recordHealth(source: Source, health: String) {
        val updated = withContext(Dispatchers.IO) { store.updateSourceHealth(source, health) } ?: return
        mutable.update { it.copy(sources = it.sources.map { row -> if (row.id == updated.id) updated else row }) }
    }
    fun checkAllSources(currentRepositoryOnly: Boolean = false) {
        if (sourceBatchJob?.isActive == true) return
        val targets = mutable.value.sources.filter { !currentRepositoryOnly || it.origin == mutable.value.activeRepository }
        if (targets.isEmpty()) return message("没有可检查的来源")
        val batchGeneration = ++sourceBatchGeneration
        sourceBatchRestore?.cancel()
        mutable.update { it.copy(sourceBatch = SourceBatchProgress(targets.size), sourceBatchHistoryPhase = SourceBatchHistoryPhase.READY) }
        sourceBatchJob = viewModelScope.launch {
            val checker = SourceCompatibilityChecker(repository)
            var wasCancelled = false
            var started = false
            try {
                withContext(Dispatchers.IO) { store.startSourceBatch(targets.size) }; started = true
                val semaphore = kotlinx.coroutines.sync.Semaphore(4)
                coroutineScope {
                    targets.map { source -> async {
                        semaphore.acquire()
                        try {
                            ensureActive()
                            val result = withContext(Dispatchers.IO) { checker.check(source) }
                            withContext(Dispatchers.IO) { store.updateSourceHealth(source, result.state.label); store.recordSourceBatch(result) }
                            if (batchGeneration == sourceBatchGeneration) mutable.update { state -> state.copy(sourceBatch = state.sourceBatch?.let {
                                it.copy(completed = it.completed + 1, results = it.results + (source.id to result))
                            }) }
                        } finally {
                            semaphore.release()
                        }
                    } }.awaitAll()
                }
            } catch (cancelled: CancellationException) { wasCancelled = true; throw cancelled }
            catch (_: Exception) { wasCancelled = true; message("检查中断，请保留结果后重试") }
            finally {
                checker.clear()
                if (started) withContext(NonCancellable + Dispatchers.IO) { store.finishSourceBatch(wasCancelled) }
                if (batchGeneration == sourceBatchGeneration) mutable.update { it.copy(sourceBatch = it.sourceBatch?.copy(running = false, cancelled = wasCancelled)) }
                refresh()
            }
        }
    }
    fun cancelSourceChecks() { sourceBatchJob?.cancel() }
    fun disableIncompatibleSources() {
        if (mutable.value.sourceBatchHistoryPhase != SourceBatchHistoryPhase.READY ||
            mutable.value.sourceBatch?.running == true || batchMutationJob?.isActive == true) return
        val targets = mutable.value.sourceBatch?.results?.values.orEmpty().filter { it.canDisable }.map { it.source }
        batchMutationJob = viewModelScope.launch {
            val changed = withContext(Dispatchers.IO) { store.setSourcesEnabled(targets, false) }
            val undoCount = withContext(Dispatchers.IO) { store.sourceBatchUndo().size }
            mutable.update { it.copy(batchUndoCount = undoCount) }
            if (changed.any { it.runtimeApproved }) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
            refresh()
        }
    }
    fun undoBatchDisable() {
        if (mutable.value.sourceBatchHistoryPhase != SourceBatchHistoryPhase.READY ||
            batchMutationJob?.isActive == true || mutable.value.sourceBatch?.running == true) return
        batchMutationJob = viewModelScope.launch {
        withContext(Dispatchers.IO) { store.setSourcesEnabled(store.sourceBatchUndo(), true).also { store.clearBatchUndo() } }
        mutable.update { it.copy(batchUndoCount = 0) }
        refresh()
    } }
    fun checkSource(source: Source) = runRequest {
        try {
            val result = repository.page(source)
            val health = if (result.media.isEmpty() && result.categories.isEmpty()) "L0 · 接口返回空目录" else "L1 · 目录可读取；播放需另验"
            recordHealth(source, health)
            message("${source.name}：${result.media.size} 项 · $health")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { recordHealth(source, "请求失败 · ${e.javaClass.simpleName}"); throw e }
    }
    fun deepCheckSource(source: Source) = runRequest { token ->
        require(source.enabled && source.supported && source.kind != -1) { "请先启用来源并完成所需的运行包审核" }
        withTimeout(60_000) {
            val home = repository.page(source)
            val preview = home.media.firstOrNull() ?: home.categories.firstOrNull()?.let { repository.page(source, it.id).media.firstOrNull() }
                ?: error("目录没有可检查的样本")
            val detail = repository.page(source, detail = preview.remoteId).media.firstOrNull { it.remoteId == preview.remoteId }
                ?: error("DETAIL · 来源未返回样本详情")
            val line = detail.lines.firstOrNull { it.episodes.isNotEmpty() } ?: error("PLAYER_CONTENT · 样本没有播放线路")
            val episode = line.episodes.first()
            val resolved = if (source.kind in setOf(3, 4)) {
                try { repository.resolve(source, episode, line.name) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { throw sourcePlaybackFailure(source, failure) }
            } else ResolvedPlayback(episode.url, emptyMap())
            val proxy = resolved.lease.isNotBlank() || resolved.url.startsWith("http://127.0.0.1") || resolved.url.startsWith("http://localhost")
            if (!proxy) {
                try { repository.fetchResponse(resolved.url, limit = 512 * 1024,
                    headers = SourceHttpRedirects.playbackHeaders(source, resolved.url) + resolved.headers + mapOf("Range" to "bytes=0-65535")) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { throw SourcePlaybackFailure(PlaybackFailureStage.MEDIA_HTTP, failure) }
            }
            coroutineContext.ensureActive()
            require(store.source(source.id)?.configDigest == source.configDigest && store.source(source.id)?.enabled == true) { "来源配置已变化，检查结果已丢弃" }
            if (generation == token) message("样本 ${detail.title.take(60)} · ${line.name.take(40)} · " +
                if (proxy) "播放任务已取得；需实际播放验证代理和首帧" else "媒体响应可读取；清单、分片与首帧仍需实际播放验证")
        }
    }
    fun confirmImport(autoPrepareRuntimes: Boolean = false) {
        val preview = mutable.value.importPreview ?: return
        runRequest {
            val pending = pendingImport ?: error("导入预览已失效，请重新读取配置")
            require(pending.first == preview.origin) { "导入预览与原始配置不匹配，请重新读取" }
            var committed: LibraryStore.ImportCommit? = null
            var pendingDynamicSources: List<Source> = emptyList()
            val localCopy = pendingLocalFile
            val enabledAfterImport = mutable.value.enabledRepositoryOrigins + preview.origin
            try {
                withContext(Dispatchers.IO) {
                    if (localCopy != null && Uri.fromFile(localCopy.first).toString() == preview.origin) {
                        val target = localCopy.first
                        target.parentFile?.mkdirs()
                        val temp = java.io.File(target.parentFile, "${target.name}.tmp")
                        temp.writeBytes(localCopy.second)
                        if (!temp.renameTo(target)) {
                            target.writeBytes(localCopy.second)
                            temp.delete()
                        }
                    }
                    committed = store.commitImport(preview, pending.second, pending.third)
                    NetworkRulesStore.updateOrigin(preview.origin, preview.networkRules)
                    repositoryPreferences.edit().putString("origin", preview.origin)
                        .putStringSet("enabled_origins", enabledAfterImport).commit()
                    if (autoPrepareRuntimes) {
                        pendingDynamicSources = store.sources().filter {
                            it.origin == preview.origin && it.kind == 3 && it.enabled && !it.runtimeApproved
                        }
                    }
                }
            } finally {
                // A cancellation after the transaction commits must still invalidate removed/changed source sessions.
                if (committed != null) {
                    runtimeSessionCache.clear(); detailSessionCache.clear()
                    if (committed!!.invalidateRuntime) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
                    refreshSources()
                    refreshPersonal()
                    refreshMusic()
                }
            }
            clearImportContext()
            mutable.update { it.copy(importReturnTarget = "", importHasParent = false, importPreview = null, importChain = emptyList(), activeRepository = preview.origin,
                enabledRepositories = enabledAfterImport, selectedSource = "", selectedSourceDigest = "",
                categories = emptyList(), category = "", items = emptyList(), detail = null, sourceFilters = emptyMap(), selectedFilters = emptyMap(),
                searchStatuses = emptyList(), catalogAnchor = "", catalogAnchorIndex = -1, epg = null, epgUrl = "", liveAnchor = "",
                message = "") }
            if (pendingDynamicSources.isNotEmpty()) {
                preflightAllRuntimes(
                    currentRepositoryOnly = true,
                    targetOrigin = preview.origin,
                    autoApproveCompatible = true,
                    openDialogWhenDone = false,
                    preloadedTargets = pendingDynamicSources,
                )
            }
        }
    }
    fun toggle(source: Source) { viewModelScope.launch {
        withContext(Dispatchers.IO) { store.source(source.id)?.let { store.saveSources(listOf(it.copy(enabled = !it.enabled))) } }
        runtimeSessionCache.clearSource(source.id); detailSessionCache.clearSource(source.id)
        if (source.kind == 3 && source.enabled && source.runtimeApproved) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
        refresh()
    } }
    fun delete(source: Source) { viewModelScope.launch {
        withContext(Dispatchers.IO) { store.deleteSource(source.id); WebSessions.clear(getApplication(), source.id) }
        runtimeSessionCache.clearSource(source.id); detailSessionCache.clearSource(source.id)
        if (source.kind == 3 && source.runtimeApproved) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
        refresh()
    } }
    fun previewRepositoryDeletion() {
        val origin = mutable.value.activeRepository ?: return message("尚无当前仓库")
        runRequest {
            val preview = withContext(Dispatchers.IO) { store.previewRepositoryDeletion(origin) }
            require(preview != null) { "此仓库已无可删除内容" }
            mutable.update { it.copy(repositoryDeletion = preview) }
        }
    }
    fun dismissRepositoryDeletion() { mutable.update { it.copy(repositoryDeletion = null) } }
    fun showRevisions() { mutable.value.activeRepository?.let(::loadRevisions) ?: message("尚无当前仓库") }
    private fun loadRevisions(origin: String) = runRequest {
        val history = withContext(Dispatchers.IO) { store.revisionHistory(origin) }
        mutable.update { it.copy(revisionHistory = history, revisionRestore = null) }
    }
    fun dismissRevisions() { mutable.update { it.copy(revisionHistory = null, revisionRestore = null) } }
    fun previewRevisionRestore(revision: Int) {
        val origin = mutable.value.revisionHistory?.origin ?: return
        runRequest {
            val plan = withContext(Dispatchers.IO) { store.previewRevisionRestore(origin, revision) }
            mutable.update { it.copy(revisionRestore = plan) }
        }
    }
    fun dismissRevisionRestore() {
        val origin = mutable.value.revisionRestore?.snapshot?.origin ?: return
        mutable.update { it.copy(revisionRestore = null) }; loadRevisions(origin)
    }
    fun confirmRevisionRestore() {
        val plan = mutable.value.revisionRestore ?: return
        runRequest {
            var committed: LibraryStore.ImportCommit? = null
            try {
                withContext(Dispatchers.IO) { committed = store.restoreRevision(plan) }
            } finally {
                if (committed != null) {
                    if (committed!!.invalidateRuntime) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
                    if (mutable.value.activeRepository == plan.snapshot.origin) mutable.update { it.copy(
                        selectedSource = "", selectedSourceDigest = "", detail = null, items = emptyList(), categories = emptyList(), category = "",
                        sourceFilters = emptyMap(), selectedFilters = emptyMap(), searchStatuses = emptyList(), pageNumber = 1, pageCount = 1,
                        pageCountKnown = true, catalogPaginated = true,
                        catalogAnchor = "", catalogAnchorIndex = -1, catalogAnchorSource = "", catalogAnchorGroupIndex = -1,
                        epg = null, epgUrl = "", epgMessage = "未配置节目单", epgFetchedAt = 0, epgLastAttempt = 0, liveAnchor = "") }
                    mutable.update { it.copy(revisionRestore = null, revisionHistory = null) }; refresh()
                }
            }
        }
    }
    fun confirmRepositoryDeletion() {
        val preview = mutable.value.repositoryDeletion ?: return
        runRequest {
            var removed: List<Source>? = null
            var nextOrigin: String? = null
            var cleanupFailed = false
            try {
                withContext(Dispatchers.IO) {
                    removed = store.deleteRepository(preview)
                    NetworkRulesStore.removeOrigin(preview.origin)
                    nextOrigin = store.preferredRepository()
                }
            } finally {
                if (removed != null) withContext(NonCancellable) {
                    // Commit may finish just before cancellation: revoke sessions and complete the visible transition regardless.
                    if (removed!!.any { it.runtimeApproved }) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
                    withContext(Dispatchers.IO) {
                        if (runCatching { ParserChoices.clear(getApplication(), preview.origin) }.isFailure) cleanupFailed = true
                        removed!!.forEach { source -> if (runCatching { WebSessions.clear(getApplication(), source.id) }.isFailure) cleanupFailed = true }
                    }
                    val enabledAfterDelete = mutable.value.enabledRepositoryOrigins - preview.origin
                    val nextManagementOrigin = enabledAfterDelete.sorted().firstOrNull() ?: nextOrigin
                    repositoryPreferences.edit().putStringSet("enabled_origins", enabledAfterDelete).apply {
                        if (mutable.value.activeRepository == preview.origin) {
                            if (nextManagementOrigin == null) remove("origin") else putString("origin", nextManagementOrigin)
                        }
                    }.apply()
                    if (mutable.value.activeRepository == preview.origin) {
                        mutable.update { it.copy(activeRepository = nextManagementOrigin, enabledRepositories = enabledAfterDelete, selectedSource = "", selectedSourceDigest = "", detail = null,
                            items = emptyList(), categories = emptyList(), category = "", sourceFilters = emptyMap(), selectedFilters = emptyMap(),
                            searchStatuses = emptyList(), catalogAnchor = "", catalogAnchorIndex = -1, catalogAnchorSource = "", catalogAnchorGroupIndex = -1,
                            pageNumber = 1, pageCount = 1, pageCountKnown = true, catalogPaginated = true, epg = null, epgUrl = "", epgMessage = "未配置节目单", epgFetchedAt = 0, epgLastAttempt = 0, liveAnchor = "") }
                    } else mutable.update { it.copy(enabledRepositories = enabledAfterDelete) }
                    mutable.update { it.copy(repositoryDeletion = null) }; refresh()
                }
            }
            if (cleanupFailed) message("仓库已删除，但部分登录态文件清理失败（已失去来源授权）")
        }
    }
    fun favorite(media: Media) { viewModelScope.launch {
        withContext(Dispatchers.IO) { store.toggleFavorite(media) }; refreshPersonal()
    } }
    fun removeFavorites(medias: List<Media>) { viewModelScope.launch {
        withContext(Dispatchers.IO) { store.deleteFavorites(medias.map { it.id }) }; refreshPersonal()
    } }
    fun deleteHistory(media: Media) { viewModelScope.launch { withContext(Dispatchers.IO) { store.deleteHistory(media.id) }; refreshPersonal() } }
    fun removeHistory(medias: List<Media>) { viewModelScope.launch {
        withContext(Dispatchers.IO) { store.deleteHistories(medias.map { it.id }) }; refreshPersonal()
    } }
    fun locateSource(media: Media) {
        val source = mutable.value.sources.firstOrNull { it.id == media.sourceId } ?: return message("原来源已移除，请重新搜索")
        selectRepository(source.origin)
        if (media.domain == "live") { page("直播"); browse(source, liveAnchor = media.id) }
        else { page("影视"); browse(source) }
    }
    fun openSource(source: Source) {
        selectRepository(source.origin)
        if (source.kind == -1) { page("直播"); browse(source) } else { page("影视"); browse(source) }
    }
    fun openHomeBrowse() {
        val current = mutable.value
        val available = current.contentSources.filter { it.enabled && it.supported }
        val source = homeBrowseSource(available, current.activeRepository)
        if (source == null) page("来源") else openSource(source)
    }
    fun relinkSearch(title: String) { page("搜索"); search(title) }
    fun importText(text: String) = runRequest { token ->
        val preview = CatalogParser.import(text, "pairing://${System.currentTimeMillis()}")
        if (generation == token) {
            clearImportContext(); importResolved[preview.origin] = preview.configBase
            pendingImport = Triple(preview.origin, "", text)
            mutable.update { it.copy(importReturnTarget = "", importHasParent = false, importChain = listOf(preview.origin), importPreview = preview) }
        }
    }
    fun importPairedFile(fileName: String, text: String) = runRequest { token ->
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 4 * 1024 * 1024) { "配置超过 4 MB（首版上限），请拆分后导入" }
        val safeName = sanitizePairedFileName(fileName)
        val dir = java.io.File(getApplication<Application>().filesDir, "live")
        val target = java.io.File(dir, stagedLocalImportFileName("pairing-file://$safeName", text))
        val origin = Uri.fromFile(target).toString()
        val preview = CatalogParser.import(text, origin)
        val diff = withContext(Dispatchers.IO) { store.snapshotDiff(preview.origin, preview.sources, newWarehouses = preview.warehouses, newRaw = text) }
        if (generation == token) {
            clearImportContext(); importResolved[preview.origin] = preview.configBase
            pendingImport = Triple(preview.origin, safeName, text)
            pendingLocalFile = target to bytes
            mutable.update { it.copy(importReturnTarget = "", importHasParent = false, importChain = listOf(preview.origin), importPreview = preview.copy(revisionDiff = diff)) }
        }
    }
    fun exportMigration(): String = Migration.export(getApplication())
    fun importMigration(text: String) = runRequest { token ->
        val preview = withContext(Dispatchers.IO) { Migration.preview(text) }
        pendingMigration = text
        if (generation == token) mutable.update { it.copy(migrationPreview = preview) }
    }
    fun dismissMigration() { pendingMigration = null; mutable.update { it.copy(migrationPreview = null) } }
    fun confirmMigration(replaceConflicts: Boolean = false) {
        val text = pendingMigration ?: return
        runRequest {
            val result = withContext(Dispatchers.IO) { Migration.apply(getApplication(), text, replaceConflicts) }
            if (replaceConflicts) (getApplication<Application>() as FreedeskApplication).sourceRuntime.reset()
            pendingMigration = null
            dismissMigration(); refresh(); message(result)
        }
    }
    fun previewMigrationUndo() = runRequest { token ->
        val preview = withContext(Dispatchers.IO) { MigrationUndo.preview(store) } ?: error("没有可撤销的成功迁移")
        if (generation == token) mutable.update { it.copy(migrationUndoPreview = preview) }
    }
    fun dismissMigrationUndo() { mutable.update { it.copy(migrationUndoPreview = null) } }
    fun confirmMigrationUndo(keepConflicts: Boolean) {
        val preview = mutable.value.migrationUndoPreview ?: return
        runRequest {
            val runtime = (getApplication<Application>() as FreedeskApplication).sourceRuntime
            runtime.reset()
            val result = withContext(Dispatchers.IO) { MigrationUndo.restore(store, preview.token, keepConflicts) }
            runtime.reset()
            dismissMigrationUndo(); refresh(); message(result)
        }
    }
    fun checkUpdateFeed(url: String, channel: String) = runUpdateRequest { token ->
        val normalized = updateHttpsUrl(url)
        require(channel in setOf("stable", "test"))
        getApplication<Application>().getSharedPreferences("updates", 0).edit().putString("feed", normalized).putString("channel", channel).apply()
        mutable.update { it.copy(updateOffer = null, updateReady = null, updateProgress = -1) }
        val offer = UpdateFeedClient.check(getApplication(), normalized, channel)
        if (updateGeneration == token) {
            mutable.update { it.copy(updateOffer = offer) }
            message(if (offer == null) "当前渠道没有适用于本机的新版本（包名、签名、系统与架构均需匹配）" else "发现 ${offer.release.versionName} · ${offer.asset.abi}；确认后下载")
        }
    }
    fun clearUpdateOffer() {
        updateGeneration++
        updateJob?.cancel()
        updateJob = null
        mutable.update { it.copy(updateOffer = null, updateReady = null, updateProgress = -1, busy = false) }
    }
    fun downloadOfferedUpdate() {
        val offer = mutable.value.updateOffer ?: return
        runUpdateRequest { token ->
            mutable.update { it.copy(updateProgress = 0, updateReady = null) }
            var file: java.io.File? = null
            try {
                val downloaded = ApkUpdater.download(getApplication(), offer.asset.url, offer.asset) { percent -> if (updateGeneration == token) mutable.update { it.copy(updateProgress = percent) } }
                file = downloaded
                val version = withContext(Dispatchers.IO) { ApkUpdater.verify(getApplication(), downloaded, offer) }
                if (updateGeneration == token) mutable.update { it.copy(updateProgress = -1, updateReady = downloaded.absolutePath to version) }
            } catch (failure: Exception) { file?.delete(); throw failure }
            finally { if (updateGeneration == token) mutable.update { it.copy(updateProgress = -1) } }
        }
    }
    fun updateApk(url: String) = runUpdateRequest { token ->
        mutable.update { it.copy(updateProgress = 0, updateReady = null, updateOffer = null) }
        var file: java.io.File? = null
        try {
            val downloaded = ApkUpdater.download(getApplication(), url) { percent -> if (updateGeneration == token) mutable.update { it.copy(updateProgress = percent) } }
            file = downloaded
            val version = withContext(Dispatchers.IO) { ApkUpdater.verify(getApplication(), downloaded) }
            if (updateGeneration == token) mutable.update { it.copy(updateReady = downloaded.absolutePath to version) }
        } catch (failure: Exception) { file?.delete(); throw failure }
        finally { if (updateGeneration == token) mutable.update { it.copy(updateProgress = -1) } }
    }
    fun installUpdate(path: String) { viewModelScope.launch {
        runCatching { ApkUpdater.install(getApplication(), java.io.File(path)) }
            .onSuccess { message("已交给系统安装器，请在系统对话框中确认") }
            .onFailure { message(it.message?.take(120) ?: "系统安装器启动失败") }
    } }
    private fun cachedVodPage() = mutable.value.let { state ->
        catalogPageCache.browseSnapshot(state.catalogRoute, state.enabledRepositoryOrigins)
            ?: runtimeSessionCache.browseSnapshot(state.catalogRoute, state.enabledRepositoryOrigins)
    }

    private fun restoreCachedVodPage(saved: CatalogBrowseSnapshot) {
        val token = generation
        vodRestoreRequest = viewModelScope.launch {
            val source = withContext(Dispatchers.IO) { store.source(saved.source.id) }
            vodRestoreRequest = null
            if (token != generation || mutable.value.page != "影视" || mutable.value.selectedSource != saved.source.id) return@launch
            val currentSaved = catalogPageCache.browseSnapshot(saved.route, saved.origins)
                ?: runtimeSessionCache.browseSnapshot(saved.route, saved.origins)
            if (currentSaved !== saved) {
                mutable.update { it.copy(catalogRestoring = false) }
                restoreVodPage()
                return@launch
            }
            if (source == null || !source.enabled || !source.supported || source.configDigest != saved.source.configDigest ||
                source.runtimeSha256 != saved.source.runtimeSha256 || source.runtimeApprovedAt != saved.source.runtimeApprovedAt ||
                mutable.value.enabledRepositoryOrigins != saved.origins || source.origin !in saved.origins) {
                catalogPageCache.forgetBrowse(saved.route)
                runtimeSessionCache.forgetBrowse(saved.route)
                mutable.update { state -> state.copy(catalogRestoring = false, sources = state.sources.mapNotNull {
                    if (it.id == saved.source.id) source else it
                }) }
                restoreVodPage()
                return@launch
            }
            catalogLoadedAt = saved.loadedAt
            catalogFocus = saved.anchor to saved.anchorIndex
            mutable.update { it.copy(selectedSource = source.id, selectedSourceDigest = source.configDigest,
                category = saved.category, selectedFilters = saved.filters, categories = saved.page.categories,
                sourceFilters = saved.page.sourceFilters, items = saved.page.media, pageNumber = saved.page.page,
                pageCount = saved.page.pageCount, pageCountKnown = saved.page.pageCountKnown,
                catalogPaginated = isCatalogPaginated(source, saved.category),
                catalogNextPage = saved.nextPage, catalogHasMore = saved.hasMore,
                catalogRoute = saved.route, catalogAnchor = saved.anchor, catalogAnchorIndex = saved.anchorIndex,
                catalogAppendError = "", catalogLoadingMore = false, catalogRestoring = false) }
        }
    }
    fun restoreVodPage() {
        if (mutable.value.selectedSource.isNotBlank() || vodRestoreRequest?.isActive == true) return
        cachedVodPage()?.let { restoreCachedVodPage(it); return }
        val prefs = vodPreferences
        val sourceId = prefs.getString("sourceId", "").orEmpty()
        if (sourceId.isBlank()) return
        val source = mutable.value.contentSources.firstOrNull { it.id == sourceId && it.enabled && it.supported && it.kind != -1 } ?: return
        val sameConfig = prefs.getString("digest", "") == source.configDigest
        val filters = if (sameConfig) runCatching {
            val json = org.json.JSONObject(prefs.getString("filters", "{}").orEmpty())
            json.keys().asSequence().associateWith { json.getString(it) }
        }.getOrDefault(emptyMap()) else emptyMap()
        browse(source, if (sameConfig) prefs.getString("category", "").orEmpty() else "", if (sameConfig) prefs.getInt("page", 1) else 1,
            filters = filters, restoreCategory = sameConfig)
    }
    fun importMedia(uris: List<Uri>) = runRequest {
        val app = getApplication<Application>()
        val songs = withContext(Dispatchers.IO) { uris.map { uri ->
            runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(app, uri)
                val fallback = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "本地媒体"
                val domain = if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") "vod" else "music"
                val media = MusicMetadataReader.enrich(Media(stableId(uri.toString()), "local", uri.toString(), fallback, domain = domain, fileRevision = localMusicRevision(app, uri)), retriever)
                media.copy(lines = listOf(PlayLine("本地文件", listOf(Episode(media.title, uri.toString())))))
            } finally { retriever.release() }
        } }
        withContext(Dispatchers.IO) { store.saveMusic(songs) }
        refreshMusic()
    }
    override fun onCleared() { runtimeBatchJob?.cancel(); batchMutationJob?.cancel(); sourceBatchJob?.cancel(); detailJob?.cancel(); updateJob?.cancel(); request?.cancel(); super.onCleared() }
}



