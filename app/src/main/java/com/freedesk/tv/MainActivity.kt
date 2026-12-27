package com.freedesk.tv

import android.Manifest
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.common.util.concurrent.ListenableFuture

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()
    private var controller by mutableStateOf<MediaController?>(null)
    private var connection: ListenableFuture<MediaController>? = null
    private var playbackSessionError by mutableStateOf("")
    private var resumedOnce = false
    private var lyricsTarget: String? = null
    private var artworkTarget: String? = null
    private var subtitleTarget: String? = null
    private var lyricsRevision by mutableIntStateOf(0)
    private var artworkRevision by mutableIntStateOf(0)
    private var subtitleRevision by mutableIntStateOf(0)
    private var folderRevision by mutableIntStateOf(0)
    private var safRevision by mutableIntStateOf(0)
    private var diagnosticDocument: String? = null
    private var migrationDraft: String? = null
    private var migrationExportPreparing = false
    private fun openReminderIntent(intent: android.content.Intent) {
        val id = intent.getStringExtra("reminderId") ?: return
        intent.removeExtra("reminderId")
        model.openReminder(id)
    }
    private val diagnosticPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val document = diagnosticDocument; diagnosticDocument = null
        if (uri != null && document != null) lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) {
                Diagnostics.write(this@MainActivity, uri, document)
            } }.onFailure { model.message("诊断导出失败，请更换保存位置后重试") }
        }
    }
    private fun exportDiagnostics(document: String) {
        diagnosticDocument = document
        runCatching { diagnosticPicker.launch("Freedesk-TV-diagnostics.json") }
            .onFailure { diagnosticDocument = null; model.message("设备没有可用的系统文件保存器") }
    }
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { LocalFolders(this@MainActivity).save(uri) } }
                .onSuccess { folderRevision++ }
                .onFailure { model.message("目录授权失败，请重新选择") }
        }
    }
    private var safRebindId: String? = null
    private val safTreePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) lifecycleScope.launch {
            val rebind = safRebindId; safRebindId = null
            runCatching { withContext(Dispatchers.IO) {
                val locations = MusicLocations(this@MainActivity)
                if (rebind == null) locations.addSaf(locations.safName(uri), uri) else locations.rebindSaf(rebind, uri)
            } }.onSuccess { safRevision++ }
                .onFailure { model.message("目录授权失败：${it.message?.take(80) ?: "请重新选择"}") }
        }
    }
    private fun chooseSafTree(rebindId: String? = null) {
        safRebindId = rebindId
        runCatching { safTreePicker.launch(null) }
            .onFailure { model.message("设备没有可用的系统目录选择器，请先安装或启用文件管理器") }
    }
    private fun chooseMusicFolder() {
        val initial = runCatching {
            LocalFolders(this).root().takeIf { it.isNotBlank() }?.let { value ->
                val tree = android.net.Uri.parse(value)
                android.provider.DocumentsContract.buildDocumentUri(tree.authority, android.provider.DocumentsContract.getTreeDocumentId(tree))
            }
        }.getOrNull()
        runCatching { folderPicker.launch(initial) }
            .onFailure { model.message("设备没有可用的系统目录选择器，请先安装或启用文件管理器") }
    }
    private val lyricsPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = lyricsTarget
        lyricsTarget = null
        if (uri != null && target != null) lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val record = org.json.JSONObject(target)
                    val media = Media.from(record)
                    contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    MusicAssets(this@MainActivity).bindLyrics(media, uri, record.getString("_assetStamp"))
                }
            }.onSuccess { lyricsRevision++ }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    model.message(if (it.message.orEmpty().contains("已改变")) "音乐身份已改变，请刷新曲库后重新绑定歌词" else "歌词导入失败，请检查文件与读取授权后重试")
                }
        }
    }
    private val artworkPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = artworkTarget; artworkTarget = null
        if (uri != null && target != null) lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val record = org.json.JSONObject(target)
                MusicAssets(this@MainActivity).bindCover(Media.from(record), uri, record.getString("_assetStamp"))
            } }.onSuccess { artworkRevision++ }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    model.message(if (it.message.orEmpty().contains("已改变")) "音乐身份已改变，请刷新曲库后重新绑定封面" else "封面导入失败，请检查读取授权并选择不超过 5 MiB 的有效图片")
                }
        }
    }
    private fun assetTarget(song: String): String? = controller?.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.takeIf {
        runCatching { org.json.JSONObject(it).getString("id") == song }.getOrDefault(false)
    }?.let { payload -> org.json.JSONObject(payload).apply { put("_assetStamp", MusicAssets(this@MainActivity).stamp(Media.from(this))) }.toString() }
    private val configPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = result.data?.data
            if (uri != null && uri.scheme in listOf("content", "file")) importConfigFile(uri)
            else model.message("文件管理器未返回可读取的文件，请重新选择")
        }
    }
    private var localConfigBrowser: ConfigFileBrowser? = null
    internal fun importConfigFile(uri: android.net.Uri) {
        model.importFile(uri) { chooseConfig(preferSystem = false) }
    }
    private fun launchDocumentPicker(picker: androidx.activity.result.ActivityResultLauncher<android.content.Intent>): Boolean {
        for (action in listOf(android.content.Intent.ACTION_OPEN_DOCUMENT, android.content.Intent.ACTION_GET_CONTENT)) {
            try {
                picker.launch(android.content.Intent(action).setType("*/*")
                    .addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
                return true
            } catch (_: android.content.ActivityNotFoundException) {
                // TV ROMs can omit the system documents app.
            } catch (_: SecurityException) {
                // Disabled/vendor-only pickers also need the app-owned fallback.
            } catch (_: RuntimeException) {
                // Some TV ROMs throw a parcelled framework NPE while resolving a missing
                // documents component. Keep this boundary around the external launch only.
            }
        }
        return false
    }
    internal fun chooseConfig(preferSystem: Boolean = true) {
        if (preferSystem && launchDocumentPicker(configPicker)) return
        localConfigBrowser?.close()
        localConfigBrowser = ConfigFileBrowser(this, lifecycleScope,
            openPicker = { chooseConfig(preferSystem = true) }, select = model::importFile).also { it.open() }
    }
    private val migrationPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val token = migrationDraft; migrationDraft = null
        if (token == null) {
            if (uri != null) model.message("待导出资料已失效，请重新导出")
        } else if (uri == null) MigrationExportDraft(this).clear(token)
        else lifecycleScope.launch {
            try { runCatching { withContext(Dispatchers.IO) {
                val bytes = MigrationExportDraft(this@MainActivity).read(token)
                contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: error("无法写入文件")
            } }
                .onSuccess { model.message("迁移包已导出，可保存到 U 盘或网盘后在新设备恢复") }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; model.message("迁移包导出失败，请重新导出并更换保存位置后重试") }
            } finally { MigrationExportDraft(this@MainActivity).clear(token) }
        }
    }
    private val migrationImportPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = result.data?.data
            if (uri != null && uri.scheme in listOf("content", "file")) readMigration(uri)
            else model.message("文件管理器未返回可读取的迁移文件")
        }
    }
    internal fun readMigration(uri: android.net.Uri) {
        if (uri.scheme !in listOf("content", "file")) { model.message("不支持此迁移文件地址"); return }
        lifecycleScope.launch {
            val text = runCatching { withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { it.readBytesBounded(8 * 1024 * 1024).toString(Charsets.UTF_8) } ?: error("无法读取文件")
            } }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
            if (text == null) model.message("迁移包读取失败，请选择有效的 JSON 文件")
            else model.importMigration(text)
        }
    }
    private fun exportMigration() {
        lifecycleScope.launch {
            val document = runCatching { withContext(Dispatchers.IO) { model.exportMigration() } }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
            if (document == null) { model.message("迁移包生成失败，请重试"); return@launch }
            saveMigration(document)
        }
    }
    internal fun saveMigration(document: String, preferSystem: Boolean = true) {
        if (migrationExportPreparing || migrationDraft != null) { model.message("已有迁移导出正在处理，请完成或取消后重试"); return }
        migrationExportPreparing = true
        lifecycleScope.launch {
            try {
            if (preferSystem) {
                val drafts = MigrationExportDraft(this@MainActivity)
                var staged: String? = null
                try { withContext(Dispatchers.IO) { staged = drafts.stage(document) } }
                catch (failure: kotlinx.coroutines.CancellationException) { drafts.clear(staged); throw failure }
                catch (_: Exception) { model.message("无法准备迁移导出，请检查资料大小与存储空间"); return@launch }
                drafts.clear(migrationDraft); migrationDraft = staged
                try { migrationPicker.launch("Freedesk-TV-migration.json"); return@launch }
                catch (_: android.content.ActivityNotFoundException) { migrationDraft = null; drafts.clear(staged) }
                catch (_: SecurityException) { migrationDraft = null; drafts.clear(staged) }
                catch (_: RuntimeException) { migrationDraft = null; drafts.clear(staged) }
            }
            runCatching { withContext(Dispatchers.IO) { MigrationFiles.save(this@MainActivity, document) } }
                .onSuccess { model.message("迁移包已保存：${it.location}；可从迁移导入中的‘最近导出的迁移包’读取") }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; model.message("迁移包保存失败，请检查存储空间后重试") }
            } finally { migrationExportPreparing = false }
        }
    }
    internal fun importMigrationFile(preferSystem: Boolean = true) {
        if (preferSystem && launchDocumentPicker(migrationImportPicker)) return
        localConfigBrowser?.close()
        localConfigBrowser = ConfigFileBrowser(this, lifecycleScope, migration = true,
            openPicker = { importMigrationFile(preferSystem = true) }, select = ::readMigration).also { it.open() }
    }
    private val subtitlePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = subtitleTarget
        subtitleTarget = null
        if (uri != null && target != null) lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytesBounded(1024 * 1024) } ?: error("字幕不可读")
                    val file = SubtitleFile.parse(uri.lastPathSegment?.substringAfterLast('/') ?: "外挂字幕", bytes)
                    check(getSharedPreferences("subtitle", MODE_PRIVATE).edit()
                        .putString(target, org.json.JSONObject().put("uri", uri.toString()).put("name", file.name).toString()).commit()) { "字幕绑定未保存" }
                }
            }.onSuccess { subtitleRevision++ }
                .onFailure { model.message("字幕加载失败：${it.message?.take(80) ?: "请检查文件格式"}") }
        }
    }
    private val mediaPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) model.importMedia(uris) }
    private val networkPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) model.message("局域网权限未开启，NAS 与局域网直播可能无法连接；公网来源仍可使用")
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        model.message(if (granted) "通知已开启，请再次确认预约" else "通知未开启，无法发送节目提醒")
    }
    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else runCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName).putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, ReminderStore.CHANNEL)) }
            .recoverCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName"))) }
            .onFailure { model.message("当前设备无法打开通知设置，请在系统设置中允许 Freedesk-TV 通知") }
    }
    private fun ensurePlaybackController() {
        if (isDestroyed || isFinishing || connection != null) return
        val appContext = applicationContext
        val playbackModel = model
        // Media3 can keep the controller until pending session commands finish.
        val future = MediaController.Builder(appContext, SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onError(controller: MediaController, sessionError: androidx.media3.session.SessionError) {
                    val text = sessionError.message.takeIf { it.isNotBlank() } ?: "来源解析失败，请返回检查来源或更换线路"
                    playbackSessionError = text
                    playbackModel.message(text)
                }
            }).buildAsync()
        connection = future
        future.addListener({
            if (!isDestroyed) runCatching { future.get() }.onSuccess { controller = it }
                .onFailure { playbackModel.message("播放服务连接失败") }
        }, ContextCompat.getMainExecutor(appContext))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        migrationDraft = savedInstanceState?.getString("migrationDraft")?.takeIf(MigrationExportDraft::valid)
        if (intent?.hasExtra("reminderId") == true) openReminderIntent(intent)
        lyricsTarget = savedInstanceState?.getString("lyricsTarget")
        artworkTarget = savedInstanceState?.getString("artworkTarget")
        subtitleTarget = savedInstanceState?.getString("subtitleTarget")
        diagnosticDocument = savedInstanceState?.getString("diagnosticDocument")
        // 极速冷启动首帧：首帧上屏仅渲染与 AppTheme 无缝衔接的轻量底面，
        // 紧接下一 VSync（16ms）挂载完整首页，160ms 后再延迟拉起 PlaybackService（ExoPlayer/FFmpeg），
        // 彻底将播放服务与重对象构造移出冷启动关键路径。
        window.decorView.post {
            window.decorView.postDelayed(::ensurePlaybackController, 160L)
        }
        setContent {
            var firstFrameDrawn by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                withFrameNanos { }
                firstFrameDrawn = true
            }
            if (!firstFrameDrawn) {
                Box(Modifier.fillMaxSize().background(Color(0xFF15120E)))
            } else {
                val state by model.state.collectAsState()
                FreedeskApp(state, model, controller,
                    requestNotifications = ::requestNotifications,
                    pickMusicFolder = ::chooseMusicFolder, folderRevision = folderRevision,
                    safRevision = safRevision, pickSafTree = ::chooseSafTree,
                    lyricsRevision = lyricsRevision,
                    exportDiagnostics = ::exportDiagnostics,
                    // Providers disagree on .lrc MIME types; validate the bounded content after selection.
                    pickLyrics = { song -> assetTarget(song)?.let { lyricsTarget = it; runCatching { lyricsPicker.launch(arrayOf("*/*")) }.onFailure { lyricsTarget = null; model.message("当前设备未安装系统文件选择器") } } },
                    pickArtwork = { song -> assetTarget(song)?.let { artworkTarget = it; runCatching { artworkPicker.launch(arrayOf("image/*")) }.onFailure { artworkTarget = null; model.message("当前设备未安装系统文件选择器") } } }, artworkRevision = artworkRevision,
                    pickConfig = { chooseConfig() },
                    pickLocalConfig = { chooseConfig(preferSystem = false) },
                    pickMedia = { runCatching { mediaPicker.launch(arrayOf("audio/*", "video/*")) }.onFailure { model.message("当前设备未安装系统文件选择器，可通过音乐目录或来源添加媒体") } },
                    pickSubtitle = { key -> subtitleTarget = key; runCatching { subtitlePicker.launch(arrayOf("text/plain", "application/x-subrip", "text/x-ssa", "application/octet-stream", "*/*")) }.onFailure { subtitleTarget = null; model.message("设备没有可用的系统文件选择器") } },
                    subtitleRevision = subtitleRevision,
                    exportMigration = ::exportMigration, importMigrationFile = { importMigrationFile() },
                    requestLan = { if (Build.VERSION.SDK_INT >= 37) networkPermission.launch("android.permission.ACCESS_LOCAL_NETWORK") else model.message("当前系统不需要单独的局域网权限") },
                    playbackSessionError = playbackSessionError,
                    clearPlaybackSessionError = { playbackSessionError = "" })
            }
        }
    }
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent); setIntent(intent)
        openReminderIntent(intent)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("migrationDraft", migrationDraft)
        outState.putString("lyricsTarget", lyricsTarget)
        outState.putString("artworkTarget", artworkTarget)
        outState.putString("subtitleTarget", subtitleTarget)
        diagnosticDocument?.let { outState.putString("diagnosticDocument", it) }
        super.onSaveInstanceState(outState)
    }
    override fun onResume() {
        super.onResume()
        // 冷启动首帧已由 AppModel 异步加载个人数据，仅从后台切回前台时刷新，避免首帧重复 SQLite 查询。
        if (resumedOnce) {
            model.refreshPersonal()
        } else {
            resumedOnce = true
        }
    }
    override fun onStop() {
        if (!isChangingConfigurations) {
            val domain = controller?.currentMediaItem?.mediaMetadata?.extras?.getString("domain")
            if (domain != "music") controller?.pause()
            // A paused live timeline still refreshes HLS in the background. Keep the
            // item for explicit resume, but release its loading pipeline while hidden.
            if (domain == "live") controller?.stop()
        }
        super.onStop()
    }
    override fun onDestroy() {
        if (isFinishing) MigrationExportDraft(this).clear(migrationDraft)
        localConfigBrowser?.close()
        connection?.let { MediaController.releaseFuture(it) }
        connection = null
        controller = null
        super.onDestroy()
    }
}
