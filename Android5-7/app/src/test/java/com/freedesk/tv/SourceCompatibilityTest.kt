package com.freedesk.tv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Test

class SourceCompatibilityTest {
    private fun js(id: String = "one") = Source(id, id, "https://example.org/owned.js", 3)
    @Test fun executableButUnapprovedScriptIsInspectedWithoutExecutingOrApproving() = runBlocking {
        var calls = 0
        val checker = SourceCompatibilityChecker({ _, _ -> "function home() { return '{}'; }".toByteArray() }, { calls++; error("must not execute") })
        val source = js()
        val result = checker.check(source)
        assertEquals(SourceCheckState.NEEDS_APPROVAL, result.state)
        assertEquals(0, calls)
        assertFalse(result.canDisable)
        assertFalse(source.runtimeApproved)
    }
    @Test fun forbiddenProfileCanBeDisabledButNetworkAndEmptyResultsCannot() = runBlocking {
        val unsupported = SourceCompatibilityChecker({ _, _ -> "Java.use('owned')".toByteArray() }, { error("not reached") }).check(js())
        assertEquals(SourceCheckState.UNSUPPORTED, unsupported.state)
        assertTrue(unsupported.canDisable)
        val network = SourceCompatibilityChecker({ _, _ -> throw java.io.IOException("owned-network") }, { error("not reached") }).check(js())
        assertEquals(SourceCheckState.NETWORK_ERROR, network.state)
        assertFalse(network.canDisable)
        val empty = SourceCompatibilityChecker({ _, _ -> error("not reached") }, { CatalogPage(emptyList(), emptyList(), 1, 1) })
            .check(Source("cms", "cms", "https://example.org/api", 1))
        assertEquals(SourceCheckState.EMPTY, empty.state)
        assertFalse(empty.canDisable)
    }
    @Test fun categoriesOnlyCatalogIsReadableAndCancellationPropagates() = runBlocking {
        val source = Source("cms", "cms", "https://example.org/api", 1)
        val result = SourceCompatibilityChecker({ _, _ -> error("not reached") }, { CatalogPage(listOf(Category("1", "Movies")), emptyList(), 1, 1) }).check(source)
        assertEquals(SourceCheckState.DIRECTORY_OK, result.state)
        try {
            SourceCompatibilityChecker({ _, _ -> throw CancellationException("owned") }, { error("not reached") }).check(js())
            fail("Cancellation must not become incompatibility")
        } catch (_: CancellationException) { }
    }
    @Test fun sharedRuntimeIsDownloadedOnceButDifferentHeadersAreNotMixed() = runBlocking {
        var downloads = 0
        val checker = SourceCompatibilityChecker({ _, _ -> downloads++; delay(10); "function home() {}".toByteArray() }, { error("must not execute") })
        listOf(async { checker.check(js("one")) }, async { checker.check(js("two")) }).awaitAll()
        assertEquals(1, downloads)
        checker.check(js("three").copy(headers = mapOf("Referer" to "https://other.example.org")))
        assertEquals(2, downloads)
    }
    @Test fun staleResultsNeverApplyAfterConfigOrApprovalOrEnableStateChanges() {
        val source = js()
        val result = SourceCheckResult(source, SourceCheckState.UNSUPPORTED)
        assertTrue(result.appliesTo(source.copy(health = "changed status")))
        assertFalse(result.appliesTo(source.copy(url = "https://example.org/changed.js")))
        assertFalse(result.appliesTo(source.copy(runtimeApprovedAt = 1)))
        assertFalse(result.appliesTo(source.copy(enabled = false)))
    }
}
