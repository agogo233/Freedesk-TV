package com.freedesk.tv.youtube

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.freedesk.tv.*
import kotlinx.coroutines.*

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun YouTubeAccountsDialog(store: YouTubeAccountStore, close: () -> Unit, select: suspend (String, Boolean) -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    val accounts = remember(revision) { store.accounts() }
    val active = remember(revision) { store.activeAccountId() }
    var alias by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<YouTubeAccountProfile?>(null) }
    var editing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    fun edit(action: suspend () -> Unit) {
        if (editing) return
        editing = true
        error = ""
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message?.take(100) ?: "账号操作失败，请重试" }
            finally { revision++; editing = false }
        }
    }
    val dismiss = { if (!editing) close() }
    TvDialog(dismiss) {
        LazyColumn(Modifier.widthIn(max = 760.dp).heightIn(max = 620.dp).background(Raised).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("本机 YouTube 账号", color = Amber, fontSize = 25.sp) }
            item { Text("别名由你填写，不代表已核实的 Google 身份。每个档案独立扫码，授权、历史、搜索、队列和页面缓存分别保存。", color = Muted, fontSize = 16.sp) }
            item { TvAction("使用游客模式", Modifier.focusRequester(first), selected = active.isBlank(), enabled = active.isNotBlank() && !editing) { edit { select("", true) } } }
            items(accounts, key = { it.id }) { profile ->
                Text(profile.label + if (store.hasAuthorization(profile.id)) " · 已保存授权" else " · 需要登录", fontSize = 20.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvAction(if (profile.id == active) "当前账号" else "切换此账号", selected = profile.id == active, enabled = profile.id != active && !editing) { edit { select(profile.id, true) } }
                    TvAction("用下方别名重命名", enabled = alias.isNotBlank() && !editing) {
                        val label = alias
                        edit { withContext(Dispatchers.IO) { store.renameAccount(profile.id, label) }; alias = "" }
                    }
                    TvAction("移除账号及本机记录", enabled = !editing) { removing = profile }
                }
            }
            item { InputField(alias, { alias = it.take(24) }, "新账号别名／重命名", Modifier.fillMaxWidth()) }
            item { TvAction("添加并切换账号", enabled = accounts.size < 8 && alias.isNotBlank() && !editing) {
                val label = alias
                edit { val id = withContext(Dispatchers.IO) { store.addAccount(label) }; select(id, true) }
            } }
            if (error.isNotBlank()) item { Text(error, color = Amber, fontSize = 16.sp) }
            item { TvAction("关闭", enabled = !editing, onClick = dismiss) }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    removing?.let { profile ->
        val cancel = remember { FocusRequester() }
        TvDialog({ if (!editing) removing = null }) {
            Column(Modifier.widthIn(max = 660.dp).background(Raised).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("移除 ${profile.label}？", fontSize = 24.sp)
                Text("仅清除此档案在本机的令牌、历史、队列与偏好。不会删除 Google 账号或撤销其他设备授权；其他档案保留。", color = Muted, fontSize = 17.sp)
                TvAction(if (editing) "正在移除…" else "确认移除", enabled = !editing) {
                    edit {
                        val wasActive = withContext(Dispatchers.IO) {
                            val active = store.activeAccountId() == profile.id
                            store.removeAccount(profile.id)
                            active
                        }
                        removing = null
                        if (wasActive) select("", false)
                    }
                }
                if (error.isNotBlank()) Text(error, color = Amber)
                TvAction("取消", Modifier.focusRequester(cancel), enabled = !editing) { removing = null }
            }
        }
        LaunchedEffect(profile.id) { cancel.requestFocus() }
    }
}
