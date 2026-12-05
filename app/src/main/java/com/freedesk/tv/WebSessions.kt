package com.freedesk.tv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.security.KeyStore

/** Keystore-encrypted login cookie snapshots, isolated per source; never written in clear text. */
internal object WebSessions {
    internal data class Snapshot(val origin: String, val cookie: String)
    internal fun origin(url: String): String {
        val uri = java.net.URI(CatalogParser.httpUrl(url))
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null) { "请输入有效的 HTTP 或 HTTPS 登录地址" }
        require(uri.port == -1 || uri.port in 1..65535) { "登录地址端口无效" }
        val port = uri.port.takeIf { it != -1 && it != if (uri.scheme == "https") 443 else 80 }
        val host = uri.host.lowercase().let { if (':' in it && !it.startsWith('[')) "[$it]" else it }
        return "${uri.scheme}://$host${port?.let { ":$it" }.orEmpty()}"
    }
    internal fun cookiePairs(cookie: String): List<String> {
        require(cookie.length <= 16 * 1024) { "登录态超出限制" }
        require(cookie.none { it == '\r' || it == '\n' || it == '\u0000' }) { "登录态格式无效" }
        return cookie.split(';').map(String::trim).filter(String::isNotBlank).also { pairs ->
            require(pairs.size <= 128 && pairs.all { it.substringBefore('=').matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) && '=' in it }) { "登录态格式无效" }
        }
    }
    private fun scope(source: Source) = stableId(source.configDigest, source.runtimeSha256, source.runtimeApprovedAt.toString())
    fun allowed(source: Source) = source.enabled && source.webParseApproved && (source.kind == 4 || source.runtimeApproved)
    private fun active(context: Context, sourceId: String): Source? =
        (context.applicationContext as FreedeskApplication).library.source(sourceId)?.takeIf(::allowed)
    fun matches(context: Context, source: Source): Boolean = active(context, source.id)?.let(::scope) == scope(source)
    private fun file(context: Context, sourceId: String) = AtomicFile(java.io.File(context.filesDir, "web-session-${stableId(sourceId)}.enc"))
    private fun <T> locked(context: Context, sourceId: String, block: (AtomicFile) -> T): T = synchronized(this) {
        // AtomicFile needs external synchronization. Keep the lock file stable across deletion,
        // and combine a JVM monitor with an OS lock for main/:sources readers and writers.
        java.io.FileOutputStream(java.io.File(context.filesDir, "web-session-${stableId(sourceId)}.lock"), true).channel.use { channel ->
            channel.lock().use { block(file(context, sourceId)) }
        }
    }
    fun save(context: Context, source: Source, pageUrl: String, cookie: String) {
        cookiePairs(cookie)
        val json = JSONObject().put("origin", origin(pageUrl)).put("cookie", cookie).put("scope", scope(source)).toString()
        require(matches(context, source)) { "来源或网页解析批准已变化，请重新登录" }
        locked(context, source.id) { target ->
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(source.id)) }
            val output = target.startWrite()
            try { output.write(cipher.iv + cipher.doFinal(json.toByteArray(Charsets.UTF_8))); target.finishWrite(output) }
            catch (failure: Throwable) { target.failWrite(output); throw failure }
        }
        require(matches(context, source)) { "来源或网页解析批准已变化，请重新登录" }
    }
    fun load(context: Context, sourceId: String): Snapshot? = locked(context, sourceId) { target ->
        val source = active(context, sourceId) ?: return@locked null
        if (!target.baseFile.exists()) return@locked null
        require(target.baseFile.length() <= 32 * 1024) { "登录态已损坏，请重新登录" }
        // Read from disk on every call: SharedPreferences caches are not coherent across processes.
        val bytes = target.readFully()
        require(bytes.size > 12) { "登录态已损坏，请重新登录" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(sourceId), GCMParameterSpec(128, bytes.copyOfRange(0, 12))) }
        val json = JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
        if (json.optString("scope") != scope(source)) return@locked null
        val savedOrigin = origin(json.getString("origin"))
        val cookie = json.getString("cookie").also(::cookiePairs)
        Snapshot(savedOrigin, cookie)
    }
    fun clear(context: Context, sourceId: String) = locked(context, sourceId) { target ->
        target.delete()
        context.getSharedPreferences("web-session-$sourceId", Context.MODE_PRIVATE).edit().clear().commit()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); for (name in listOf(alias(sourceId), "freedesk-web-$sourceId")) if (containsAlias(name)) deleteEntry(name) }
    }
    private fun alias(sourceId: String) = "freedesk-web-${stableId(sourceId)}"
    private fun key(sourceId: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias(sourceId), null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias(sourceId), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}
