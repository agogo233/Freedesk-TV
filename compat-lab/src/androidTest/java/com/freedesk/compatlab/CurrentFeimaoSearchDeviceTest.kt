package com.freedesk.compatlab

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Prepared opt-in only. This parameter must not be enabled until the human authorizes this new root. */
class CurrentFeimaoSearchDeviceTest {
    @Test fun oneFixedCurrentSiteSearchWithoutMainApprovalOrPlayback() {
        val inst = InstrumentationRegistry.getInstrumentation(); val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("currentFeimaoSearchAuthorized") == "true")
        val key = args.getString("siteKey").orEmpty(); require(key in setOf("csp_Jpys", "csp_Gz360"))
        val keyword = args.getString("keyword") ?: "斯图尔特未能拯救世界"
        require(keyword in setOf("斯图尔特未能拯救世界", "庆余年"))
        val context = inst.targetContext; val file = File(context.filesDir, "current-feimao-$key.json")
        val report = JSONObject().put("status", "running").put("siteKey", key).put("keyword", keyword).put("mainApplicationApprovalGranted", false).put("playbackVerified", false)
        val watchdog = Executors.newSingleThreadScheduledExecutor(); watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 30, TimeUnit.SECONDS)
        try {
            com.github.catvod.crawler.SpiderDebug.resetDiagnostics()
            val site = LabRuntime.sites(2).single { it.key == key }
            require(site.configHash == FixedFeimaoScope.CURRENT_CONFIG_SHA && site.runtime == FixedFeimaoScope.CURRENT_RUNTIME_URL)
            val prepared = LabRuntime.prepare(site); require(prepared.sha256 == FixedFeimaoScope.CURRENT_ROOT_SHA)
            report.put("rootSha256", prepared.sha256).put("configSha256", site.configHash); file.writeText(report.toString(2))
            val result = LabRuntime.search(context, prepared, keyword, packageInit = false, homeFirst = args.getString("homeFirst") == "true") { phase -> report.put("stage", phase); file.writeText(report.toString(2)) }
            assertEquals(prepared.sha256, result.getString("runtimeSha256"))
            report.put("status", "completed").put("callCompleted", true).put("result", result); file.writeText(report.toString(2))
        } catch (failure: Throwable) {
            report.put("status", "failed").put("errorClass", failure.javaClass.simpleName); file.writeText(report.toString(2)); throw failure
        } finally {
            report.put("sourceDiagnostics", com.github.catvod.crawler.SpiderDebug.diagnostics()); file.writeText(report.toString(2))
            watchdog.shutdown() /* Keep the absolute deadline for any package-created background threads. */
        }
    }
}
