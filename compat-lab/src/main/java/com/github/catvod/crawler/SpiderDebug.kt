package com.github.catvod.crawler

import org.json.JSONArray
import org.json.JSONObject

/** Lab diagnostics capture types/frames only; never arbitrary source strings or exception messages. */
object SpiderDebug {
    private val errors = mutableListOf<JSONObject>()
    private var stringMessages = 0
    @JvmStatic fun log(message: String?) { synchronized(errors) { stringMessages++ } }
    @JvmStatic fun log(failure: Throwable?) {
        if (failure == null) return
        synchronized(errors) {
            if (errors.size >= 16) return
            errors += JSONObject().put("errorClass", failure.javaClass.name)
                .put("frames", JSONArray(failure.stackTrace.take(12).map { "${it.className}.${it.methodName}:${it.lineNumber}" }))
        }
    }
    internal fun resetDiagnostics() = synchronized(errors) { errors.clear(); stringMessages = 0 }
    internal fun diagnostics(): JSONObject = synchronized(errors) {
        JSONObject().put("throwables", JSONArray(errors.toList())).put("stringMessageCount", stringMessages)
    }
}
