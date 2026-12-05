package com.freedesk.tv

import android.content.Intent
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class RuntimeReviewDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as FreedeskApplication
    private suspend fun waitFor(predicate: () -> Boolean) = withTimeout(10_000) { while (!predicate()) delay(60) }

    private inner class Fixture : AutoCloseable {
        val original = instrumentation.context.assets.open("owned-runtime.jar").use { it.readBytes() }
        val body = AtomicReference(original)
        val gate = AtomicReference<CountDownLatch?>(null)
        val requests = AtomicInteger()
        private val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val raw = Source("owned-review-${java.util.UUID.randomUUID()}", "自有更新批准验证", "csp_FreedeskFixture", 3,
            spider = "http://127.0.0.1:${socket.localPort}/owned.jar", siteConfig = "{\"ext\":{\"stream\":\"https://example.org/owned.wav\"}}")
        val artifacts = RuntimeArtifacts(context)
        val inspection = artifacts.stage(raw, original)
        val approved = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
            runtimeApprovedAt = System.currentTimeMillis(), webParseApproved = true)
        val staged = mutableSetOf(inspection.sha256)
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!socket.isClosed) try { socket.accept().use { client ->
                client.soTimeout = 5000
                val reader = client.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) { }
                requests.incrementAndGet(); gate.get()?.await(8, TimeUnit.SECONDS)
                val bytes = body.get()
                client.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush()
                }
            } } catch (_: Exception) { }
        }
        init { app.library.saveSources(listOf(approved)) }
        override fun close() {
            gate.get()?.countDown(); socket.close(); worker.join(1000)
            app.sourceRuntime.reset(); app.library.deleteSource(raw.id)
            staged.filter { sha -> app.library.sources().none { it.runtimeSha256 == sha } }.forEach { artifacts.file(it).delete() }
        }
    }

    @Test fun actualPreviewKeepsSameApprovalInvalidatesChangedAndBlockedRootsAndClearsFailedPreview() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
            try {
                withContext(Dispatchers.Main) { model.inspectRuntime(fixture.approved) }
                waitFor { model.state.value.runtimePreview?.second?.sha256 == fixture.inspection.sha256 && !model.state.value.busy }
                assertEquals(fixture.approved.runtimeApprovedAt, app.library.source(fixture.raw.id)!!.runtimeApprovedAt)
                assertTrue(app.library.source(fixture.raw.id)!!.webParseApproved)
                fixture.body.set("<!DOCTYPE html><html>owned error</html>".toByteArray())
                withContext(Dispatchers.Main) { model.inspectRuntime(fixture.approved) }
                waitFor { !model.state.value.busy && model.state.value.message.contains("网页") }
                assertNull(model.state.value.runtimePreview)
                assertTrue(app.library.source(fixture.raw.id)!!.runtimeApproved)
                val changed = withMarker(fixture.original)
                val newInspection = RuntimePackage.inspect(changed, RuntimeReference.from(fixture.raw))
                fixture.staged += newInspection.sha256; fixture.body.set(changed)
                withContext(Dispatchers.Main) { model.inspectRuntime(fixture.approved) }
                waitFor { model.state.value.runtimePreview?.second?.sha256 == newInspection.sha256 && !model.state.value.busy }
                assertFalse(app.library.source(fixture.raw.id)!!.runtimeApproved)
                assertFalse(app.library.source(fixture.raw.id)!!.webParseApproved)
                assertFalse(model.state.value.sources.single { it.id == fixture.raw.id }.runtimeApproved)
                val oldFailure = runCatching { withTimeout(7000) { app.sourceRuntime.call(fixture.approved, "home") } }.exceptionOrNull()
                assertTrue("Old approved request must fail without timing out", oldFailure is IllegalStateException)
                withContext(Dispatchers.Main) { model.approveRuntime() }
                waitFor { app.library.source(fixture.raw.id)?.runtimeApproved == true && !model.state.value.busy }
                val newlyApproved = app.library.source(fixture.raw.id)!!
                assertEquals(newInspection.sha256, newlyApproved.runtimeSha256)
                assertNull(app.library.updateSourceHealth(fixture.approved, "owned stale runtime health"))
                assertEquals(newlyApproved, app.library.source(fixture.raw.id))
                fixture.body.set(instrumentation.context.assets.open("unreviewed-runtime.jar").use { it.readBytes() })
                withContext(Dispatchers.Main) { model.inspectRuntime(newlyApproved) }
                waitFor { model.state.value.runtimePreview != null && !model.state.value.busy }
                assertFalse(model.state.value.runtimePreview!!.second.plainExecutable)
                assertFalse(app.library.source(fixture.raw.id)!!.runtimeApproved)
                proof("runtime-review-refresh.json", JSONObject().put("sameRootKeptApproval", true).put("failedDownloadKeptCachedApprovalButClearedPreview", true)
                    .put("changedRootRevokedApprovalAndWebParse", true).put("oldRequestRejected", true)
                    .put("ownedNewRootRequiredExplicitApproval", true).put("blockedNewRootAlsoRevokedOldApproval", true)
                    .put("staleRuntimeHealthDiscarded", true))
            } finally { withContext(Dispatchers.Main) { model.cancel(); activity.finish() } }
        }
    }

    @Test fun configChangeDuringDownloadAndNewerApprovalCannotBeOverwrittenByStaleReview() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
            try {
                val gate = CountDownLatch(1); fixture.gate.set(gate)
                withContext(Dispatchers.Main) { model.inspectRuntime(fixture.approved) }
                waitFor { fixture.requests.get() > 0 }
                val changedConfig = fixture.approved.copy(siteConfig = "{\"ext\":{\"stream\":\"https://example.org/new-owned.wav\"}}", health = "owned newer health")
                val current = changedConfig.copy(runtimeConfigDigest = changedConfig.configDigest)
                app.library.saveSources(listOf(current)); gate.countDown(); fixture.gate.set(null)
                waitFor { !model.state.value.busy && model.state.value.message.contains("配置已变化") }
                assertEquals(current, app.library.source(current.id)); assertNull(model.state.value.runtimePreview)
                assertNull(app.library.updateSourceHealth(fixture.approved, "owned stale health"))
                assertEquals("owned newer health", app.library.source(current.id)!!.health)
                withContext(Dispatchers.Main) { model.inspectRuntime(current) }
                waitFor { model.state.value.runtimePreview != null && !model.state.value.busy }
                val newerApproval = app.library.source(current.id)!!.copy(runtimeApprovedAt = current.runtimeApprovedAt + 1000)
                app.library.saveSources(listOf(newerApproval))
                withContext(Dispatchers.Main) { model.approveRuntime() }
                waitFor { !model.state.value.busy && model.state.value.message.contains("执行批准已变化") }
                assertEquals(newerApproval, app.library.source(current.id))
                withContext(Dispatchers.Main) { model.toggleWebParse(current) }
                waitFor { model.state.value.message.contains("请刷新来源") }
                assertEquals(newerApproval, app.library.source(current.id))
                withContext(Dispatchers.Main) { model.toggleWebParse(newerApproval) }
                waitFor { app.library.source(current.id)?.webParseApproved == false }
                proof("runtime-review-races.json", JSONObject().put("changedConfigDuringDownloadPreserved", true)
                    .put("staleHealthDiscarded", true).put("newerApprovalPreserved", true)
                    .put("staleWebParseActionRejected", true).put("currentWebParseToggleApplied", true))
            } finally { fixture.gate.get()?.countDown(); withContext(Dispatchers.Main) { model.cancel(); activity.finish() } }
        }
    }

    @Test fun changedRootRemainsRevokedAndUiRefreshesWhenVerifiedCacheCannotBePublished() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val changed = withMarker(fixture.original)
            val inspection = RuntimePackage.inspect(changed, RuntimeReference.from(fixture.raw))
            fixture.staged += inspection.sha256
            val badCache = fixture.artifacts.file(inspection.sha256)
            badCache.writeText("owned damaged cache")
            fixture.body.set(changed)
            val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
            try {
                withContext(Dispatchers.Main) { model.inspectRuntime(fixture.approved) }
                waitFor { !model.state.value.busy && model.state.value.message.contains("摘要") }
                waitFor { model.state.value.sources.any { it.id == fixture.raw.id && !it.runtimeApproved } }
                assertFalse(app.library.source(fixture.raw.id)!!.runtimeApproved)
                assertFalse(app.library.source(fixture.raw.id)!!.webParseApproved)
                assertNull(model.state.value.runtimePreview)
                assertEquals("owned damaged cache", badCache.readText())
                proof("runtime-review-stage-failure.json", JSONObject().put("changedRootRevokedBeforeCacheFailure", true)
                    .put("uiShowsRevokedApproval", true).put("damagedCacheNotOverwritten", true).put("noStalePreview", true))
            } finally { withContext(Dispatchers.Main) { model.cancel(); activity.finish() } }
        }
    }

    @Test fun closingReviewCancelsDownloadAndApprovalWaitingForDatabaseThenFreshReviewWorks() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val unapproved = fixture.approved.copy(runtimeSha256 = "", runtimeConfigDigest = "", runtimeApprovedAt = 0, webParseApproved = false)
            app.library.saveSources(listOf(unapproved))
            val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
            val releaseDatabase = CountDownLatch(1)
            var holder: Thread? = null
            try {
                val downloadGate = CountDownLatch(1); fixture.gate.set(downloadGate)
                withContext(Dispatchers.Main) { model.inspectRuntime(unapproved) }
                waitFor { fixture.requests.get() > 0 }
                withContext(Dispatchers.Main) { model.dismissRuntime() }
                downloadGate.countDown(); fixture.gate.set(null)
                delay(250)
                assertNull(model.state.value.runtimePreview)
                assertFalse(model.state.value.busy)
                assertFalse(app.library.source(unapproved.id)!!.runtimeApproved)

                withContext(Dispatchers.Main) { model.inspectRuntime(unapproved) }
                waitFor { model.state.value.runtimePreview != null && !model.state.value.busy }
                val locked = CountDownLatch(1)
                holder = kotlin.concurrent.thread(isDaemon = true) {
                    val db = app.library.writableDatabase
                    db.beginTransaction()
                    try { locked.countDown(); releaseDatabase.await(8, TimeUnit.SECONDS) }
                    finally { db.endTransaction() }
                }
                assertTrue(withContext(Dispatchers.IO) { locked.await(3, TimeUnit.SECONDS) })
                withContext(Dispatchers.Main) { model.approveRuntime() }
                delay(250) // Approval is waiting behind a real SQLite transaction.
                assertTrue(model.state.value.busy)
                withContext(Dispatchers.Main) { model.dismissRuntime() }
                releaseDatabase.countDown()
                withContext(Dispatchers.IO) { holder!!.join(3000) }
                delay(250)
                assertNull(model.state.value.runtimePreview)
                assertFalse(model.state.value.busy)
                assertFalse(app.library.source(unapproved.id)!!.runtimeApproved)
                assertFalse(model.state.value.message.contains("已批准"))
                withContext(Dispatchers.Main) { model.approveRuntime() }
                assertFalse(app.library.source(unapproved.id)!!.runtimeApproved)

                withContext(Dispatchers.Main) { model.inspectRuntime(unapproved) }
                waitFor { model.state.value.runtimePreview != null && !model.state.value.busy }
                withContext(Dispatchers.Main) { model.approveRuntime() }
                waitFor { app.library.source(unapproved.id)?.runtimeApproved == true && !model.state.value.busy }
                assertNull(model.state.value.runtimePreview)
                proof("runtime-review-cancel.json", JSONObject().put("closedDownloadCannotReopenPreview", true)
                    .put("closedQueuedApprovalCannotCommit", true).put("closedPreviewCannotApprove", true)
                    .put("freshReviewCanApprove", true))
            } finally {
                releaseDatabase.countDown(); withContext(Dispatchers.IO) { holder?.join(3000) }
                withContext(Dispatchers.Main) { model.dismissRuntime(); model.cancel(); activity.finish() }
            }
        }
    }

    private fun withMarker(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { output -> ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) { val entry = input.nextEntry ?: break
                output.putNextEntry(ZipEntry(entry.name)); input.copyTo(output); output.closeEntry()
            }
            output.putNextEntry(ZipEntry("META-INF/owned-refresh-marker")); output.write("owned new revision".toByteArray()); output.closeEntry()
        } }
    }.toByteArray()
    private fun proof(name: String, fields: JSONObject) {
        File(context.filesDir, name).writeText(fields.put("status", "passed").put("thirdPartyCodeExecuted", false)
            .put("generatedAtMs", System.currentTimeMillis()).toString(2))
    }
}
