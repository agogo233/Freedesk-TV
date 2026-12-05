package com.freedesk.tv

import android.content.Context
import java.io.File
import java.security.MessageDigest

class RuntimeArtifacts(context: Context) {
    private val directory = File(context.filesDir, "source-runtime").apply { mkdirs() }
    fun file(sha256: String, profile: Profile = Profile.DEX): File {
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "运行包摘要无效" }
        return File(directory, "$sha256.${if (profile == Profile.JS) "js" else "jar"}")
    }
    fun stage(source: Source, bytes: ByteArray): RuntimeInspection {
        val reference = RuntimeReference.from(source)
        val inspection = when (reference.profile) {
            Profile.JS -> JsPackage.inspect(bytes, reference)
            Profile.DEX -> RuntimePackage.inspect(bytes, reference)
        }
        require(inspection.executable) { "运行包不属于可执行档案；请核对原生依赖、额外加载或禁用宿主能力" }
        if (inspection.restrictedDexExecutable) RestrictedDexProfiles.validate(source, inspection)
        if (inspection.protectedDexExecutable) ProtectedDexProfiles.validate(source, inspection)
        if (inspection.eggpDexExecutable) EggpDexProfile.validate(source, inspection)
        val target = file(inspection.sha256, reference.profile)
        if (!target.exists()) {
            val temporary = File.createTempFile("runtime-", ".tmp", directory)
            try {
                temporary.outputStream().use { output ->
                    check(temporary.setReadOnly()) { "无法设置运行包只读" }
                    output.write(bytes)
                }
                check(temporary.renameTo(target) || target.exists()) { "运行包保存失败" }
            } finally { temporary.delete() }
        }
        checkedFile(inspection.sha256, reference.profile)
        return inspection
    }
    /** 批量预检专用：同一运行包字节仅落盘一次，避免同仓数十上百个站点重复写盘校验。 */
    fun stageVerifiedBytes(sha256: String, profile: Profile, bytes: ByteArray): File {
        val target = file(sha256, profile)
        if (!target.exists()) {
            val temporary = File.createTempFile("runtime-", ".tmp", directory)
            try {
                temporary.outputStream().use { output ->
                    check(temporary.setReadOnly()) { "无法设置运行包只读" }
                    output.write(bytes)
                }
                check(temporary.renameTo(target) || target.exists()) { "运行包保存失败" }
            } finally { temporary.delete() }
        }
        return checkedFile(sha256, profile)
    }
    fun checkedFile(sha256: String, profile: Profile = Profile.DEX): File {
        val target = file(sha256, profile)
        val limit = if (profile == Profile.JS) JsPackage.MAX_BYTES else RuntimePackage.MAX_BYTES
        require(target.isFile && target.length() in 4..limit) { "获批运行包缺失，请重新预检" }
        val actual = target.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(8192)
            while (true) { val n = input.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        require(actual == sha256 && target.setReadOnly()) { "运行包摘要或只读状态变化，拒绝执行" }
        return target
    }
}
