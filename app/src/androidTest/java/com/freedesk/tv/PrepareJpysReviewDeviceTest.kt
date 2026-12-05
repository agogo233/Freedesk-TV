package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Explicitly opt-in preparation only: no approveRuntime(), runtime call, detail or playback. */
class PrepareJpysReviewDeviceTest {
    @Test fun actualMainActivityPreparesFixedJpysReviewWithoutGrantingExecution() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("prepareJpysReview") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val source = app.library.sources().single { it.origin == "http://xn--z7x900a.net/tv" && it.siteKey == "csp_Jpys" }
        assertFalse(source.runtimeApproved)
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun reviewUiReady(): Boolean {
            if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
            var approvalVisible = false; var closeFocused = false
            fun text(node: android.view.accessibility.AccessibilityNodeInfo): String = node.text?.toString() ?: buildString {
                repeat(node.childCount) { node.getChild(it)?.let { append(text(it)) } }
            }
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo?) {
                if (node == null) return
                if (android.os.Build.VERSION.SDK_INT < 34 && !node.refresh()) return
                if (node.text?.toString() == "我已核查并信任，允许此摘要执行") approvalVisible = true
                if (node.isFocused && text(node) == "关闭") closeFocused = true
                repeat(node.childCount) { visit(node.getChild(it)) }
            }
            visit(instrumentation.uiAutomation.rootInActiveWindow)
            return approvalVisible && closeFocused
        }
        try {
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
            withTimeout(5000) { while (model.state.value.sources.none { it.id == source.id }) delay(50) }
            instrumentation.setInTouchMode(false)
            withContext(Dispatchers.Main) { model.page("来源"); model.inspectRuntime(source) }
            withTimeout(30_000) { while (model.state.value.busy) delay(50) }
            val inspection = model.state.value.runtimePreview?.second ?: error(model.state.value.message)
            assertEquals(RestrictedDexProfiles.JPYS, inspection.restrictedDexProfile)
            RestrictedDexProfiles.validate(source, inspection)
            RuntimeArtifacts(context).checkedFile(inspection.sha256)
            assertFalse(app.library.source(source.id)!!.runtimeApproved)
            withTimeout(5000) { while (!reviewUiReady()) delay(50) }
            delay(400) // Let the window transition settle before capturing review evidence.
            instrumentation.waitForIdleSync()
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "jpys-main-review.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            File(context.filesDir, "jpys-main-review.json").writeText(JSONObject().put("status", "prepared")
                .put("sourceId", source.id).put("configDigest", source.configDigest).put("runtimeSha256", inspection.sha256)
                .put("profile", inspection.restrictedDexProfile).put("mainExecutionApproved", false)
                .put("thirdPartyCodeExecuted", false).put("readonlyArtifactStaged", true)
                .put("approvalActionVisible", true).put("closeInitiallyFocused", true).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
