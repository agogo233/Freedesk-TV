package com.freedesk.tv

import org.json.JSONArray
import org.json.JSONObject

/** Bounded session-only, host-generated enums and digests; never source strings or exception messages. */
internal object RuntimeAudit {
    private val events = ArrayDeque<JSONObject>()
    @Synchronized fun record(source: Source, phase: String, code: String, artifact: String = "") {
        require(phase in setOf("inspect", "gate", "call"))
        require(code in setOf("PROFILE_READY", "PROFILE_UNSUPPORTED", "APPROVAL_REQUIRED", "TYPE_UNSUPPORTED", "CALL_FAILED", "CALL_OK"))
        if (events.size == 64) events.removeFirst()
        events.addLast(JSONObject().put("timeMs", System.currentTimeMillis()).put("sourceDigest", stableId(source.id))
            .put("phase", phase).put("code", code).put("artifactSha256", artifact.takeIf { it.matches(Regex("[0-9a-f]{64}")) }.orEmpty()))
    }
    @Synchronized fun snapshot(): JSONArray = JSONArray(events.map { JSONObject(it.toString()) })
}
