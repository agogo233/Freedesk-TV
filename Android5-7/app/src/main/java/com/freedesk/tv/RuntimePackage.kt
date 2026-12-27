package com.freedesk.tv

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.ZipInputStream

enum class Profile { DEX, JS }

data class ProtectedPayloadInfo(val entry: String, val bytes: Int, val sha256: String)

data class RuntimeReference(val url: String, val md5: String, val className: String, val profile: Profile = Profile.DEX,
    val md5IsCacheHint: Boolean = false) {
    companion object {
        fun from(source: Source): RuntimeReference {
            require(source.kind == 3) { "仅动态站点具有运行包" }
            val profile: Profile
            val name: String
            when {
                source.url.startsWith("csp_") -> { profile = Profile.DEX; name = "com.github.catvod.spider." + source.url.removePrefix("csp_") }
                source.url.startsWith("class:") -> { profile = Profile.DEX; name = source.url.removePrefix("class:") }
                source.isJsApi() -> { profile = Profile.JS; name = "" }
                else -> throw IllegalArgumentException("该站点不是已识别的 CatVod DEX／JS 档案")
            }
            if (profile == Profile.DEX) require(name.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+"))) { "站点类名无效" }
            val declaration = if (profile == Profile.JS && source.jsUsesSeparateApi()) source.url else source.spider
            require(declaration.isNotBlank()) { "配置没有声明爬虫运行包" }
            val parts = declaration.split(";md5;")
            require(parts.size <= 2) { "运行包摘要格式无效" }
            val rawDigest = parts.getOrElse(1) { "" }.trim()
            val remoteMd5Hint = rawDigest.startsWith("http://", ignoreCase = true) || rawDigest.startsWith("https://", ignoreCase = true)
            val digest = if (remoteMd5Hint) "" else rawDigest.lowercase()
            require(digest.isEmpty() || digest.matches(Regex("[0-9a-f]{32}"))) { "运行包 MD5 摘要格式无效" }
            return RuntimeReference(CatalogParser.httpUrl(parts[0], source.configBase.ifBlank { source.origin }), digest, name, profile,
                md5IsCacheHint = profile == Profile.DEX)
        }
    }
}

data class RuntimeInspection(val sha256: String, val bytes: Int, val md5Checked: Boolean,
                             val dexCount: Int, val classCount: Int, val siteClassFound: Boolean,
                             val nativeAbis: List<String>, val protectedPayload: Boolean,
                             val codeLoading: Boolean = false, val processExecution: Boolean = false,
                             val profile: Profile = Profile.DEX,
                             val jsForbiddenReferences: List<String> = emptyList(),
                             val hostApiReferences: List<String> = emptyList(),
                             val nativeLibraries: List<NativeLibraryInfo> = emptyList(),
                             val nativeDependencies: List<NativeDependencyInfo> = emptyList(),
                             val protectedPayloads: List<ProtectedPayloadInfo> = emptyList(),
                             val nativeExecutionProfile: String = "",
                             val dexLoading: Boolean = false, val nativeLoading: Boolean = false,
                             val restrictedDexProfile: String = "", val md5HintMismatch: Boolean = false,
                             val protectedDexProfile: String = "", val eggpDexProfile: String = "",
                             val hasInitClass: Boolean = false,
                             val remoteProtectedBootstrap: Boolean = false,
                             val requiresForegroundPopup: Boolean = false) {
    val unpackagedNativeLoading get() = nativeLoading && nativeLibraries.isEmpty()
    val plainExecutable get() = profile == Profile.DEX && siteClassFound && nativeAbis.isEmpty() && !protectedPayload && !codeLoading && !dexLoading && !nativeLoading && !processExecution
    val jsExecutable get() = profile == Profile.JS && jsForbiddenReferences.isEmpty()
    val nativeExecutable get() = profile == Profile.DEX && siteClassFound && nativeLibraries.isNotEmpty() && !protectedPayload && !dexLoading && !processExecution && nativeExecutionProfile.isNotBlank()
    val restrictedDexExecutable get() = profile == Profile.DEX && siteClassFound && nativeLibraries.isEmpty() && nativeAbis.isEmpty() &&
        !protectedPayload && !dexLoading && restrictedDexProfile in setOf(RestrictedDexProfiles.JPYS, RestrictedDexProfiles.JPYS_CURRENT, RestrictedDexProfiles.GZ360_CURRENT, RestrictedDexProfiles.OWNED)
    val protectedDexExecutable get() = profile == Profile.DEX && siteClassFound && protectedPayload && nativeLibraries.isNotEmpty() &&
        ProtectedDexProfiles.matches(this)
    val eggpDexExecutable get() = profile == Profile.DEX && siteClassFound && nativeAbis.isEmpty() && nativeLibraries.isEmpty() &&
        !protectedPayload && !nativeLoading && eggpDexProfile in setOf(EggpDexProfile.ID, EggpDexProfile.PACKAGE) && sha256 == EggpDexProfile.ROOT_SHA
    /** 通用保护壳 DEX 契约：包含保护载荷、原生解密库及有效入口（站点类或 Init 引导类），无需硬编码历史 SHA-256。 */
    val genericProtectedDexExecutable get() = profile == Profile.DEX && !protectedDexExecutable &&
        protectedPayload && nativeLibraries.isNotEmpty() && (siteClassFound || hasInitClass)
    /** 通用远程保护壳引导 DEX 契约：一级轻量壳包含 Init 引导类与二级加载器/引导载荷特征，运行时按本机 ABI 拉取校验后的加密载荷与原生解密库。 */
    val remoteProtectedDexExecutable get() = profile == Profile.DEX && !plainExecutable && !nativeExecutable &&
        !restrictedDexExecutable && !protectedDexExecutable && !eggpDexExecutable &&
        !genericProtectedDexExecutable && siteClassFound && hasInitClass &&
        nativeLoading && nativeLibraries.isEmpty() && remoteProtectedBootstrap
    /** 通用原生/扩展 DEX 契约：含包内自带原生库或二级加载/进程引用，且站点类存在、无缺失原生库。 */
    val genericNativeDexExecutable get() = profile == Profile.DEX && !plainExecutable && !nativeExecutable &&
        !restrictedDexExecutable && !protectedDexExecutable && !eggpDexExecutable && !protectedPayload &&
        siteClassFound && !unpackagedNativeLoading && (nativeLibraries.isNotEmpty() || dexLoading || processExecution)
    val executable get() = plainExecutable || jsExecutable || nativeExecutable || restrictedDexExecutable ||
        protectedDexExecutable || eggpDexExecutable || genericProtectedDexExecutable ||
        remoteProtectedDexExecutable || genericNativeDexExecutable
    val tierLabel: String get() = when {
        !executable -> "不兼容"
        jsExecutable -> "标准 JS"
        plainExecutable -> "标准 DEX"
        protectedDexExecutable || genericProtectedDexExecutable -> "通用保护壳 DEX"
        remoteProtectedDexExecutable -> "远程保护壳 DEX"
        nativeExecutable || genericNativeDexExecutable -> "原生/扩展 DEX"
        restrictedDexExecutable -> "受限审核 DEX"
        eggpDexExecutable -> "整包初始化 DEX"
        else -> "兼容运行包"
    }
    val rejectionReason: String get() = when {
        executable -> ""
        !siteClassFound && profile == Profile.DEX -> "运行包未包含所声明的站点类"
        unpackagedNativeLoading -> "声明原生加载接口，但包内未打包原生库"
        protectedPayload && nativeLibraries.isEmpty() -> "包含保护载荷但缺少对应原生解密库"
        else -> "运行包引用未获审核的宿主能力"
    }
    val summary get() = (if (md5HintMismatch) "配置MD5缓存提示未命中；以实际SHA-256审核，不自动信任。" else "") +
        (if (requiresForegroundPopup) "【兼容提醒】该第三方运行包内置前台广告弹窗门控（WuyiNative），依赖宿主主进程前台窗口弹窗，与本软件独立后台进程隔离不兼容，可能导致无法解密或播放异常。" else "") + when (profile) {
        Profile.JS -> when {
            jsForbiddenReferences.isNotEmpty() -> "JS 档案引用了禁用宿主能力（${jsForbiddenReferences.take(3).joinToString("、")}）；不能批准执行"
            else -> "JS 档案已按 UTF-8 解析；引用宿主 API：${hostApiReferences.sorted().joinToString("、").ifBlank { "无" }}；尚未执行"
        }
        Profile.DEX -> when {
            eggpDexExecutable -> "eggp DEX 已匹配整包初始化档案：绑定真实 Application，由站点执行自身初始化；尚未执行"
            restrictedDexExecutable -> "受限DEX审核档案 $restrictedDexProfile：跳过全局初始化并排除指定辅助类；仍需设备验收，尚未执行"
            protectedDexExecutable -> "保护DEX／JNI 已匹配固定整包档案 $protectedDexProfile；初始化将加载包内保护载荷，尚未执行" +
                if (protectedDexProfile == ProtectedDexProfiles.CURRENT) "；新版实验适配，尚未完成设备播放验收" else ""
            genericProtectedDexExecutable -> formatGenericProtectedSummary()
            remoteProtectedDexExecutable -> "已识别远程保护壳引导 DEX（运行时将在独立 :sources 进程按本机 ABI 加载加密载荷与原生解密库）；授权绑定当前 SHA-256，包更新自动失效"
            nativeExecutable -> "DEX／JNI 已匹配审核白名单 $nativeExecutionProfile；仍需设备执行验证，尚未执行"
            genericNativeDexExecutable -> "已识别通用扩展 DEX（${if (nativeAbis.isNotEmpty()) "原生库 ${nativeAbis.joinToString("/")}" else "含动态加载/扩展调用"}）；核查信任后可按 SHA-256 批准"
            !siteClassFound -> "运行包未包含此站点类；尚未执行"
            unpackagedNativeLoading -> "引用原生加载接口，但包内未提供原生库；二级依赖仍需核查，尚未执行"
            protectedPayload -> "包含保护载荷但缺少可用原生库或 Init 入口，无法加载"
            else -> "DEX 与站点类已识别；尚未执行"
        }
    }

    fun formatGenericProtectedSummary(siteHitCount: Int = -1, siteTotalCount: Int = -1): String {
        val shaPrefix = sha256.take(16)
        val md5Note = when {
            md5HintMismatch -> "MD5与配置不符(以SHA-256为准)"
            md5Checked -> "MD5一致"
            else -> "未声明MD5"
        }
        val guardBytes = protectedPayloads.sumOf { it.bytes }
        val guardText = if (guardBytes > 0) "${guardBytes / 1024} KiB" else "有"
        val abiText = nativeAbis.joinToString("/").ifBlank { "未知ABI" }
        val hitText = if (siteHitCount >= 0 && siteTotalCount > 0) "，站点命中 $siteHitCount/$siteTotalCount" else ""
        return "新根包将走通用保护壳路径（SHA-256:$shaPrefix，$md5Note，ABI:$abiText，保护载荷:$guardText，一级类:$classCount$hitText）；授权绑定当前 SHA-256，包更新自动失效"
    }
}

/** Structural inspection only. No classes, static initializers or native libraries are loaded. */
object RuntimePackage {
    const val MAX_BYTES = 32 * 1024 * 1024
    const val MAX_ENTRY_BYTES = 24 * 1024 * 1024
    private fun hash(bytes: ByteArray, algorithm: String) = MessageDigest.getInstance(algorithm)
        .digest(bytes).joinToString("") { "%02x".format(it) }

    /** 支持标准 DEX/ZIP 以及图片伪装头拼接 ZIP（PNG/JPG/GIF/WEBP + PK\x03\x04 偏移），剥离前置图片头返回有效归档字节。 */
    internal fun extractArchivePayload(bytes: ByteArray): ByteArray {
        if (bytes.size < 4) return bytes
        if (bytes.copyOfRange(0, 4).contentEquals("dex\n".toByteArray())) return bytes
        if (bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) return bytes
        val looksLikeImage =
            (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4e.toByte() && bytes[3] == 0x47.toByte()) ||
            (bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()) ||
            (bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()) ||
            (bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte())
        if (!looksLikeImage) return bytes
        val searchLimit = minOf(bytes.size - 4, 256 * 1024)
        for (offset in 4..searchLimit) {
            if (bytes[offset] == 0x50.toByte() && bytes[offset + 1] == 0x4b.toByte() &&
                bytes[offset + 2] == 0x03.toByte() && bytes[offset + 3] == 0x04.toByte()
            ) {
                return bytes.copyOfRange(offset, bytes.size)
            }
        }
        return bytes
    }

    internal data class ParsedArchive(
        val sha256: String,
        val md5: String,
        val rawBytes: Int,
        val dexCount: Int,
        val classes: Set<String>,
        val abis: List<String>,
        val nativeLibraries: List<NativeLibraryInfo>,
        val nativeDependencies: List<NativeDependencyInfo>,
        val protectedPayload: Boolean,
        val protectedPayloads: List<ProtectedPayloadInfo>,
        val codeLoading: Boolean,
        val dexLoading: Boolean,
        val nativeLoading: Boolean,
        val processExecution: Boolean,
        val remoteProtectedBootstrap: Boolean = false,
        val requiresForegroundPopup: Boolean = false,
    ) {
        val hasInitClass: Boolean get() = "com.github.catvod.spider.Init" in classes
        fun toInspection(reference: RuntimeReference): RuntimeInspection {
            val md5Matches = reference.md5.isNotEmpty() && md5 == reference.md5
            val hintMismatch = reference.md5.isNotEmpty() && !md5Matches && reference.md5IsCacheHint
            require(reference.md5.isEmpty() || md5Matches || reference.md5IsCacheHint) { "运行包 MD5 与配置不一致，拒绝使用" }
            return RuntimeInspection(
                sha256 = sha256,
                bytes = rawBytes,
                md5Checked = md5Matches,
                dexCount = dexCount,
                classCount = classes.size,
                siteClassFound = reference.className in classes,
                nativeAbis = abis,
                protectedPayload = protectedPayload,
                codeLoading = codeLoading,
                processExecution = processExecution,
                nativeLibraries = nativeLibraries,
                nativeDependencies = nativeDependencies,
                protectedPayloads = protectedPayloads,
                nativeExecutionProfile = NativeExecutionProfiles.identify(sha256, reference.className),
                dexLoading = dexLoading,
                nativeLoading = nativeLoading,
                restrictedDexProfile = RestrictedDexProfiles.identify(sha256, reference.className),
                md5HintMismatch = hintMismatch,
                protectedDexProfile = ProtectedDexProfiles.identify(sha256, reference.className),
                eggpDexProfile = EggpDexProfile.identify(sha256, reference.className),
                hasInitClass = hasInitClass,
                remoteProtectedBootstrap = remoteProtectedBootstrap,
                requiresForegroundPopup = requiresForegroundPopup,
            )
        }
    }

    internal fun parseArchive(bytes: ByteArray): ParsedArchive {
        require(bytes.size in 4..MAX_BYTES) { "运行包为空或超过 32 MiB" }
        require(!CatalogParser.isWebPage(bytes.copyOfRange(0, minOf(bytes.size, 4096)).toString(Charsets.UTF_8))) {
            "运行包请求返回网页，尚未取得 Android DEX；请核对地址、请求头与服务响应"
        }
        val sha256 = hash(bytes, "SHA-256")
        val md5 = hash(bytes, "MD5")
        val payload = extractArchivePayload(bytes)
        if (payload.copyOfRange(0, 4).contentEquals("dex\n".toByteArray())) {
            val dex = dexSymbols(payload)
            return ParsedArchive(
                sha256 = sha256, md5 = md5, rawBytes = bytes.size, dexCount = 1,
                classes = dex.classes, abis = emptyList(), nativeLibraries = emptyList(),
                nativeDependencies = emptyList(), protectedPayload = false, protectedPayloads = emptyList(),
                codeLoading = dex.codeLoading, dexLoading = dex.dexLoading,
                nativeLoading = dex.nativeLoading, processExecution = dex.processExecution,
                remoteProtectedBootstrap = dex.dexLoaderTypeRef,
                requiresForegroundPopup = dex.requiresForegroundPopup,
            )
        }
        require(payload[0] == 0x50.toByte() && payload[1] == 0x4b.toByte()) { "响应不是 Android DEX／DEX JAR，可能返回网页或错误内容" }
        val classes = mutableSetOf<String>()
        val abis = mutableSetOf<String>()
        val nativeLibraries = mutableListOf<NativeLibraryInfo>()
        val protectedPayloads = mutableListOf<ProtectedPayloadInfo>()
        val names = mutableSetOf<String>()
        var expanded = 0
        var dexCount = 0
        var protectedPayload = false
        var codeLoading = false
        var processExecution = false
        var dexLoading = false
        var nativeLoading = false
        var dexLoaderTypeRef = false
        var hasBootstrapAsset = false
        var requiresForegroundPopup = false
        ZipInputStream(ByteArrayInputStream(payload)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(names.size < 4096 && names.add(entry.name)) { "运行包条目过多或存在重名条目" }
                require(!entry.name.startsWith('/') && '\\' !in entry.name && entry.name.split('/').none { it == ".." } && ':' !in entry.name) { "运行包条目路径无效" }
                val data = zip.readBytesBounded(minOf(MAX_ENTRY_BYTES, 64 * 1024 * 1024 - expanded))
                expanded += data.size
                when {
                    entry.name.matches(Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")) -> {
                        val dex = dexSymbols(data)
                        classes += dex.classes; codeLoading = codeLoading || dex.codeLoading
                        dexLoading = dexLoading || dex.dexLoading; nativeLoading = nativeLoading || dex.nativeLoading
                        processExecution = processExecution || dex.processExecution
                        dexLoaderTypeRef = dexLoaderTypeRef || dex.dexLoaderTypeRef
                        requiresForegroundPopup = requiresForegroundPopup || dex.requiresForegroundPopup
                        dexCount++
                    }
                    entry.name.endsWith(".so") -> {
                        val layout = NativeElf.inspect(data)
                        abis += layout.abi
                        require(nativeLibraries.size < 128) { "运行包原生库数量超限" }
                        nativeLibraries += NativeLibraryInfo(entry.name, layout.abi, hash(data, "SHA-256"), layout.loadSegments,
                            layout.aligned16kb, layout.soname, layout.needed)
                    }
                    entry.name.endsWith(".guard") -> {
                        require(protectedPayloads.size < 128) { "运行包保护载荷数量超限" }
                        protectedPayload = true
                        protectedPayloads += ProtectedPayloadInfo(entry.name, data.size, hash(data, "SHA-256"))
                    }
                    entry.name.startsWith("assets/") &&
                        entry.name.substringAfterLast('.', "").lowercase() in setOf("bin", "amns", "dat", "enc") &&
                        data.isNotEmpty() -> {
                        hasBootstrapAsset = true
                    }
                }
                zip.closeEntry()
            }
        }
        require(dexCount > 0) { "归档没有 Android classes.dex；普通 JVM JAR 不能直接在 ART 中执行" }
        return ParsedArchive(
            sha256 = sha256, md5 = md5, rawBytes = bytes.size, dexCount = dexCount,
            classes = classes, abis = abis.sorted(), nativeLibraries = nativeLibraries,
            nativeDependencies = nativeDependencyEdges(nativeLibraries),
            protectedPayload = protectedPayload, protectedPayloads = protectedPayloads,
            codeLoading = codeLoading, dexLoading = dexLoading,
            nativeLoading = nativeLoading, processExecution = processExecution,
            remoteProtectedBootstrap = dexLoaderTypeRef || hasBootstrapAsset,
            requiresForegroundPopup = requiresForegroundPopup,
        )
    }

    fun inspect(bytes: ByteArray, reference: RuntimeReference): RuntimeInspection {
        require(bytes.size in 4..MAX_BYTES) { "运行包为空或超过 32 MiB" }
        require(!CatalogParser.isWebPage(bytes.copyOfRange(0, minOf(bytes.size, 4096)).toString(Charsets.UTF_8))) {
            "运行包请求返回网页，尚未取得 Android DEX；请核对地址、请求头与服务响应"
        }
        val md5Matches = reference.md5.isNotEmpty() && hash(bytes, "MD5") == reference.md5
        require(reference.md5.isEmpty() || md5Matches || reference.md5IsCacheHint) { "运行包 MD5 与配置不一致，拒绝使用" }
        return parseArchive(bytes).toInspection(reference)
    }

    /** 单次解析同一运行包字节并批量产出多站点的预检结果，避免同仓数十上百个子源重复解压扫描。 */
    internal fun inspectBatch(bytes: ByteArray, references: List<RuntimeReference>): Map<RuntimeReference, RuntimeInspection> {
        val archive = parseArchive(bytes)
        return references.associateWith { archive.toInspection(it) }
    }

    private data class DexSymbols(
        val classes: Set<String>,
        val dexLoading: Boolean,
        val nativeLoading: Boolean,
        val processExecution: Boolean,
        val dexLoaderTypeRef: Boolean = false,
        val requiresForegroundPopup: Boolean = false,
    ) {
        val codeLoading get() = dexLoading || nativeLoading
    }
    private fun dexSymbols(data: ByteArray): DexSymbols {
        require(data.size >= 112 && data.copyOfRange(0, 4).contentEquals("dex\n".toByteArray()) && data[7] == 0.toByte()) { "DEX 文件头无效" }
        require(data.copyOfRange(4, 7).toString(Charsets.US_ASCII) in setOf("035", "037", "038", "039", "040")) { "DEX 版本尚未支持" }
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun number(offset: Int): Int {
            require(offset >= 0 && offset.toLong() + 4 <= data.size) { "DEX 数据越界" }
            return buffer.getInt(offset).also { require(it >= 0) { "DEX 索引超出预算" } }
        }
        require(number(32) == data.size && number(36) == 112 && number(40) == 0x12345678) { "DEX 大小／版本布局不支持" }
        val checksum = Adler32().apply { update(data, 12, data.size - 12) }.value
        require(buffer.getInt(8).toLong() and 0xffffffffL == checksum &&
            MessageDigest.getInstance("SHA-1").digest(data.copyOfRange(32, data.size)).contentEquals(data.copyOfRange(12, 32))) { "DEX 内部校验失败" }
        fun table(countAt: Int, offsetAt: Int, width: Int): Pair<Int, Int> {
            val count = number(countAt); val offset = number(offsetAt)
            require(count <= 1_000_000 && (count == 0 || offset >= 112) && offset.toLong() + count.toLong() * width <= data.size) { "DEX 表越界或过大" }
            return count to offset
        }
        val (strings, stringOffset) = table(56, 60, 4)
        val (types, typeOffset) = table(64, 68, 4)
        val (count, classOffset) = table(96, 100, 32)
        fun stringValue(string: Int): String {
            require(string < strings) { "DEX 字符串索引无效" }
            var cursor = number(stringOffset + string * 4)
            var prefix = 0
            do { require(cursor < data.size && prefix++ < 5) { "DEX 字符串长度无效" } } while (data[cursor++].toInt() and 128 != 0)
            val start = cursor
            while (cursor < data.size && data[cursor] != 0.toByte()) { require(cursor - start < 1024) { "DEX 类名过长" }; cursor++ }
            require(cursor < data.size) { "DEX 类名没有结束符" }
            return data.copyOfRange(start, cursor).toString(Charsets.UTF_8)
        }
        fun typeValue(type: Int): String {
            require(type < types) { "DEX 类型索引无效" }
            return stringValue(number(typeOffset + type * 4))
        }
        val classes = (0 until count).map { index ->
            val descriptor = typeValue(number(classOffset + index * 32))
            require(descriptor.startsWith('L') && descriptor.endsWith(';')) { "DEX 类描述符无效" }
            descriptor.substring(1, descriptor.lastIndex).replace('/', '.')
        }.toSet()
        val (methods, methodOffset) = table(88, 92, 8)
        var dexLoading = false
        var nativeLoading = false
        var processExecution = false
        var dexLoaderTypeRef = false
        var hasWuyiPopupGate = false
        val loaders = setOf("Ldalvik/system/DexClassLoader;", "Ldalvik/system/PathClassLoader;", "Ldalvik/system/InMemoryDexClassLoader;", "Ldalvik/system/BaseDexClassLoader;")
        val secondaryDexTypes = setOf("Ldalvik/system/DexClassLoader;", "Ldalvik/system/InMemoryDexClassLoader;")
        val wuyiPopupMethods = setOf("popupRequire", "popupViolation", "popupArm", "popupCheck")
        for (index in 0 until types) {
            if (typeValue(index) in secondaryDexTypes) {
                dexLoaderTypeRef = true
                break
            }
        }
        val nativeLoaders = setOf("Ljava/lang/System;", "Ljava/lang/Runtime;")
        for (index in 0 until methods) {
            val at = methodOffset + index * 8
            val owner = typeValue(buffer.getShort(at).toInt() and 0xffff)
            val method = stringValue(number(at + 4))
            dexLoading = dexLoading || owner in loaders && method == "<init>" ||
                owner == "Ldalvik/system/DexFile;" && (method == "loadDex" || method == "loadClass")
            nativeLoading = nativeLoading || owner in nativeLoaders && (method == "load" || method == "loadLibrary")
            processExecution = processExecution || owner == "Ljava/lang/Runtime;" && method == "exec" || owner == "Ljava/lang/ProcessBuilder;" && (method == "<init>" || method == "start")
            if (owner == "Lcom/github/catvod/utils/WuyiNative;" && method in wuyiPopupMethods) {
                hasWuyiPopupGate = true
            }
        }
        return DexSymbols(classes, dexLoading, nativeLoading, processExecution, dexLoaderTypeRef, hasWuyiPopupGate)
    }
}

/**
 * Structural inspection for single-file JS archives. Token scanning is leak defence only;
 * the real boundary is the engine: unreviewed scripts run inside QuickJS with only the
 * whitelisted host bridge injected, and no other global is reachable.
 */
object JsPackage {
    const val MAX_BYTES = 2 * 1024 * 1024
    private val FORBIDDEN = listOf(
        "Packages", "Java.use", "loadClass", "ProcessBuilder", "Runtime.exec", "XMLHttpRequest",
        "child_process"
    )
    private val REQUIRE_CALL = Regex("""\brequire\s*\(\s*['"]([^'"]+)['"]\s*\)""")
    private val ALLOWED_REQUIRE_TOKENS = listOf(
        "crypto-js", "crypto", "cheerio", "cat.js", "cat", "drpy", "urijs", "uri.js", "gbk",
        "lodash", "dayjs", "moment", "underscore", "jinja", "template", "assets://js/lib/"
    )
    private val HOST_API = listOf("req", "getHeaders", "setResult", "pdfa", "pdfh", "pd", "local", "fetch", "require", "localStorage")

    private fun isAllowedRequireModule(spec: String): Boolean {
        val lower = spec.trim().lowercase()
        return ALLOWED_REQUIRE_TOKENS.any { token ->
            lower == token || lower.endsWith("/$token") || lower.startsWith("assets://js/lib/") || lower.contains("crypto-js") || lower.contains("cheerio")
        }
    }

    fun inspect(bytes: ByteArray, reference: RuntimeReference): RuntimeInspection {
        require(bytes.size in 8..MAX_BYTES) { "JS 运行文件为空或超过 2 MiB" }
        val digest = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        require(reference.md5.isEmpty() || digest == reference.md5) { "JS 运行文件 MD5 与配置不一致，拒绝使用" }
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try { decoder.decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF") }
        catch (_: CharacterCodingException) { throw IllegalArgumentException("JS 文件不是有效的 UTF-8 编码") }
        val forbidden = FORBIDDEN.filter { text.contains(it) }.toMutableList()
        REQUIRE_CALL.findAll(text).forEach { match ->
            val mod = match.groupValues[1]
            if (!isAllowedRequireModule(mod)) {
                val tag = "require($mod)"
                if (tag !in forbidden) forbidden += tag
            }
        }
        val host = HOST_API.filter { name -> Regex("\\b$name\\s*\\(").containsMatchIn(text) }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return RuntimeInspection(sha256, bytes.size, reference.md5.isNotEmpty(), dexCount = 0, classCount = 0,
            siteClassFound = false, nativeAbis = emptyList(), protectedPayload = false,
            profile = Profile.JS, jsForbiddenReferences = forbidden, hostApiReferences = host)
    }
}


