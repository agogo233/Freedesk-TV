package com.freedesk.tv.youtube

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.freedesk.tv.readBytesBounded
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Module-private encrypted storage; neither source migration nor diagnostics exports it. */
internal class YouTubeAccountStore(context: Context, name: String = "youtube-device-account") {
    init { require(name.matches(Regex("[a-z0-9-]{1,80}"))) }
    private val prefs = context.getSharedPreferences(name, 0)
    private val appContext = context.applicationContext
    // Android shares this preferences instance across Activities using the same file.
    private val mutationLock = appContext.getSharedPreferences(name, 0)
    private val alias = "freedesk-$name"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun accounts(): List<YouTubeAccountProfile> = runCatching { decodeAccountProfiles(prefs.getString("profiles", null)) }.getOrDefault(emptyList())
    fun activeAccountId(): String = prefs.getString("active_profile", "primary").orEmpty().takeIf { id -> accounts().any { it.id == id } }.orEmpty()
    fun hasAuthorization(id: String): Boolean = accounts().any { it.id == id } && prefs.contains(youtubeAccountTokenKey(id))
    fun selectAccount(id: String) = synchronized(mutationLock) {
        require(id.isEmpty() || accounts().any { it.id == id }) { "账号档案已不存在" }
        check(prefs.edit().putString("active_profile", id).putLong("revision", revision() + 1).commit())
    }
    fun addAccount(label: String): String = synchronized(mutationLock) {
        val profiles = accounts(); require(profiles.size < 8) { "最多保存8个账号档案" }
        val id = java.util.UUID.randomUUID().toString()
        check(prefs.edit().putString("profiles", encodeAccountProfiles(profiles + YouTubeAccountProfile(id, checkedAccountLabel(label)))).commit())
        id
    }
    fun renameAccount(id: String, label: String) = synchronized(mutationLock) {
        val profiles = accounts(); require(profiles.any { it.id == id }) { "账号档案已不存在" }
        check(prefs.edit().putString("profiles", encodeAccountProfiles(profiles.map { if (it.id == id) it.copy(label = checkedAccountLabel(label)) else it })).commit())
    }
    fun removeAccount(id: String) = synchronized(mutationLock) {
        val profiles = accounts(); require(profiles.any { it.id == id }) { "账号档案已不存在" }
        YouTubeSettings.clearProfile(appContext, youtubeAccountStorage(id))
        val editor = prefs.edit().putString("profiles", encodeAccountProfiles(profiles.filterNot { it.id == id })).remove(youtubeAccountTokenKey(id)).putLong("revision", revision() + 1)
        if (activeAccountId() == id) editor.putString("active_profile", "")
        check(editor.commit())
    }
    private fun removeAllTokens(editor: android.content.SharedPreferences.Editor): android.content.SharedPreferences.Editor {
        prefs.all.keys.filter { it == "tokens" || it.startsWith("tokens_") }.forEach { editor.remove(it) }
        return editor
    }
    fun read(name: String): JSONObject? = if (name == "tokens") authorization(activeAccountId()) else readEncrypted(name)
    fun authorization(accountId: String): JSONObject? = synchronized(mutationLock) {
        accountId.takeIf(String::isNotBlank)?.let { readEncrypted(youtubeAccountTokenKey(it)) }
    }
    private fun readEncrypted(name: String): JSONObject? {
        val raw = prefs.getString(name, null) ?: return null
        val bytes = Base64.decode(raw, Base64.NO_WRAP); require(bytes.size > 12) { "账号配置损坏，请重新配置" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12))) }
        return JSONObject(cipher.doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8))
    }
    private fun encode(value: JSONObject): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toString().toByteArray()), Base64.NO_WRAP)
    }
    fun save(name: String, value: JSONObject) = synchronized(mutationLock) {
        val key = if (name == "tokens") youtubeAccountTokenKey(activeAccountId()) else name
        check(prefs.edit().putString(key, encode(value)).commit())
    }
    fun revision(): Long = prefs.getLong("revision", 0)
    fun clearAccountIfCurrent(accountId: String, expected: Long): Boolean = synchronized(mutationLock) {
        if (accountId.isBlank() || activeAccountId() != accountId || revision() != expected) return@synchronized false
        clearAccountLocked(accountId)
        true
    }
    fun clearAccount() = synchronized(mutationLock) { clearAccountLocked(activeAccountId()) }
    fun clearAccountIfRevision(expected: Long, previousAccessToken: String? = null) = synchronized(mutationLock) {
        if (revision() == expected && (previousAccessToken == null || read("tokens")?.optString("access_token") == previousAccessToken)) {
            clearAccountLocked(activeAccountId())
        }
    }
    private fun clearAccountLocked(accountId: String) {
        val key = accountId.takeIf(String::isNotBlank)?.let(::youtubeAccountTokenKey)
        val previous = key?.let { prefs.getString(it, null) }
        val editor = prefs.edit().putLong("revision", revision() + 1)
        if (key != null) editor.remove(key)
        if (editor.commit()) return
        // A failed commit can still have removed the token from the in-memory preferences.
        // Keep the new revision so an in-flight refresh cannot overwrite the restored grant.
        val restored = previous == null || prefs.edit().putString(key, previous).commit()
        throw IOException(if (restored) "本机授权保存失败，请重试退出" else "本机授权恢复未能保存，请重试退出")
    }
    fun clientConfiguration(): JSONObject? = read("client") ?: run {
        val id = com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_ID
        val secret = com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_SECRET
        if (id.isBlank() || secret.isBlank()) null else JSONObject().put("client_id", id).put("client_secret", secret)
    }
    fun saveTokensForClient(fingerprint: String, expectedRevision: Long, tokens: JSONObject, previousAccessToken: String? = null) = synchronized(mutationLock) {
        require(revision() == expectedRevision) { "授权会话已变化，请重新登录" }
        require(clientConfiguration()?.let(::youtubeOAuthClientFingerprint) == fingerprint) { "OAuth 客户端已变化，请重新登录" }
        if (previousAccessToken != null) require(read("tokens")?.optString("access_token") == previousAccessToken) { "授权已更新，请重试当前操作" }
        save("tokens", tokens)
    }
    fun useDistributionClient() = synchronized(mutationLock) {
        require(com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_ID.isNotBlank() && com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_SECRET.isNotBlank()) { "此安装包没有发行客户端配置" }
        check(removeAllTokens(prefs.edit().remove("client")).putLong("revision", revision() + 1).commit())
    }
    suspend fun recordStatus(stage: OAuthStage, reason: String) = withContext(Dispatchers.IO) {
        YouTubeAuthDiagnostics.write(appContext, stage, reason)
    }

    fun configure(id: String, secret: String) = synchronized(mutationLock) {
        require(id.matches(Regex("[A-Za-z0-9_-]{10,200}\\.apps\\.googleusercontent\\.com"))) { "请填写电视设备类型的 OAuth Client ID" }
        require(secret.length in 1..300 && secret.all { it.code in 33..126 }) { "OAuth 配置格式无效" }
        check(removeAllTokens(prefs.edit().putString("client", encode(JSONObject().put("client_id", id).put("client_secret", secret)))).putLong("revision", revision() + 1).commit())
    }
}

/** Only official OAuth endpoints receive credentials. Redirects cannot forward them to another origin. */
internal class YouTubeDeviceAuth(private val store: YouTubeAccountStore,
    private val transport: (suspend (String, Map<String, String>) -> JSONObject)? = null) : Closeable {
    @Volatile private var authAttempt = 0L
    @Volatile private var paused = false
    fun cancelPendingAuthorization() { authAttempt++ }
    fun pauseAuthorization() { paused = true }
    fun resumeAuthorization() { paused = false }
    private fun checkAttempt(code: YouTubeDeviceCode) {
        if (paused || code.authAttempt != authAttempt || code.accountRevision != store.revision()) throw CancellationException("Authorization session stopped")
    }
    private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    suspend fun begin(playbackAccess: Boolean = false): YouTubeDeviceCode {
        val attempt = ++authAttempt
        return withContext(Dispatchers.IO) {
            val revision = store.revision()
            store.recordStatus(OAuthStage.DEVICE_CODE, "REQUEST")
            val config = store.clientConfiguration() ?: throw YouTubeOAuthFailure(OAuthStage.CONFIG, "CONFIG_MISSING")
            val requestedScope = if (playbackAccess) "https://www.googleapis.com/auth/youtube https://www.googleapis.com/auth/youtube.readonly" else "https://www.googleapis.com/auth/youtube.readonly"
            val parsed = parseYouTubeDeviceCode(post("device/code", mapOf("client_id" to config.getString("client_id"),
                "scope" to requestedScope)), android.os.SystemClock.elapsedRealtime(), youtubeOAuthClientFingerprint(config)).copy(accountRevision = revision, authAttempt = attempt, requestedScope = requestedScope)
            checkAttempt(parsed)
            parsed
        }
    }
    suspend fun await(code: YouTubeDeviceCode): Unit = withContext(Dispatchers.IO) {
        checkAttempt(code)
        val config = store.clientConfiguration() ?: throw YouTubeOAuthFailure(OAuthStage.CONFIG, "CONFIG_MISSING")
        if (code.clientFingerprint.isNotBlank() && code.clientFingerprint != youtubeOAuthClientFingerprint(config)) throw YouTubeOAuthFailure(OAuthStage.CONFIG, "CLIENT_CHANGED")
        val deadline = code.issuedAtMs + code.seconds * 1000L
        var interval = code.pollIntervalSeconds
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(minOf((code.nextPollAtMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0), (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)))
            if (android.os.SystemClock.elapsedRealtime() >= deadline) break
            checkAttempt(code)
            val result = post("token", mapOf("client_id" to config.getString("client_id"), "client_secret" to config.getString("client_secret"),
                "device_code" to code.device, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"))
            interval = nextYouTubeOAuthInterval(interval, result)
            code.pollIntervalSeconds = interval
            code.nextPollAtMs = android.os.SystemClock.elapsedRealtime() + interval * 1000L
            when (youtubeOAuthError(result)) {
                "authorization_pending" -> Unit
                "slow_down" -> Unit
                "access_denied" -> throw YouTubeOAuthFailure(OAuthStage.POLL, "access_denied")
                "expired_token" -> throw YouTubeOAuthFailure(OAuthStage.POLL, "expired_token")
                "" -> {
                    coroutineContext.ensureActive(); checkAttempt(code)
                    if (store.clientConfiguration()?.let(::youtubeOAuthClientFingerprint) != youtubeOAuthClientFingerprint(config)) throw YouTubeOAuthFailure(OAuthStage.CONFIG, "CLIENT_CHANGED")
                    if (result.optString("scope").isBlank()) result.put("scope", code.requestedScope)
                    saveTokens(result, client = config, revision = code.accountRevision); store.recordStatus(OAuthStage.POLL, "SUCCESS"); return@withContext
                }
                else -> throw YouTubeOAuthFailure(OAuthStage.POLL, checkedYouTubeOAuthReason(youtubeOAuthError(result)))
            }
        }
        throw YouTubeOAuthFailure(OAuthStage.POLL, "expired_token")
    }
    private fun saveTokens(result: JSONObject, previous: JSONObject? = null, client: JSONObject, revision: Long) {
        require(result.optString("token_type").equals("Bearer", true) && result.optString("access_token").isNotBlank()) { "Google 未返回有效授权令牌" }
        if (result.optString("refresh_token").isBlank() && previous != null) result.put("refresh_token", previous.optString("refresh_token"))
        require(result.optLong("expires_in", 3600) in 1..86400) { "Google 返回的令牌有效期无效，已有授权保持不变" }
        if (result.optString("scope").isBlank() && previous != null) result.put("scope", previous.optString("scope"))
        result.put("token_validated_at", System.currentTimeMillis())
        result.put("client_fingerprint", youtubeOAuthClientFingerprint(client))
        result.put("expires_at", System.currentTimeMillis() + result.optLong("expires_in", 3600).coerceIn(1, 86400) * 1000)
        store.saveTokensForClient(youtubeOAuthClientFingerprint(client), revision, result, previous?.optString("access_token"))
    }
    suspend fun accessToken(): String = withContext(Dispatchers.IO) {
        val revision = store.revision()
        var token = store.read("tokens") ?: throw IOException("请先扫码登录")
        val fingerprint = store.clientConfiguration()?.let(::youtubeOAuthClientFingerprint)
        if (token.optString("client_fingerprint").isNotBlank() && token.optString("client_fingerprint") != fingerprint) {
            store.clearAccountIfRevision(revision); throw YouTubeOAuthFailure(OAuthStage.CONFIG, "CLIENT_CHANGED")
        }
        if (token.optLong("expires_at") <= System.currentTimeMillis() + 60_000) {
            val config = store.clientConfiguration() ?: throw YouTubeOAuthFailure(OAuthStage.CONFIG, "CONFIG_MISSING")
            val refreshed = post("token", mapOf("client_id" to config.getString("client_id"), "client_secret" to config.getString("client_secret"),
                "refresh_token" to token.optString("refresh_token"), "grant_type" to "refresh_token"))
            if (youtubeOAuthError(refreshed).isNotBlank()) {
                if (youtubeOAuthError(refreshed) == "invalid_grant") store.clearAccountIfRevision(revision, token.optString("access_token"))
                throw YouTubeOAuthFailure(OAuthStage.REFRESH, checkedYouTubeOAuthReason(youtubeOAuthError(refreshed)))
            }
            coroutineContext.ensureActive(); saveTokens(refreshed, token, config, revision); token = refreshed
        }
        ensureActive()
        if (store.revision() != revision) throw CancellationException("Authorization session stopped")
        token.getString("access_token")
    }
    private suspend fun post(endpoint: String, values: Map<String, String>): JSONObject {
        val stage = if (endpoint == "device/code") OAuthStage.DEVICE_CODE else if (values["grant_type"] == "refresh_token") OAuthStage.REFRESH else OAuthStage.POLL
        try { return postRaw(endpoint, values).also {
            store.recordStatus(stage,
                youtubeOAuthError(it).takeIf { value -> value.isNotBlank() }?.let(::checkedYouTubeOAuthReason) ?: "RESPONSE")
        } } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            val reason = when (failure) { is YouTubeOAuthFailure -> failure.reason; is IOException -> "NETWORK"; else -> "INVALID_RESPONSE" }
            store.recordStatus(stage, reason)
            throw if (failure is YouTubeOAuthFailure) failure else YouTubeOAuthFailure(stage, reason)
        }
    }
    private suspend fun postRaw(endpoint: String, values: Map<String, String>): JSONObject {
        transport?.let { return it(endpoint, values) }
        return suspendCancellableCoroutine { continuation ->
        val body = FormBody.Builder().apply { values.forEach { (key, value) -> add(key, value) } }.build()
        val call = http.newCall(Request.Builder().url("https://oauth2.googleapis.com/$endpoint").post(body).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(IOException("无法连接 Google 授权服务")) }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use {
                    if (it.code in 300..399) throw IOException("授权服务发生重定向，已停止发送凭据")
                    val json = JSONObject(it.body?.byteStream()?.use { stream -> stream.readBytesBounded(128 * 1024).toString(Charsets.UTF_8) } ?: "{}")
                    if (!it.isSuccessful && youtubeOAuthError(json).isBlank()) throw YouTubeOAuthFailure(OAuthStage.RESPONSE, "INVALID_RESPONSE")
                    json
                } }
                if (continuation.isActive) result.fold(continuation::resume, continuation::resumeWithException)
            }
        })
        }
    }
    override fun close() { cancelPendingAuthorization(); closeYouTubeHttp(http) }
}

