package com.freedesk.tv

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Prepares bytes only. Does not approve a package, load a class/library, or inspect opaque secondary code. */
internal class NativeRuntimeFiles(context: Context) {
    private val cache = context.codeCacheDir.canonicalFile
    private val root = File(cache, "source-native")
    private val pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE).also {
        require(it >= 4096 && it <= 65536 && it and (it - 1) == 0L) { "无法确定设备内存页大小" }
    }

    fun prepare(bytes: ByteArray, expectedSha256: String, reference: RuntimeReference, abi: String): File {
        require(expectedSha256.matches(Regex("[0-9a-f]{64}")) && hash(bytes) == expectedSha256) { "原生运行包摘要已变化" }
        require(abi in processAbis()) { "原生库与当前应用进程 ABI 不匹配" }
        val inspection = RuntimePackage.inspect(bytes, reference)
        val libraries = inspection.nativeLibraries.filter { it.abi == abi }
        require(libraries.isNotEmpty()) { "运行包没有当前进程的原生库" }
        val names = libraries.associateWith { library ->
            library.soname.ifBlank { library.entry.substringAfterLast('/') }.also {
                require(it.matches(Regex("[A-Za-z0-9_.-]+\\.so")) && !it.startsWith(".") && ".." !in it) { "原生库加载名称无效" }
            }
        }
        require(names.values.toSet().size == libraries.size) { "原生库加载名称重复" }
        require(libraries.all { library -> library.needed.all { it in names.values || it in SYSTEM_LIBRARIES } }) {
            "原生库包含未解析的依赖，不能准备加载"
        }
        directory(root)
        val packageRoot = File(root, expectedSha256).also(::directory)
        val target = File(packageRoot, abi)
        if (target.exists()) { verify(target, names); return target }
        val temporary = File(packageRoot, "stage-${java.util.UUID.randomUUID()}").also(::directory)
        try {
            val archiveBytes = RuntimePackage.extractArchivePayload(bytes)
            ZipInputStream(ByteArrayInputStream(archiveBytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val library = libraries.find { it.entry == entry.name }
                    if (library != null) {
                        val content = zip.readBytesBounded(16 * 1024 * 1024)
                        require(hash(content) == library.sha256) { "原生库摘要已变化" }
                        require(NativeElf.inspect(content).supportsPageSize(pageSize)) { "原生库不支持设备当前 ${pageSize / 1024} KiB 内存页" }
                        val output = File(temporary, names.getValue(library))
                        FileOutputStream(output).use { stream ->
                            check(output.setReadOnly()) { "原生库无法设置只读" }
                            stream.write(content); stream.fd.sync()
                        }
                    }
                    zip.closeEntry()
                }
            }
            verify(temporary, names)
            check(temporary.renameTo(target) || target.isDirectory) { "原生库准备失败" }
            verify(target, names)
            return target
        } finally {
            // Only files created in this invocation's private staging directory are removed.
            names.values.forEach { File(temporary, it).delete() }
            temporary.delete()
        }
    }

    private fun directory(file: File) {
        require(file.canonicalFile == file.absoluteFile) { "原生缓存路径被重定向" }
        check(file.isDirectory || file.mkdir()) { "无法创建原生缓存目录" }
    }

    private fun verify(directory: File, names: Map<NativeLibraryInfo, String>) {
        require(directory.isDirectory && directory.canonicalFile == directory.absoluteFile) { "原生缓存路径已变化" }
        require(directory.list()?.toSet() == names.values.toSet()) { "原生缓存条目已变化" }
        names.forEach { (library, name) ->
            val file = File(directory, name)
            require(file.isFile && file.canonicalFile == file.absoluteFile && !file.canWrite()) { "原生缓存文件或只读状态已变化" }
            val bytes = file.inputStream().use { it.readBytesBounded(16 * 1024 * 1024) }
            require(hash(bytes) == library.sha256) { "原生缓存摘要已变化" }
            val elf = NativeElf.inspect(bytes)
            require(elf.abi == library.abi && elf.supportsPageSize(pageSize) && elf.soname == library.soname && elf.needed == library.needed) {
                "原生缓存 ELF 档案已变化"
            }
        }
    }

    companion object {
        // Android 公开 NDK 系统库白名单，覆盖常见标准 C/日志/图形/音频/媒体 NDK 依赖。
        private val SYSTEM_LIBRARIES = setOf(
            "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so",
            "libstdc++.so", "libjnigraphics.so", "libOpenSLES.so", "libEGL.so", "libGLESv2.so", "libmediandk.so",
        )
        fun processAbis(): List<String> = Build.SUPPORTED_ABIS.filter {
            it in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") && (it in setOf("arm64-v8a", "x86_64")) == Process.is64Bit()
        }
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
