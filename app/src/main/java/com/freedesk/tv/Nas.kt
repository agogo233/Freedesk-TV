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
    private val client = SMBClient(
        SmbConfig.builder()
            .withTimeout(12, TimeUnit.SECONDS)
            .withSoTimeout(15, TimeUnit.SECONDS)
            .withReadBufferSize(1024 * 1024)
            .withMultiProtocolNegotiate(true)
            .withDfsEnabled(false)
            .build()
    )
    private var connection: com.hierynomus.smbj.connection.Connection? = null
    private var session: com.hierynomus.smbj.session.Session? = null
    lateinit var share: DiskShare
        private set
    val isHealthy: Boolean
        get() = runCatching { connection?.isConnected == true && ::share.isInitialized && share.isConnected }.getOrDefault(false)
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

/**
 * 轻量 SMB 会话连接池（带健康探活与 60s 空闲过期）：
 * 消除播放 Seek、轨道探测与蓝光 ISO 随机读期间反复 TCP 建连与 SMB 鉴权的 1~3 秒卡顿。
 */
internal object SmbConnectionPool {
    private const val MAX_IDLE = 4
    private const val IDLE_TTL_MS = 60_000L
    private data class Pooled(val key: String, val conn: NasConnection, val returnedAtMs: Long)
    private val lock = Any()
    private val idle = ArrayDeque<Pooled>()

    private fun keyFor(c: NasCredentials): String =
        stableId(c.address, c.username, c.domain, c.password)

    fun borrow(credentials: NasCredentials): Pair<NasConnection, Boolean> {
        val key = keyFor(credentials)
        val now = System.currentTimeMillis()
        val stale = mutableListOf<NasConnection>()
        var hit: NasConnection? = null
        synchronized(lock) {
            val iter = idle.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val expired = now - entry.returnedAtMs > IDLE_TTL_MS
                if (expired || !entry.conn.isHealthy) {
                    iter.remove()
                    stale += entry.conn
                } else if (hit == null && entry.key == key) {
                    iter.remove()
                    hit = entry.conn
                }
            }
        }
        stale.forEach { runCatching { it.close() } }
        return hit?.let { it to true } ?: (NasConnection(credentials) to false)
    }

    fun release(credentials: NasCredentials?, conn: NasConnection?, broken: Boolean) {
        if (conn == null) return
        if (broken || credentials == null || !conn.isHealthy) {
            runCatching { conn.close() }
            return
        }
        val key = keyFor(credentials)
        var evicted: NasConnection? = null
        synchronized(lock) {
            while (idle.size >= MAX_IDLE) {
                evicted = idle.removeFirst().conn
            }
            idle.addLast(Pooled(key, conn, System.currentTimeMillis()))
        }
        runCatching { evicted?.close() }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SmbDataSource(private val context: Context, private val locationId: String = "nas", private val relativePath: String? = null) : BaseDataSource(true) {
    internal var fileRevision = ""; private set
    private var credentials: NasCredentials? = null
    private var connection: NasConnection? = null
    private var file: com.hierynomus.smbj.share.File? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false
    private var broken = false

    // 同步小块路径缓冲（仅用于 < 512KB 随机探测/元数据读取）
    private var syncBuffer: ByteArray? = null
    private var bufferOffset = 0
    private var bufferSize = 0

    // 大流异步滑窗预读（单 File 句柄 + 单后台预读线程，512KB/块 × 8 块 = 4MiB 上限，低配 32 位盒子安全不 OOM）
    private class PrefetchChunk(val data: ByteArray, val size: Int, val error: IOException? = null, val eof: Boolean = false)
    private var prefetchActive = false
    private var prefetchQueue: java.util.concurrent.ArrayBlockingQueue<PrefetchChunk>? = null
    private val prefetchCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private var prefetchThread: Thread? = null
    private var currentChunk: ByteArray? = null
    private var currentChunkOffset = 0
    private var currentChunkSize = 0

    private fun openFileOnConnection(nas: NasConnection, path: String, dataSpec: DataSpec): Long {
        val information = nas.share.getFileInformation(path)
        val size = information.standardInformation.endOfFile
        fileRevision = stableId(size.toString(), information.basicInformation.lastWriteTime.toString())
        require(dataSpec.position <= size) { "播放位置超出文件长度" }
        file = nas.share.openFile(
            path,
            setOf(AccessMask.FILE_READ_DATA),
            null,
            setOf(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        position = dataSpec.position
        bufferOffset = 0; bufferSize = 0
        currentChunk = null; currentChunkOffset = 0; currentChunkSize = 0
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size - position else minOf(size - position, dataSpec.length)
        return remaining
    }

    private fun startPrefetchWorker(targetFile: com.hierynomus.smbj.share.File, startPos: Long, totalBytes: Long) {
        val queue = java.util.concurrent.ArrayBlockingQueue<PrefetchChunk>(PREFETCH_WINDOW_CHUNKS)
        prefetchQueue = queue
        prefetchCancelled.set(false)
        prefetchActive = true
        val worker = Thread({
            var readPos = startPos
            var left = totalBytes
            try {
                while (!prefetchCancelled.get() && left > 0L) {
                    val toRead = minOf(left, PREFETCH_CHUNK_BYTES.toLong()).toInt()
                    val buf = ByteArray(toRead)
                    val got = targetFile.read(buf, readPos, 0, toRead)
                    if (got <= 0) {
                        queue.put(PrefetchChunk(ByteArray(0), 0, IOException("NAS 文件提前结束")))
                        return@Thread
                    }
                    readPos += got
                    left -= got
                    if (prefetchCancelled.get()) return@Thread
                    queue.put(PrefetchChunk(buf, got))
                }
                if (!prefetchCancelled.get()) {
                    queue.put(PrefetchChunk(ByteArray(0), 0, eof = true))
                }
            } catch (_: InterruptedException) {
                // close() 主动取消预读线程
            } catch (e: Exception) {
                if (!prefetchCancelled.get()) {
                    runCatching { queue.offer(PrefetchChunk(ByteArray(0), 0, IOException("NAS 连接中断，当前曲目已停止", e))) }
                }
            }
        }, "smb-prefetch-${startPos ushr 20}").apply { isDaemon = true }
        prefetchThread = worker
        worker.start()
    }

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        broken = false
        try {
            val (saved, rebound) = MusicLocations(context).playback(locationId, "smb", relativePath)
            val creds = saved ?: error("NAS 凭证缺失，请重新连接")
            credentials = creds
            val location = NasLocation.parse(rebound ?: dataSpec.uri.toString())
            require(NasLocation.parse(creds.address).contains(location)) { "播放文件超出 NAS 授权目录" }
            val path = location.path.replace('/', '\\')

            val (borrowed, fromPool) = SmbConnectionPool.borrow(creds)
            connection = borrowed
            val openedLength = try {
                openFileOnConnection(borrowed, path, dataSpec)
            } catch (firstErr: Exception) {
                if (!fromPool) throw firstErr
                // 池化连接可能因盒子休眠或 Wi-Fi 瞬断失效：驱逐旧连接并无感重连一次
                runCatching { file?.close() }; file = null
                runCatching { borrowed.close() }; connection = null
                val fresh = NasConnection(creds).also { connection = it }
                openFileOnConnection(fresh, path, dataSpec)
            }

            val f = file
            if (f != null && openedLength >= PREFETCH_MIN_STREAM_BYTES) {
                startPrefetchWorker(f, position, openedLength)
            }
            uri = dataSpec.uri; opened = true; transferStarted(dataSpec)
            return openedLength
        } catch (e: Exception) {
            broken = true
            close()
            throw IOException("NAS 读取失败，请检查连接或凭证", e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        if (prefetchActive) {
            try {
                if (currentChunk == null || currentChunkOffset >= currentChunkSize) {
                    val next = prefetchQueue?.take() ?: throw IOException("NAS 预读队列已关闭")
                    if (next.error != null) {
                        broken = true
                        throw next.error
                    }
                    if (next.eof || next.size <= 0) return C.RESULT_END_OF_INPUT
                    currentChunk = next.data
                    currentChunkOffset = 0
                    currentChunkSize = next.size
                }
                val chunk = currentChunk!!
                val count = minOf(length, currentChunkSize - currentChunkOffset, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                System.arraycopy(chunk, currentChunkOffset, buffer, offset, count)
                currentChunkOffset += count
                if (currentChunkOffset >= currentChunkSize) currentChunk = null
                position += count; remaining -= count; bytesTransferred(count)
                return count
            } catch (e: IOException) {
                broken = true
                throw e
            } catch (e: Exception) {
                broken = true
                throw IOException("NAS 连接中断，当前曲目已停止", e)
            }
        }
        try {
            val localBuf = syncBuffer ?: ByteArray(SYNC_BUFFER_BYTES).also { syncBuffer = it }
            if (bufferOffset == bufferSize) {
                bufferSize = file!!.read(localBuf, position, 0, minOf(remaining, localBuf.size.toLong()).toInt())
                bufferOffset = 0
                if (bufferSize <= 0) throw IOException("NAS 文件提前结束")
            }
            val count = minOf(length, bufferSize - bufferOffset)
            localBuf.copyInto(buffer, offset, bufferOffset, bufferOffset + count)
            bufferOffset += count
            position += count; remaining -= count; bytesTransferred(count)
            return count
        } catch (e: Exception) {
            broken = true
            throw IOException("NAS 连接中断，当前曲目已停止", e)
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        prefetchCancelled.set(true)
        prefetchQueue?.clear()
        val worker = prefetchThread
        prefetchThread = null
        if (worker != null) {
            worker.interrupt()
            runCatching { worker.join(500L) }
        }
        prefetchQueue?.clear()
        prefetchQueue = null
        prefetchActive = false
        currentChunk = null; currentChunkOffset = 0; currentChunkSize = 0
        bufferOffset = 0; bufferSize = 0
        runCatching { file?.close() }; file = null
        val conn = connection; connection = null
        val creds = credentials; credentials = null
        SmbConnectionPool.release(creds, conn, broken = broken)
        uri = null
        if (opened) { opened = false; transferEnded() }
    }

    companion object {
        private const val SYNC_BUFFER_BYTES = 128 * 1024
        private const val PREFETCH_CHUNK_BYTES = 512 * 1024
        private const val PREFETCH_WINDOW_CHUNKS = 8 // 上限 4 MiB，兼容 32 位低内存盒子
        private const val PREFETCH_MIN_STREAM_BYTES = 512 * 1024L
    }
}
