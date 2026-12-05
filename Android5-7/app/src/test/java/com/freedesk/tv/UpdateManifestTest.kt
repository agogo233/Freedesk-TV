package com.freedesk.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdateManifestTest {
    private val signer = "a".repeat(64)
    private fun row(code: Int = 77, abi: String = "arm64-v8a", channel: String = "stable") = JSONObject()
        .put("channel", channel).put("packageName", "com.freedesk.tv.debug").put("versionCode", code).put("versionName", "1.0.$code")
        .put("minSdk", 26).put("sourceCommit", "b".repeat(40)).put("signers", JSONArray().put(signer))
        .put("assets", JSONArray().put(JSONObject().put("abi", abi).put("url", "https://example.org/app.apk").put("bytes", 100).put("sha256", "c".repeat(64))))
    private fun feed(vararg rows: JSONObject) = JSONObject().put("schema", 1).put("releases", JSONArray(rows.toList())).toString()
    private val current = UpdateInstallation("com.freedesk.tv.debug", 76, 26, listOf("armeabi-v7a"), listOf(signer))
    @Test fun selectsChannelVersionAndActualProcessAbiWithoutDowngrading() {
        val parsed = parseUpdateManifest(feed(row(78, "arm64-v8a"), row(77, "armeabi-v7a"), row(99, "armeabi-v7a", "test")))
        assertEquals(77L, selectUpdate(parsed, "stable", current)!!.release.versionCode)
        assertEquals(99L, selectUpdate(parsed, "test", current)!!.release.versionCode)
        assertNull(selectUpdate(parsed, "stable", current.copy(versionCode = 100)))
    }
    @Test fun rejectsWrongPackageSignerAndUnsupportedAndroidVersion() {
        val release = parseUpdateManifest(feed(row(77, "armeabi-v7a"))).single()
        assertNull(selectUpdate(listOf(release.copy(packageName = "other.package")), "stable", current))
        assertNull(selectUpdate(listOf(release.copy(signers = listOf("d".repeat(64)))), "stable", current))
        assertNull(selectUpdate(listOf(release.copy(minSdk = 28)), "stable", current))
    }
    @Test fun universalFallbackDoesNotOverrideAnExactAbiAsset() {
        val release = parseUpdateManifest(feed(row(77, "universal"))).single()
        val exact = release.assets.single().copy(abi = "armeabi-v7a")
        assertEquals(exact, selectUpdate(listOf(release.copy(assets = release.assets + exact)), "stable", current)!!.asset)
    }
    @Test fun duplicateVersionAndAbiAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { parseUpdateManifest(feed(row(), row())) }
        val value = row(); value.getJSONArray("assets").put(value.getJSONArray("assets").getJSONObject(0))
        assertThrows(IllegalArgumentException::class.java) { parseUpdateManifest(feed(value)) }
    }
    @Test fun httpUserInfoFragmentsAndInvalidPortsAreRejected() {
        for (url in listOf("http://example.org/app.apk", "https://user:pass@example.org/app.apk", "https://example.org/app.apk#token", "https://example.org:0/app.apk", "file:///app.apk")) {
            assertThrows(Exception::class.java) { updateHttpsUrl(url) }
        }
        assertEquals("https://example.org:8443/feed.json", updateHttpsUrl("https://example.org:8443/feed.json"))
    }
    @Test fun invalidHashOversizeAssetAndUnknownSchemaCannotBecomeAnOffer() {
        val value = row();value.getJSONArray("assets").getJSONObject(0).put("sha256", "bad")
        assertThrows(IllegalArgumentException::class.java) { parseUpdateManifest(feed(value)) }
        value.getJSONArray("assets").getJSONObject(0).put("sha256", "c".repeat(64)).put("bytes", 201L * 1024 * 1024)
        assertThrows(IllegalArgumentException::class.java) { parseUpdateManifest(feed(value)) }
        assertThrows(IllegalArgumentException::class.java) { parseUpdateManifest(JSONObject(feed(row())).put("schema", 2).toString()) }
    }
}
