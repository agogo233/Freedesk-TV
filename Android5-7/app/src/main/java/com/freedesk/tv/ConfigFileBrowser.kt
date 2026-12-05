package com.freedesk.tv

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*
import java.io.File

/** Read-only fallback for TV ROMs without a document picker. No broad storage permission. */
internal class ConfigFileBrowser(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val migration: Boolean = false,
    private val openPicker: () -> Unit = {},
    private val select: (Uri) -> Unit
) {
    internal data class Entry(val name: String, val uri: Uri, val directory: Boolean)
    private var dialog: AlertDialog? = null
    private var job: Job? = null
    private var root: Uri? = null
    private val path = mutableListOf<Entry>()
    private var awaitingGrant = false
    private var watcherAttached = false
    private val resumeWatcher = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME && awaitingGrant) {
            awaitingGrant = false
            if (sharedAccessGranted()) open()
        }
    }

    fun close() {
        job?.cancel(); dialog?.dismiss(); dialog = null
        if (watcherAttached) { runCatching { activity.lifecycle.removeObserver(resumeWatcher) }; watcherAttached = false }
    }

    internal fun roots(): List<Entry> {
        // Order is deliberate: the app-owned directory comes first because it is the only root
        // that needs no system grant. TV ROMs whose picker returns an unreadable content URI
        // depend on this entry being the default landing spot — do not reorder.
        val entries = mutableListOf<Entry>()
        activity.getExternalFilesDirs(null).filterNotNull().forEach { base ->
            val inbox = File(base, if (migration) "migrations" else "configs")
            if ((inbox.isDirectory || inbox.mkdirs()) && inbox.canRead())
                entries += Entry("${if (migration) "应用迁移目录" else "应用配置目录"} · ${inbox.absolutePath}", Uri.fromFile(inbox), true)
        }
        if (migration) {
            val privateDirectory = File(activity.filesDir, "migrations")
            if (privateDirectory.isDirectory) entries += Entry("应用迁移目录 · ${privateDirectory.absolutePath}", Uri.fromFile(privateDirectory), true)
            MigrationFiles.latest(activity)?.let { entries += Entry("最近导出的迁移包 · ${it.name}", it.uri, false) }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            activity.getSystemService(StorageManager::class.java).storageVolumes.forEach { volume ->
                volume.directory?.takeIf { it.isDirectory && it.canRead() }?.let {
                    entries += Entry("${volume.getDescription(activity)} · ${it.absolutePath}", Uri.fromFile(it), true)
                }
            }
        } else {
            val storage = Environment.getExternalStorageDirectory()
            if (storage.isDirectory && storage.canRead()) entries += Entry("本机存储 · ${storage.absolutePath}", Uri.fromFile(storage), true)
        }
        activity.contentResolver.persistedUriPermissions.filter { it.isReadPermission && compatIsTreeUri(it.uri) }.forEach {
            entries += Entry("已授权目录 · ${it.uri.lastPathSegment}", it.uri, true)
        }
        return entries.distinctBy { it.uri }
    }

    internal suspend fun list(root: Uri, current: Uri): List<Entry> = withContext(Dispatchers.IO) {
        if (root.scheme == "content") {
            LocalFolders(activity).list(root.toString(), current.toString(), configsOnly = true)
                .map { Entry(it.name, Uri.parse(it.uri), it.directory) }
                .filter { it.directory || !migration || migrationName(it.name) }
        } else {
            require(root.scheme == "file" && current.scheme == "file") { "不支持此存储位置" }
            val base = File(requireNotNull(root.path)).canonicalFile
            val directory = File(requireNotNull(current.path)).canonicalFile
            require(directory == base || directory.path.startsWith(base.path + File.separator)) { "目录超出所选位置" }
            val files = directory.listFiles() ?: error("系统不允许读取此目录，请使用系统文件管理器授权，或将配置放入应用配置目录")
            require(files.size <= 5000) { "此目录超过 5000 项，请使用系统文件管理器选择较小的目录" }
            files.mapNotNull { file ->
                ensureActive()
                val canonical = file.canonicalFile
                if (!canonical.path.startsWith(base.path + File.separator)) null
                else if (file.isDirectory || if (migration) migrationName(file.name) else configName(file.name)) Entry(file.name, Uri.fromFile(canonical), file.isDirectory)
                else null
            }.sortedWith(compareBy<Entry> { !it.directory }.thenBy { it.name.lowercase() })
        }
    }

    fun open() {
        job?.cancel()
        job = scope.launch {
            try {
                // 作用域存储下没有授权时，File API 只回目录项、不回文件项，直接列举会得到
                // "只有文件夹、没有 JSON" 的空结果。这里先拦一道，给出可行动的三个出口。
                if (path.isNotEmpty() && needsStorageGrant()) { showStorageGate(); return@launch }
                val entries = if (path.isEmpty()) withContext(Dispatchers.IO) { roots() }
                    else list(requireNotNull(root), path.last().uri)
                show(entries, if (entries.isEmpty()) if (migration) "此位置没有 JSON 或 TXT 迁移文件。" else "此位置没有 JSON、TXT 或播放列表文件。" else null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { show(emptyList(), e.message?.take(200) ?: "目录无法读取") }
        }
    }

    private fun up() {
        if (path.isNotEmpty()) path.removeAt(path.lastIndex)
        if (path.isEmpty()) root = null
        open()
    }

    private fun sharedAccessGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun appOwned(uri: Uri): Boolean {
        val target = uri.path ?: return false
        val bases = activity.getExternalFilesDirs(null).filterNotNull().map { it.absolutePath } + activity.filesDir.absolutePath
        return bases.any { target == it || target.startsWith(it + File.separator) }
    }

    private fun needsStorageGrant(): Boolean {
        val current = root ?: return false
        if (appOwned(current)) return false
        return !sharedAccessGranted()
    }

    private fun showStorageGate() {
        if (activity.isFinishing || activity.isDestroyed) return
        dialog?.dismiss()
        val place = path.lastOrNull()?.name?.substringBefore(" · ")?.trim().orEmpty().ifBlank { "此位置" }
        // 用三个按钮而不是 setItems：AlertDialog 同时设置 message 与 items 时列表可能不渲染，
        // 而这三条出口缺一不可（授权 / 应用目录兜底 / 系统选择器）。
        dialog = AlertDialog.Builder(activity)
            .setTitle("需要文件读取权限")
            .setMessage("Android 10 起限制应用直接读取共享存储中的文件：在「$place」只能看到文件夹，看不到 JSON、TXT、M3U 等文件。\n\n「去授权」将打开系统的「所有文件访问权限」页面；也可以改用应用配置目录，或用系统文件选择器挑选文件。")
            .setPositiveButton("去授权") { _, _ -> requestStorageAccess() }
            .setNeutralButton("应用配置目录") { _, _ -> gotoAppDirectory() }
            .setNegativeButton("系统选择器") { _, _ -> close(); openPicker() }
            .setOnCancelListener { close() }
            .showWithActionIcons()
        dialog?.window?.decorView?.let { view ->
            view.post { view.findViewById<android.view.View>(android.R.id.button1)?.requestFocus() }
        }
    }

    private fun requestStorageAccess() {
        awaitingGrant = true
        if (!watcherAttached) { runCatching { activity.lifecycle.addObserver(resumeWatcher) }; watcherAttached = true }
        if (Build.VERSION.SDK_INT >= 30) {
            val opened = runCatching {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${activity.packageName}")))
                true
            }.getOrDefault(false) || runCatching {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                true
            }.getOrDefault(false)
            if (!opened) {
                awaitingGrant = false
                dialog?.dismiss()
                dialog = AlertDialog.Builder(activity)
                    .setTitle("此设备没有权限设置页")
                    .setMessage("系统未提供「所有文件访问权限」入口。请把配置文件复制到应用配置目录后重新导入，或用系统文件选择器挑选。")
                    .setPositiveButton("知道了") { _, _ -> close() }
                    .setOnCancelListener { close() }
                    .showWithActionIcons()
            }
        } else {
            runCatching { androidx.core.app.ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), STORAGE_REQUEST) }
        }
    }

    private fun gotoAppDirectory() {
        val app = roots().firstOrNull { it.directory && appOwned(it.uri) }
        if (app == null) { close(); return }
        path.clear(); path += app; root = app.uri
        open()
    }

    private fun show(entries: List<Entry>, error: String?) {
        if (activity.isFinishing || activity.isDestroyed) return
        dialog?.dismiss()
        val builder = AlertDialog.Builder(activity)
            .setTitle("${if (migration) "选择迁移包" else "选择本地配置"} · ${if (path.isEmpty()) "存储位置" else path.last().name.substringBefore(" · ")}")
            .setNegativeButton("关闭") { _, _ -> close() }
            .setNeutralButton("读取说明") { _, _ ->
                dialog = AlertDialog.Builder(activity).setTitle("本地文件读取说明")
                    .setMessage(if (migration) "可选择 JSON、TXT 迁移文件，最大8 MiB；选择后先预览，确认后才合并资料。\n\n导出包可从‘最近导出的迁移包’读取。Android可能限制本机或U盘访问；请使用支持文件授权的管理器，或将迁移包复制到列表显示的应用迁移目录。" else "当前使用应用内文件浏览。可选择 JSON、TXT、M3U 文件，最大 4 MiB；选择后先预览，不会直接执行来源代码。\n\nAndroid 可能限制本机或 U 盘目录访问。请启用支持‘打开文件’的系统文件管理器，或将配置复制到上一级列表显示的应用配置目录。已授权的目录也可直接浏览。")
                    .setPositiveButton("返回浏览") { _, _ -> open() }.setOnCancelListener { open() }.showWithActionIcons()
            }
            .setOnCancelListener { if (path.isNotEmpty()) up() else close() }
        if (path.isNotEmpty()) builder.setPositiveButton(if (error == null) "上级目录" else "返回目录") { _, _ -> if (error == null) up() else open() }
        if (error != null) builder.setMessage(error)
        else builder.setItems(entries.map { (if (it.directory) "目录 · " else "文件 · ") + it.name }.toTypedArray()) { _, index ->
            val entry = entries[index]
            if (entry.directory) {
                if (path.isEmpty()) root = entry.uri
                path += entry
                open()
            } else {
                job = scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            activity.contentResolver.openInputStream(entry.uri)?.use { it.read() } ?: error("无法读取文件")
                        }
                        job = null; close(); select(entry.uri)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { show(emptyList(), "系统不允许读取此文件。请使用系统文件管理器授权，或将文件复制到应用配置目录后重试。") }
                }
            }
        }
        dialog = builder.showWithActionIcons()
        dialog?.listView?.let { list ->
            list.post {
                // Leave touch mode as well: the first remote confirmation must open the selected row.
                list.requestFocusFromTouch()
                list.setSelection(0)
            }
        }
    }

    companion object {
        private const val STORAGE_REQUEST = 4711
        internal fun configName(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("json", "txt", "m3u", "m3u8")
        internal fun migrationName(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("json", "txt")
    }
}
