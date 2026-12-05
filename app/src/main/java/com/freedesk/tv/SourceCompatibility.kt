package com.freedesk.tv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class SourceCheckState(val label: String) {
    DIRECTORY_OK("目录可读，播放未验"), EMPTY("目录为空，需复测"),
    NEEDS_APPROVAL("档案匹配，待批准"), UNSUPPORTED("当前版本不兼容"),
    NETWORK_ERROR("请求失败，需复测"), DISABLED("已停用，未执行目录")
}

data class SourceCheckResult(val source: Source, val state: SourceCheckState, val checkedAt: Long = System.currentTimeMillis()) {
    fun appliesTo(current: Source): Boolean = current === source ||
        current.id == source.id && current.enabled == source.enabled && current.runtimeApprovedAt == source.runtimeApprovedAt &&
        current.runtimeSha256 == source.runtimeSha256 && current.configDigest == source.configDigest
    val canDisable get() = source.enabled && state == SourceCheckState.UNSUPPORTED
}

data class SourceBatchProgress(val total: Int, val completed: Int = 0, val running: Boolean = true,
    val results: Map<String, SourceCheckResult> = emptyMap(), val cancelled: Boolean = false)

enum class SourceBatchHistoryPhase { READY, LOADING, FAILED }

/** Persistent identity only: never stores URL headers, credentials, source code or approval grants. */
internal data class SourceCheckSnapshot(val id: String, val digest: String, val sha: String, val approvedAt: Long,
    val enabled: Boolean, val state: SourceCheckState, val checkedAt: Long) {
    fun appliesTo(source: Source) = id == source.id && digest == source.configDigest && sha == source.runtimeSha256 &&
        approvedAt == source.runtimeApprovedAt && enabled == source.enabled
    fun json() = org.json.JSONObject().put("schema", 1).put("id", id).put("digest", digest).put("sha", sha)
        .put("approvedAt", approvedAt).put("enabled", enabled).put("state", state.name).put("checkedAt", checkedAt)
    companion object {
        fun of(result: SourceCheckResult) = result.source.let { SourceCheckSnapshot(it.id, it.configDigest, it.runtimeSha256, it.runtimeApprovedAt, it.enabled, result.state, result.checkedAt) }
        fun from(json: org.json.JSONObject): SourceCheckSnapshot {
            require(json.getInt("schema") == 1)
            return SourceCheckSnapshot(json.getString("id"), json.getString("digest"), json.getString("sha"), json.getLong("approvedAt"),
                json.getBoolean("enabled"), SourceCheckState.valueOf(json.getString("state")), json.getLong("checkedAt"))
        }
    }
}

/** Read-only inspection never stages or approves a package. Network failures are not incompatibility. */
internal class SourceCompatibilityChecker(
    private val download: suspend (Source, RuntimeReference) -> ByteArray,
    private val directory: suspend (Source) -> CatalogPage,
    private val deviceCompatible: (RuntimeInspection) -> Boolean = { true }
) {
    constructor(repository: CatalogRepository) : this({ source, reference -> repository.fetchRuntime(source, reference).bytes }, { repository.page(it) }, { inspection ->
        if (inspection.nativeLibraries.isEmpty()) true else {
            val abi = NativeRuntimeFiles.processAbis().firstOrNull()
            val libraries = inspection.nativeLibraries.filter { it.abi == abi }
            val page = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
            libraries.isNotEmpty() && (page != 16384L || libraries.all { it.aligned16kb })
        }
    })
    // Two bounded workers share at most two archives; same-package downloads coalesce. Different headers never share credentials.
    private val packages = linkedMapOf<String, ByteArray>()
    private val packageLock = Mutex()
    suspend fun check(source: Source): SourceCheckResult {
        fun result(state: SourceCheckState) = SourceCheckResult(source, state)
        return try {
            withTimeout(35_000) {
                if (source.kind !in setOf(-1, 0, 1, 3, 4)) return@withTimeout result(SourceCheckState.UNSUPPORTED)
                if (source.kind == 3) {
                    val reference = try { RuntimeReference.from(source) }
                    catch (_: IllegalArgumentException) { return@withTimeout result(SourceCheckState.UNSUPPORTED) }
                    val key = stableId(reference.url, reference.md5, reference.profile.name, source.headers.toSortedMap().toString())
                    val bytes = packageLock.withLock {
                        packages[key] ?: download(source, reference).also {
                            if (packages.size == 2) packages.remove(packages.keys.first())
                            packages[key] = it
                        }
                    }
                    val inspection = try {
                        when (reference.profile) { Profile.JS -> JsPackage.inspect(bytes, reference); Profile.DEX -> RuntimePackage.inspect(bytes, reference) }
                    } catch (_: IllegalArgumentException) { return@withTimeout result(SourceCheckState.EMPTY) }
                    if (!inspection.executable || !deviceCompatible(inspection)) return@withTimeout result(SourceCheckState.UNSUPPORTED)
                    try {
                        if (inspection.protectedDexExecutable) ProtectedDexProfiles.validate(source, inspection)
                        if (inspection.restrictedDexExecutable) RestrictedDexProfiles.validate(source, inspection)
                        if (inspection.eggpDexExecutable) EggpDexProfile.validate(source, inspection)
                    } catch (_: IllegalArgumentException) { return@withTimeout result(SourceCheckState.UNSUPPORTED) }
                    if (!source.runtimeApproved || source.runtimeSha256 != inspection.sha256) return@withTimeout result(SourceCheckState.NEEDS_APPROVAL)
                    if (!source.enabled) return@withTimeout result(SourceCheckState.DISABLED)
                }
                val page = directory(source.copy(enabled = true))
                result(if (page.media.isNotEmpty() || page.categories.isNotEmpty()) SourceCheckState.DIRECTORY_OK else SourceCheckState.EMPTY)
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) { result(SourceCheckState.NETWORK_ERROR) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { result(SourceCheckState.NETWORK_ERROR) }
    }
    fun clear() = packages.clear()
}
