package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Parcel
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LiveHoverRestoreDeviceTest {
    private val inst get()=InstrumentationRegistry.getInstrumentation()
    private val context get()=inst.targetContext
    private var phase="setup"
    private fun nodes():List<AccessibilityNodeInfo> {
        inst.uiAutomation.clearCache(); val result=mutableListOf<AccessibilityNodeInfo>()
        fun visit(n:AccessibilityNodeInfo?) { if(n==null)return;result+=n;repeat(n.childCount){visit(n.getChild(it))} }
        visit(inst.uiAutomation.rootInActiveWindow);return result
    }
    private fun label(n:AccessibilityNodeInfo):String=n.text?.toString()?:n.contentDescription?.toString()?:buildString { repeat(n.childCount){n.getChild(it)?.let{append(label(it))}} }
    private suspend fun focus(value:String) { withTimeoutOrNull(10000){while(nodes().firstOrNull{it.isFocused}?.let(::label)!=value)delay(40)}?:error("$phase expected $value; actual ${nodes().firstOrNull{it.isFocused}?.let(::label)}") }
    private suspend fun key(code:Int) { inst.sendKeyDownUpSync(code);delay(100) }
    private fun bounds(value:String):Rect { var n=nodes().first{it.isVisibleToUser&&label(it)==value};while(!n.isClickable)n=n.parent!!;return Rect().also{n.getBoundsInScreen(it)} }
    private fun shot(name:String) { inst.uiAutomation.takeScreenshot()?.let{b->File(context.filesDir,name).outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()} }
    @Test fun hoverIdentityAndViewportSurviveSidewaysPagesRecreationAndMissingRowsWithoutPlaying()=runBlocking<Unit> {
        val app=context.applicationContext as FreedeskApplication;val id="owned-live-hover-${java.util.UUID.randomUUID()}"
        val prefs=context.getSharedPreferences("repository-scope",0);val hadOrigin=prefs.contains("origin");val oldOrigin=prefs.getString("origin",null)
        var origin="";var activity:MainActivity?=null;var player:MediaController?=null;val mediaIds=mutableSetOf<String>();val sourceIds=mutableSetOf<String>()
        val monitor=inst.addMonitor(MainActivity::class.java.name,null,false)
        val xml=AtomicReference("")
        try {
            OwnedMediaHttpServer{OwnedMediaHttpServer.Reply(xml.get().toByteArray())}.use {server->
                origin="${server.url}/$id-config.json"
                fun listing(indices:List<Int>)="#EXTM3U\n"+indices.joinToString("\n"){i->"#EXTINF:-1 group-title=\"组${(i-1)/10+1}\",悬停频道$i\n${server.url}/never-play-$i.mp4"}+"\n"
                xml.set(listing((1..60).toList()))
                val source=Source(id,"悬停来源1","${server.url}/list.m3u",-1,origin=origin)
                val sources=(1..3).map{i->source.copy(id=if(i==1)id else "$id-$i",name="悬停来源$i",url=if(i==1)source.url else "${server.url}/list$i.m3u")};sourceIds+=sources.map{it.id}
                app.library.saveSources(sources);inst.setInTouchMode(false)
                activity=inst.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                withContext(Dispatchers.IO){monitor.waitForActivityWithTimeout(2000)}
                val future=withContext(Dispatchers.Main){MediaController.Builder(context,SessionToken(context,ComponentName(context,PlaybackService::class.java))).buildAsync()}
                val controller=withContext(Dispatchers.IO){future.get(10,TimeUnit.SECONDS)};player=controller
                val model=withContext(Dispatchers.Main){ViewModelProvider(activity!!)[AppModel::class.java]}
                withTimeout(10000){while(!withContext(Dispatchers.Main){model.state.value.sources.any{it.id==id}})delay(50)}
                withContext(Dispatchers.Main){controller.pause();controller.stop();controller.clearMediaItems();model.selectRepository(origin);model.page("直播");model.browse(source)}
                suspend fun loaded(){withTimeout(12000){while(!withContext(Dispatchers.Main){model.state.value.items.isNotEmpty()&&!model.state.value.busy})delay(50)}}
                loaded();mediaIds+=withContext(Dispatchers.Main){model.state.value.items.map{it.id}}
                suspend fun pageReturn(target:String){withContext(Dispatchers.Main){model.page("设置");model.page("直播")};loaded();focus(target)}
                suspend fun recreate(target:String) {
                    val previous=activity!!;withContext(Dispatchers.Main){previous.recreate()}
                    withTimeout(10000){while(!previous.isDestroyed)delay(50)}
                    activity=withTimeout(12000){
                        var next:MainActivity?=null
                        while(next==null){
                            val candidate=withContext(Dispatchers.IO){monitor.waitForActivityWithTimeout(1000)} as? MainActivity
                            if(candidate!=null && candidate!==previous && !candidate.isDestroyed)next=candidate
                        };next
                    }
                    assertNotNull(activity);assertNotSame(previous,activity);focus(target)
                }
                focus("悬停频道1");repeat(39){key(KeyEvent.KEYCODE_DPAD_DOWN)};focus("悬停频道40")
                phase="sideways-hover";val before=bounds("悬停频道40")
                repeat(100){cycle->key(KeyEvent.KEYCODE_DPAD_RIGHT);focus("进入全屏");key(KeyEvent.KEYCODE_DPAD_LEFT);focus("悬停频道40");if(cycle%10==9)File(context.filesDir,"live-hover-progress.json").writeText(JSONObject().put("sidewaysCycles",cycle+1).toString())}
                assertTrue("Hover must leave the first channel preview selected",nodes().any{it.isVisibleToUser&&label(it)=="悬停频道1"})
                assertTrue(kotlin.math.abs(before.top-bounds("悬停频道40").top)<=2)
                phase="channel-page-return";val reads=server.requests.size;pageReturn("悬停频道40");delay(600)
                assertTrue(kotlin.math.abs(before.top-bounds("悬停频道40").top)<=2)
                phase="channel-recreation";recreate("悬停频道40");delay(600);assertTrue(kotlin.math.abs(before.top-bounds("悬停频道40").top)<=2)
                assertEquals(reads,server.requests.size);shot("live-hover-channel.png")
                repeat(39){key(KeyEvent.KEYCODE_DPAD_UP)};focus("悬停频道1");key(KeyEvent.KEYCODE_DPAD_UP);focus("全部")
                phase="group-navigation"
                for (target in listOf("收藏", "组1", "组2")) {
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    focus(target)
                }
                phase="group-page-return";pageReturn("组2");recreate("组2");shot("live-hover-group.png")
                assertEquals(60,withContext(Dispatchers.Main){model.state.value.items.size})
                phase="open-source-picker"
                key(KeyEvent.KEYCODE_DPAD_UP);focus("播放源");key(KeyEvent.KEYCODE_DPAD_CENTER)
                val firstSource = nodes().first { it.isVisibleToUser && it.isFocusable && label(it) == "悬停来源1" }
                assertTrue(firstSource.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
                focus("悬停来源1");repeat(2){key(KeyEvent.KEYCODE_DPAD_RIGHT)};focus("悬停来源3")
                phase="source-page-return";pageReturn("悬停来源3");recreate("悬停来源3");shot("live-hover-source.png")
                assertEquals(id,withContext(Dispatchers.Main){model.state.value.selectedSource});assertEquals(reads,server.requests.size)
                phase="disabled-hovered-source-fallback";app.library.saveSources(listOf(sources.last().copy(enabled=false)));withContext(Dispatchers.Main){model.refresh()}
                withTimeout(10000){while(withContext(Dispatchers.Main){model.state.value.sources.first{it.id==sources.last().id}.enabled})delay(50)};focus("悬停来源2")
                phase="reenabled-hovered-source-stays-neighbour";app.library.saveSources(listOf(sources.last()));withContext(Dispatchers.Main){model.refresh()}
                withTimeout(10000){while(!withContext(Dispatchers.Main){model.state.value.sources.first{it.id==sources.last().id}.enabled})delay(50)};focus("悬停来源2")
                assertEquals(id,withContext(Dispatchers.Main){model.state.value.selectedSource});assertEquals(reads,server.requests.size)
                key(KeyEvent.KEYCODE_DPAD_DOWN);focus("组2");key(KeyEvent.KEYCODE_DPAD_CENTER);key(KeyEvent.KEYCODE_DPAD_DOWN);focus("悬停频道11")
                repeat(4){key(KeyEvent.KEYCODE_DPAD_DOWN)};focus("悬停频道15")
                key(KeyEvent.KEYCODE_DPAD_RIGHT);focus("进入全屏");key(KeyEvent.KEYCODE_DPAD_LEFT);focus("悬停频道15")
                phase="removed-channel-neighbour";xml.set(listing((1..60).filter{it!=15}));withContext(Dispatchers.Main){model.browse(source)};loaded();focus("悬停频道16")
                phase="reappearing-channel-stays-neighbour";xml.set(listing((1..60).toList()));withContext(Dispatchers.Main){model.browse(source)};loaded();focus("悬停频道16")
                repeat(5){key(KeyEvent.KEYCODE_DPAD_UP)};focus("悬停频道11");key(KeyEvent.KEYCODE_DPAD_UP);focus("组2")
                phase="removed-group-fallback";xml.set(listing((1..60).filter{it !in 11..20}));withContext(Dispatchers.Main){model.browse(source)};loaded();focus("全部")
                withContext(Dispatchers.Main){assertFalse(controller.isPlaying);assertNull(controller.currentMediaItem)}
                assertTrue("No media or unselected source must be requested",server.requests.all{it.path=="/list.m3u"})
                val saved=Bundle();withContext(Dispatchers.Main){inst.callActivityOnSaveInstanceState(activity!!,saved)};val parcel=Parcel.obtain();val savedBytes=try{parcel.writeBundle(saved);parcel.dataSize()}finally{parcel.recycle()};assertTrue(savedBytes<256*1024)
                File(context.filesDir,"live-hover-restore.json").writeText(JSONObject().put("status","passed").put("actualMainActivity",true).put("sidewaysCycles",100).put("hoverDoesNotChangePreviewOrPlay",true)
                    .put("channelViewportPreserved",true).put("channelGroupSourcePageAndActivityRecreation",true).put("unselectedSourceNotFetched",true).put("removedChannelNearestIndexAndReappearingStable",true)
                    .put("removedGroupFallsBackAll",true).put("disabledHoveredSourceNearestAndReenabledStable",true).put("savedStateBytes",savedBytes).put("thirdPartyExecuted",false).put("realTvVerified",false).toString(2))
            }
        }catch(e:Throwable){shot("live-hover-failure.png");File(context.filesDir,"live-hover-failure.json").writeText(JSONObject().put("phase",phase).put("message",e.message).toString(2));throw e}
        finally{withContext(Dispatchers.Main){activity?.setContent{}};inst.waitForIdleSync();withContext(Dispatchers.Main){player?.let{it.pause();it.stop();it.clearMediaItems();it.release()};activity?.finish()};inst.removeMonitor(monitor);sourceIds.forEach{app.library.deleteSource(it)};mediaIds.forEach{app.library.deleteHistory(it)};if(prefs.getString("origin",null)==origin)prefs.edit().apply{if(hadOrigin)putString("origin",oldOrigin)else remove("origin")}.commit()}
    }
}
