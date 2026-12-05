package com.freedesk.tv

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Private draft survives activity recreation without putting an 8 MiB document in a Bundle. */
internal class MigrationExportDraft(context: Context) {
    private val directory = File(context.filesDir, "migration-export-drafts")
    fun stage(text: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..8 * 1024 * 1024) { "迁移包为空或超过8 MiB" }
        check(directory.isDirectory || directory.mkdirs()) { "无法准备迁移导出" }
        directory.listFiles().orEmpty().filter { file ->
            (valid(file.name.removeSuffix(".json")) || file.name.endsWith(".tmp")) &&
                System.currentTimeMillis() - file.lastModified() > 24L * 60 * 60 * 1000
        }.forEach { it.delete() }
        require(directory.listFiles().orEmpty().sumOf { it.length() } + bytes.size <= 32L * 1024 * 1024) { "待导出资料已满，请取消旧导出后重试" }
        val token = "${java.util.UUID.randomUUID()}-${hash(bytes)}"
        val temporary = File.createTempFile("draft-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            check(temporary.renameTo(file(token))) { "无法保存待导出资料" }
        } finally { temporary.delete() }
        return token
    }
    fun read(token: String): ByteArray {
        val bytes = file(token).inputStream().use { it.readBytesBounded(8 * 1024 * 1024) }
        require(bytes.isNotEmpty() && hash(bytes) == token.takeLast(64)) { "待导出资料已变化，请重新导出" }
        return bytes
    }
    fun clear(token: String?) { token?.takeIf(::valid)?.let { file(it).delete() } }
    private fun file(token: String): File {
        require(valid(token)) { "待导出资料身份无效" }
        return File(directory, "$token.json")
    }
    companion object {
        fun valid(token: String) = token.matches(Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}-[0-9a-f]{64}"))
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
