package com.freedesk.tv.youtube

import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.security.MessageDigest

internal enum class OAuthStage { CONFIG, DEVICE_CODE, POLL, REFRESH, RESPONSE }
internal class YouTubeOAuthFailure(val stage: OAuthStage, val reason: String) : IOException(
    "YouTube 授权 · ${stage.name} · " + when (reason) {
        "CONFIG_MISSING" -> "本安装包未配置发行客户端，请在模块设置配置或安装已配置的发行版"
        "CLIENT_CHANGED" -> "客户端配置已变化，请重新生成二维码"
        "invalid_client", "unauthorized_client" -> "客户端无效或类型错误，请检查电视设备 OAuth 配置"
        "invalid_scope" -> "授权范围不受支持，请核对 Google 项目配置"
        "access_denied" -> "授权被拒绝；若手机提示测试用户限制，请检查项目发布状态"
        "expired_token" -> "授权码已过期，请重新生成"
        "rate_limit_exceeded" -> "授权请求达到速率限制，请稍后重试"
        "invalid_grant" -> "授权已失效，请重新扫码登录"
        "NETWORK" -> "无法连接 Google 授权服务，请检查网络后重试"
        else -> "授权服务响应无效，请重试并查看脱敏诊断"
    })

internal fun youtubeOAuthError(json: JSONObject): String {
    val raw = json.opt("error")
    val value = if (raw is JSONObject) raw.optString("status") else if (raw is String) raw else ""
    return value.ifBlank { json.optString("error_code") }
}

internal fun checkedYouTubeOAuthReason(raw: String): String = raw.takeIf {
    it in setOf("CONFIG_MISSING", "CLIENT_CHANGED", "invalid_client", "unauthorized_client", "invalid_scope", "access_denied",
        "expired_token", "rate_limit_exceeded", "invalid_grant", "NETWORK", "authorization_pending", "slow_down")
} ?: "INVALID_RESPONSE"

internal fun requireYouTubeOAuthSuccess(json: JSONObject, stage: OAuthStage) {
    val error = youtubeOAuthError(json)
    if (error.isNotBlank()) throw YouTubeOAuthFailure(stage, checkedYouTubeOAuthReason(error))
}

internal data class YouTubeDeviceCode(val device: String, val user: String, val url: String, val seconds: Int, val interval: Int,
    val issuedAtMs: Long = 0, val clientFingerprint: String = "", val accountRevision: Long = 0, val authAttempt: Long = 0, val requestedScope: String = "") {
    var pollIntervalSeconds: Int = interval
    var nextPollAtMs: Long = issuedAtMs + interval * 1000L
    fun remainingSeconds(nowMs: Long): Int = ((issuedAtMs + seconds * 1000L - nowMs).coerceAtLeast(0) + 999L).div(1000).toInt()
}

internal fun parseYouTubeDeviceCode(json: JSONObject, nowMs: Long = 0, clientFingerprint: String = ""): YouTubeDeviceCode {
    requireYouTubeOAuthSuccess(json, OAuthStage.DEVICE_CODE)
    try {
        val url = json.optString("verification_url").ifBlank { json.optString("verification_uri") }
        val uri = URI(url)
        require(uri.scheme == "https" && uri.port in listOf(-1, 443) && uri.userInfo == null && uri.fragment == null &&
            uri.host in setOf("www.google.com", "google.com", "accounts.google.com", "www.youtube.com", "youtube.com", "yt.be"))
        val user = json.getString("user_code"); val device = json.getString("device_code")
        require(user.length in 1..100 && user.all { it.code in 32..126 } && device.length in 1..4096)
        val seconds = json.getInt("expires_in"); val interval = json.optInt("interval", 5)
        require(seconds in 1..86400 && interval in 1..3600)
        return YouTubeDeviceCode(device, user, url, seconds, interval, nowMs, clientFingerprint)
    } catch (_: Exception) { throw YouTubeOAuthFailure(OAuthStage.DEVICE_CODE, "INVALID_RESPONSE") }
}

internal fun youtubeOAuthClientFingerprint(client: JSONObject): String = MessageDigest.getInstance("SHA-256")
    .digest((client.optString("client_id") + "\u0000" + client.optString("client_secret")).toByteArray())
    .joinToString("") { "%02x".format(it) }

internal fun nextYouTubeOAuthInterval(current: Int, response: JSONObject): Int =
    if (youtubeOAuthError(response) == "slow_down") (current.toLong() + 5).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else current

