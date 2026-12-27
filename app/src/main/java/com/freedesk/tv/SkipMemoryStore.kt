package com.freedesk.tv

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 剧集片头 / 片尾跳过记忆（按归一化剧名跨源共享，原子文件持久化，API 21+ 兼容）。
 */
data class SkipMemory(
    val titleKey: String,
    val displayTitle: String = "",
    val introMs: Long = 0L,
    val outroMs: Long = 0L,
    val enabled: Boolean = true,
    val updatedAt: Long = 0L,
) {
    val active: Boolean get() = enabled && (introMs > 0L || outroMs > 0L)
}

internal object SkipMemoryStore {
    private const val FILE_NAME = "skip-memory-v1.json"
    private const val MAX_ENTRIES = 500

    private val lock = Any()
    private val items = ConcurrentHashMap<String, SkipMemory>()
    private val revisions = MutableStateFlow(0L)
    val revision = revisions.asStateFlow()

    @Volatile
    private var storageFile: File? = null

    @Volatile
    private var loaded: Boolean = false

    fun init(context: Context) {
        storageFile = File(context.applicationContext.filesDir, FILE_NAME)
        ensureLoaded()
    }

    /** 仅绑定文件路径（零磁盘 IO、零线程创建），由统一延迟低优预热或首次读取幂等触发。 */
    fun bindOnly(context: Context) {
        storageFile = File(context.applicationContext.filesDir, FILE_NAME)
    }

    fun warmLoad() = ensureLoaded()

    /** 冷启动专用：主线程仅绑定文件路径，后台守护线程异步加载；极早读取由 ensureLoaded() 幂等兜底。 */
    fun initAsync(context: Context) {
        storageFile = File(context.applicationContext.filesDir, FILE_NAME)
        if (!loaded) {
            Thread({ runCatching { ensureLoaded() } }, "skip-memory-init").apply { isDaemon = true }.start()
        }
    }

    internal fun resetForTest() {
        storageFile = null
        loaded = true
        items.clear()
        revisions.value++
    }

    fun get(rawTitle: String): SkipMemory? {
        if (rawTitle.isBlank()) return null
        ensureLoaded()
        return items[SourceSearchScheduler.skipMemoryKey(rawTitle)]
    }

    fun save(rawTitle: String, introMs: Long, outroMs: Long, enabled: Boolean = true): SkipMemory {
        ensureLoaded()
        val key = SourceSearchScheduler.skipMemoryKey(rawTitle)
        val cleanIntro = introMs.coerceIn(0L, 15 * 60_000L)
        val cleanOutro = outroMs.coerceIn(0L, 15 * 60_000L)
        val entry = SkipMemory(
            titleKey = key,
            displayTitle = SourceSearchScheduler.normalizeMediaTitle(rawTitle),
            introMs = cleanIntro,
            outroMs = cleanOutro,
            enabled = enabled,
            updatedAt = System.currentTimeMillis(),
        )
        synchronized(lock) {
            if (cleanIntro <= 0L && cleanOutro <= 0L) {
                items.remove(key)
            } else {
                items[key] = entry
                pruneLocked()
            }
            persistLocked()
        }
        revisions.value++
        return entry
    }

    fun clear(rawTitle: String) {
        if (rawTitle.isBlank()) return
        ensureLoaded()
        val key = SourceSearchScheduler.skipMemoryKey(rawTitle)
        synchronized(lock) {
            if (items.remove(key) != null) {
                persistLocked()
            }
        }
        revisions.value++
    }

    fun all(): List<SkipMemory> {
        ensureLoaded()
        return items.values.sortedByDescending { it.updatedAt }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val file = storageFile ?: return
            if (!file.exists()) return
            runCatching {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until minOf(arr.length(), MAX_ENTRIES)) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val key = obj.optString("key").trim()
                    if (key.isEmpty()) continue
                    items[key] = SkipMemory(
                        titleKey = key,
                        displayTitle = obj.optString("title"),
                        introMs = obj.optLong("introMs", 0L).coerceIn(0L, 15 * 60_000L),
                        outroMs = obj.optLong("outroMs", 0L).coerceIn(0L, 15 * 60_000L),
                        enabled = obj.optBoolean("enabled", true),
                        updatedAt = obj.optLong("updatedAt", 0L),
                    )
                }
            }
        }
    }

    private fun pruneLocked() {
        if (items.size <= MAX_ENTRIES) return
        val victims = items.values.sortedBy { it.updatedAt }.take(items.size - MAX_ENTRIES)
        victims.forEach { items.remove(it.titleKey) }
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            items.values.sortedByDescending { it.updatedAt }.take(MAX_ENTRIES).forEach { m ->
                arr.put(
                    JSONObject()
                        .put("key", m.titleKey)
                        .put("title", m.displayTitle)
                        .put("introMs", m.introMs)
                        .put("outroMs", m.outroMs)
                        .put("enabled", m.enabled)
                        .put("updatedAt", m.updatedAt)
                )
            }
            val tmp = File(file.parentFile, "$FILE_NAME.tmp.${android.os.Process.myPid()}")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
