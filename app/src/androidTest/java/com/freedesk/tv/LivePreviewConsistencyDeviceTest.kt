@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LivePreviewConsistencyDeviceTest {
    private val inst get()=InstrumentationRegistry.getInstrumentation()
    private val context get()=inst.targetContext
    private var phase="setup"
    private fun nodes():List<AccessibilityNodeInfo>{inst.uiAutomation.clearCache();val list=mutableListOf<AccessibilityNodeInfo>();fun visit(n:AccessibilityNodeInfo?){if(n==null)return;list+=n;repeat(n.childCount){visit(n.getChild(it))}};visit(inst.uiAutomation.rootInActiveWindow);return list}
    private fun label(n:AccessibilityNodeInfo):String=n.text?.toString()?:n.contentDescription?.toString()?:buildString{repeat(n.childCount){n.getChild(it)?.let{append(label(it))}}}
    private suspend fun focus(value:String){withTimeoutOrNull(10000){while(nodes().firstOrNull{it.isFocused}?.let(::label)!=value)delay(50)}?:error("$phase expected $value; actual ${nodes().firstOrNull{it.isFocused}?.let(::label)}")}
    private suspend fun key(code:Int){inst.sendKeyDownUpSync(code);delay(180)}
    private suspend fun ready(check:()->Boolean)=withTimeout(12000){while(!withContext(Dispatchers.Main){check()})delay(50)}
    private fun shot(name:String){inst.uiAutomation.takeScreenshot()?.let{b->File(context.filesDir,name).outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
    private suspend fun preview(activity:MainActivity,player:MediaController,name:String){
        ready{fun visit(view:View):List<PlayerView> = (if(view is PlayerView)listOf(view)else emptyList())+(if(view is ViewGroup)(0 until view.childCount).flatMap{visit(view.getChildAt(it))}else emptyList())
            visit(activity.window.decorView).count{it.isShown&&it.width>0&&it.height>0&&it.player?.currentMediaItem?.mediaId==player.currentMediaItem?.mediaId}==1}
        delay(500);val image=checkNotNull(inst.uiAutomation.takeScreenshot())
        try{val point=withContext(Dispatchers.Main){fun find(v:View):PlayerView?{if(v is PlayerView&&v.isShown)return v;if(v is ViewGroup)repeat(v.childCount){find(v.getChildAt(it))?.let{return it}};return null};val v=checkNotNull(find(activity.window.decorView));val xy=IntArray(2);v.getLocationOnScreen(xy);intArrayOf(xy[0],xy[1],v.width,v.height)}
            val coloured=(1..3).sumOf{row->(1..3).count{column->val c=image.getPixel(point[0]+point[2]*column/4,point[1]+point[3]*row/4);val rgb=listOf(Color.red(c),Color.green(c),Color.blue(c));rgb.max()-rgb.min()>25&&rgb.max()>40}};assertTrue("Owned video reaches visible preview: $coloured/9 coloured samples",coloured>=2)
            File(context.filesDir,name).outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)}
        }finally{image.recycle()}
    }
    @Test fun playingCrossGroupFullscreenReturnShowsActualChannel()=runBlocking{scenario("playing")}
    @Test fun pausedCrossGroupFullscreenReturnKeepsPausedFrame()=runBlocking{scenario("paused")}
    @Test fun refreshKeepsPreviewAndRemovedChannelCannotPlayHidden()=runBlocking{scenario("refresh")}
    private suspend fun scenario(mode:String){
        val app=context.applicationContext as FreedeskApplication;val id="owned-preview-${java.util.UUID.randomUUID()}"
        val prefs=context.getSharedPreferences("repository-scope",0);val hadOrigin=prefs.contains("origin");val oldOrigin=prefs.getString("origin",null)
        var origin="";var activity:MainActivity?=null;var player:MediaController?=null;val mediaIds=mutableSetOf<String>()
        val video=withContext(Dispatchers.IO){ownedVideoFixture(context,60)};val bytes=video.readBytes()
        val catalogue=AtomicReference("");val gate=AtomicReference<CountDownLatch?>(null);val listFailure=java.util.concurrent.atomic.AtomicBoolean(false)
        try{OwnedMediaHttpServer{request->if(request.path=="/list.m3u"){check(gate.get()?.await(10000,TimeUnit.MILLISECONDS)!=false);OwnedMediaHttpServer.Reply(catalogue.get().toByteArray(),if(listFailure.get())503 else 200)}else OwnedMediaHttpServer.Reply(bytes,headers=mapOf("Content-Type" to "video/mp4"))}.use{server->
            origin="${server.url}/$id-config.json"
            val a="#EXTINF:-1 group-title=\"甲组\",甲频道\n${server.url}/a.mp4\n";val b="#EXTINF:-1 group-title=\"乙组\",乙频道\n${server.url}/b.mp4\n";catalogue.set("#EXTM3U\n"+a+b)
            val source=Source(id,"预览验证来源","${server.url}/list.m3u",-1,origin=origin);app.library.saveSources(listOf(source));inst.setInTouchMode(false)
            activity=inst.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val future=withContext(Dispatchers.Main){MediaController.Builder(context,SessionToken(context,ComponentName(context,PlaybackService::class.java))).buildAsync()};val controller=withContext(Dispatchers.IO){future.get(10,TimeUnit.SECONDS)};player=controller
            val model=withContext(Dispatchers.Main){ViewModelProvider(activity!!)[AppModel::class.java]};ready{model.state.value.sources.any{it.id==id}}
            withContext(Dispatchers.Main){controller.pause();controller.stop();controller.clearMediaItems();model.selectRepository(origin);model.page("直播");model.browse(source)}
            ready{model.state.value.items.size==2&&!model.state.value.busy};mediaIds+=withContext(Dispatchers.Main){model.state.value.items.map{it.id}}
            fun title()=controller.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let{Media.from(JSONObject(it)).title}
            focus("甲频道");key(KeyEvent.KEYCODE_DPAD_UP);focus("全部");key(KeyEvent.KEYCODE_DPAD_RIGHT);focus("收藏");key(KeyEvent.KEYCODE_DPAD_RIGHT);focus("甲组");key(KeyEvent.KEYCODE_DPAD_CENTER);key(KeyEvent.KEYCODE_DPAD_DOWN);focus("甲频道");key(KeyEvent.KEYCODE_DPAD_CENTER)
            ready{controller.isPlaying&&title()=="甲频道"&&controller.currentPosition>300};phase="initial-preview-$mode";preview(activity!!,controller,"live-preview-$mode-initial.png")
            val initialItem=withContext(Dispatchers.Main){controller.currentMediaItem!!.mediaId}
            if(mode!="refresh"){
                phase="cross-group-fullscreen-$mode";key(KeyEvent.KEYCODE_DPAD_RIGHT);focus("进入全屏");key(KeyEvent.KEYCODE_DPAD_CENTER);key(KeyEvent.KEYCODE_DPAD_DOWN)
                ready{controller.isPlaying&&title()=="乙频道"&&controller.currentPosition>300};val item=withContext(Dispatchers.Main){controller.currentMediaItem!!.mediaId}
                key(KeyEvent.KEYCODE_DPAD_LEFT);focus("暂停")
                if(mode=="paused"){key(KeyEvent.KEYCODE_DPAD_CENTER);ready{!controller.playWhenReady}}
                key(KeyEvent.KEYCODE_DPAD_LEFT);focus("返回列表");key(KeyEvent.KEYCODE_DPAD_CENTER)
                phase="cross-group-return-$mode";focus("▶ 乙频道");ready{title()=="乙频道"&&controller.playWhenReady==(mode=="playing")}
                assertEquals(item,withContext(Dispatchers.Main){controller.currentMediaItem!!.mediaId});preview(activity!!,controller,"live-preview-$mode-return.png")
                assertTrue("Actual channel is visible in its returned group",nodes().any{it.isVisibleToUser&&label(it)=="乙频道"})
            }else{
                phase="slow-refresh";val hold=CountDownLatch(1);gate.set(hold);val reads=server.requests.count{it.path=="/list.m3u"}
                withContext(Dispatchers.Main){model.browse(source)};withTimeout(10000){while(server.requests.count{it.path=="/list.m3u"}==reads)delay(40)}
                try{withContext(Dispatchers.Main){assertTrue(model.state.value.busy);assertEquals(2,model.state.value.items.size);assertTrue(controller.isPlaying);assertEquals(initialItem,controller.currentMediaItem!!.mediaId)};preview(activity!!,controller,"live-preview-refresh-loading.png")}finally{gate.set(null);hold.countDown()}
                ready{!model.state.value.busy};assertEquals(initialItem,withContext(Dispatchers.Main){controller.currentMediaItem!!.mediaId})
                phase="failed-refresh";listFailure.set(true);val old=server.requests.count{it.path=="/list.m3u"};withContext(Dispatchers.Main){model.browse(source)};withTimeout(10000){while(server.requests.count{it.path=="/list.m3u"}==old)delay(40)};ready{!model.state.value.busy}
                withContext(Dispatchers.Main){assertEquals(2,model.state.value.items.size);assertTrue(controller.isPlaying)};preview(activity!!,controller,"live-preview-refresh-failed.png")
                phase="removed-playing-channel";listFailure.set(false);catalogue.set("#EXTM3U\n"+b);withContext(Dispatchers.Main){model.browse(source)};ready{!model.state.value.busy&&model.state.value.items.size==1};ready{!controller.playWhenReady}
                assertEquals(0,server.requests.count{it.path=="/b.mp4"});focus("乙频道");shot("live-preview-removed-paused.png")
                withContext(Dispatchers.Main){controller.play()};ready{!controller.playWhenReady};assertEquals(0,server.requests.count{it.path=="/b.mp4"})
                key(KeyEvent.KEYCODE_DPAD_CENTER);ready{controller.isPlaying&&title()=="乙频道"&&controller.currentPosition>300};preview(activity!!,controller,"live-preview-explicit-next.png")
                phase="valid-empty-directory";catalogue.set("#EXTM3U\n");withContext(Dispatchers.Main){model.browse(source)};ready{!model.state.value.busy&&model.state.value.items.isEmpty()};ready{!controller.playWhenReady};withContext(Dispatchers.Main){assertTrue(model.state.value.message.isBlank())}
                focus("播放源");shot("live-preview-empty-paused.png")
                phase="empty-directory-source-picker"
                val readsBeforePicker = server.requests.count { it.path == "/list.m3u" }
                fun sourceChoiceVisible() = nodes().any { it.isVisibleToUser && it.isFocusable && label(it) == source.name }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(5000) { while (!sourceChoiceVisible()) delay(50) }
                focus("播放源");key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(5000) { while (sourceChoiceVisible()) delay(50) }
                focus("播放源")
                withContext(Dispatchers.Main) { assertEquals(source.id, model.state.value.selectedSource); assertFalse(controller.playWhenReady) }
                assertEquals(readsBeforePicker, server.requests.count { it.path == "/list.m3u" })
                withContext(Dispatchers.Main){controller.play()};ready{!controller.playWhenReady}
                phase="catalogue-recovers-without-autoplay";catalogue.set("#EXTM3U\n"+a+b);withContext(Dispatchers.Main){model.browse(source)};ready{!model.state.value.busy&&model.state.value.items.size==2};withContext(Dispatchers.Main){assertFalse(controller.playWhenReady)}

            }
            File(context.filesDir,"live-preview-$mode.json").writeText(JSONObject().put("status","passed").put("actualMainActivity",true).put("ownedVideoOnVisiblePreview",true).put("mode",mode)
                .put("crossGroupReturnSameItemAndPlayIntent",mode!="refresh").put("loadingAndFailureRetainPreview",mode=="refresh").put("removedChannelPausesIncludingSessionPlay",mode=="refresh").put("newChannelRequiresConfirmation",mode=="refresh")
                .put("validEmptyDirectoryPausesAndFocusesSource",mode=="refresh").put("catalogueRecoveryDoesNotAutoplay",mode=="refresh").put("thirdPartyExecuted",false).put("realTvVerified",false).toString(2))
        }}catch(e:Throwable){gate.get()?.countDown();shot("live-preview-$mode-failure.png");File(context.filesDir,"live-preview-$mode-failure.json").writeText(JSONObject().put("phase",phase).put("message",e.message).toString(2));throw e}
        finally{gate.get()?.countDown();withContext(Dispatchers.Main){activity?.setContent{}};inst.waitForIdleSync();withContext(Dispatchers.Main){player?.let{it.pause();it.stop();it.clearMediaItems();it.release()};activity?.finish()};app.library.deleteSource(id);mediaIds.forEach{app.library.deleteHistory(it)};video.delete();if(prefs.getString("origin",null)==origin)prefs.edit().apply{if(hadOrigin)putString("origin",oldOrigin)else remove("origin")}.commit()}
    }
}
