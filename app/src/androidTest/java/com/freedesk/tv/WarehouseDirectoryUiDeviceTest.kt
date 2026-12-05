package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class WarehouseDirectoryUiDeviceTest {
    @Test fun actualSaveCachedSelectionChildConfirmationAndModelGuardsPreserveUserData() = runBlocking<Unit> {
        val inst=InstrumentationRegistry.getInstrumentation(); val context=inst.targetContext
        val app=context.applicationContext as FreedeskApplication; val store=app.library
        val prefs=context.getSharedPreferences("repository-scope",0); val savedScope=prefs.getString("origin",null)
        val existing=store.sources().associate { it.id to it.json().toString() }
        val rootAvailable=AtomicBoolean(true); val failLeafOnce=AtomicBoolean(true)
        val rootRaw="""{"urls":[{"name":"自有叶子","url":"../leaf.json"},{"name":"自有循环","url":"root.json#owned-fragment"},{"name":"别名循环","url":"../alias.json"},{"name":"深层目录","url":"../l1.json"}]}"""
        val rootContent=AtomicReference(rootRaw)
        val leafRaw="""{"sites":[{"key":"own","name":"自有子仓来源","type":3,"api":"csp_Own"}]}"""
        var activity:MainActivity?=null; var model:AppModel?=null
        fun nodes():List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result=mutableListOf<AccessibilityNodeInfo>()
            fun visit(node:AccessibilityNodeInfo?) { if(node==null)return; result+=node;repeat(node.childCount){visit(node.getChild(it))} }
            visit(inst.uiAutomation.rootInActiveWindow);return result
        }
        fun label(node:AccessibilityNodeInfo):String=node.text?.toString() ?: buildString { repeat(node.childCount){node.getChild(it)?.let { append(label(it)) }} }
        suspend fun focus(text:String)=withTimeout(7000){while(nodes().firstOrNull{it.isFocused}?.let(::label)!=text)delay(50)}
        suspend fun key(code:Int){inst.sendKeyDownUpSync(code);delay(200)}
        suspend fun click(text:String){withTimeout(8000){while(true){
            var node=nodes().firstOrNull{it.text?.toString()==text && it.isVisibleToUser};while(node!=null && !node.isClickable)node=node.parent
            if(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true)break
            nodes().firstOrNull{it.isScrollable}?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);delay(100)
        }};delay(200)}
        suspend fun ready()=withTimeout(8000){while(model!!.state.value.busy)delay(50)}
        fun screenshot(name:String){inst.uiAutomation.takeScreenshot()?.let { bitmap->File(context.filesDir,name).outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle() }}
        OwnedMediaHttpServer { req -> when(req.path) {
            "/root.json","/alias.json" -> OwnedMediaHttpServer.Reply(byteArrayOf(),302,mapOf("Location" to "/dir/root.json"))
            "/dir/root.json" -> OwnedMediaHttpServer.Reply(if(rootAvailable.get())rootContent.get().toByteArray() else "offline".toByteArray(),if(rootAvailable.get())200 else 503)
            "/leaf.json" -> if(failLeafOnce.getAndSet(false))OwnedMediaHttpServer.Reply("owned transient".toByteArray(),503) else OwnedMediaHttpServer.Reply(leafRaw.toByteArray())
            "/l1.json" -> OwnedMediaHttpServer.Reply("""{"urls":[{"name":"二层","url":"l2.json"}]}""".toByteArray())
            "/l2.json" -> OwnedMediaHttpServer.Reply("""{"urls":[{"name":"越界","url":"l3.json"}]}""".toByteArray())
            "/oversized.json" -> OwnedMediaHttpServer.Reply(ByteArray(4*1024*1024+1){120})
            else -> OwnedMediaHttpServer.Reply("owned forbidden".toByteArray(),404)
        } }.use { server ->
            val origin="${server.url}/root.json"; val leafOrigin="${server.url}/leaf.json"
            val parsedLeaf=CatalogParser.import(leafRaw,leafOrigin).sources.single()
            try {
                inst.setInTouchMode(false)
                activity=inst.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                model=withContext(Dispatchers.Main){ViewModelProvider(activity!!)[AppModel::class.java]}
                withContext(Dispatchers.Main){model!!.page("来源");model!!.importUrl(origin)};ready();focus("取消")
                assertEquals(4,model!!.state.value.importPreview!!.warehouses.size);assertNull(store.readSnapshot(origin,1))
                key(KeyEvent.KEYCODE_DPAD_LEFT);focus("保存仓库目录");key(KeyEvent.KEYCODE_DPAD_CENTER);ready()
                withTimeout(5000){while(model!!.state.value.repositories.none{it.origin==origin && it.warehouses==4})delay(50)}
                assertEquals(1,store.activeRevision(origin));assertEquals(rootRaw,store.readSnapshot(origin,1)!!.raw)
                assertEquals("${server.url}/dir/root.json",store.readSnapshot(origin,1)!!.base);assertNull(store.source(parsedLeaf.id))
                rootAvailable.set(false);val requests=server.requests.size
                withContext(Dispatchers.Main){if(savedScope!=null)model!!.selectRepository(savedScope)}
                click("切换仓库");focus("关闭");click(origin);ready();focus("取消")
                assertEquals(requests,server.requests.size);assertEquals(origin,model!!.state.value.activeRepository)
                assertTrue(model!!.state.value.importPreview!!.warnings.any{it.contains("已保存修订 1")})
                delay(400);screenshot("warehouse-directory-cached.png")
                rootAvailable.set(true)
                val beforeCycle=server.requests.size
                withContext(Dispatchers.Main){model!!.openWarehouse("自有循环","${server.url}/dir/root.json#owned-fragment")}
                assertEquals(beforeCycle,server.requests.size);assertTrue(model!!.state.value.message.contains("循环"))
                withContext(Dispatchers.Main){model!!.openWarehouse("伪造引用","${server.url}/unlisted.json")}
                assertEquals(beforeCycle,server.requests.size)
                click("打开仓库：自有叶子");ready()
                assertEquals(listOf(origin),model!!.state.value.importChain);assertEquals(origin,model!!.state.value.importPreview!!.origin)
                assertFalse(model!!.state.value.importHasParent)
                click("打开仓库：自有叶子");ready();focus("取消")
                assertEquals(listOf(origin,leafOrigin),model!!.state.value.importChain);assertNull(store.source(parsedLeaf.id))
                key(KeyEvent.KEYCODE_DPAD_CENTER);ready();assertNull(store.source(parsedLeaf.id));assertEquals(1,store.activeRevision(origin))
                click("打开仓库目录");ready();click("打开仓库：自有叶子");ready();focus("取消")
                key(KeyEvent.KEYCODE_DPAD_LEFT);focus("导入这些来源");key(KeyEvent.KEYCODE_DPAD_CENTER);ready()
                assertNotNull(store.source(parsedLeaf.id));assertFalse(store.source(parsedLeaf.id)!!.runtimeApproved)
                assertEquals(1,store.activeRevision(origin));assertEquals(1,store.activeRevision(leafOrigin))
                withContext(Dispatchers.Main){model!!.selectRepository(origin)};ready();focus("取消")
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                rootContent.set("""{"urls":[{"name":"自有叶子","url":"../leaf.json"},{"name":"深层目录","url":"../l1.json"}]}""")
                click("更新当前仓库");ready();focus("取消")
                assertTrue(model!!.state.value.importPreview!!.revisionDiff.any{it.contains("移除子仓引用")})
                key(KeyEvent.KEYCODE_DPAD_CENTER);assertEquals(1,store.activeRevision(origin))
                click("更新当前仓库");ready();focus("取消");key(KeyEvent.KEYCODE_DPAD_LEFT);focus("保存仓库目录");key(KeyEvent.KEYCODE_DPAD_CENTER);ready()
                assertEquals(2,store.activeRevision(origin));assertNotNull(store.source(parsedLeaf.id))
                click("修订记录");ready();click("预览修订 1");ready();focus("取消")
                assertTrue(nodes().any{it.text?.toString()=="确认恢复"})
                assertTrue(nodes().any{it.text?.toString()?.contains("4 个仓库")==true})
                assertTrue(nodes().none{it.text?.toString()?.startsWith("打开仓库：")==true})
                key(KeyEvent.KEYCODE_DPAD_CENTER);assertEquals(2,store.activeRevision(origin))
                click("预览修订 1");ready();focus("取消");delay(300);screenshot("warehouse-directory-restore.png")
                key(KeyEvent.KEYCODE_DPAD_LEFT);focus("确认恢复");key(KeyEvent.KEYCODE_DPAD_CENTER);ready()
                assertEquals(3,store.activeRevision(origin));assertEquals(rootRaw,store.readSnapshot(origin,3)!!.raw)
                assertFalse(store.source(parsedLeaf.id)!!.runtimeApproved)
                withContext(Dispatchers.Main){model!!.openSavedRepository()};ready();focus("取消")
                val aliasBefore=server.requests.size
                withContext(Dispatchers.Main){model!!.openWarehouse("别名循环","${server.url}/alias.json")};ready()
                assertEquals(aliasBefore+2,server.requests.size);assertTrue(model!!.state.value.message.contains("循环"))
                assertEquals(listOf(origin),model!!.state.value.importChain)
                withContext(Dispatchers.Main){model!!.openWarehouse("深层目录","${server.url}/l1.json")};ready()
                withContext(Dispatchers.Main){model!!.openWarehouse("二层","${server.url}/l2.json")};ready()
                val beforeDepth=server.requests.size
                withContext(Dispatchers.Main){model!!.openWarehouse("越界","${server.url}/l3.json")}
                assertEquals(beforeDepth,server.requests.size);assertTrue(model!!.state.value.message.contains("3 层"))
                assertTrue(model!!.state.value.importHasParent)
                val beforeBack=server.requests.size
                key(KeyEvent.KEYCODE_BACK);focus("打开仓库：二层")
                assertEquals("${server.url}/l1.json",model!!.state.value.importPreview!!.origin)
                assertEquals(beforeBack,server.requests.size)
                click("上一级仓库");focus("打开仓库：深层目录")
                assertEquals(origin,model!!.state.value.importPreview!!.origin)
                assertFalse(model!!.state.value.importHasParent);assertEquals(beforeBack,server.requests.size)
                assertEquals(4,model!!.state.value.importPreview!!.warehouses.size)
                // Returning discards only the child branch; revisiting it must not be mistaken for a cycle.
                withContext(Dispatchers.Main){model!!.openWarehouse("深层目录","${server.url}/l1.json");model!!.backImport()}
                ready();assertEquals("${server.url}/l1.json",model!!.state.value.importPreview!!.origin)
                assertTrue(model!!.state.value.importHasParent)
                click("上一级仓库");focus("打开仓库：深层目录")
                val beforeParentSave=server.requests.size
                withContext(Dispatchers.Main){model!!.confirmImport()};ready()
                assertEquals(beforeParentSave,server.requests.size)
                assertEquals(4,store.activeRevision(origin));assertEquals(rootRaw,store.readSnapshot(origin,4)!!.raw)
                assertEquals(0,store.activeRevision("${server.url}/l1.json"))
                withContext(Dispatchers.Main){model!!.openSavedRepository()};ready()
                withContext(Dispatchers.Main){model!!.openWarehouse("深层目录","${server.url}/l1.json")};ready()
                click("取消");assertNull(model!!.state.value.importPreview)
                withContext(Dispatchers.Main){model!!.backImport()};assertNull(model!!.state.value.importPreview)
                withContext(Dispatchers.Main){model!!.openSavedRepository()};ready()
                withContext(Dispatchers.Main){model!!.openWarehouse("深层目录","${server.url}/l1.json")};ready()
                withContext(Dispatchers.Main){model!!.page("首页");model!!.backImport()}
                assertNull(model!!.state.value.importPreview);assertTrue(model!!.state.value.importChain.isEmpty())
                withContext(Dispatchers.Main){model!!.page("来源")}
                store.writableDatabase.execSQL("UPDATE config_snapshots SET raw=raw||' ' WHERE repository_id=?",arrayOf(stableId(origin)))
                withContext(Dispatchers.Main){model!!.openSavedRepository()};ready()
                assertNull(model!!.state.value.importPreview);assertTrue(model!!.state.value.message.contains("摘要"))
                withContext(Dispatchers.Main){model!!.importUrl("${server.url}/oversized.json")};ready()
                assertNull(model!!.state.value.importPreview);assertTrue(model!!.state.value.message.contains("响应体过大"))
                assertEquals(0,store.activeRevision("${server.url}/oversized.json"))
                existing.forEach{(id,payload)->assertEquals(payload,store.source(id)!!.json().toString())}
                File(context.filesDir,"warehouse-directory-main-ui.json").writeText(JSONObject().put("status","passed")
                    .put("actualRemoteDirectorySave",true).put("cachedSelectorReadsNoNetwork",true).put("redirectBasePreserved",true)
                    .put("childRetryAfterFailureAndCancelDoesNotSave",true).put("childRequiresOwnConfirmationAndApproval",true)
                    .put("onlineDirectoryRefreshCancelAndSave",true).put("actualPureDirectoryRevisionRestoreToNewRevision",true)
                    .put("modelRejectsUnlistedAndKnownCycleBeforeRequest",true).put("redirectAliasCycleRejected",true)
                    .put("backAndUpRestoreParentWithoutNetwork",true).put("returnRestoresEnteredChildFocus",true)
                    .put("revisitChildAfterBackAllowed",true).put("busyBackIgnored",true).put("parentSaveUsesParentRaw",true)
                    .put("cancelAndPageClearParentHistory",true).put("thirdLevelCannotFetchFourth",true).put("corruptSnapshotFailsClosed",true).put("existingUserSourcesUnchanged",true)
                    .put("networkConfigFourMiBBudgetBeforeParsing",true)
                    .put("thirdPartyCodeExecuted",false).toString(2))
            }catch(failure:Throwable){screenshot("warehouse-directory-ui-failure.png");throw failure}
            finally{
                withContext(Dispatchers.Main){model?.cancel();activity?.finish()}
                listOf(origin,leafOrigin).forEach{owned->store.sources().filter{it.origin==owned}.forEach{store.deleteSource(it.id)}
                    store.writableDatabase.delete("config_snapshots","repository_id=?",arrayOf(stableId(owned)))
                    store.writableDatabase.delete("repositories","repository_id=?",arrayOf(stableId(owned)))}
                prefs.edit().apply{if(savedScope==null)remove("origin")else putString("origin",savedScope)}.commit()
            }
        }
    }
}
