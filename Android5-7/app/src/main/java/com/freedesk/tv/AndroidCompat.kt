package com.freedesk.tv

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * 兼容 Android 5.0–7.0（API 21–25）的轻量 `CompletableFuture` 替代实现，
 * 消除 API 24+ 才引入 Android 的 `java.util.concurrent.CompletableFuture` 依赖。
 */
open class CompatFuture<T> {
    private val lock = Any()
    private val latch = CountDownLatch(1)
    private var completed = false
    private var value: T? = null
    private var failure: Throwable? = null
    private val listeners = mutableListOf<(T?, Throwable?) -> Unit>()

    open val isDone: Boolean get() = completed
    open val isCompletedExceptionally: Boolean get() = completed && failure != null

    fun complete(result: T?): Boolean {
        val pending: List<(T?, Throwable?) -> Unit>
        synchronized(lock) {
            if (completed) return false
            completed = true
            value = result
            pending = listeners.toList()
            listeners.clear()
        }
        latch.countDown()
        pending.forEach { it(result, null) }
        return true
    }

    fun completeExceptionally(error: Throwable): Boolean {
        val pending: List<(T?, Throwable?) -> Unit>
        synchronized(lock) {
            if (completed) return false
            completed = true
            failure = error
            pending = listeners.toList()
            listeners.clear()
        }
        latch.countDown()
        pending.forEach { it(null, error) }
        return true
    }

    open fun getNow(valueIfAbsent: T?): T? {
        if (!completed) return valueIfAbsent
        val err = failure
        if (err != null) throw RuntimeException(err)
        return value
    }

    fun get(): T {
        latch.await()
        val err = failure
        if (err != null) throw ExecutionException(err)
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    fun get(timeout: Long, unit: TimeUnit): T {
        if (!latch.await(timeout, unit)) throw TimeoutException("CompatFuture timed out")
        val err = failure
        if (err != null) throw ExecutionException(err)
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    fun whenComplete(action: (T?, Throwable?) -> Unit): CompatFuture<T> {
        var runNow = false
        var currentVal: T? = null
        var currentErr: Throwable? = null
        synchronized(lock) {
            if (completed) {
                runNow = true
                currentVal = value
                currentErr = failure
            } else {
                listeners += action
            }
        }
        if (runNow) action(currentVal, currentErr)
        return this
    }

    companion object {
        fun <T> completedFuture(value: T?): CompatFuture<T> = CompatFuture<T>().apply { complete(value) }

        fun runAsync(task: () -> Unit, executor: Executor): CompatFuture<Void> {
            val future = CompatFuture<Void>()
            try {
                executor.execute {
                    try {
                        task()
                        future.complete(null)
                    } catch (err: Throwable) {
                        future.completeExceptionally(err)
                    }
                }
            } catch (err: Throwable) {
                future.completeExceptionally(err)
            }
            return future
        }
    }
}

/** 替代 API 24 的 `ConcurrentHashMap.newKeySet()`，全版本安全。 */
fun <T : Any> compatConcurrentSet(): MutableSet<T> =
    Collections.newSetFromMap(ConcurrentHashMap<T, Boolean>())

/** 替代 API 23 的 `Process.is64Bit()`，在 Android 5.0–5.1 上通过 VMRuntime 反射安全探测。 */
fun compatIs64Bit(): Boolean {
    if (Build.VERSION.SDK_INT >= 23) return Process.is64Bit()
    val reflected = runCatching {
        val vmRuntime = Class.forName("dalvik.system.VMRuntime")
        val runtime = vmRuntime.getMethod("getRuntime").invoke(null)
        vmRuntime.getMethod("is64Bit").invoke(runtime) as? Boolean
    }.getOrNull()
    if (reflected != null) return reflected
    return Build.SUPPORTED_64_BIT_ABIS.isNotEmpty() && !System.getProperty("os.arch").orEmpty().startsWith("arm", true)
}

/** 替代 API 24 的 `DocumentsContract.isTreeUri(uri)`，与 AOSP 7.0 语义完全一致。 */
fun compatIsTreeUri(uri: Uri): Boolean {
    if (Build.VERSION.SDK_INT >= 24) return DocumentsContract.isTreeUri(uri)
    val paths = uri.pathSegments
    return paths != null && paths.size >= 2 && paths[0] == "tree"
}

/**
 * 跨版本 AES-GCM 密钥存储：
 * - Android 6.0+（API 23+）：继续使用硬件/系统级 AndroidKeyStore + KeyGenParameterSpec；
 * - Android 5.0–5.1（API 21–22）：无 AndroidKeyStore AES 密钥生成 API，在私有 MODE_PRIVATE 偏好文件安全保存 256-bit AES 密钥。
 */
object CompatKeyStore {
    private const val LEGACY_PREFS = "freedesk-legacy-keystore"

    fun getOrCreateAesKey(context: Context, alias: String): SecretKey {
        if (Build.VERSION.SDK_INT >= 23) return getOrCreateAndroidKeyStoreKey(alias)
        val prefs = context.applicationContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        synchronized(this) {
            val saved = prefs.getString(alias, null)
            if (!saved.isNullOrBlank()) {
                val decoded = runCatching { CompatBase64.decodeUrl(saved) }.getOrNull()
                if (decoded != null && decoded.size == 32) return SecretKeySpec(decoded, "AES")
            }
            val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
            check(prefs.edit().putString(alias, CompatBase64.encodeUrlNoPadding(raw)).commit()) { "本地加密密钥保存失败" }
            return SecretKeySpec(raw, "AES")
        }
    }

    fun deleteAesKey(context: Context, alias: String) {
        if (Build.VERSION.SDK_INT >= 23) {
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply {
                    load(null)
                    if (containsAlias(alias)) deleteEntry(alias)
                }
            }
        } else {
            runCatching {
                context.applicationContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
                    .edit().remove(alias).commit()
            }
        }
    }

    @RequiresApi(23)
    private fun getOrCreateAndroidKeyStoreKey(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }
}
