package com.freedesk.tv

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class NasLocation(val host: String, val port: Int, val share: String, val path: String) {
    fun contains(other: NasLocation) = host.equals(other.host, true) && port == other.port && share == other.share &&
        (path.isEmpty() || other.path == path || other.path.startsWith("$path/"))
    fun url(): String = URI("smb", null, host, if (port == 445) -1 else port, "/$share" + if (path.isEmpty()) "" else "/$path", null, null).toASCIIString()
    companion object {
        fun parse(value: String): NasLocation {
            val uri = URI(value.trim())
            require(uri.scheme == "smb" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null) { "请输入不含密码的 smb://服务器/共享/目录 地址" }
            val parts = uri.path.orEmpty().trim('/').split('/')
            require(parts.all { it.isNotBlank() && it !in listOf(".", "..") && '\\' !in it && '\u0000' !in it }) { "共享路径无效" }
            require(uri.port == -1 || uri.port in 1..65535) { "端口无效" }
            return NasLocation(uri.host, if (uri.port == -1) 445 else uri.port, parts.first(), parts.drop(1).joinToString("/"))
        }
    }
}

data class NasCredentials(val address: String, val username: String = "", val password: String = "", val domain: String = "")

class NasSettings(context: Context, name: String = "nas", private val validate: (String) -> Unit = { NasLocation.parse(it) }, private val beforeSave: (NasCredentials) -> Unit = {}, private val afterSave: (NasCredentials) -> Unit = {}) {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val alias = "freedesk-$name"
    fun address(): String = preferences.getString("address", "").orEmpty()
    fun rememberAddress(address: String) {
        validate(address)
        preferences.edit().putString("address", address).apply()
    }
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun load(): NasCredentials? {
        val bytes = preferences.getString("credentials", null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        require(bytes.size > 12) { "NAS 凭证已损坏，请重新录入" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12))) }
        val json = JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
        return NasCredentials(json.getString("address"), json.getString("username"), json.getString("password"), json.getString("domain"))
    }
    fun save(credentials: NasCredentials) {
        validate(credentials.address)
        beforeSave(credentials)
        val json = JSONObject().put("address", credentials.address).put("username", credentials.username)
            .put("password", credentials.password).put("domain", credentials.domain).toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        check(preferences.edit().putString("credentials", Base64.encodeToString(cipher.iv + cipher.doFinal(json.toByteArray()), Base64.NO_WRAP)).commit())
        afterSave(credentials)
    }
    fun clear() {
        check(preferences.edit().clear().commit()) { "保存凭证清除失败" }
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); if (containsAlias(alias)) deleteEntry(alias) }
    }
}

class NasConnection(credentials: NasCredentials) : AutoCloseable {
    val root = NasLocation.parse(credentials.address)
    private val client = SMBClient(SmbConfig.builder().withTimeout(12, TimeUnit.SECONDS).withSoTimeout(15, TimeUnit.SECONDS).build())
    private var connection: com.hierynomus.smbj.connection.Connection? = null
    private var session: com.hierynomus.smbj.session.Session? = null
    lateinit var share: DiskShare
        private set
    init {
        try {
            connection = client.connect(root.host, root.port)
            session = connection!!.authenticate(if (credentials.username.isBlank()) AuthenticationContext.anonymous() else AuthenticationContext(credentials.username, credentials.password.toCharArray(), credentials.domain))
            share = session!!.connectShare(root.share) as? DiskShare ?: error("目标不是文件共享")
        } catch (e: Exception) { close(); throw e }
    }
    override fun close() {
        if (::share.isInitialized) runCatching { share.close() }
        runCatching { session?.close() }; runCatching { connection?.close() }; runCatching { client.close() }
    }
    fun list(location: NasLocation): List<NasEntry> {
        require(root.contains(location)) { "目录超出已授权范围" }
        return share.list(location.path.replace('/', '\\')).mapNotNull { row ->
            val name = row.fileName
            if (name in listOf(".", "..") || name.any { it == '/' || it == '\\' || it == '\u0000' }) null
            else NasEntry(name, location.copy(path = listOf(location.path, name).filter { it.isNotEmpty() }.joinToString("/")), row.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L,
                stableId(row.endOfFile.toString(), row.lastWriteTime.toString()))
        }.sortedWith(compareBy<NasEntry> { !it.directory }.thenBy { it.name.lowercase() })
    }
}
data class NasEntry(val name: String, val location: NasLocation, val directory: Boolean, val revision: String = "")

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SmbDataSource(private val context: Context, private val locationId: String = "nas", private val relativePath: String? = null) : BaseDataSource(true) {
    internal var fileRevision = ""; private set
    private var connection: NasConnection? = null
    private var file: com.hierynomus.smbj.share.File? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false
    private val buffer by lazy { ByteArray(64 * 1024) }
    private var bufferOffset = 0
    private var bufferSize = 0
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            val (saved, rebound) = MusicLocations(context).playback(locationId, "smb", relativePath)
            val credentials = saved ?: error("NAS 凭证缺失，请重新连接")
            val location = NasLocation.parse(rebound ?: dataSpec.uri.toString())
            require(NasLocation.parse(credentials.address).contains(location)) { "播放文件超出 NAS 授权目录" }
            val nas = NasConnection(credentials).also { connection = it }
            val path = location.path.replace('/', '\\')
            val information = nas.share.getFileInformation(path)
            val size = information.standardInformation.endOfFile
            fileRevision = stableId(size.toString(), information.basicInformation.lastWriteTime.toString())
            require(dataSpec.position <= size) { "播放位置超出文件长度" }
            file = nas.share.openFile(path, setOf(AccessMask.FILE_READ_DATA), null,
                setOf(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE), SMB2CreateDisposition.FILE_OPEN, null)
            position = dataSpec.position; bufferOffset = 0; bufferSize = 0
            remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size - position else minOf(size - position, dataSpec.length)
            uri = dataSpec.uri; opened = true; transferStarted(dataSpec)
            return remaining
        } catch (e: Exception) { close(); throw IOException("NAS 读取失败，请检查连接或凭证", e) }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        try {
            if (bufferOffset == bufferSize) {
                bufferSize = file!!.read(this.buffer, position, 0, minOf(remaining, this.buffer.size.toLong()).toInt())
                bufferOffset = 0
                if (bufferSize <= 0) throw IOException("NAS 文件提前结束")
            }
            val count = minOf(length, bufferSize - bufferOffset)
            this.buffer.copyInto(buffer, offset, bufferOffset, bufferOffset + count)
            bufferOffset += count
            position += count; remaining -= count; bytesTransferred(count)
            return count
        } catch (e: Exception) { throw IOException("NAS 连接中断，当前曲目已停止", e) }
    }
    override fun getUri(): Uri? = uri
    override fun close() {
        bufferOffset = 0; bufferSize = 0
        runCatching { file?.close() }; file = null
        connection?.close(); connection = null; uri = null
        if (opened) { opened = false; transferEnded() }
    }
}
