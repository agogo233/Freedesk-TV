package com.freedesk.tv

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class UpdateAndAccountsDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun installedApkVerificationAlsoWorksOnAndroidEight() {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        assertEquals(packageInfo.versionName, ApkUpdater.verify(context, File(context.applicationInfo.sourceDir)))
    }
    @Test fun tokenSlotsStayEncryptedAndSwitchingRejectsOldPendingWrites() {
        val name = "youtube-account-test-${System.nanoTime()}"
        val store = YouTubeAccountStore(context, name)
        try {
            store.configure("owned-client-123456.apps.googleusercontent.com", "owned-test-secret")
            store.save("tokens", JSONObject().put("access_token", "owned-first"))
            val revision = store.revision();val fingerprint = youtubeOAuthClientFingerprint(store.clientConfiguration()!!)
            val second = store.addAccount("第二档案");store.selectAccount(second)
            assertNull(store.read("tokens"))
            assertThrows(IllegalArgumentException::class.java) { store.saveTokensForClient(fingerprint, revision, JSONObject().put("access_token", "stale")) }
            store.save("tokens", JSONObject().put("access_token", "owned-second"))
            val otherStore = YouTubeAccountStore(context, name)
            assertFalse(otherStore.clearAccountIfCurrent("primary", revision))
            assertFalse(otherStore.clearAccountIfCurrent("primary", store.revision()))
            assertEquals("owned-second", store.read("tokens")!!.getString("access_token"))
            store.selectAccount("primary");assertEquals("owned-first", store.read("tokens")!!.getString("access_token"))
            val beforeLogout = otherStore.revision()
            assertTrue(store.clearAccountIfCurrent("primary", beforeLogout))
            assertThrows(IllegalArgumentException::class.java) {
                otherStore.saveTokensForClient(fingerprint, beforeLogout, JSONObject().put("access_token", "late-refresh"))
            }
            assertNull(store.read("tokens"))
            store.selectAccount(second);assertEquals("owned-second", store.read("tokens")!!.getString("access_token"))
            assertFalse(context.getSharedPreferences(name, 0).all.values.joinToString().contains("owned-second"))
            store.selectAccount("");assertNull(store.read("tokens"))
        } finally { context.getSharedPreferences(name, 0).edit().clear().commit() }
    }
    @Test fun profileHistoryAndQueueRemainSeparate() {
        val firstName = "youtube-first-test-${System.nanoTime()}"; val secondName = "youtube-second-test-${System.nanoTime()}"
        val first = YouTubeSettings(context, firstName);val second = YouTubeSettings(context, secondName)
        try {
            val item = YouTubeItem("abcdefghijk", "Owned fixture")
            first.enqueueHistory(item).get(); first.saveQueue(listOf(item), true)
            assertEquals(1, first.history().size);assertEquals(1, first.queue().size)
            assertTrue(second.history().isEmpty());assertTrue(second.queue().isEmpty())
        } finally { YouTubeSettings.clearProfile(context, firstName);YouTubeSettings.clearProfile(context, secondName) }
    }
    @Test fun databaseUpgradeFromThirteenKeepsExistingSources() {
        val name = "upgrade-source-${System.nanoTime()}.db"
        try {
            LibraryStore(context, name).use { store ->
                store.saveSources(listOf(Source("legacy", "Legacy", "https://example.org/api", 1)))
                val db = store.writableDatabase
                listOf("source_batch_results", "source_batch_undo", "source_batch_summary").forEach { db.execSQL("DROP TABLE $it") }
                db.execSQL("DROP INDEX favorites_updated_desc")
                db.execSQL("DROP INDEX history_updated_desc")
                db.version = 13
            }
            LibraryStore(context, name).use { store ->
                assertEquals("Legacy", store.source("legacy")!!.name)
                store.startSourceBatch(1);assertEquals(1, store.sourceBatchProgress()!!.total)
                assertEquals(15, store.readableDatabase.version)
            }
        } finally { context.deleteDatabase(name) }
    }
}
