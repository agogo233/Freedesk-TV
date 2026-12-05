@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Parcel
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class PlaybackRecreationDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private var phase = "setup"
    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(n: AccessibilityNodeInfo?) { if(n==null) return; result+=n; repeat(n.childCount) { visit(n.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow?.apply { refresh() }); return result
    }
    private fun label(n: AccessibilityNodeInfo): String = n.text?.toString() ?: n.contentDescription?.toString() ?: buildString { repeat(n.childCount) { n.getChild(it)?.let { append(label(it)) } } }
    private suspend fun text(value: String) = withTimeout(12000) { while(nodes().none { it.isVisibleToUser && label(it)==value }) delay(50) }
    private suspend fun focus(vararg labels: String) {
        withTimeoutOrNull(12000) {
            while (nodes().firstOrNull { it.isFocused }?.let(::label) !in labels) delay(50)
        } ?: error("$phase expected focus ${labels.joinToString(" / ")}; actual ${nodes().firstOrNull { it.isFocused }?.let(::label)}")
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(220) }
    private suspend fun ready(check: () -> Boolean) = withTimeout(12000) { while(!withContext(Dispatchers.Main) { check() }) delay(50) }
    private fun shot(name: String, video: Boolean = false) {
        val bitmap=checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            if(video) { val pixel=bitmap.getPixel(bitmap.width/2,bitmap.height*2/5); val rgb=listOf(Color.red(pixel),Color.green(pixel),Color.blue(pixel)); assertTrue("Own video must reach the recreated surface", rgb.max()-rgb.min()>25 && rgb.max()>40) }
            File(context.filesDir,name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        } finally { bitmap.recycle() }
    }
    @Test fun pausedVodRestoresFullscreenPanelAspectAndPosition() = runBlocking { scenario(false,false) }
    @Test fun playingLiveKeepsVideoAndHiddenControlsAcrossRecreation() = runBlocking { scenario(true,false) }
    @Test fun consumedReminderDoesNotReopenOrRefetchOnRecreation() = runBlocking { scenario(true,true) }

    private suspend fun scenario(live: Boolean, reminder: Boolean) {
        val mode=if(reminder) "reminder" else if(live) "live" else "vod"
        val app=context.applicationContext as FreedeskApplication
        val prefs=context.getSharedPreferences("repository-scope",0); val hadOrigin=prefs.contains("origin"); val oldOrigin=prefs.getString("origin",null)
        val livePreferences=context.getSharedPreferences("live",0); val hadPreviewMute=livePreferences.contains("previewMute"); val oldPreviewMute=livePreferences.getBoolean("previewMute",false)
        val playbackPreferences = context.getSharedPreferences("playback", 0)
        val oldSeekStep = playbackPreferences.getInt("seekStepSeconds", 10).takeIf { playbackPreferences.contains("seekStepSeconds") }
        if(live) livePreferences.edit().putBoolean("previewMute",true).commit()
        else check(playbackPreferences.edit().putInt("seekStepSeconds", 10).commit())
        val video=withContext(Dispatchers.IO) { ownedVideoFixture(context,60) }; val bytes=video.readBytes()
        val id="owned-player-recreate-${java.util.UUID.randomUUID()}"; var origin=""; val mediaIds=mutableSetOf<String>(); var reminderId=""
        val monitor=inst.addMonitor(MainActivity::class.java.name,null,false)
        var activity: MainActivity?=null; var player: MediaController?=null
        try {
            OwnedMediaHttpServer { request -> if(request.path.endsWith(".m3u")) OwnedMediaHttpServer.Reply("#EXTM3U\n#EXTINF:-1,重建频道\n${request.headers.getValue("host").let { "http://$it" }}/video.mp4\n".toByteArray()) else OwnedMediaHttpServer.Reply(bytes,headers=mapOf("Content-Type" to "video/mp4")) }.use { server ->
                origin="${server.url}/$id-config.json"
                val source=Source(id,"重建验证来源","${server.url}/$id-list.m3u",-1,origin=origin)
                app.library.saveSources(listOf(source)); inst.setInTouchMode(false)
                activity=inst.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(2000) }
                val future=withContext(Dispatchers.Main) { MediaController.Builder(context,SessionToken(context,ComponentName(context,PlaybackService::class.java))).buildAsync() }
                val controller=withContext(Dispatchers.IO) { future.get(10,TimeUnit.SECONDS) }; player=controller
                val model=withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
                ready { model.state.value.sources.any { it.id==id } }
                withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); model.selectRepository(origin); model.page(if(live) "直播" else "影视") }
                if(live) {
                    withContext(Dispatchers.Main) { model.browse(source) }; ready { model.state.value.items.isNotEmpty() && !model.state.value.busy }
                    val channel=withContext(Dispatchers.Main) { model.state.value.items.first() }; mediaIds+=channel.id
                    if(reminder) {
                        val now=System.currentTimeMillis(); val booked=app.reminders.book(channel,Programme("one","重建预约",now+3600000,now+7200000)); reminderId=booked.id
                        val revision=withContext(Dispatchers.Main) { model.state.value.reminderNavigation }
                        withContext(Dispatchers.Main) { inst.callActivityOnNewIntent(activity!!,Intent(context,MainActivity::class.java).putExtra("reminderId",booked.id)) }
                        ready { model.state.value.reminderNavigation>revision && model.state.value.items.isNotEmpty() && !model.state.value.busy }
                    }
                    focus("重建频道"); key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("进入全屏"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                } else {
                    val media=Media(id,"local",id,"重建点播",lines=listOf(PlayLine("原创",listOf(Episode("第1集","${server.url}/video.mp4")))))
                    mediaIds+=media.id; withContext(Dispatchers.Main) { model.detail(media) }; focus("播放"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                }
                phase="initial-fullscreen-$mode"; text("播放画面，轻点显示或隐藏控件"); ready { controller.isPlaying && controller.currentPosition>1000 && controller.videoSize.width==320 }
                withContext(Dispatchers.Main) { controller.seekTo(12000) }; ready { controller.currentPosition>=12000 }
                if(!live) {
                    focus("暂停"); key(KeyEvent.KEYCODE_DPAD_CENTER); ready { !controller.playWhenReady }; focus("播放")
                    text("快退10秒"); text("快进10秒")
                    val transport = nodes().filter { it.isClickable && it.isVisibleToUser }
                        .associateBy { label(it) }
                    val bounds = listOf("快退10秒", "播放", "快进10秒").map { label ->
                        Rect().also { transport.getValue(label).getBoundsInScreen(it) }
                    }
                    assertTrue("Transport actions must appear together in playback order",
                        bounds.zipWithNext().all { (left, right) -> left.right <= right.left && left.centerY() == right.centerY() })
                    shot("player-vod-controls.png", true)
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("快进10秒")
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("画质"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("自动画质")
                    shot("player-vod-quality-shortcut.png")
                    key(KeyEvent.KEYCODE_BACK); focus("画质")
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("字幕")
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("音轨")
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("更多"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                    focus("倍速 1.0×"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("控制设置")
                    key(KeyEvent.KEYCODE_DPAD_CENTER); focus("5秒")
                    repeat(2) { key(KeyEvent.KEYCODE_DPAD_DOWN) }; focus("30秒"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                    ready { playbackPreferences.getInt("seekStepSeconds", 10) == 30 && !controller.playWhenReady }
                    key(KeyEvent.KEYCODE_BACK); focus("控制设置")
                    key(KeyEvent.KEYCODE_DPAD_DOWN); focus("画质")
                    repeat(4) { key(KeyEvent.KEYCODE_DPAD_DOWN) }; focus("画面比例：适应"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("画面比例：裁切")
                    key(KeyEvent.KEYCODE_DPAD_DOWN); focus("播放信息"); key(KeyEvent.KEYCODE_DPAD_CENTER); text("播放信息内容")
                }
                val before=withContext(Dispatchers.Main) { controller.currentPosition }; val item=withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaId }; val count=withContext(Dispatchers.Main) { controller.mediaItemCount }
                val revision=withContext(Dispatchers.Main) { model.state.value.reminderNavigation }; val lists=server.requests.count { it.path.endsWith(".m3u") }
                val saved=Bundle(); withContext(Dispatchers.Main) { inst.callActivityOnSaveInstanceState(activity!!,saved) }
                val parcel=Parcel.obtain(); val savedBytes=try { parcel.writeBundle(saved); parcel.dataSize() } finally { parcel.recycle() }; assertTrue(savedBytes<256*1024)
                shot("player-recreate-$mode-before.png")
                phase="recreate-$mode"; val previous=activity!!; withContext(Dispatchers.Main) { previous.recreate() }
                withTimeout(12000) { while(!previous.isDestroyed) delay(50) }
                activity=withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(12000) } as? MainActivity
                assertNotNull(activity); assertNotSame(previous,activity)
                text(if(live) "播放画面，轻点显示或隐藏控件" else "播放信息内容"); delay(700)
                withContext(Dispatchers.Main) {
                    assertEquals(item,controller.currentMediaItem!!.mediaId); assertEquals(count,controller.mediaItemCount)
                    assertEquals(revision,model.state.value.reminderNavigation); assertEquals(live,controller.playWhenReady)
                    if(!live) assertTrue("Paused position must not restart",kotlin.math.abs(controller.currentPosition-before)<=200)
                }
                assertEquals("Recreation must not re-read the live source",lists,server.requests.count { it.path.endsWith(".m3u") })
                if(!live) {
                    text("播放信息内容")
                    key(KeyEvent.KEYCODE_BACK); focus("播放信息"); key(KeyEvent.KEYCODE_DPAD_UP); focus("画面比例：裁切")
                    key(KeyEvent.KEYCODE_BACK); focus("更多")
                    key(KeyEvent.KEYCODE_BACK)
                } else {
                    assertTrue("Live controls remain hidden",nodes().none { it.isVisibleToUser && label(it)=="返回列表" })
                    ready { controller.isPlaying && controller.currentPosition>before+500 }
                }
                shot("player-recreate-$mode-after.png",true)
                if(live && !reminder) {
                    phase="background-pause-$mode"
                    assertTrue("Activity task must move to background", withContext(Dispatchers.Main) { activity!!.moveTaskToBack(true) })
                    ready { !controller.playWhenReady }; delay(300)
                    phase="background-return-$mode"
                    withContext(Dispatchers.Main) { context.startActivity(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                    ready { activity!!.lifecycle.currentState==androidx.lifecycle.Lifecycle.State.RESUMED }
                    text("播放画面，轻点显示或隐藏控件"); delay(500)
                    withContext(Dispatchers.Main) { assertFalse(controller.playWhenReady); assertEquals(item,controller.currentMediaItem!!.mediaId) }
                }
                phase="return-$mode"
                if(!live) withTimeout(5000) {
                    while(withContext(Dispatchers.IO) { app.library.history().none { it.media.id==id && it.episode=="第1集" && it.position>=before-200 } }) delay(50)
                }
                if(live) { key(KeyEvent.KEYCODE_DPAD_LEFT); focus(if(reminder) "暂停" else "播放"); key(KeyEvent.KEYCODE_BACK) }
                key(KeyEvent.KEYCODE_BACK)
                if(live) {
                    val liveSnapshot = withContext(Dispatchers.Main) {
                        val currentItem = controller.currentMediaItem
                        val extras = currentItem?.mediaMetadata?.extras
                        val rawMedia = extras?.getString("media")
                        val currentMedia = rawMedia?.let { runCatching { Media.from(JSONObject(it)) }.getOrNull() }
                        val detail = "item=${currentItem?.mediaId}; title=${currentItem?.mediaMetadata?.title}; extras=${extras?.keySet()?.joinToString()}; rawMedia=${rawMedia?.take(120)}; domain=${currentMedia?.domain}"
                        Triple(currentMedia, detail, model.state.value.items.firstOrNull { it.title == "重建频道" })
                    }
                    val playbackMedia = liveSnapshot.first
                    val playbackDetails = liveSnapshot.second
                    val channel = liveSnapshot.third
                    assertNotNull(channel)
                    assertEquals(channel?.id, playbackMedia?.id)
                    try { focus("重建频道当前频道", "重建频道正在播放") }
                    catch (failure: Throwable) {
                        throw IllegalStateException("${failure.message}; queueMedia=${playbackMedia?.id}; channel=${channel?.id}; $playbackDetails", failure)
                    }
                    assertEquals("Returning to live browse must restore the configured preview mute", 0f, withContext(Dispatchers.Main) { controller.volume }, 0.001f)
                } else {
                    ready { model.state.value.history.any { it.media.id==id && it.episode=="第1集" } }
                    focus("继续 第1集")
                }
                File(context.filesDir,"player-recreate-$mode.json").writeText(JSONObject().put("status","passed").put("actualMainActivity",true).put("realActivityRecreation",true).put("live",live).put("simulatedReminderIntent",reminder)
                    .put("sameQueueItem",true).put("preservesPlayIntent",true).put("beforePositionMs",before).put("savedStateBytes",savedBytes).put("noExtraLiveSourceReads",true).put("videoOnRecreatedSurface",true)
                    .put("panelParentsAspectAndFocusVerified",!live).put("seekSettingSavedWhilePaused",!live).put("backgroundStillPausesWithoutAutoplay",live && !reminder).put("returnToBrowseVerified",true).put("vodHistoryAndResumeButtonVerified",!live).put("processDeathVerified",false).put("thirdPartyExecuted",false).toString(2))
            }
        } catch(e:Throwable) { shot("player-recreate-$mode-failure.png"); File(context.filesDir,"player-recreate-$mode-failure.json").writeText(JSONObject().put("phase",phase).put("message",e.message).toString(2)); throw e }
        finally {
            withContext(Dispatchers.Main) { activity?.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player?.let { it.pause();it.stop();it.clearMediaItems();it.release() }; activity?.finish() }; inst.removeMonitor(monitor)
            if(reminderId.isNotBlank()) app.reminders.cancel(reminderId)
            app.library.deleteSource(id); mediaIds.forEach { app.library.deleteHistory(it) }; video.delete()
            livePreferences.edit().apply { if(hadPreviewMute) putBoolean("previewMute",oldPreviewMute) else remove("previewMute") }.commit()
            if (!live) playbackPreferences.edit().apply {
                if (oldSeekStep == null) remove("seekStepSeconds") else putInt("seekStepSeconds", oldSeekStep)
            }.commit()
            if(prefs.getString("origin",null)==origin) prefs.edit().apply { if(hadOrigin) putString("origin",oldOrigin) else remove("origin") }.commit()
        }
    }
}
