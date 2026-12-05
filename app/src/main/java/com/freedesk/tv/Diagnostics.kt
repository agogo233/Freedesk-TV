package com.freedesk.tv

import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object Diagnostics {
    fun write(context: Context, uri: android.net.Uri, document: String) {
        val bytes = document.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 64 * 1024) { "诊断内容过大" }
        (context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入文件")).use { it.write(bytes) }
    }

    fun create(context: Context, system: Boolean, library: Boolean,
               store: LibraryStore = (context.applicationContext as FreedeskApplication).library): String {
        require(system || library) { "请至少选择一类诊断内容" }
        // Only explicitly selected numeric/version fields enter the export; never serialize configuration payloads.
        val report = JSONObject().put("schemaVersion", 2).put("sourceCommit", BuildConfig.SOURCE_COMMIT)
        if (system) {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val metrics = context.resources.displayMetrics
            report.put("system", JSONObject().put("appVersion", info.versionName).put("package", context.packageName)
                .put("process64Bit", android.os.Process.is64Bit()).put("pageSizeBytes", android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE))
                .put("androidApi", Build.VERSION.SDK_INT).put("targetApi", context.applicationInfo.targetSdkVersion)
                .put("abis", org.json.JSONArray(Build.SUPPORTED_ABIS.toList())).put("displayWidthPx", metrics.widthPixels)
                .put("displayHeightPx", metrics.heightPixels).put("densityDpi", metrics.densityDpi)
                .put("systemFontScale", context.resources.configuration.fontScale))
        }
        if (library) {
            val db = store.readableDatabase
            db.beginTransaction()
            try {
                fun count(table: String, condition: String = "") = db.rawQuery("SELECT count(*) FROM $table $condition", null).use { it.moveToFirst(); it.getInt(0) }
                val sources = store.sources()
                report.put("libraryCounts", JSONObject().put("databaseVersion", db.version).put("sources", sources.size)
                    .put("enabledSources", sources.count { it.enabled }).put("approvedRuntimeSources", sources.count { it.runtimeApproved })
                    .put("localMedia", count("music")).put("indexedTracks", count("music_tracks"))
                    .put("unavailableIndexedTracks", count("music_tracks", "WHERE available=0"))
                    .put("musicLocations", count("music_locations")).put("favorites", count("favorites"))
                    .put("history", count("history")).put("playlists", count("playlists")))
                report.put("runtimeSessionEvents", RuntimeAudit.snapshot())
                com.freedesk.tv.youtube.YouTubeAuthDiagnostics.read(context)?.let { report.put("youtubeAuthStatus", it) }
                report.put("runtimeStateCounts", JSONObject().put("dynamicSources", sources.count { it.kind == 3 })
                    .put("awaitingApproval", sources.count { it.kind == 3 && !it.runtimeApproved }))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return report.toString(2)
    }
}

@Composable internal fun DiagnosticsPanel(close: () -> Unit, export: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var system by remember { mutableStateOf(true) }
    var library by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    LaunchedEffect(system, library) {
        preview = ""; failure = ""
        if (system || library) {
            val loaded = withContext(Dispatchers.IO) { runCatching { Diagnostics.create(context, system, library) } }
            preview = loaded.getOrDefault(""); if (loaded.isFailure) failure = "诊断读取失败，请关闭后重试"
        }
    }
    TvDialog(onDismissRequest = close) {
        LazyColumn(Modifier.widthIn(max = 860.dp).heightIn(max = 600.dp).background(MaterialTheme.colorScheme.surface).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("诊断 · 选择内容并预览") }
            item { Text("只导出系统／应用版本和可选的数量统计、最近64条脱敏运行状态。预览即导出内容，不包含来源地址、凭证、文件路径、播放地址或原始日志。") }
            item { TvAction(if (system) "系统与应用版本：包含" else "系统与应用版本：不包含", Modifier.focusRequester(first)) { system = !system; preview = "" } }
            item { TvAction(if (library) "资料库数量：包含" else "资料库数量：不包含") { library = !library; preview = "" } }
            item { Text(if (preview.isNotBlank()) preview else failure.ifBlank { if (!system && !library) "请至少选择一类内容" else "正在生成预览…" }) }
            item { TvAction("选择位置并导出诊断 JSON") { if (preview.isNotBlank()) export(preview) } }
            item { TvAction("关闭诊断", onClick = close) }
        }
        LaunchedEffect(Unit) { first.requestFocus() }
    }
}

