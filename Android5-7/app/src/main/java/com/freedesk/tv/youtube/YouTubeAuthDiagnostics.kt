package com.freedesk.tv.youtube

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject

/** Cross-process last status; never stores codes, client IDs, server messages or tokens. */
internal object YouTubeAuthDiagnostics {
    private val extraReasons = setOf("REQUEST", "RESPONSE", "SUCCESS", "CANCELLED")
    @Synchronized fun write(context: Context, stage: OAuthStage, reason: String) {
        val safe = if (reason in extraReasons) reason else checkedYouTubeOAuthReason(reason)
        runCatching {
            val file = AtomicFile(java.io.File(context.filesDir, "youtube-auth-status.json"))
            val stream = file.startWrite()
            try {
                stream.write(JSONObject().put("phase", stage.name).put("code", safe).put("timeMs", System.currentTimeMillis()).toString().toByteArray())
                file.finishWrite(stream)
            } catch (failure: Exception) { file.failWrite(stream) }
        }
    }
    fun read(context: Context): JSONObject? = runCatching {
        val file = java.io.File(context.filesDir, "youtube-auth-status.json")
        if (!file.isFile || file.length() > 2048) return@runCatching null
        val raw = JSONObject(AtomicFile(file).readFully().toString(Charsets.UTF_8))
        val phase = OAuthStage.valueOf(raw.getString("phase"))
        val reason = raw.getString("code")
        JSONObject().put("phase", phase.name).put("code", if (reason in extraReasons) reason else checkedYouTubeOAuthReason(reason))
            .put("timeMs", raw.optLong("timeMs"))
    }.getOrNull()
}
