package com.freedesk.tv

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Docs
import java.net.URI
import java.util.UUID

internal data class MusicLocation(val id: String, val kind: String, val name: String, val root: String = "", val enabled: Boolean = true, val revision: Long = 0) {
    val legacy get() = id == "nas" || id == "webdav"
    val kindLabel get() = when (kind) { "smb" -> "SMB2／3"; "webdav" -> "WebDAV"; "saf" -> "本地目录（SAF）"; else -> kind }
    fun relative(url: String): String {
        val path = when (kind) {
            "saf" -> {
                val tree = Uri.parse(root); val target = Uri.parse(url)
                require(target.authority == tree.authority && Docs.getTreeDocumentId(target) == Docs.getTreeDocumentId(tree)) { "文件超出音乐位置根目录" }
                val document = runCatching { Docs.getDocumentId(target) }.getOrNull() ?: Docs.getTreeDocumentId(target)
                document.removePrefix(Docs.getTreeDocumentId(tree)).removePrefix(":").removePrefix("/").trim('/')
            }
            "smb" -> {
                val base = NasLocation.parse(root); val target = NasLocation.parse(url)
                require(base.contains(target)) { "歌曲超出音乐位置根目录" }; target.path.removePrefix(base.path).trimStart('/')
            }
            else -> {
                val base = WebDav.location(root); val target = WebDav.httpUrl(url)
                require(WebDav.contains(base, target)) { "歌曲超出音乐位置根目录" }; target.path.removePrefix(base.path.trimEnd('/')).trim('/')
            }
        }
        validateRelative(path)
        return path
    }
    fun resolve(relative: String): String {
        validateRelative(relative)
        return when (kind) {
            "saf" -> {
                val tree = Uri.parse(root)
                Docs.buildDocumentUriUsingTree(tree, Docs.getTreeDocumentId(tree) + "/" + relative).toString()
            }
            "smb" -> NasLocation.parse(root).let { it.copy(path = listOf(it.path, relative).filter(String::isNotEmpty).joinToString("/")).url() }
            else -> WebDav.location(root).let { WebDav.mediaUrl(URI(it.scheme, null, it.host, it.port, it.path.trimEnd('/') + "/" + relative, null, null)) }
        }
    }
    fun directory(url: String): String {
        val same = when (kind) {
            "saf" -> {
                val tree = Uri.parse(root); val target = Uri.parse(url)
                target.authority == tree.authority && Docs.getTreeDocumentId(target) == Docs.getTreeDocumentId(tree) &&
                    (runCatching { Docs.getDocumentId(target) }.getOrNull() ?: Docs.getTreeDocumentId(target)) == Docs.getTreeDocumentId(tree)
            }
            "smb" -> NasLocation.parse(root).let { base -> NasLocation.parse(url).let { base.contains(it) && base.path == it.path } }
            else -> WebDav.location(root).let { base -> WebDav.httpUrl(url).let { WebDav.contains(base, it) && base.path.trimEnd('/') == it.path.trimEnd('/') } }
        }
        return if (same) "" else relative(url)
    }
    fun parentUri(relative: String): String {
        validateRelative(relative)
        if (kind != "saf") return ""
        val tree = Uri.parse(root)
        val parent = relative.substringBeforeLast('/', "")
        val document = Docs.getTreeDocumentId(tree) + if (parent.isBlank()) "" else "/$parent"
        return Docs.buildDocumentUriUsingTree(tree, document).toString()
    }
    fun media(url: String, title: String, fileRevision: String = ""): Media {
        val remote = if (legacy || kind == "saf") relative(url) else relative(url)
        val id = if (this.id == "nas") stableId(url) else stableId(this.id, remote)
        return Media(id, this.id, remote, title.substringBeforeLast('.'), domain = "music",
            lines = listOf(PlayLine(if (kind == "saf") "本地目录" else if (kind == "smb") "NAS" else "WebDAV", listOf(Episode(title, url)))),
            locationPath = if (root.isBlank()) "" else relative(url), fileRevision = fileRevision,
            musicDirectory = if (kind == "saf") parentUri(remote) else "")
    }
    private fun validateRelative(value: String) {
        require(value.isNotBlank() && !value.startsWith('/') && value.split('/').none { it.isBlank() || it in setOf(".", "..") || '\\' in it || '\u0000' in it }) { "音乐相对路径无效" }
    }
}

internal class MusicLocations(private val context: Context, private val store: LibraryStore = (context.applicationContext as FreedeskApplication).library) {
    fun all(): List<MusicLocation> = store.readableDatabase.rawQuery("SELECT id,kind,name,root,enabled,revision FROM music_locations ORDER BY rowid", null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(MusicLocation(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3), cursor.getInt(4) != 0, cursor.getLong(5))) }
    }
    fun get(id: String): MusicLocation = all().firstOrNull { it.id == id } ?: error("音乐位置已删除，请重新选择")
    fun add(kind: String, name: String): MusicLocation {
        require(kind in setOf("smb", "webdav")) { "音乐位置协议无效" }
        val clean = checkedName(name)
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            require(all().size < 32) { "最多保存 32 个音乐位置" }
            val item = MusicLocation(UUID.randomUUID().toString(), kind, clean)
            db.insertOrThrow("music_locations", null, ContentValues().apply { put("id", item.id); put("kind", kind); put("name", clean) })
            db.setTransactionSuccessful(); return item
        } finally { db.endTransaction() }
    }
    // A persisted SAF tree grant; no credentials are involved and the files stay where they are.
    fun addSaf(name: String, tree: Uri): MusicLocation {
        require(tree.scheme == "content" && compatIsTreeUri(tree)) { "请选择系统提供的目录" }
        val clean = checkedName(name)
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            require(all().none { it.kind == "saf" && it.root == tree.toString() }) { "此目录已添加为音乐位置" }
            require(all().size < 32) { "最多保存 32 个音乐位置" }
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val item = MusicLocation(UUID.randomUUID().toString(), "saf", clean, root = tree.toString(), enabled = true)
            db.insertOrThrow("music_locations", null, ContentValues().apply {
                put("id", item.id); put("kind", "saf"); put("name", clean); put("root", item.root); put("enabled", 1)
            })
            db.setTransactionSuccessful(); return item
        } finally { db.endTransaction() }
    }
    // Re-point an existing SAF location at a new tree; relative paths keep their identity.
    fun rebindSaf(id: String, tree: Uri) {
        val item = get(id)
        require(item.kind == "saf") { "此位置不是本地目录" }
        require(tree.scheme == "content" && compatIsTreeUri(tree)) { "请选择系统提供的目录" }
        require(all().none { it.kind == "saf" && it.id != id && it.root == tree.toString() }) { "此目录已属于其他音乐位置" }
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        update(id, ContentValues().apply { put("root", tree.toString()); put("enabled", 1) })
    }
    fun safName(tree: Uri): String {
        val document = runCatching { Docs.getTreeDocumentId(tree) }.getOrNull().orEmpty()
        val label = document.substringAfterLast('/').substringAfterLast(':').trim().take(60)
        return label.ifBlank { "本地目录" }
    }
    fun rename(id: String, name: String) { update(id, ContentValues().apply { put("name", checkedName(name)) }) }
    fun enable(id: String, enabled: Boolean) { if (get(id).enabled != enabled) update(id, ContentValues().apply { put("enabled", if (enabled) 1 else 0) }) }
    fun resetRoot(id: String) { update(id, ContentValues().apply { put("root", ""); put("enabled", 0) }) }
    fun delete(id: String) {
        val item = get(id)
        require(!item.legacy) { "默认位置可以断开或清除凭证，不能删除" }
        if (item.kind == "saf") {
            runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(item.root), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        } else settings(id).clear()
        store.writableDatabase.update("music_tracks", ContentValues().apply { put("location_name", item.name) }, "location_id=?", arrayOf(id))
        store.writableDatabase.delete("music_locations", "id=?", arrayOf(id))
    }
    fun settings(id: String, kind: String? = null, requireEnabled: Boolean = false): NasSettings {
        val item = get(id)
        require(item.kind != "saf") { "本地目录位置不需要连接设置" }
        require(kind == null || item.kind == kind) { "音乐位置协议不匹配" }
        require(!requireEnabled || item.enabled) { "音乐位置已断开，请在位置管理中重新连接" }
        val name = if (item.legacy) item.id else "music-location-${item.id}"
        fun checkRoot(credentials: NasCredentials): String {
            val root = canonicalRoot(item.kind, credentials.address)
            val current = get(id)
            require(current.legacy || current.root.isBlank() || current.root == root) { "根目录已改变，请先在位置管理中确认重绑" }
            return root
        }
        return NasSettings(context, name, { address -> canonicalRoot(item.kind, address) }, { credentials -> checkRoot(credentials) }, { credentials ->
            val root = checkRoot(credentials)
            update(id, ContentValues().apply { put("root", root); put("enabled", 1) })
        })
    }
    fun playback(id: String, kind: String, relative: String?): Pair<NasCredentials?, String?> {
        val item = get(id)
        if (item.kind == "saf") {
            require(item.enabled && item.root.isNotBlank()) { "本地目录授权已失效，请在位置管理中重新选择" }
            return null to relative?.let { item.resolve(it) }
        }
        val credentials = settings(id, kind, requireEnabled = true).load() ?: error("音乐位置凭证缺失，请重新连接")
        require(get(id) == item && (item.root.isBlank() || canonicalRoot(kind, credentials.address) == item.root)) { "音乐位置已改变，请重新连接" }
        val target = if (relative != null) item.resolve(relative) else null
        return credentials to target
    }
    private fun update(id: String, values: ContentValues) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val item = get(id)
            values.put("revision", item.revision + 1)
            check(db.update("music_locations", values, "id=?", arrayOf(id)) == 1) { "音乐位置已变化" }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun checkedName(name: String) = name.trim().also { require(it.isNotBlank() && it.length <= 100 && it.none(Char::isISOControl)) { "位置名称需为 1–100 个可显示字符" } }
    private fun canonicalRoot(kind: String, address: String) = if (kind == "smb") NasLocation.parse(address).url() else WebDav.location(address).toASCIIString().trimEnd('/') + "/"
}
