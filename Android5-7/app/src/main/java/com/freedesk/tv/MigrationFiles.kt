package com.freedesk.tv

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** User-requested data export only. No all-files permission and no existing file replacement. */
internal object MigrationFiles {
    const val PREFERENCES = "migration-files"
    const val LAST_EXPORT = "last-export"
    data class Exported(val uri: Uri, val name: String, val location: String)

    fun save(context: Context, text: String): Exported {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..8 * 1024 * 1024) { "迁移包为空或超过8 MiB" }
        val name = "Freedesk-TV-migration-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date())}-${java.util.UUID.randomUUID().toString().take(8)}.json"
        val exported = if (Build.VERSION.SDK_INT >= 29) try { saveDownloads(context, bytes, name) } catch (_: Exception) { null } else null
        val result = exported ?: run {
            val directory = File(context.getExternalFilesDir(null) ?: context.filesDir, "migrations")
            check(directory.isDirectory || directory.mkdirs()) { "无法创建迁移导出目录" }
            val target = File(directory, name)
            val temporary = File.createTempFile("migration-", ".tmp", directory)
            try {
                FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
                check(!target.exists() && temporary.renameTo(target)) { "迁移包保存失败" }
            } finally { temporary.delete() }
            Exported(Uri.fromFile(target), name, target.absolutePath)
        }
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString(LAST_EXPORT, JSONObject()
            .put("uri", result.uri.toString()).put("name", result.name).put("location", result.location).toString()).commit()
        return result
    }
    @android.annotation.TargetApi(29)
    private fun saveDownloads(context: Context, bytes: ByteArray, name: String): Exported {
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Freedesk-TV")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: error("系统下载目录不可用")
        try {
            resolver.openOutputStream(uri, "w")?.use { it.write(bytes) } ?: error("无法写入下载目录")
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            return Exported(uri, name, "下载/Freedesk-TV/$name")
        } catch (failure: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
    }
    fun latest(context: Context): Exported? = runCatching {
        val text = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(LAST_EXPORT, null) ?: return null
        val json = JSONObject(text); val uri = Uri.parse(json.getString("uri"))
        val valid = when (uri.scheme) {
            "content" -> Build.VERSION.SDK_INT >= 29 && listOf(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)).any { uri.toString().startsWith(it.toString() + "/") }
            "file" -> File(requireNotNull(uri.path)).canonicalFile.parentFile in
                (context.getExternalFilesDirs(null).filterNotNull() + context.filesDir).map { File(it, "migrations").canonicalFile }
            else -> false
        }
        require(valid)
        Exported(uri, json.getString("name"), json.getString("location"))
    }.getOrNull()
}
