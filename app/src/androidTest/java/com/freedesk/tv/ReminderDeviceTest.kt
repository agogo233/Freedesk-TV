package com.freedesk.tv

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReminderDeviceTest {
    @Test fun persistedReservationsCancelAndDeliverOnceWithoutAutoplay() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        val store = (context.applicationContext as FreedeskApplication).reminders
        val manager = context.getSystemService(NotificationManager::class.java)
        val suffix = java.util.UUID.randomUUID().toString()
        val media = Media("reminder-test-$suffix", "reminder-test-source", "test", "预约验证频道", domain = "live")
        val now = System.currentTimeMillis()
        val programme = Programme("one", "预约验证节目", now + 3_600_000, now + 7_200_000)
        val ids = mutableSetOf<String>()
        fun book(row: Programme = programme, channel: Media = media): ProgrammeReminder = store.book(channel, row).also { ids.add(it.id) }
        fun alarm(id: String) = PendingIntent.getBroadcast(context, 0, Intent(context, ReminderReceiver::class.java)
            .setAction(ReminderStore.ACTION).setData(Uri.parse("freedesk://reminder/$id")), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        try {
            val first = book()
            assertEquals(first.id, book().id)
            assertEquals(1, store.all().count { it.id == first.id })
            assertEquals(first, ReminderStore(context).all().first { it.id == first.id })
            assertNotNull(alarm(first.id))
            store.deliver(first.id, now)
            assertEquals("pending", store.all().first { it.id == first.id }.status)
            val other = book(channel = media.copy(id = "${media.id}-other"))
            assertNotEquals(first.id, other.id)
            store.cancel(other.id)
            assertNull(alarm(other.id)); assertFalse(store.all().any { it.id == other.id })
            assertTrue(runCatching { store.book(media, programme.copy(start = now - 1)) }.isFailure)
            assertTrue(runCatching { store.book(media, programme.copy(end = programme.start)) }.isFailure)
            assertTrue(runCatching { store.book(media, programme.copy(start = now + 31L * 86_400_000, end = 0)) }.isFailure)
            assertTrue(runCatching { store.book(media.copy(domain = "music"), programme) }.isFailure)
            store.restore(now)
            assertEquals("pending", store.all().first { it.id == first.id }.status)
            store.deliver(first.id, programme.start + 1)
            assertEquals("delivered", store.all().first { it.id == first.id }.status)
            assertTrue(manager.activeNotifications.any { it.tag == first.id })
            store.deliver(first.id, programme.start + 2)
            assertEquals(1, manager.activeNotifications.count { it.tag == first.id })
            val expired = book(programme.copy(title = "已结束验证"))
            store.deliver(expired.id, programme.end)
            assertEquals("missed", store.all().first { it.id == expired.id }.status)
            assertFalse(manager.activeNotifications.any { it.tag == expired.id })
            val late = book(programme.copy(title = "超时验证", end = 0))
            store.deliver(late.id, programme.start + 3_600_001)
            assertEquals("missed", store.all().first { it.id == late.id }.status)
            store.cancel(first.id)
            assertFalse(manager.activeNotifications.any { it.tag == first.id })
            assertNull(alarm(first.id))
            val realtime = book(programme.copy(title = "真实接收器验证", start = System.currentTimeMillis() + 1000, end = System.currentTimeMillis() + 60_000))
            Thread.sleep(1300)
            // Explicitly send the native PendingIntent: this verifies the receiver, not OS scheduling latency.
            alarm(realtime.id)!!.send()
            val deadline = android.os.SystemClock.elapsedRealtime() + 8000
            while (store.all().first { it.id == realtime.id }.status == "pending" && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
            assertEquals("delivered", store.all().first { it.id == realtime.id }.status)
            assertTrue(manager.activeNotifications.any { it.tag == realtime.id })
            File(context.filesDir, "reminder-store-verification.json").writeText(JSONObject()
                .put("persistedReload", true).put("idempotentReservation", true).put("distinctChannels", true)
                .put("pendingIntentCreatedAndCancelled", true).put("actualNotificationPosted", true)
                .put("duplicateDeliverySuppressed", true).put("expiredAndTooLateSkipped", true)
                .put("privateBroadcastReceiverVerifiedViaPendingIntent", true)
                .put("deliveryUsesAcceleratedClock", true).put("actualAlarmTimingVerified", false)
                .put("permissionPromptVerified", false).put("rebootVerified", false).toString(2))
        } finally { ids.forEach(store::cancel) }
    }
}
