package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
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
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class LiveEpgReferenceDeviceTest {
    private val inst get()=InstrumentationRegistry.getInstrumentation()
    private val context get()=inst.targetContext
    private fun labels():String {
        inst.uiAutomation.clearCache()
        fun text(n:AccessibilityNodeInfo?):String=if(n==null)"" else buildString{n.text?.let{append(it);append('\n')};repeat(n.childCount){append(text(n.getChild(it)))}}
        return text(inst.uiAutomation.rootInActiveWindow)
    }
    @Test fun changedReferenceDiscardsOldGuideEvenWhenNewGuideFailsAndRemovalClearsIt()=runBlocking<Unit>{
        val app=context.applicationContext as FreedeskApplication;val id="owned-epg-ref-${java.util.UUID.randomUUID()}"
        val prefs=context.getSharedPreferences("repository-scope",0);val hadOrigin=prefs.contains("origin");val oldOrigin=prefs.getString("origin",null)
        var origin="";val urls=mutableListOf<String>();var activity:MainActivity?=null;var player:MediaController?=null
        val header=AtomicReference("a");val listGate=AtomicReference<CountDownLatch?>(null);val guideGate=AtomicReference<CountDownLatch?>(null);val failNew=AtomicBoolean(true)
        val now=System.currentTimeMillis();val format=DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        fun xml(title:String)="<tv><channel id='one'><display-name>引用频道</display-name></channel><programme channel='one' start='${format.format(Instant.ofEpochMilli(now-60000))}' stop='${format.format(Instant.ofEpochMilli(now+3600000))}'><title>$title</title></programme></tv>"
        var phase="setup"
        try{OwnedMediaHttpServer{r->when(r.path){
            "/list.m3u"->{check(listGate.get()?.await(10000,TimeUnit.MILLISECONDS)!=false);val base="http://${r.headers.getValue("host")}";val ref=header.get().takeIf{it.isNotBlank()}?.let{" x-tvg-url=\"$base/$it.xml\""}.orEmpty();OwnedMediaHttpServer.Reply("#EXTM3U$ref\n#EXTINF:-1 tvg-id=\"one\",引用频道\n$base/must-not-play.mp4\n".toByteArray())}
            "/a.xml"->OwnedMediaHttpServer.Reply(xml("旧引用节目").toByteArray())
            "/b.xml"->{check(guideGate.get()?.await(10000,TimeUnit.MILLISECONDS)!=false);OwnedMediaHttpServer.Reply(xml("新引用节目").toByteArray(),if(failNew.get())503 else 200)}
            else->OwnedMediaHttpServer.Reply(byteArrayOf(),404)
        }}.use{server->
            origin="${server.url}/$id-config.json";urls+=listOf("${server.url}/a.xml","${server.url}/b.xml")
            val source=Source(id,"节目单引用来源","${server.url}/list.m3u",-1,origin=origin);app.library.saveSources(listOf(source))
            activity=inst.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val future=withContext(Dispatchers.Main){MediaController.Builder(context,SessionToken(context,ComponentName(context,PlaybackService::class.java))).buildAsync()};val controller=withContext(Dispatchers.IO){future.get(10,TimeUnit.SECONDS)};player=controller
            val model=withContext(Dispatchers.Main){ViewModelProvider(activity!!)[AppModel::class.java]}
            suspend fun ready(check:()->Boolean)=withTimeout(10000){while(!withContext(Dispatchers.Main){check()})delay(40)}
            suspend fun contains(value:String)=withTimeout(10000){while(!labels().contains(value))delay(40)}
            ready{model.state.value.sources.any{it.id==id}}
            withContext(Dispatchers.Main){controller.pause();controller.stop();controller.clearMediaItems();model.selectRepository(origin);model.page("直播");model.browse(source)}
            ready{!model.state.value.busy&&model.state.value.epg!=null};contains("旧引用节目")
            val original=withContext(Dispatchers.Main){model.state.value.epg};assertNotNull(EpgCache(File(context.filesDir,"epg-cache")).read(urls[0]))
            phase="retain-until-list-reference-confirmed";val holdList=CountDownLatch(1);val holdGuide=CountDownLatch(1);listGate.set(holdList);guideGate.set(holdGuide);header.set("b")
            val reads=server.requests.count{it.path=="/list.m3u"};withContext(Dispatchers.Main){model.browse(source)}
            withTimeout(10000){while(server.requests.count{it.path=="/list.m3u"}==reads)delay(40)}
            withContext(Dispatchers.Main){assertTrue(model.state.value.busy);assertSame(original,model.state.value.epg);assertEquals(urls[0],model.state.value.epgUrl)};contains("旧引用节目")
            phase="new-reference-clears-old-before-response";listGate.set(null);holdList.countDown()
            withTimeout(10000){while(server.requests.none{it.path=="/b.xml"})delay(40)}
            withContext(Dispatchers.Main){assertEquals(urls[1],model.state.value.epgUrl);assertNull(model.state.value.epg);assertEquals(0L,model.state.value.epgFetchedAt)}
            withTimeout(10000){while(labels().contains("旧引用节目"))delay(40)}
            phase="failed-new-reference-never-falls-back-to-old";guideGate.set(null);holdGuide.countDown();ready{!model.state.value.busy}
            withContext(Dispatchers.Main){assertNull(model.state.value.epg);assertEquals(0L,model.state.value.epgFetchedAt);assertTrue(model.state.value.epgMessage.contains("读取失败"))}
            assertFalse(labels().contains("旧引用节目"));assertNotNull(EpgCache(File(context.filesDir,"epg-cache")).read(urls[0]))
            phase="retry-new-reference";failNew.set(false);withContext(Dispatchers.Main){model.refreshEpg()};ready{!model.state.value.busy&&model.state.value.epg!=null};contains("新引用节目");assertFalse(labels().contains("旧引用节目"))
            phase="remove-reference";header.set("");withContext(Dispatchers.Main){model.browse(source)};ready{!model.state.value.busy}
            withContext(Dispatchers.Main){assertNull(model.state.value.epg);assertEquals("",model.state.value.epgUrl);assertEquals(0L,model.state.value.epgFetchedAt);assertEquals(0L,model.state.value.epgLastAttempt);assertFalse(controller.playWhenReady);assertNull(controller.currentMediaItem)}
            withTimeout(10000){while(labels().contains("新引用节目"))delay(40)}
            assertTrue(server.requests.all{it.path in listOf("/list.m3u","/a.xml","/b.xml")})
            File(context.filesDir,"live-epg-reference.json").writeText(JSONObject().put("status","passed").put("actualMainActivity",true).put("oldGuideVisibleOnlyBeforeNewReferenceConfirmed",true)
                .put("oldGuideClearedBeforeNewResponse",true).put("failedNewReferenceDoesNotUseOldCache",true).put("newReferenceRetryWorks",true).put("removedReferenceClearsGuideAndTimestamps",true)
                .put("doesNotPlayOrFetchMedia",true).put("thirdPartyExecuted",false).toString(2))
        }}catch(e:Throwable){listGate.get()?.countDown();guideGate.get()?.countDown();File(context.filesDir,"live-epg-reference-failure.json").writeText(JSONObject().put("phase",phase).put("message",e.message).toString(2));throw e}
        finally{listGate.get()?.countDown();guideGate.get()?.countDown();withContext(Dispatchers.Main){activity?.setContent{}};inst.waitForIdleSync();withContext(Dispatchers.Main){player?.let{it.pause();it.stop();it.clearMediaItems();it.release()};activity?.finish()};app.library.deleteSource(id);urls.forEach{android.util.AtomicFile(File(context.filesDir,"epg-cache/${stableId(it)}")).delete()};if(prefs.getString("origin",null)==origin)prefs.edit().apply{if(hadOrigin)putString("origin",oldOrigin)else remove("origin")}.commit()}
    }
}
