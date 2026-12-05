package com.freedesk.tv

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import org.json.JSONObject

data class ProgrammeReminder(val id: String, val sourceId: String, val channelId: String, val channel: String,
    val title: String, val start: Long, val end: Long, val status: String = "pending") {
    fun json() = JSONObject().put("id", id).put("sourceId", sourceId).put("channelId", channelId).put("channel", channel)
        .put("title", title).put("start", start).put("end", end).put("status", status)
    companion object {
        fun id(media: Media, programme: Programme) = stableId(media.id, programme.channel, programme.start.toString(), programme.title)
        fun from(j: JSONObject) = ProgrammeReminder(j.getString("id"), j.getString("sourceId"), j.getString("channelId"),
            j.getString("channel"), j.getString("title"), j.getLong("start"), j.getLong("end"), j.optString("status", "pending"))
    }
}

class ReminderStore(private val context: Context) {
    companion object { const val CHANNEL = "programme-reminders"; const val ACTION = "com.freedesk.tv.PROGRAMME_REMINDER" }
    private val preferences = context.getSharedPreferences("programme-reminders", Context.MODE_PRIVATE)
    private val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun channel() {
        if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "节目预约提醒", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }
    fun canNotify(): Boolean {
        channel()
        val enabled = androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        val channelOk = Build.VERSION.SDK_INT < 26 || notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        return enabled && channelOk &&
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }
    @Synchronized fun all(): List<ProgrammeReminder> = preferences.all.values.mapNotNull { value ->
        runCatching { ProgrammeReminder.from(JSONObject(value as String)) }.getOrNull()
    }.sortedBy { it.start }
    private fun save(item: ProgrammeReminder) { check(preferences.edit().putString(item.id, item.json().toString()).commit()) { "预约保存失败" } }
    private fun pending(id: String) = PendingIntent.getBroadcast(context, 0,
        Intent(context, ReminderReceiver::class.java).setAction(ACTION).setData(Uri.parse("freedesk://reminder/$id")), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun schedule(item: ProgrammeReminder) {
        if (Build.VERSION.SDK_INT >= 23) alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.start, pending(item.id))
        else alarms.set(AlarmManager.RTC_WAKEUP, item.start, pending(item.id))
    }
    @Synchronized fun book(media: Media, programme: Programme, now: Long = System.currentTimeMillis()): ProgrammeReminder {
        require(media.domain == "live" && programme.title.isNotBlank() && programme.channel.isNotBlank() && programme.channel.length <= 512 &&
            (programme.end == 0L || programme.end > programme.start)) { "预约节目无效" }
        require(programme.start > now && programme.start - now <= 30 * 24 * 60 * 60 * 1000L) { "只能预约未来 30 天内的节目" }
        check(canNotify()) { "请先开启节目通知权限" }
        val item = ProgrammeReminder(ProgrammeReminder.id(media, programme), media.sourceId, media.id, media.title.take(200),
            programme.title.take(500), programme.start, programme.end)
        all().filter { it.start < now - 7 * 24 * 60 * 60 * 1000L }.forEach { cancel(it.id) }
        check(all().count { it.id != item.id } < 100) { "最多保留 100 个预约，请先清理旧预约" }
        save(item)
        try { schedule(item) } catch (e: Exception) { save(item.copy(status = "failed")); throw e }
        return item
    }
    @Synchronized fun cancel(id: String) {
        val operation = pending(id)
        alarms.cancel(operation); operation.cancel()
        notifications.cancel(id, 1)
        check(preferences.edit().remove(id).commit()) { "取消预约保存失败" }
    }
    @Synchronized fun restore(now: Long = System.currentTimeMillis()) {
        all().filter { it.status == "pending" }.forEach { item ->
            runCatching { if (item.start > now) schedule(item) else deliver(item.id, now) }
                .onFailure { save(item.copy(status = "failed")) }
        }
    }
    @Synchronized fun deliver(id: String, now: Long = System.currentTimeMillis()) {
        val item = all().firstOrNull { it.id == id && it.status == "pending" } ?: return
        if (now < item.start) { schedule(item); return }
        if ((item.end > 0 && now >= item.end) || now - item.start > 60 * 60 * 1000L) { save(item.copy(status = "missed")); return }
        if (!canNotify()) { save(item.copy(status = "blocked")); return }
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .setData(Uri.parse("freedesk://programme/$id")).putExtra("reminderId", id)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.app_icon).setContentTitle("${item.channel} · 节目提醒")
            .setContentText(item.title).setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER).build()
        save(item.copy(status = "delivered"))
        try { notifications.notify(id, 1, notification) }
        catch (e: Exception) { save(item.copy(status = "failed")); throw e }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = (context.applicationContext as FreedeskApplication).reminders
                if (intent.action == ReminderStore.ACTION) intent.data?.lastPathSegment?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }?.let { store.deliver(it) }
                else if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED)) store.restore()
            } catch (e: Exception) { android.util.Log.e("FreedeskReminder", "Reminder delivery failed", e) }
            finally { result.finish() }
        }
    }
}
