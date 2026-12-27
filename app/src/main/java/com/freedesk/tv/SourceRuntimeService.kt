package com.freedesk.tv

import android.app.Service
import android.content.Intent
import android.os.*
import com.github.catvod.crawler.Spider
import dalvik.system.DexClassLoader
import org.json.JSONObject

/** Crash containment only: :sources shares the application UID and is not a security sandbox. */
class SourceRuntimeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var workExecutor: java.util.concurrent.ThreadPoolExecutor
    private lateinit var proxyExecutor: java.util.concurrent.ThreadPoolExecutor
    private val deadlines = java.util.concurrent.ConcurrentHashMap<Int, Runnable>()
    private val activeTasks = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.Future<*>>()
    private val cancelledIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val instancesLock = Any()
    private val sourceInitLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private data class Instance(val key: String, val runtimeSha256: String, val spider: Spider, val proxy: java.lang.reflect.Method?)
    private val instances = linkedMapOf<String, Instance>()
    // 供 SourceProxy 线程池并发查询，避免代理图片/配置请求与慢速目录爬虫互相阻塞。
    private val instanceSnapshot = java.util.concurrent.ConcurrentHashMap<String, Instance>()
    private data class VerifiedSourceStamp(val version: Long, val source: Source?)
    private val verifiedSourceCache = java.util.concurrent.ConcurrentHashMap<String, VerifiedSourceStamp>()
    private val externalPlaybackActiveUntilMs = java.util.concurrent.atomic.AtomicLong(0L)
    private lateinit var proxy: SourceProxy
    private lateinit var messenger: Messenger

    private fun hasActiveMediaPlayback(): Boolean =
        (::proxy.isInitialized && proxy.hasRecentStreamProgress()) ||
            SystemClock.elapsedRealtime() < externalPlaybackActiveUntilMs.get()

    private fun lookupActiveSource(sourceId: String): Source? {
        val library = (application as FreedeskApplication).library
        val version = library.sourceDataVersion
        val cached = verifiedSourceCache[sourceId]
        if (cached != null && cached.version == version) return cached.source
        return library.source(sourceId).also { verifiedSourceCache[sourceId] = VerifiedSourceStamp(version, it) }
    }

    private fun syncProxyBridge(loader: ClassLoader, port: Int, lanHost: String, force: Boolean = false) {
        val stamp = "$port|$lanHost"
        val loaderKey = System.identityHashCode(loader)
        if (!force && syncedProxyStamps[loaderKey] == stamp) return
        fun apply(targetLoader: ClassLoader) {
            runCatching {
                val bridge = targetLoader.loadClass("com.github.catvod.Proxy")
                bridge.getMethod("set", Int::class.javaPrimitiveType).invoke(null, port)
                if (lanHost.isNotBlank()) {
                    runCatching { bridge.getMethod("setLanHost", String::class.java).invoke(null, lanHost) }
                }
            }
        }
        apply(loader)
        val secondary = runCatching {
            val init = loader.loadClass("com.github.catvod.spider.Init")
            if (init.classLoader === loader) init.getMethod("loader").invoke(null) as? ClassLoader else null
        }.getOrNull()
        if (secondary != null && secondary !== loader) apply(secondary)
        syncedProxyStamps[loaderKey] = stamp
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { System.setProperty("java.net.preferIPv6Addresses", "false") }
        ParserHealthMemory.attachStoreAsync(java.io.File(cacheDir, "parser-health-v1.json"))
        val threadCounter = java.util.concurrent.atomic.AtomicInteger(1)
        val proxyCounter = java.util.concurrent.atomic.AtomicInteger(1)
        workExecutor = java.util.concurrent.ThreadPoolExecutor(
            6,
            12,
            60L,
            java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(48),
            java.util.concurrent.ThreadFactory { r -> Thread(r, "source-call-${threadCounter.getAndIncrement()}").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
        proxyExecutor = java.util.concurrent.ThreadPoolExecutor(
            4,
            12,
            60L,
            java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(48),
            java.util.concurrent.ThreadFactory { r -> Thread(r, "source-proxy-exec-${proxyCounter.getAndIncrement()}").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
        proxy = SourceProxy(
            invoke = { source, params ->
                val task = proxyExecutor.submit<Array<*>> {
                    val active = lookupActiveSource(source.id)
                    require(active?.enabled == true && active.runtimeApproved && active.configDigest == source.configDigest && active.runtimeSha256 == source.runtimeSha256) { "代理来源批准失效" }
                    if (params["do"] == "raw") return@submit rawStream(params)
                    val entry = instanceSnapshot[source.id] ?: synchronized(instancesLock) { instances[source.id] } ?: error("代理来源实例已释放")
                    require(entry.key == stableId(source.configDigest, source.runtimeSha256)) { "代理实例已变化" }
                    (entry.proxy?.invoke(null, params) ?: entry.spider.proxy(params)) as? Array<*> ?: error("代理响应无效")
                }
                try { task.get(30, java.util.concurrent.TimeUnit.SECONDS) }
                catch (failure: java.util.concurrent.TimeoutException) { task.cancel(true); throw failure }
            },
            directInvoke = { params ->
                val snapshot = instanceSnapshot.entries.toList().asReversed()
                var matched: Array<*>? = null
                for ((sourceId, entry) in snapshot) {
                    val active = lookupActiveSource(sourceId) ?: continue
                    if (!active.enabled || !active.runtimeApproved) continue
                    if (entry.key != stableId(active.configDigest, active.runtimeSha256)) continue
                    val candidate = runCatching {
                        (entry.proxy?.invoke(null, HashMap(params)) as? Array<*>)?.takeIf { it.size >= 3 }
                    }.getOrNull() ?: runCatching {
                        (entry.spider.proxy(HashMap(params)) as? Array<*>)?.takeIf { it.size >= 3 }
                    }.getOrNull()
                    if (candidate != null) {
                        matched = candidate
                        break
                    }
                }
                matched
            },
            hasExternalActivePlayback = { SystemClock.elapsedRealtime() < externalPlaybackActiveUntilMs.get() },
        )
        // 若进程内已缓存插件类加载器，重建代理服务时同步最新本地代理端口与局域网地址（含二级 Init.loader），避免旧插件 302 指向失效端口。
        val currentPort = com.github.catvod.Proxy.getPort()
        val currentLanHost = com.github.catvod.Proxy.getLanHost()
        syncedProxyStamps.clear()
        synchronized(nativeLoaders) { nativeLoaders.values.toList() }.forEach { loader ->
            syncProxyBridge(loader, currentPort, currentLanHost, force = true)
        }
        synchronized(plainDexLoaders) { plainDexLoaders.values.toList() }.forEach { loader ->
            syncProxyBridge(loader, currentPort, currentLanHost, force = true)
        }
        messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.sendingUid != Process.myUid()) return@Handler true
            val id = message.arg1
            if (message.what == CANCEL) {
                if (id == 0) {
                    // 显式撤销执行权限（reset）：立刻销毁 :sources 进程确保旧插件彻底停止。
                    Process.killProcess(Process.myPid())
                } else {
                    // 普通单次请求取消（切换分类/点进详情/切页）：温和中断工作线程并丢弃结果，
                    // 绝不杀掉 :sources 进程，保留已热启动的 DEX、保护壳和 Spider 实例，避免冷启动卡顿。
                    cancelledIds.add(id)
                    deadlines.remove(id)?.let(main::removeCallbacks)
                    activeTasks.remove(id)?.cancel(true)
                }
                return@Handler true
            }
            if (message.what == PLAYBACK_STATE) {
                externalPlaybackActiveUntilMs.set(
                    if (message.arg1 != 0) SystemClock.elapsedRealtime() + EXTERNAL_PLAYBACK_LEASE_MS else 0L
                )
                return@Handler true
            }
            if (message.what != CALL || deadlines.size >= 24) {
                reply(message.replyTo, id, "", "来源运行时繁忙，请稍后重试")
                return@Handler true
            }
            val data = Bundle(message.data)
            val opNameForTimeout = data.getString("operation").orEmpty()
            val timeoutMs = when (opNameForTimeout) {
                "proxyInfo" -> 8_000L
                "search" -> 18_000L
                "home", "category" -> 22_000L
                "detail" -> 24_000L
                "warmup" -> 25_000L
                else -> 30_000L
            }
            val target = message.replyTo
            val timeout = Runnable {
                val stalled = activeTasks.remove(id)
                stalled?.cancel(true)
                deadlines.remove(id)
                // 对标影视仓常驻策略：单次子源超时仅中断当前任务，绝不杀掉整个 :sources 进程，
                // 保持同仓保护壳 DexClassLoader、GoProxy 与已热连接的 4K 子源实例稳定在线。
                if (!cancelledIds.remove(id)) {
                    cancelledIds.add(id)
                    android.util.Log.w("FreedeskRuntime", "task timeout id=$id op=$opNameForTimeout timeoutMs=$timeoutMs activePlayback=${hasActiveMediaPlayback()}; cancelling task only")
                    reply(target, id, "", "来源响应超时，请重试或切换线路")
                }
            }
            deadlines[id] = timeout
            try {
                val future = workExecutor.submit {
                    var result = ""; var error = ""
                    main.post {
                        if (!cancelledIds.contains(id) && deadlines[id] === timeout) {
                            main.postDelayed(timeout, timeoutMs)
                        }
                    }
                    try {
                        if (!cancelledIds.contains(id)) result = execute(data)
                    } catch (_: InterruptedException) {
                        error = "请求已取消"
                    } catch (failure: Throwable) {
                        val operation = data.getString("operation").orEmpty().take(24)
                        if (failure is UnsupportedOperationException && failure.stackTrace.any { it.className == "com.github.catvod.crawler.Spider" }) {
                            error = "此来源未实现该功能接口（$operation），请切换其他影视来源"
                        } else {
                            // Do not expose source URLs, cookies, ext or reflection exception messages.
                            // Under R8 minification our own class names may be obfuscated, so match
                            // either own-package frames or explicit host-authored safe messages.
                            val own = failure.stackTrace.firstOrNull()?.className?.startsWith("com.freedesk.") == true
                            val rawMsg = failure.message.orEmpty()
                            val safeOwnMsg = own || isSafeHostRuntimeMessage(rawMsg)
                            val detail = rawMsg.take(200).replace(Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+"), "<url>")
                            error = "来源执行失败 · ${failure.javaClass.simpleName} · $operation" +
                                if (safeOwnMsg && detail.isNotBlank()) " · $detail" else ""
                        }
                    } finally {
                        activeTasks.remove(id)
                        main.removeCallbacks(timeout)
                    }
                    main.post {
                        deadlines.remove(id)?.let(main::removeCallbacks)
                        if (!cancelledIds.remove(id)) reply(target, id, result, error)
                    }
                }
                activeTasks[id] = future
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                deadlines.remove(id)?.let(main::removeCallbacks)
                reply(target, id, "", "来源运行时繁忙，请稍后重试")
            }
            true
        })
    }
    private fun execute(data: Bundle): String {
        val requested = Source.from(JSONObject(data.getString("source") ?: error("站点缺失")))
        val store = (application as FreedeskApplication).library
        val source = store.source(requested.id) ?: error("站点已移除")
        require(source.enabled && source.runtimeApproved && source.configDigest == requested.configDigest && source.runtimeSha256 == requested.runtimeSha256) { "执行批准失效" }
        val args = JSONObject(data.getString("args", "{}"))
        val traceStarted = SystemClock.elapsedRealtime()
        fun trace(phase: String) {
            if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0 || !args.optBoolean("_hostTrace")) return
            // Opt-in development diagnostics contain no source URLs, arguments or credentials.
            val record = JSONObject().put("phase", phase).put("elapsedMs", SystemClock.elapsedRealtime() - traceStarted)
                .put("pid", Process.myPid()).put("is64Bit", Process.is64Bit()).put("api", Build.VERSION.SDK_INT)
            runCatching {
                val file = android.util.AtomicFile(java.io.File(filesDir, "source-runtime-phase.json"))
                val stream = file.startWrite()
                try { stream.write(record.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
                catch (failure: Exception) { file.failWrite(stream) }
            }
        }
        trace("approval-checked")
        when (data.getString("operation")) {
            "leaseKeep" -> { proxy.keep(source, args.getString("lease")); return "{}" }
            "leaseRelease" -> { proxy.release(source, args.getString("lease")); return "{}" }
            "warmup" -> {
                warmDexRuntime(source)
                val warmMs = SystemClock.elapsedRealtime() - traceStarted
                android.util.Log.i("FreedeskRuntime", "op=warmup src=${source.name.take(20)} ms=$warmMs")
                return "{}"
            }
        }
        val key = stableId(source.configDigest, source.runtimeSha256)
        val initStarted = SystemClock.elapsedRealtime()
        var initCold = false
        var spider = instanceSnapshot[source.id]?.takeIf { it.key == key }?.spider
        if (spider == null) {
            initCold = true
            val initLock = sourceInitLocks.computeIfAbsent(source.id) { Any() }
            spider = synchronized(initLock) {
                instanceSnapshot[source.id]?.takeIf { it.key == key }?.spider ?: run {
                    trace("inspect-start")
                    proxy.releaseSource(source.id)
                    instanceSnapshot.remove(source.id)
                    synchronized(instancesLock) {
                        instances.remove(source.id)?.spider?.destroy()
                        while (instances.size >= 64) {
                            val evict = instances.keys.firstOrNull { !proxy.hasLease(it) } ?: error("正在播放的来源会话已满")
                            instanceSnapshot.remove(evict)
                            instances.remove(evict)?.spider?.destroy()
                        }
                    }
                    val reference = RuntimeReference.from(source)
                    val artifacts = RuntimeArtifacts(this)
                    val expectedFile = artifacts.file(source.runtimeSha256, reference.profile)
                    val cachedDex = if (reference.profile == Profile.DEX) synchronized(parsedDexCache) {
                        parsedDexCache[source.runtimeSha256]?.takeIf {
                            expectedFile.isFile &&
                                it.fileLength == expectedFile.length() &&
                                it.lastModified == expectedFile.lastModified() &&
                                !expectedFile.canWrite() &&
                                java.io.File(it.dexFilePath).isFile &&
                                (it.nativeDirPath == null || java.io.File(it.nativeDirPath).isDirectory)
                        }
                    } else null
                    val file = if (cachedDex != null) expectedFile else artifacts.checkedFile(source.runtimeSha256, reference.profile)
                    var rawBytesCache: ByteArray? = null
                    var freshlyParsedDex: RuntimePackage.ParsedArchive? = null
                    fun readRawBytes(): ByteArray = rawBytesCache ?: file.readBytes().also { rawBytesCache = it }
                    val inspection = when (reference.profile) {
                        Profile.JS -> JsPackage.inspect(readRawBytes(), reference)
                        Profile.DEX -> cachedDex?.archive?.toInspection(reference) ?: run {
                            val parsed = RuntimePackage.parseArchive(readRawBytes())
                            freshlyParsedDex = parsed
                            parsed.toInspection(reference)
                        }
                    }
                    require(inspection.executable) { "运行包不属于已批准的可执行档案" }
                    if (inspection.restrictedDexExecutable) RestrictedDexProfiles.validate(source, inspection)
                    if (inspection.protectedDexExecutable) ProtectedDexProfiles.validate(source, inspection)
                    if (inspection.eggpDexExecutable) EggpDexProfile.validate(source, inspection)
                    val config = JSONObject(source.siteConfig.ifBlank { "{}" })
                    val extend = config.opt("ext")?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty()
                    val extendTarget = resolveExtendRelativeUrls(extend, source.configBase.ifBlank { source.origin })
                    var proxyMethod: java.lang.reflect.Method? = null
                    val createdSpider: Spider = when (reference.profile) {
                        Profile.JS -> {
                            // The engine is host-provided; the script only sees the whitelisted bridge.
                            val instance = JsSpider(file.readText(Charsets.UTF_8), source.id)
                            instance.siteKey = source.siteKey.ifBlank { source.id }
                            instance.init(applicationContext, extendTarget)
                            instance
                        }
                        Profile.DEX -> {
                            // Host-owned JNI engine. Package-provided native/secondary code still requires its own profile.
                            if (quickJsInitialized.compareAndSet(false, true)) {
                                trace("quickjs-load-start")
                                com.whl.quickjs.android.QuickJSLoader.init()
                                trace("quickjs-load-complete")
                            }
                            val host = object : ClassLoader(classLoader) {
                                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                                    if (name.startsWith("com.freedesk.")) throw ClassNotFoundException("Host business classes are not part of the source ABI")
                                    return super.loadClass(name, resolve)
                                }
                            }
                            val dexFilePath = cachedDex?.dexFilePath ?: prepareDexLoadableFile(file, readRawBytes(), inspection.sha256)
                            val nativeDirectory = if (cachedDex != null) {
                                cachedDex.nativeDirPath?.let { java.io.File(it) }
                            } else if (inspection.nativeLibraries.isNotEmpty()) {
                                runCatching {
                                    NativeRuntimeFiles(this).prepare(readRawBytes(), inspection.sha256, reference,
                                        NativeRuntimeFiles.processAbis().firstOrNull() ?: error("当前进程没有受支持的 ABI"))
                                }.getOrElse { rawErr ->
                                    if (inspection.genericProtectedDexExecutable || inspection.protectedDexExecutable) {
                                        android.util.Log.w("FreedeskRuntime", "stage=${ProtectedInitStage.NATIVE_PREP} err=${rawErr.javaClass.simpleName}")
                                        throw ProtectedInitException(
                                            stage = ProtectedInitStage.NATIVE_PREP,
                                            message = formatProtectedInitFailure(ProtectedInitStage.NATIVE_PREP, rawErr),
                                            cause = rawErr,
                                        )
                                    }
                                    throw rawErr
                                }
                            } else null
                            if (cachedDex == null && freshlyParsedDex != null) {
                                val parsed = freshlyParsedDex!!
                                synchronized(parsedDexCache) {
                                    while (parsedDexCache.size >= 12) {
                                        val firstKey = parsedDexCache.keys.firstOrNull() ?: break
                                        parsedDexCache.remove(firstKey)
                                    }
                                    parsedDexCache[inspection.sha256] = CachedDexPackage(
                                        fileLength = file.length(),
                                        lastModified = file.lastModified(),
                                        archive = parsed,
                                        dexFilePath = dexFilePath,
                                        nativeDirPath = nativeDirectory?.absolutePath,
                                    )
                                }
                            }
                            val needsProtectedInit = inspection.protectedDexExecutable || inspection.genericProtectedDexExecutable || inspection.remoteProtectedDexExecutable
                            var deferNativeLoaderCache = false
                            val loader = if (inspection.restrictedDexExecutable) RestrictedSourceClassLoader(dexFilePath, codeCacheDir.absolutePath, host, RestrictedDexProfiles.deniedClasses(inspection.restrictedDexProfile))
                            else if (nativeDirectory == null && !needsProtectedInit) {
                                synchronized(plainDexLoaders) { plainDexLoaders[inspection.sha256] } ?: run {
                                    val shardLock = loaderShardLock("plain:${inspection.sha256}")
                                    synchronized(shardLock) {
                                        synchronized(plainDexLoaders) { plainDexLoaders[inspection.sha256] } ?: run {
                                            val createdLoader = DexClassLoader(dexFilePath, codeCacheDir.absolutePath, null, host)
                                            synchronized(plainDexLoaders) {
                                                while (plainDexLoaders.size >= 16) {
                                                    val oldest = plainDexLoaders.keys.firstOrNull { sha ->
                                                        synchronized(instancesLock) { instances.values.none { it.runtimeSha256 == sha } }
                                                    } ?: break
                                                    plainDexLoaders.remove(oldest)
                                                }
                                                plainDexLoaders[inspection.sha256] = createdLoader
                                            }
                                            createdLoader
                                        }
                                    }
                                }
                            }
                            else {
                                synchronized(nativeLoaders) { nativeLoaders[inspection.sha256] } ?: run {
                                    val shardLock = loaderShardLock("native:${inspection.sha256}")
                                    synchronized(shardLock) {
                                        synchronized(nativeLoaders) { nativeLoaders[inspection.sha256] } ?: run {
                                            val createdLoader = DexClassLoader(dexFilePath, codeCacheDir.absolutePath, nativeDirectory?.absolutePath, host)
                                            var cacheableLoader = true
                                            if (needsProtectedInit) {
                                                trace("protected-package-init-start")
                                                val init = runCatching { createdLoader.loadClass("com.github.catvod.spider.Init") }.getOrNull()
                                                if (init != null && init.classLoader === createdLoader) {
                                                    runCatching {
                                                        init.getMethod("init", android.content.Context::class.java)
                                                            .invoke(null, applicationContext)
                                                    }.onFailure { rawErr ->
                                                        val rootErr = (rawErr as? java.lang.reflect.InvocationTargetException)?.targetException ?: rawErr
                                                        android.util.Log.w(
                                                            "FreedeskRuntime",
                                                            "stage=${ProtectedInitStage.INIT_INVOKE} err=${rootErr.javaClass.simpleName} abis=${inspection.nativeAbis.joinToString("/")}"
                                                        )
                                                        throw ProtectedInitException(
                                                            stage = ProtectedInitStage.INIT_INVOKE,
                                                            message = if (inspection.requiresForegroundPopup) {
                                                                "该第三方运行包内置前台广告弹窗门控，无法在独立后台进程完成初始化，请切换其他接口"
                                                            } else {
                                                                formatProtectedInitFailure(ProtectedInitStage.INIT_INVOKE, rootErr)
                                                            },
                                                            cause = rootErr,
                                                        )
                                                    }
                                                    if (inspection.protectedDexExecutable) {
                                                        val loaded = runCatching { init.getMethod("loader").invoke(null) }.getOrNull()
                                                        if (loaded !is DexClassLoader) {
                                                            throw ProtectedInitException(
                                                                stage = ProtectedInitStage.LOADER_CHECK,
                                                                message = "保护运行包未建立有效加载器[LOADER_CHECK]",
                                                            )
                                                        }
                                                    } else if (inspection.genericProtectedDexExecutable && inspection.protectedPayload) {
                                                        val loaderMethod = runCatching { init.getMethod("loader") }.getOrNull()
                                                        if (loaderMethod != null) {
                                                            val loaded = runCatching { loaderMethod.invoke(null) as? ClassLoader }.getOrNull()
                                                            if (loaded == null) {
                                                                cacheableLoader = false
                                                                deferNativeLoaderCache = true
                                                                android.util.Log.w(
                                                                    "FreedeskRuntime",
                                                                    "stage=${ProtectedInitStage.LOADER_CHECK} genericProtected secondaryLoader=null siteClassFound=${inspection.siteClassFound}"
                                                                )
                                                                if (!inspection.siteClassFound) {
                                                                    throw ProtectedInitException(
                                                                        stage = ProtectedInitStage.LOADER_CHECK,
                                                                        message = "保护壳二级加载器未建立[LOADER_CHECK]",
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                } else if (inspection.protectedDexExecutable) {
                                                    throw ProtectedInitException(
                                                        stage = ProtectedInitStage.INIT_INVOKE,
                                                        message = "保护初始化类并非来自已审核运行包[INIT_INVOKE]",
                                                    )
                                                }
                                                trace("protected-package-init-complete")
                                            }
                                            if (cacheableLoader) {
                                                synchronized(nativeLoaders) {
                                                    while (nativeLoaders.size >= 8) {
                                                        val oldest = nativeLoaders.keys.firstOrNull { sha ->
                                                            synchronized(instancesLock) {
                                                                instances.entries.none { (sid, inst) ->
                                                                    inst.runtimeSha256 == sha && (inst.key.isNotEmpty() || proxy.hasLease(sid))
                                                                }
                                                            }
                                                        } ?: break
                                                        nativeLoaders.remove(oldest)
                                                        secondaryLoaders.remove(oldest)
                                                        proxyHookCache.remove(oldest)
                                                    }
                                                    nativeLoaders[inspection.sha256] = createdLoader
                                                }
                                            }
                                            createdLoader
                                        }
                                    }
                                }
                            }
                            // Some packages contain their own public port bridge; keep its listener synced across primary & Init.loader().
                            syncProxyBridge(loader, com.github.catvod.Proxy.getPort(), com.github.catvod.Proxy.getLanHost())
                            if (inspection.eggpDexExecutable) EggpDexProfile.bindApplication(loader, applicationContext)
                            val initMethod = if (inspection.restrictedDexExecutable || needsProtectedInit || inspection.eggpDexExecutable) null else optionalSourceHook(loader, "com.github.catvod.spider.Init", "init", android.content.Context::class.java)
                            if (initMethod != null) {
                                initMethod.invoke(null, applicationContext)
                            }
                            // 对标 TVBox / 影视仓：缓存保护壳或扩展包的 Init.loader() 二级 ClassLoader，切子源时零反射直出。
                            val secondaryLoader = if (inspection.restrictedDexExecutable) null else {
                                secondaryLoaders[inspection.sha256] ?: runCatching {
                                    val init = loader.loadClass("com.github.catvod.spider.Init")
                                    if (init.classLoader === loader) init.getMethod("loader").invoke(null) as? ClassLoader else null
                                }.getOrNull()?.also { secondaryLoaders[inspection.sha256] = it }
                            }
                            if (inspection.genericProtectedDexExecutable && inspection.protectedPayload && secondaryLoader == null && !inspection.siteClassFound) {
                                android.util.Log.w("FreedeskRuntime", "stage=${ProtectedInitStage.LOADER_CHECK} genericProtected secondaryLoader=null")
                                throw ProtectedInitException(
                                    stage = ProtectedInitStage.LOADER_CHECK,
                                    message = "保护壳二级加载器未建立[LOADER_CHECK]",
                                )
                            }
                            val spiderLoader = secondaryLoader ?: loader
                            trace("source-class-load-start")
                            val spiderClass = runCatching { spiderLoader.loadClass(reference.className) }
                                .getOrElse { primaryErr ->
                                    runCatching { loader.loadClass(reference.className) }.getOrElse { fallbackErr ->
                                        if (inspection.genericProtectedDexExecutable && inspection.protectedPayload && secondaryLoader == null) {
                                            throw ProtectedInitException(
                                                stage = ProtectedInitStage.LOADER_CHECK,
                                                message = "保护壳二级加载器未建立且一级类加载失败[LOADER_CHECK]",
                                                cause = fallbackErr,
                                            )
                                        }
                                        throw ProtectedInitException(
                                            stage = ProtectedInitStage.CLASS_LOAD,
                                            message = formatProtectedInitFailure(ProtectedInitStage.CLASS_LOAD, primaryErr),
                                            cause = primaryErr,
                                        )
                                    }
                                }
                            val dexSpider = runCatching {
                                spiderClass.getDeclaredConstructor().newInstance() as? Spider
                            }.getOrElse { err ->
                                val rootErr = (err as? java.lang.reflect.InvocationTargetException)?.targetException ?: err
                                throw ProtectedInitException(
                                    stage = ProtectedInitStage.SPIDER_INIT,
                                    message = if (inspection.requiresForegroundPopup) {
                                        "该第三方运行包内置前台广告弹窗门控，无法在独立后台进程正常解析播放，请切换其他接口"
                                    } else {
                                        formatProtectedInitFailure(ProtectedInitStage.SPIDER_INIT, rootErr)
                                    },
                                    cause = rootErr,
                                )
                            } ?: throw ProtectedInitException(
                                stage = ProtectedInitStage.CLASS_LOAD,
                                message = "Spider ABI 不匹配[CLASS_LOAD]",
                            )
                            trace("source-init-start")
                            dexSpider.siteKey = source.siteKey.ifBlank { source.id }
                            dexSpider.initApi(com.github.catvod.crawler.SpiderApi(applicationContext))
                            runCatching {
                                dexSpider.init(applicationContext, extendTarget)
                            }.onFailure { err ->
                                val rootErr = (err as? java.lang.reflect.InvocationTargetException)?.targetException ?: err
                                android.util.Log.w("FreedeskRuntime", "stage=${ProtectedInitStage.SPIDER_INIT} err=${rootErr.javaClass.simpleName}")
                                throw ProtectedInitException(
                                    stage = ProtectedInitStage.SPIDER_INIT,
                                    message = if (inspection.requiresForegroundPopup) {
                                        "该第三方运行包内置前台广告弹窗门控，无法在独立后台进程正常解析播放，请切换其他接口"
                                    } else {
                                        formatProtectedInitFailure(ProtectedInitStage.SPIDER_INIT, rootErr)
                                    },
                                    cause = rootErr,
                                )
                            }
                            if (deferNativeLoaderCache) {
                                synchronized(nativeLoaders) {
                                    if (!nativeLoaders.containsKey(inspection.sha256)) {
                                        nativeLoaders[inspection.sha256] = loader
                                    }
                                }
                            }
                            trace("source-init-complete")
                            proxyMethod = if (inspection.restrictedDexExecutable) null else {
                                proxyHookCache[inspection.sha256]?.method ?: run {
                                    val found = optionalSourceHook(spiderLoader, "com.github.catvod.spider.Proxy", "proxy", Map::class.java)
                                        ?: optionalSourceHook(loader, "com.github.catvod.spider.Proxy", "proxy", Map::class.java)
                                    proxyHookCache[inspection.sha256] = OptionalMethod(found)
                                    found
                                }
                            }
                            dexSpider
                        }
                    }
                    val created = Instance(key, source.runtimeSha256, createdSpider, proxyMethod)
                    synchronized(instancesLock) { instances[source.id] = created }
                    instanceSnapshot[source.id] = created
                    createdSpider
                }
            }
        }
        val initMs = SystemClock.elapsedRealtime() - initStarted
        val opStarted = SystemClock.elapsedRealtime()
        trace("operation-start")
        val result = resolveOperation(data, source, args, spider)
        val opMs = SystemClock.elapsedRealtime() - opStarted
        trace("operation-complete")
        val opName = data.getString("operation").orEmpty()
        val extraTag = if (opName == "category") " cat=${args.optString("category")} pg=${args.optInt("page", 1)}" else ""
        android.util.Log.i("FreedeskRuntime", "op=$opName$extraTag src=${source.name.take(20)} cold=$initCold initMs=$initMs opMs=$opMs chars=${result.length}")
        val maxBytes = runtimeReplyByteLimitFor(opName)
        require(result.toByteArray(Charsets.UTF_8).size <= maxBytes) { "来源返回超限，请使用分页" }
        // Recheck approval/config after execution; a revoked result cannot reach UI or playback.
        val active = store.source(source.id)
        require(active?.enabled == true && active.runtimeApproved && active.configDigest == source.configDigest && active.runtimeSha256 == source.runtimeSha256) { "执行批准已变化" }
        return result
    }
    private fun rewriteLocalProxyScheme(jsonText: String): String {
        val port = com.github.catvod.Proxy.getPort()
        if (port <= 0 || !jsonText.contains("proxy://")) return jsonText
        return jsonText.replace("proxy://?", "http://127.0.0.1:$port/proxy?")
            .replace("proxy://", "http://127.0.0.1:$port/proxy?")
    }

    private fun resolveOperation(data: Bundle, source: Source, args: JSONObject, spider: Spider): String = when (data.getString("operation")) {
        "home" -> {
            val home = JSONObject(spider.homeContent(source.filterable).ifBlank { "{}" })
            if ((home.optJSONArray("list")?.length() ?: 0) == 0) {
                val videos = spider.homeVideoContent()
                if (videos.isNotBlank()) {
                    val videoObj = JSONObject(videos)
                    home.put("list", videoObj.optJSONArray("list"))
                    for (metaKey in listOf("page", "pagecount", "pageCount", "total", "limit")) {
                        if (!home.has(metaKey) && videoObj.has(metaKey) && !videoObj.isNull(metaKey)) {
                            home.put(metaKey, videoObj.opt(metaKey))
                        }
                    }
                }
            }
            rewriteLocalProxyScheme(home.toString())
        }
        "category" -> rewriteLocalProxyScheme(spider.categoryContent(args.getString("category"), args.optInt("page", 1).toString(), source.filterable,
            args.optJSONObject("filters")?.let { filters -> HashMap(filters.keys().asSequence().associateWith { filters.getString(it) }) } ?: hashMapOf()))
        "detail" -> try {
            rewriteLocalProxyScheme(spider.detailContent(arrayListOf(args.getString("detail"))))
        } catch (failure: UnsupportedOperationException) {
            if (isBaseSpiderUnsupported(failure, "detailContent")) {
                org.json.JSONObject().put("list", org.json.JSONArray()).put("_freedeskDetailUnsupported", true).toString()
            } else throw failure
        }
        "search" -> rewriteLocalProxyScheme(spider.searchContent(args.getString("query"), false, args.optInt("page", 1).toString()))
        "action" -> {
            val payload = args.optString("action")
            val raw = try {
                spider.action(payload)
            } catch (failure: UnsupportedOperationException) {
                if (isBaseSpiderUnsupported(failure, "action")) "" else throw failure
            }
            rewriteLocalProxyScheme(raw)
        }
        "proxyInfo" -> JSONObject()
            .put("localPort", proxy.localPort)
            .put("lanHost", com.github.catvod.Proxy.getLanHost())
            .toString()
        "player" -> {
            val flagLine = args.getString("line")
            val playResult = spiderApiWebTask(spider.playerContent(flagLine, args.getString("url"), ArrayList(source.vipFlags)))
            val base = source.configBase.ifBlank { source.origin }
            val plans = playbackParserPlans(applicationContext, source, playResult, flagLine)
            fun executePlan(plan: ParserPlan?, rawText: String, perParserTimeoutMs: Long): String {
                val text = plan?.text ?: rawText
                val json = JsonPlayback.requested(text)
                val parsed = if (json) kotlinx.coroutines.runBlocking {
                    CatalogRepository(applicationContext).resolveJsonPlaybackTask(
                        source, text, base, plan?.parser?.headers.orEmpty(), timeoutMs = perParserTimeoutMs
                    )
                } else playbackResult(text, base)
                plan?.validate(applicationContext)
                return if (parsed.optInt("parse", 0) == 1 && parsed.optInt("jx", 0) == 0 && parsed.optString("url").startsWith("http")) {
                    // 兼容部分 TVBox 插件（如 AppRJ）在已获取直连 .m3u8/.mp4 流时仍固定附带 parse=1：
                    // 若目标本身已是直接可播媒体流，直接放行直播而非误送 WebView 嗅探。
                    val directMedia = if (!json && plan == null) extractDirectMediaFallback(parsed.toString(), base) else null
                    if (directMedia != null) {
                        proxy.wrap(source, directMedia.toString())
                    } else {
                        // Web play parsing goes through the host-controlled sniffer, only after the
                        // per-source opt-in; unreviewed parse bridges stay rejected.
                        require(source.webParseApproved) { "此来源未启用网页嗅探，请在来源页开启后重试" }
                        val web = WebPlayback.request(parsed.toString(), base, if (json) emptyMap() else plan?.parser?.headers.orEmpty()) ?: error("无效网页任务")
                        val videoCheck = if (spider.manualVideoCheck()) spider::isVideoFormat else null
                        val sniffer = WebViewSniffer(applicationContext)
                        val sniffed = sniffer.sniff(web.url, source.id, timeoutMs = perParserTimeoutMs, headers = web.headers, videoCheck = videoCheck)
                            // 该分支必然是 parse=1 的网页任务，没有"原有直链"可回落——静默回退会让
                            // 调用方收到更难懂的"网页解析任务尚未接入"。如实报嗅探结果。
                            ?: error("网页嗅探超时或未发现媒体 · ${sniffer.report()}")
                        val active = (application as FreedeskApplication).library.source(source.id)
                        require(active?.webParseApproved == true && active.runtimeApproved && active.enabled &&
                            active.configDigest == source.configDigest && active.runtimeSha256 == source.runtimeSha256 &&
                            active.runtimeApprovedAt == source.runtimeApprovedAt) { "网页解析批准已变化" }
                        plan?.validate(applicationContext)
                        proxy.leaseRaw(source, sniffed.url, sniffed.headers, sniffed.mime)
                    }
                } else proxy.wrap(source, parsed.toString())
            }
            if (plans.isEmpty()) {
                executePlan(null, playResult, 22_000L)
            } else {
                val multi = plans.size > 1
                val deadline = SystemClock.elapsedRealtime() + 22_000L
                var lastFailure: Throwable? = null
                var attempted = 0
                var succeeded: String? = null
                for (plan in plans) {
                    plan.validate(applicationContext)
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (multi && attempted > 0 && remaining < 2_000L) break
                    val budget = if (multi) minOf(6_000L, remaining.coerceAtLeast(2_000L)) else 20_000L
                    attempted++
                    try {
                        val out = executePlan(plan, playResult, budget)
                        ParserHealthMemory.recordSuccess(source.origin, flagLine, plan.parser.name)
                        android.util.Log.i("FreedeskParser", "auto-select ok parser=${plan.parser.name} attempt=$attempted/${plans.size}")
                        succeeded = out
                        break
                    } catch (failure: Throwable) {
                        // 若用户在解析途中手动切换了默认解析器，按契约立刻中止旧任务。
                        plan.validate(applicationContext)
                        ParserHealthMemory.recordFailure(source.origin, plan.parser.name)
                        android.util.Log.w("FreedeskParser", "parser fail name=${plan.parser.name} attempt=$attempted/${plans.size} err=${failure.javaClass.simpleName}:${failure.message?.take(80)}")
                        lastFailure = failure
                    }
                }
                succeeded ?: run {
                    // 全部外部解析器失效时，若插件已返回直接可播流则安全直连兜底，避免被坏解析器阻断。
                    val direct = extractDirectMediaFallback(playResult, base)
                    if (direct != null) {
                        android.util.Log.i("FreedeskParser", "all parsers failed; fallback to direct stream")
                        proxy.wrap(source, direct.toString())
                    } else if (multi) {
                        error("已自动轮询 $attempted 个解析器均不可用，请切换线路或来源")
                    } else {
                        throw (lastFailure ?: IllegalStateException("解析器未返回有效播放地址"))
                    }
                }
            }
        }
        else -> error("未支持的来源操作")
    }
    private fun rawStream(params: Map<String, String>): Array<Any> {
        val url = String(java.util.Base64.getUrlDecoder().decode(params["url"].orEmpty()))
        val headers = runCatching { JSONObject(String(java.util.Base64.getUrlDecoder().decode(params["h"].orEmpty()))) }.getOrDefault(JSONObject())
        val opened = MediaStream.open(url, headers, params["range"])
        return arrayOf(opened.code, opened.mime, opened.stream, opened.headers)
    }
    private fun reply(target: Messenger?, id: Int, result: String, error: String) {
        var fd: ParcelFileDescriptor? = null
        try {
            val bundle = Bundle()
            bundle.putString("error", error)
            val bytes = if (error.isBlank() && result.length > MAX_REPLY_BYTES / 3) result.toByteArray(Charsets.UTF_8) else null
            if (bytes != null && bytes.size > MAX_REPLY_BYTES) {
                // 超过 Binder 安全内联阈值（256 KiB）的大响应（如多线路长剧 detail）通过 unlink-on-open 私有文件描述符传递，
                // 彻底避免 TransactionTooLargeException 且绝不在磁盘留下残留文件。
                val dir = java.io.File(cacheDir, "ipc-replies").apply { mkdirs() }
                val tmp = java.io.File.createTempFile("reply-", ".json", dir)
                try {
                    tmp.writeBytes(bytes)
                    fd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                } finally {
                    tmp.delete()
                }
                bundle.putParcelable("resultFd", fd)
            } else {
                bundle.putString("result", result)
            }
            target?.send(Message.obtain(null, CALL, id, 0).apply { data = bundle })
        } catch (_: Throwable) {
            // 对端已断开时静默丢弃。
        } finally {
            runCatching { fd?.close() }
        }
    }
    override fun onBind(intent: Intent?) = messenger.binder
    override fun onDestroy() {
        val cleaned = java.util.concurrent.CountDownLatch(1)
        // A plugin can ignore interruption in destroy(), or block a stream close.
        // This deadline must not depend on the main/source worker loopers.
        kotlin.concurrent.thread(name = "source-shutdown", isDaemon = true) {
            if (!cleaned.await(3, java.util.concurrent.TimeUnit.SECONDS)) Process.killProcess(Process.myPid())
        }
        proxy.close()
        activeTasks.values.forEach { it.cancel(true) }
        activeTasks.clear()
        cancelledIds.clear()
        workExecutor.shutdownNow()
        proxyExecutor.shutdownNow()
        kotlin.concurrent.thread(name = "source-cleanup", isDaemon = true) {
            try {
                val snapshot = synchronized(instancesLock) {
                    val copy = instances.values.toList()
                    instances.clear()
                    instanceSnapshot.clear()
                    copy
                }
                snapshot.forEach { runCatching { it.spider.destroy() } }
            } finally {
                cleaned.countDown()
            }
        }
        deadlines.values.forEach(main::removeCallbacks); deadlines.clear()
        super.onDestroy()
    }
    /** 若运行包带图片伪装头，则将剥离后的纯 ZIP 落至 codeCacheDir 只读文件供 DexClassLoader 打开。 */
    private fun prepareDexLoadableFile(original: java.io.File, bytes: ByteArray, sha256: String): String {
        val payload = RuntimePackage.extractArchivePayload(bytes)
        if (payload === bytes) return original.absolutePath
        val dir = java.io.File(codeCacheDir, "source-dex").apply { mkdirs() }
        val target = java.io.File(dir, "$sha256.jar")
        if (target.isFile && target.length() == payload.size.toLong()) return target.absolutePath
        val tmp = java.io.File.createTempFile("dex-", ".tmp", dir)
        try {
            tmp.outputStream().use { out ->
                check(tmp.setReadOnly()) { "无法设置剥离运行包只读" }
                out.write(payload)
            }
            check(tmp.renameTo(target) || target.isFile) { "剥离运行包缓存失败" }
        } finally { tmp.delete() }
        return target.absolutePath
    }

    /** 静默预热整仓共用的 DEX 保护壳与类加载器（不创建具体 Spider、不触发外网爬虫），消除首次进入 4K 子源时的壳冷启延迟。 */
    private fun warmDexRuntime(source: Source) {
        val reference = RuntimeReference.from(source)
        if (reference.profile != Profile.DEX) return
        if (synchronized(nativeLoaders) { nativeLoaders.containsKey(source.runtimeSha256) } ||
            synchronized(plainDexLoaders) { plainDexLoaders.containsKey(source.runtimeSha256) }
        ) return
        val artifacts = RuntimeArtifacts(this)
        val expectedFile = artifacts.file(source.runtimeSha256, reference.profile)
        val cachedDex = synchronized(parsedDexCache) {
            parsedDexCache[source.runtimeSha256]?.takeIf {
                expectedFile.isFile &&
                    it.fileLength == expectedFile.length() &&
                    it.lastModified == expectedFile.lastModified() &&
                    !expectedFile.canWrite() &&
                    java.io.File(it.dexFilePath).isFile &&
                    (it.nativeDirPath == null || java.io.File(it.nativeDirPath).isDirectory)
            }
        }
        val file = if (cachedDex != null) expectedFile else artifacts.checkedFile(source.runtimeSha256, reference.profile)
        var rawBytesCache: ByteArray? = null
        var freshlyParsedDex: RuntimePackage.ParsedArchive? = null
        fun readRawBytes(): ByteArray = rawBytesCache ?: file.readBytes().also { rawBytesCache = it }
        val inspection = cachedDex?.archive?.toInspection(reference) ?: run {
            val parsed = RuntimePackage.parseArchive(readRawBytes())
            freshlyParsedDex = parsed
            parsed.toInspection(reference)
        }
        if (!inspection.executable || inspection.restrictedDexExecutable) return
        if (inspection.protectedDexExecutable) ProtectedDexProfiles.validate(source, inspection)
        if (inspection.eggpDexExecutable) EggpDexProfile.validate(source, inspection)
        val dexFilePath = cachedDex?.dexFilePath ?: prepareDexLoadableFile(file, readRawBytes(), inspection.sha256)
        val nativeDirectory = if (cachedDex != null) {
            cachedDex.nativeDirPath?.let { java.io.File(it) }
        } else if (inspection.nativeLibraries.isNotEmpty()) {
            NativeRuntimeFiles(this).prepare(
                readRawBytes(), inspection.sha256, reference,
                NativeRuntimeFiles.processAbis().firstOrNull() ?: return,
            )
        } else null
        if (cachedDex == null && freshlyParsedDex != null) {
            val parsed = freshlyParsedDex!!
            synchronized(parsedDexCache) {
                while (parsedDexCache.size >= 12) {
                    val firstKey = parsedDexCache.keys.firstOrNull() ?: break
                    parsedDexCache.remove(firstKey)
                }
                parsedDexCache[inspection.sha256] = CachedDexPackage(
                    fileLength = file.length(),
                    lastModified = file.lastModified(),
                    archive = parsed,
                    dexFilePath = dexFilePath,
                    nativeDirPath = nativeDirectory?.absolutePath,
                )
            }
        }
        val host = object : ClassLoader(classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("com.freedesk.")) throw ClassNotFoundException("Host business classes are not part of the source ABI")
                return super.loadClass(name, resolve)
            }
        }
        val needsProtectedInit = inspection.protectedDexExecutable || inspection.genericProtectedDexExecutable || inspection.remoteProtectedDexExecutable
        val loader = if (nativeDirectory == null && !needsProtectedInit) {
            val shardLock = loaderShardLock("plain:${inspection.sha256}")
            synchronized(shardLock) {
                synchronized(plainDexLoaders) { plainDexLoaders[inspection.sha256] } ?: DexClassLoader(dexFilePath, codeCacheDir.absolutePath, null, host).also { created ->
                    synchronized(plainDexLoaders) { plainDexLoaders[inspection.sha256] = created }
                }
            }
        } else {
            val shardLock = loaderShardLock("native:${inspection.sha256}")
            synchronized(shardLock) {
                synchronized(nativeLoaders) { nativeLoaders[inspection.sha256] } ?: run {
                    val created = DexClassLoader(dexFilePath, codeCacheDir.absolutePath, nativeDirectory?.absolutePath, host)
                    var cacheable = true
                    if (needsProtectedInit) {
                        val init = runCatching { created.loadClass("com.github.catvod.spider.Init") }.getOrNull()
                        if (init != null && init.classLoader === created) {
                            init.getMethod("init", android.content.Context::class.java).invoke(null, applicationContext)
                            val loaded = runCatching { init.getMethod("loader").invoke(null) as? ClassLoader }.getOrNull()
                            if (loaded != null) secondaryLoaders[inspection.sha256] = loaded
                            else if (inspection.protectedDexExecutable || (inspection.genericProtectedDexExecutable && inspection.protectedPayload)) {
                                cacheable = false
                            }
                        }
                    }
                    if (cacheable) {
                        synchronized(nativeLoaders) { nativeLoaders[inspection.sha256] = created }
                    }
                    created
                }
            }
        }
        syncProxyBridge(loader, com.github.catvod.Proxy.getPort(), com.github.catvod.Proxy.getLanHost())
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < TRIM_MEMORY_RUNNING_LOW) return
        verifiedSourceCache.clear()
        if (hasActiveMediaPlayback()) return
        synchronized(instancesLock) {
            val keep = if (level >= TRIM_MEMORY_BACKGROUND) 1 else 2
            while (instances.size > keep) {
                val oldestKey = instances.keys.firstOrNull() ?: break
                val removed = instances.remove(oldestKey)
                instanceSnapshot.remove(oldestKey)
                runCatching { removed?.spider?.destroy() }
            }
        }
    }

    private data class CachedDexPackage(
        val fileLength: Long,
        val lastModified: Long,
        val archive: RuntimePackage.ParsedArchive,
        val dexFilePath: String,
        val nativeDirPath: String?,
    )

    private class OptionalMethod(val method: java.lang.reflect.Method?)

    companion object {
        const val CALL = 1; const val CANCEL = 2; const val PLAYBACK_STATE = 3
        const val MAX_REPLY_BYTES = RUNTIME_INLINE_REPLY_BYTES
        private const val EXTERNAL_PLAYBACK_LEASE_MS = 45_000L
        // JNI libraries belong to one class loader. Keep reviewed loaders in LRU order for the process lifetime,
        // including service recreation; source instances and approvals remain separate.
        private val nativeLoaders = java.util.LinkedHashMap<String, DexClassLoader>(10, 0.75f, true)
        private val plainDexLoaders = java.util.LinkedHashMap<String, DexClassLoader>(16, 0.75f, true)
        private val parsedDexCache = java.util.LinkedHashMap<String, CachedDexPackage>(12, 0.75f, true)
        private val secondaryLoaders = java.util.concurrent.ConcurrentHashMap<String, ClassLoader>()
        private val proxyHookCache = java.util.concurrent.ConcurrentHashMap<String, OptionalMethod>()
        private val syncedProxyStamps = java.util.concurrent.ConcurrentHashMap<Int, String>()
        private val quickJsInitialized = java.util.concurrent.atomic.AtomicBoolean(false)
        private val loaderShardLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

        private fun loaderShardLock(key: String): Any {
            loaderShardLocks[key]?.let { return it }
            val created = Any()
            return loaderShardLocks.putIfAbsent(key, created) ?: created
        }
    }
}

internal fun isBaseSpiderUnsupported(failure: Throwable, methodName: String): Boolean =
    failure is UnsupportedOperationException &&
        failure.stackTrace.any { it.className == "com.github.catvod.crawler.Spider" && it.methodName == methodName }

/** 识别宿主自身编写的安全中文运行时提示，避免在 R8 混淆类名后被误判为第三方异常而吞掉引导文案。 */
internal fun isSafeHostRuntimeMessage(message: String): Boolean {
    val trimmed = message.trim()
    if (trimmed.isEmpty() || trimmed.length > 160 || "://" in trimmed) return false
    val safeTokens = listOf(
        "未启用网页嗅探", "网页嗅探超时或未发现媒体", "网页解析批准已变化", "无效网页任务",
        "当前仓库没有可用解析器", "当前仓库没有指定解析器", "已自动轮询", "解析器未返回有效播放地址",
        "默认解析器已变化", "仓库修订已变化", "来源或批准已变化", "执行批准失效", "执行批准已变化",
        "运行包不属于已批准的可执行档案", "没有返回播放地址", "代理会话已满", "此代理任务需要尚未接入的网页解析",
        "来源返回超限", "正在播放的来源会话已满", "站点缺失", "站点已移除",
        "保护壳初始化失败", "保护壳二级加载器未建立", "保护运行包", "保护初始化类", "Spider ABI", "已保护当前播放流",
        "前台广告弹窗门控",
    )
    return safeTokens.any { it in trimmed }
}

internal const val RUNTIME_INLINE_REPLY_BYTES = 256 * 1024
internal const val RUNTIME_LARGE_REPLY_BYTES = 1024 * 1024
internal const val RUNTIME_DETAIL_REPLY_BYTES = 4 * 1024 * 1024

internal fun runtimeReplyByteLimitFor(operation: String): Int = when (operation) {
    "detail" -> RUNTIME_DETAIL_REPLY_BYTES
    else -> RUNTIME_LARGE_REPLY_BYTES
}

/** 解析字符串或 JSON 对象型 `ext` 顶层字段中的 `./`、`../` 相对路径，提升嵌套相对配置兼容。 */
internal fun resolveExtendRelativeUrls(extend: String, base: String): String {
    val trimmed = extend.trim()
    if (trimmed.isEmpty() || base.isBlank()) return extend
    if (trimmed.startsWith("./") || trimmed.startsWith("../")) {
        return runCatching { CatalogParser.httpUrl(trimmed, base) }.getOrDefault(extend)
    }
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return extend
    val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return extend
    var changed = false
    val keys = json.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val raw = json.opt(key) as? String ?: continue
        val candidate = raw.trim()
        if (candidate.startsWith("./") || candidate.startsWith("../")) {
            val resolved = runCatching { CatalogParser.httpUrl(candidate, base) }.getOrNull()
            if (resolved != null) {
                json.put(key, resolved)
                changed = true
            }
        }
    }
    return if (changed) json.toString() else extend
}

/** Missing optional hooks are allowed; invalid signatures and initialization failures are not hidden. */
internal fun optionalSourceHook(loader: ClassLoader, owner: String, name: String, vararg parameters: Class<*>): java.lang.reflect.Method? {
    val type = try { loader.loadClass(owner) } catch (_: ClassNotFoundException) { return null }
    val method = try { type.getMethod(name, *parameters) } catch (_: NoSuchMethodException) { return null }
    require(java.lang.reflect.Modifier.isStatic(method.modifiers)) { "来源可选入口必须是静态方法" }
    return method
}

internal enum class ProtectedInitStage {
    NATIVE_PREP,
    INIT_INVOKE,
    LOADER_CHECK,
    CLASS_LOAD,
    SPIDER_INIT,
}

internal class ProtectedInitException(
    val stage: ProtectedInitStage,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal fun formatProtectedInitFailure(stage: ProtectedInitStage, err: Throwable): String =
    "保护壳初始化失败[$stage:${err.javaClass.simpleName}]"

