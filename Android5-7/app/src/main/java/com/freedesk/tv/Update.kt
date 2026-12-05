package com.freedesk.tv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import okhttp3.*
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** HTTPS only, bounded responses, cancellable calls and no downgrade on redirects. */
internal object UpdateTransport {
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    private data class Result<T>(val value: T? = null, val redirect: String? = null)
    suspend fun <T : Any> read(url: String, consume: (Response, () -> Boolean) -> T): T {
        var current = updateHttpsUrl(url)
        repeat(6) { redirects ->
            val address = current
            val result = suspendCancellableCoroutine<Result<T>> { continuation ->
                val call = client.newCall(Request.Builder().url(address).header("User-Agent", "Freedesk-TV/" + BuildConfig.VERSION_NAME).build())
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(IOException("更新服务请求失败，请检查网络后重试")) }
                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching { response.use {
                            if (it.code in setOf(301, 302, 303, 307, 308)) {
                                require(redirects < 5) { "更新地址重定向次数过多" }
                                val location = it.header("Location") ?: error("更新地址重定向无效")
                                Result<T>(redirect = updateHttpsUrl(URI(address).resolve(location).toString()))
                            } else {
                                require(it.code == 200) { "更新服务返回 HTTP ${it.code}" }
                                Result(value = consume(it) { continuation.isActive })
                            }
                        } }
                        if (continuation.isActive) result.fold(continuation::resume, continuation::resumeWithException)
                    }
                })
            }
            if (result.redirect != null) current = result.redirect else return requireNotNull(result.value)
        }
        error("更新地址重定向次数过多")
    }
    fun copy(response: Response, output: java.io.OutputStream, maxBytes: Long, active: () -> Boolean, onBytes: (ByteArray, Int, Long) -> Unit = { _, _, _ -> }): Long {
        val body = response.body ?: error("更新服务返回空内容")
        val length = body.contentLength(); require(length <= maxBytes) { "更新内容超过大小限制" }
        var total = 0L
        body.byteStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (!active()) throw java.util.concurrent.CancellationException("Update cancelled")
                val count = input.read(buffer); if (count < 0) break
                total += count; require(total <= maxBytes) { "更新内容超过大小限制" }
                output.write(buffer, 0, count); onBytes(buffer, count, total)
            }
        }
        require(length < 0 || total == length) { "更新内容下载不完整" }
        return total
    }
}

internal object UpdateFeedClient {
    suspend fun check(context: Context, url: String, channel: String): UpdateOffer? {
        val raw = UpdateTransport.read(url) { response, active ->
            java.io.ByteArrayOutputStream().use { out -> UpdateTransport.copy(response, out, 256 * 1024, active); out.toString("UTF-8") }
        }
        val releases = try { parseUpdateManifest(raw) } catch (_: Exception) { throw IOException("更新清单无效，请检查渠道配置或联系发布者") }
        return selectUpdate(releases, channel, ApkUpdater.installation(context))
    }
}

/** Metadata selects an offer; the downloaded package must independently pass hash and Android signing checks. */
internal object ApkUpdater {
    suspend fun download(context: Context, url: String, expected: UpdateAsset? = null, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val partial = File.createTempFile("update-", ".part", directory)
        var ready = false
        try {
            UpdateTransport.read(url) { response, active ->
                val hash = MessageDigest.getInstance("SHA-256"); val length = expected?.bytes ?: response.body?.contentLength() ?: -1
                var previous = -1
                val total = partial.outputStream().use { out -> UpdateTransport.copy(response, out, expected?.bytes ?: 200L * 1024 * 1024, active) { buffer, count, total ->
                    hash.update(buffer, 0, count)
                    if (length > 0) {
                        val progress = (total * 100 / length).coerceIn(0, 99).toInt()
                        if (previous != progress) { previous = progress; onProgress(progress) }
                    }
                } }
                if (expected != null) {
                    require(total == expected.bytes) { "更新包大小与清单不一致" }
                    require(hash.digest().joinToString("") { "%02x".format(it) } == expected.sha256) { "更新包 SHA-256 与清单不一致" }
                }
                true
            }
            coroutineContext.ensureActive()
            val target = File(directory, partial.name.removeSuffix(".part") + ".apk")
            check(partial.renameTo(target)) { "无法保存更新包，请检查可用空间" }
            directory.listFiles()?.filter { it != target && it.extension == "apk" }?.forEach { it.delete() }
            ready = true; onProgress(100); target
        } finally { if (!ready) partial.delete() }
    }
    private fun version(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    private fun flags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
    fun installation(context: Context): UpdateInstallation {
        val info = context.packageManager.getPackageInfo(context.packageName, flags())
        return UpdateInstallation(context.packageName, version(info), Build.VERSION.SDK_INT, NativeRuntimeFiles.processAbis(), certificates(info))
    }
    fun verify(context: Context, file: File, expected: UpdateOffer? = null): String {
        val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags()) ?: error("不是有效的 APK 文件")
        val current = installation(context)
        require(archive.packageName == current.packageName) { "更新包包名不一致，已拒绝" }
        require(version(archive) >= current.versionCode) { "更新包版本低于当前版本，已拒绝" }
        val requiredMinSdk = if (Build.VERSION.SDK_INT >= 24) (archive.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) else 21
        require(requiredMinSdk <= current.api) { "更新包要求更高版本的 Android" }
        val signers = certificates(archive)
        require(signers.isNotEmpty() && signers == current.signers) { "更新包签名与当前应用不一致，已拒绝" }
        val abis = ZipFile(file).use { zip -> zip.entries().asSequence().filter { it.name.startsWith("lib/") && it.name.endsWith(".so") }.map { it.name.split('/')[1] }.toSet() }
        require(abis.isEmpty() || current.processAbis.any { it in abis }) { "更新包与当前进程架构不兼容" }
        if (expected != null) {
            require(version(archive) == expected.release.versionCode && archive.versionName == expected.release.versionName && signers == expected.release.signers) { "APK 版本或签名与渠道清单不一致" }
        }
        return archive.versionName.orEmpty()
    }
    suspend fun install(context: Context, file: File) = withContext(Dispatchers.IO) {
        verify(context, file)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        withContext(Dispatchers.Main) { runCatching { context.startActivity(intent) }.onFailure { error("系统安装器不可用，请在系统设置中允许安装未知应用后重试") } }
    }
    private fun certificates(info: PackageInfo): List<String> {
        val entries = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners.orEmpty().toList()
            else @Suppress("DEPRECATION") info.signatures.orEmpty().toList()
        return entries.map { signature -> MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) } }.sorted()
    }
}
