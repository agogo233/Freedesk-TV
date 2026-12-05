package com.freedesk.tv

import org.json.JSONObject
import java.net.URI

data class UpdateAsset(val abi: String, val url: String, val sha256: String, val bytes: Long)
data class UpdateRelease(val channel: String, val packageName: String, val versionCode: Long, val versionName: String,
    val minSdk: Int, val sourceCommit: String, val signers: List<String>, val notes: String, val assets: List<UpdateAsset>)
data class UpdateOffer(val release: UpdateRelease, val asset: UpdateAsset)
internal data class UpdateInstallation(val packageName: String, val versionCode: Long, val api: Int,
    val processAbis: List<String>, val signers: List<String>)

internal fun updateHttpsUrl(value: String): String {
    val uri = URI(value.trim())
    require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535)) { "更新地址必须为无账号信息的 HTTPS 地址" }
    return uri.toASCIIString()
}
private fun updateInteger(json: JSONObject, key: String): Long {
    val value = json.get(key); require(value is Int || value is Long) { "更新清单数值类型无效" }
    return (value as Number).toLong()
}
internal fun parseUpdateManifest(raw: String): List<UpdateRelease> {
    require(raw.toByteArray().size <= 256 * 1024) { "更新清单过大" }
    val root = JSONObject(raw); require(updateInteger(root, "schema") == 1L) { "不支持此更新清单版本" }
    val rows = root.getJSONArray("releases"); require(rows.length() <= 100) { "更新版本数超过限制" }
    val releases = (0 until rows.length()).map { index ->
        val item = rows.getJSONObject(index)
        val channel = item.getString("channel"); require(channel in setOf("stable", "test"))
        val pkg = item.getString("packageName"); require(pkg.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")))
        val code = updateInteger(item, "versionCode"); require(code in 1..Int.MAX_VALUE.toLong())
        val version = item.getString("versionName"); require(version.isNotBlank() && version.length <= 100)
        val minSdk = updateInteger(item, "minSdk").also { require(it in 21..1000) }.toInt()
        val commit = item.getString("sourceCommit"); require(commit.matches(Regex("[0-9a-f]{40}")))
        val signatures = item.getJSONArray("signers"); require(signatures.length() in 1..4)
        val signers = (0 until signatures.length()).map { signatures.getString(it).also { hash -> require(hash.matches(Regex("[0-9a-f]{64}"))) } }.sorted()
        require(signers.distinct().size == signers.size)
        val files = item.getJSONArray("assets"); require(files.length() in 1..8)
        val assets = (0 until files.length()).map { assetIndex ->
            val asset = files.getJSONObject(assetIndex)
            val abi = asset.getString("abi"); require(abi in setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64", "universal"))
            val sha = asset.getString("sha256"); require(sha.matches(Regex("[0-9a-f]{64}")))
            val bytes = updateInteger(asset, "bytes"); require(bytes in 1..200L * 1024 * 1024)
            UpdateAsset(abi, updateHttpsUrl(asset.getString("url")), sha, bytes)
        }
        require(assets.map { it.abi }.distinct().size == assets.size) { "更新清单中架构重复" }
        UpdateRelease(channel, pkg, code, version, minSdk, commit, signers, item.optString("notes").take(4000), assets)
    }
    require(releases.distinctBy { Triple(it.channel, it.packageName, it.versionCode) }.size == releases.size) { "更新清单中版本身份重复" }
    return releases
}
internal fun selectUpdate(releases: List<UpdateRelease>, channel: String, current: UpdateInstallation): UpdateOffer? {
    require(channel in setOf("stable", "test"))
    return releases.asSequence().filter { it.channel == channel && it.packageName == current.packageName &&
        it.versionCode > current.versionCode && it.minSdk <= current.api && it.signers == current.signers.sorted() }
        .sortedByDescending { it.versionCode }.mapNotNull { release ->
            val asset = current.processAbis.firstNotNullOfOrNull { abi -> release.assets.firstOrNull { it.abi == abi } }
                ?: release.assets.firstOrNull { it.abi == "universal" }
            asset?.let { UpdateOffer(release, it) }
        }.firstOrNull()
}
