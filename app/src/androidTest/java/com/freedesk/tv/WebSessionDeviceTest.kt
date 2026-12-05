package com.freedesk.tv

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.CookieManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class WebSessionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as FreedeskApplication
    private fun source(kind: Int = 3): Source {
        val raw = Source("owned-login-${java.util.UUID.randomUUID()}", "自有登录验证", if (kind == 4) "https://example.org/api" else "csp_FreedeskSniffFixture", kind,
            spider = "https://example.org/owned.jar")
        return (if (kind == 4) raw.copy(webParseApproved = true) else raw.copy(runtimeSha256 = "1".repeat(64), runtimeConfigDigest = raw.configDigest,
            runtimeApprovedAt = System.currentTimeMillis(), webParseApproved = true)).also { app.library.saveSources(listOf(it)) }
    }
    private fun remove(source: Source) { WebSessions.clear(context, source.id); app.library.deleteSource(source.id) }
    private fun cookie(url: String): String {
        var result = ""
        instrumentation.runOnMainSync { result = CookieManager.getInstance().getCookie(url).orEmpty() }
        return result
    }

    @Test fun modelDisableRevokeAndDeleteRemoveSnapshotsAndRevokeWebPermission() = runBlocking<Unit> {
        val sources = List(3) { source() }
        val models = androidx.lifecycle.ViewModelStore()
        lateinit var model: AppModel
        instrumentation.runOnMainSync { model = AppModel(app); models.put("owned-login-model", model) }
        try {
            sources.forEach { WebSessions.save(context, it, "https://example.org/login", "session=owned-cleanup") }
            instrumentation.runOnMainSync { model.toggleWebParse(sources[0]); model.revokeRuntime(sources[1]); model.delete(sources[2]) }
            withTimeout(10_000) {
                while (sources.any { File(context.filesDir, "web-session-${stableId(it.id)}.enc").exists() }) delay(60)
            }
            assertFalse(app.library.source(sources[0].id)!!.webParseApproved)
            assertFalse(app.library.source(sources[1].id)!!.runtimeApproved)
            assertFalse(app.library.source(sources[1].id)!!.webParseApproved)
            assertNull(app.library.source(sources[2].id))
            sources.forEach { assertNull(WebSessions.load(context, it.id)) }
            File(context.filesDir, "web-session-revoke.json").writeText(JSONObject().put("status", "passed")
                .put("disabledSnapshotRemoved", true).put("revokedSnapshotAndWebPermissionRemoved", true)
                .put("deletedSourceSnapshotRemoved", true).toString(2))
        } finally {
            instrumentation.runOnMainSync { models.clear() }
            sources.forEach(::remove)
        }
    }

    @Test fun encryptedSnapshotBindsApprovalRejectsTamperAndValidatesOriginAndCookieHeader() {
        val source = source()
        try {
            WebSessions.save(context, source, "https://example.org/login", "session=owned-secret; second=two")
            assertEquals("https://example.org", WebSessions.load(context, source.id)!!.origin)
            val file = File(context.filesDir, "web-session-${stableId(source.id)}.enc")
            val bytes = file.readBytes()
            assertFalse(String(bytes, Charsets.ISO_8859_1).contains("owned-secret"))
            app.library.saveSources(listOf(source.copy(runtimeApprovedAt = source.runtimeApprovedAt + 1)))
            assertNull(WebSessions.load(context, source.id))
            assertTrue(runCatching { WebSessions.save(context, source, "https://example.org", "session=old") }.isFailure)
            app.library.saveSources(listOf(source))
            file.writeBytes(bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
            assertTrue(runCatching { WebSessions.load(context, source.id) }.isFailure)
            for (url in listOf("javascript:alert(1)", "file:///sdcard/a", "https://user:pass@example.org/", "https://example.org:99999/"))
                assertTrue(runCatching { WebSessions.origin(url) }.isFailure)
            assertEquals("https://example.org", WebSessions.origin("https://EXAMPLE.org:443/path"))
            assertEquals("https://xn--z7x900a.net", WebSessions.origin("https://肥猫.net:443/owned-login"))
            assertEquals(WebSessions.origin("https://肥猫.net/a"), WebSessions.origin("https://xn--z7x900a.net/b"))
            assertEquals("http://[::1]:8080", WebSessions.origin("http://[::1]:8080/page"))
            assertTrue(runCatching { WebSessions.cookiePairs("a=1\r\nX-Injected: secret") }.isFailure)
            assertEquals(listOf("a=1", "b=two=three"), WebSessions.cookiePairs("a=1; b=two=three"))
        } finally { remove(source) }
    }

    @Test fun browserTasksApplyAllPairsOnlyToExactOriginAndClearBeforeAndAfterSwitch() {
        val a = source(); val b = source()
        Server().use { server ->
            try {
                WebSessions.save(context, a, server.base + "/login", "first=owned-A; second=owned-2")
                val sniffer = WebViewSniffer(context)
                val first = sniffer.sniff(server.base + "/page", a.id, 10_000) { it.contains("/stream?id=owned") }!!
                assertTrue(server.seen.first { it.path == "/page" }.cookie.contains("first=owned-A"))
                assertTrue(first.headers["cookie"].orEmpty().contains("first=owned-A"))
                assertTrue(first.headers["cookie"].orEmpty().contains("second=owned-2"))
                assertTrue(first.headers["cookie"].orEmpty().contains("serverflag=owned"))
                assertEquals("", cookie(server.base))
                server.seen.clear()
                val second = sniffer.sniff(server.base + "/page", b.id, 10_000) { it.contains("/stream?id=owned") }!!
                assertEquals("", server.seen.first { it.path == "/page" }.cookie)
                assertFalse(second.headers["cookie"].orEmpty().contains("owned-A"))
                server.seen.clear()
                // Same host but another origin (port) must not receive the stored snapshot.
                WebSessions.save(context, a, "http://127.0.0.1:1/login", "first=owned-wrong-origin")
                sniffer.sniff(server.base + "/page", a.id, 10_000) { it.contains("/stream?id=owned") }
                assertEquals("", server.seen.first { it.path == "/page" }.cookie)
                assertEquals("", cookie(server.base))
                File(context.filesDir, "web-session-isolation.json").writeText(JSONObject().put("status", "passed")
                    .put("multiCookieRestored", true).put("mediaCookieCaptured", true).put("exactOriginOnly", true)
                    .put("sourceSwitchCleared", true).put("encryptedSnapshot", true).toString(2))
            } finally { remove(a); remove(b) }
        }
    }

    @Test fun sourceProcessReadsUpdatedSnapshotWithoutRestartAndLeaseRetainsOnlyItsCookie() = runBlocking<Unit> {
        Server().use { server ->
            val raw = source().let { source ->
                app.library.deleteSource(source.id)
                source.copy(runtimeSha256 = "", runtimeConfigDigest = "", runtimeApprovedAt = 0,
                    siteConfig = JSONObject().put("ext", JSONObject().put("page", server.base + "/page")).toString())
            }
            val artifacts = RuntimeArtifacts(context)
            val inspection = artifacts.stage(raw, instrumentation.context.assets.open("owned-sniff-runtime.jar").use { it.readBytes() })
            val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
            app.library.saveSources(listOf(source))
            try {
                val repository = CatalogRepository(context)
                for (value in listOf("owned-one", "owned-two")) {
                    WebSessions.save(context, source, server.base + "/login", "session=$value; pair=owned")
                    server.seen.clear()
                    val resolved = repository.resolve(source, Episode("owned", "opaque"), "owned")
                    assertEquals("owned-response", java.net.URL(resolved.url).readText())
                    assertTrue(server.seen.first { it.path == "/page" }.cookie.contains("session=$value"))
                    val mediaCookie = server.seen.first { it.path.startsWith("/stream") }.cookie
                    assertTrue(mediaCookie.contains("session=$value")); assertTrue(mediaCookie.contains("pair=owned"))
                    app.sourceRuntime.release(source, resolved.lease)
                }
                File(context.filesDir, "web-session-source-process.json").writeText(JSONObject().put("status", "passed")
                    .put("updatedSnapshotObservedWithoutReset", true).put("leaseCookieTransport", true)
                    .put("externalPackagesExecuted", 0).toString(2))
            } finally {
                app.sourceRuntime.reset(); remove(source)
                if (app.library.sources().none { it.runtimeSha256 == inspection.sha256 }) artifacts.file(inspection.sha256).delete()
            }
        }
    }

    @Test fun visibleLoginSavesRedirectDestinationAndEmptyCookieDoesNotSilentlyClose() = verifyVisibleLogin(3)
    @Test fun t4VisibleLoginWorksWithoutAnyDynamicRuntimeApproval() = verifyVisibleLogin(4)
    private fun verifyVisibleLogin(kind: Int) = runBlocking<Unit> {
        val source = source(kind)
        Server().use { server ->
            try {
                val intent = Intent(context, LoginActivity::class.java).putExtra("sourceId", source.id)
                    .putExtra("url", server.base.replace("127.0.0.1", "localhost") + "/login")
                ActivityScenario.launch<LoginActivity>(intent).use { scenario ->
                    node("当前页面：${server.base}/page")
                    activate("完成并保存登录态")
                    try { withTimeout(10_000) { while (WebSessions.load(context, source.id) == null) delay(60) } }
                    catch (failure: Exception) { throw AssertionError("Login page rendered and save clicked, but snapshot was not persisted", failure) }
                    assertEquals(server.base, WebSessions.load(context, source.id)!!.origin)
                    assertTrue(WebSessions.load(context, source.id)!!.cookie.contains("serverflag=owned"))
                }
                withTimeout(10_000) { while (cookie(server.base).isNotBlank()) delay(60) }
                WebSessions.clear(context, source.id)
                val empty = Intent(context, LoginActivity::class.java).putExtra("sourceId", source.id).putExtra("url", server.base + "/empty")
                ActivityScenario.launch<LoginActivity>(empty).use { scenario ->
                    node("当前页面：${server.base}/empty")
                    activate("完成并保存登录态")
                    node("当前网页没有可保存的 Cookie，请先完成登录")
                    assertNull(WebSessions.load(context, source.id))
                    assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, scenario.state)
                }
                // DEX source identifiers are not webpage URLs: the UI must allow entering one.
                val dynamic = Intent(context, LoginActivity::class.java).putExtra("sourceId", source.id).putExtra("url", "csp_FreedeskSniffFixture")
                ActivityScenario.launch<LoginActivity>(dynamic).use { scenario ->
                    node("输入 HTTP 或 HTTPS 登录网页地址")
                    activate("完成并保存登录态")
                    node("请先打开登录网页")
                    activate("输入 HTTP 或 HTTPS 登录网页地址")
                    fun editable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                        if (node == null || node.isEditable) return node
                        repeat(node.childCount) { editable(node.getChild(it))?.let { return it } }; return null
                    }
                    val input = withTimeout(5_000) {
                        var field: AccessibilityNodeInfo?
                        do {
                            instrumentation.uiAutomation.clearCache()
                            field = editable(instrumentation.uiAutomation.rootInActiveWindow)
                            if (field == null) delay(50)
                        } while (field == null)
                        field
                    }
                    assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, server.base + "/page")
                    }))
                    instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    activate("打开地址")
                    node("当前页面：${server.base}/page")
                    activate("完成并保存登录态")
                    withTimeout(10_000) { while (WebSessions.load(context, source.id) == null) delay(60) }
                }
                File(context.filesDir, if (kind == 4) "t4-web-session-login-ui.json" else "web-session-login-ui.json").writeText(JSONObject().put("status", "passed").put("sourceKind", kind).put("runtimeApproved", source.runtimeApproved)
                    .put("visibleLoginSavedActualRedirectOrigin", true).put("browserCookiesClearedOnExit", true)
                    .put("emptyCookieKeepsLoginVisible", true).put("dynamicSourceCanEnterLoginUrl", true)
                    .put("remoteCenterActivatedButtons", true).toString(2))
            } finally { remove(source) }
        }
    }

    @Test fun revokingWebParseWhileLoginVisibleClosesBrowserAndClearsCookies() = runBlocking<Unit> {
        val source = source()
        val models = androidx.lifecycle.ViewModelStore()
        lateinit var model: AppModel
        instrumentation.runOnMainSync { model = AppModel(app); models.put("owned-open-login-revoke", model) }
        Server().use { server ->
            try {
                WebSessions.save(context, source, server.base + "/login", "session=owned-revoke")
                ActivityScenario.launch<LoginActivity>(Intent(context, LoginActivity::class.java)
                    .putExtra("sourceId", source.id).putExtra("url", server.base + "/page")).use { scenario ->
                    node("当前页面：${server.base}/page")
                    assertTrue(cookie(server.base).contains("session=owned-revoke"))
                    instrumentation.runOnMainSync { model.toggleWebParse(source) }
                    withTimeout(10_000) { while (scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED) delay(60) }
                    withTimeout(10_000) { while (cookie(server.base).isNotBlank()) delay(60) }
                    assertNull(WebSessions.load(context, source.id))
                    assertFalse(app.library.source(source.id)!!.webParseApproved)
                }
                File(context.filesDir, "web-session-open-login-revoke.json").writeText(JSONObject().put("status", "passed")
                    .put("openLoginClosedByRevocation", true).put("cookiesAndSnapshotCleared", true).toString(2))
            } finally {
                instrumentation.runOnMainSync { models.clear() }; remove(source)
            }
        }
    }

    @Test fun approvalRevokedWhileLoginWaitsForProfileCannotStartPageAfterward() = runBlocking<Unit> {
        val source = source()
        val acquired = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val models = androidx.lifecycle.ViewModelStore()
        lateinit var model: AppModel
        instrumentation.runOnMainSync { model = AppModel(app); models.put("owned-waiting-login-revoke", model) }
        Server().use { server ->
            val holder = async(Dispatchers.IO) { WebCookieSession.use(context, "owned-profile-holder", "") { acquired.countDown(); release.await() } }
            try {
                assertTrue(acquired.await(5, java.util.concurrent.TimeUnit.SECONDS))
                ActivityScenario.launch<LoginActivity>(Intent(context, LoginActivity::class.java)
                    .putExtra("sourceId", source.id).putExtra("url", server.base + "/page")).use { scenario ->
                    instrumentation.runOnMainSync { model.toggleWebParse(source) }
                    withTimeout(2_000) { while (app.library.source(source.id)!!.webParseApproved) delay(40) }
                    release.countDown(); holder.await()
                    withTimeout(10_000) { while (scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED) delay(60) }
                    assertTrue("Revoked login must not issue a page request", server.seen.isEmpty())
                }
                File(context.filesDir, "web-session-waiting-login-revoke.json").writeText(JSONObject().put("status", "passed")
                    .put("revokedWhileWaitingCannotLoadPage", true).toString(2))
            } finally {
                release.countDown(); holder.await()
                instrumentation.runOnMainSync { models.clear() }; remove(source)
            }
        }
    }

    private suspend fun node(text: String): AccessibilityNodeInfo = withTimeout(10_000) {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || node.text?.toString() == text) return node
            repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null
        }
        while (true) {
            instrumentation.uiAutomation.clearCache()
            find(instrumentation.uiAutomation.rootInActiveWindow)?.takeIf { it.isEnabled }?.let { return@withTimeout it }
            delay(60)
        }
        error("unreachable")
    }

    private suspend fun activate(text: String) {
        var control = node(text)
        while (!control.isClickable && control.parent != null) control = control.parent
        assertTrue("Focusable button ancestor required: $text", control.isFocusable)
        assertTrue("Focus button for remote activation: $text", control.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
    }

    private data class Request(val path: String, val cookie: String)
    private class Server : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val seen = CopyOnWriteArrayList<Request>()
        private val sockets = CopyOnWriteArrayList<java.net.Socket>()
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                sockets.add(socket)
                kotlin.concurrent.thread(isDaemon = true) {
                    try { socket.use {
                        it.soTimeout = 3_000
                        val reader = it.getInputStream().bufferedReader()
                        val path = reader.readLine().orEmpty().split(' ').getOrNull(1).orEmpty()
                        val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                        seen.add(Request(path, headers.firstOrNull { h -> h.startsWith("Cookie:", true) }?.substringAfter(':')?.trim().orEmpty()))
                        val redirect = path == "/login"
                        val page = path == "/page" || path == "/empty"
                        val body = (if (page) "<!doctype html><title>Owned login</title><p>Owned login ready</p><script>fetch('/stream?id=owned')</script>" else "owned-response").toByteArray()
                        val extra = if (redirect) "Location: $base/page\r\n" else if (path == "/page") "Set-Cookie: serverflag=owned; Path=/\r\n" else ""
                        it.getOutputStream().apply {
                            write("HTTP/1.1 ${if (redirect) "302 Found" else "200 OK"}\r\n${extra}Content-Type: ${if (page) "text/html" else "text/plain"}\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
                            write(body); flush()
                        }
                    } } catch (_: Exception) { } finally { sockets.remove(socket) }
                }
            }
        }
        override fun close() { server.close(); sockets.forEach { it.close() }; worker.join(2_000) }
    }
}
