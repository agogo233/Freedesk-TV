package com.freedesk.compatlab

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import org.json.JSONObject

/** No intent/extras/autostart execution entry. Every runtime search requires visible hash-specific consent. */
class LabActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val workerThread = android.os.HandlerThread("source-calls").apply { start() }
    private val worker = Handler(workerThread.looper)
    private val watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private var sites = emptyList<LabSite>()
    private lateinit var site: Spinner
    private lateinit var status: TextView
    private lateinit var query: EditText
    private lateinit var load: Button
    private lateinit var inspect: Button
    private var prepared: LabRuntime.Prepared? = null
    private fun message(text: String) { main.post { if (!isDestroyed) status.text = text } }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 16) }
        column.addView(TextView(this).apply { text = "独立兼容调试 · 独立应用数据 · 不是正式播放器"; textSize = 20f })
        column.addView(TextView(this).apply { text = "只核查指定配置。读取/预检不加载运行包。执行搜索需再次确认摘要；样本可能启动线程和额外网络请求。结束后选择退出。" })
        val selfCheck = Button(this).apply { text = "自检宿主引擎" }; column.addView(selfCheck)
        val config = Spinner(this).apply { adapter = ArrayAdapter(this@LabActivity, android.R.layout.simple_spinner_dropdown_item, listOf("tv.json", "newwex.json", "肥猫 · 金牌/瓜子固定实验")) }
        column.addView(config)
        load = Button(this).apply { text = "读取配置" }; column.addView(load)
        site = Spinner(this); column.addView(site)
        query = EditText(this).apply { setSingleLine(); setText("斯图尔特未能拯救世界") }; column.addView(query)
        inspect = Button(this).apply { text = "预检所选站点"; isEnabled = false }; column.addView(inspect)
        val run = Button(this).apply { text = "核对摘要并申请运行一次搜索"; isEnabled = false }; column.addView(run)
        column.addView(Button(this).apply { text = "退出并结束所有调试线程"; setOnClickListener { android.os.Process.killProcess(android.os.Process.myPid()) } })
        status = TextView(this).apply { text = "尚未读取配置，未执行任何第三方运行包" }; column.addView(status)
        setContentView(ScrollView(this).apply { addView(column) })
        selfCheck.setOnClickListener {
            selfCheck.isEnabled = false
            val deadline = watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 10, java.util.concurrent.TimeUnit.SECONDS)
            worker.post {
                try {
                    com.whl.quickjs.android.QuickJSLoader.init()
                    val context = com.whl.quickjs.wrapper.QuickJSContext.create()
                    val value = try { context.evaluate("'宿主JNI:' + (40 + 2)") } finally { context.destroy() }
                    check(value == "宿主JNI:42")
                    java.io.File(filesDir, "host-self-check.json").writeText(JSONObject().put("status", "passed")
                        .put("result", value).put("wrapperVersion", "3.2.3").put("uid", android.os.Process.myUid())
                        .put("userDynamicRuntimesExecuted", 0).toString(2))
                    message("宿主引擎自检通过 · JNI:42 · 未加载来源运行包")
                } catch (failure: Throwable) { message("宿主引擎自检失败：${failure.javaClass.simpleName}") }
                finally { deadline.cancel(false); main.post { selfCheck.isEnabled = true } }
            }
        }
        load.setOnClickListener {
            val index = config.selectedItemPosition; load.isEnabled = false; inspect.isEnabled = false; run.isEnabled = false; prepared = null
            worker.post {
                try {
                    sites = LabRuntime.sites(index)
                    main.post {
                        site.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sites.map { it.name })
                        site.setSelection(sites.indexOfFirst { it.className == "com.github.catvod.spider.Duboku" }.coerceAtLeast(0))
                        inspect.isEnabled = sites.isNotEmpty(); status.text = "已读取 ${sites.size} 个动态站点，未执行运行包"
                    }
                } catch (error: Throwable) { message("配置读取失败：${error.javaClass.simpleName}") }
                finally { main.post { load.isEnabled = true } }
            }
        }
        inspect.setOnClickListener {
            val chosen = sites.getOrNull(site.selectedItemPosition) ?: return@setOnClickListener
            inspect.isEnabled = false; run.isEnabled = false; prepared = null
            worker.post {
                try {
                    val result = LabRuntime.prepare(chosen); prepared = result
                    main.post { status.text = "已预检 ${chosen.name}\nSHA-256：${result.sha256}\n配置摘要：${chosen.configHash}\n站点key：${chosen.key}\n尚未加载该运行包的类或原生库"; run.isEnabled = true }
                } catch (error: Throwable) {
                    message(if (error is LabHttpFailure) "运行包下载返回 HTTP ${error.status}，未加载运行包" else
                        "预检失败：${error.javaClass.simpleName}，摘要变化或响应不符合固定样本")
                }
                finally { main.post { inspect.isEnabled = true } }
            }
        }
        run.setOnClickListener {
            val sample = prepared ?: return@setOnClickListener
            val keyword = query.text.toString().trim()
            if (keyword.isBlank() || keyword.length > 128) { message("请输入不超过128字的搜索词"); return@setOnClickListener }
            val repetitions = if (FixedSearchProbe.matches(sample, keyword)) 2 else 1
            AlertDialog.Builder(this).setTitle("允许此样本运行搜索验证？")
                .setMessage("站点：${sample.site.name}\n入口：${sample.site.className}\n根摘要：${sample.sha256}\n配置摘要：${sample.site.configHash}\n搜索词：$keyword\n搜索次数：$repetitions · 相同关键词第一页 · 合计限时30秒\n\n将加载第三方 DEX/可能的原生库与保护层。完整二级执行图尚未核查；仅在独立调试应用内执行，不能据此批准主软件执行。")
                .setNegativeButton("取消", null).setPositiveButton("允许此次调试") { _, _ ->
                    run.isEnabled = false; inspect.isEnabled = false; load.isEnabled = false
                    var phase = "开始"
                    watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 30, java.util.concurrent.TimeUnit.SECONDS)
                    worker.post {
                        try {
                            val result = LabRuntime.search(this, sample, keyword, repetitions) { phase = it; message(it) }
                            java.io.File(filesDir, "last-result.json").writeText(result.toString(2))
                            message(if (result.optString("status") == "returned-empty")
                                "站点返回空字符串，未取得搜索结果；不代表搜索或播放通过。报告已保存，5秒后自动结束调试"
                                else "搜索调用完成（不代表播放通过）\n${result.optJSONArray("titles")}\n报告已保存，5秒后自动结束调试")
                        } catch (error: Throwable) {
                            val failures = generateSequence(error) { it.cause }.take(6).toList()
                            val report = JSONObject().put("status", "failed").put("stage", phase).put("runtimeSha256", sample.sha256)
                                .put("configSha256", sample.site.configHash).put("siteClass", sample.site.className)
                                .put("exceptionTypes", org.json.JSONArray(failures.map { it.javaClass.name }))
                                .put("frames", org.json.JSONArray(failures.last().stackTrace.take(12).map { "${it.className}.${it.methodName}:${it.lineNumber}" }))
                            java.io.File(filesDir, "last-result.json").writeText(report.toString(2))
                            message("失败阶段：$phase\n${failures.map { it.javaClass.simpleName }}\n未记录异常原文或私有请求头；请退出结束调试")
                        } finally {
                            // Keep the absolute 30-second process deadline, including post-result threads.
                            watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 5, java.util.concurrent.TimeUnit.SECONDS)
                        }
                    }
                }.create().also { dialog ->
                    dialog.show()
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
                        isFocusableInTouchMode = true
                        requestFocus()
                    }
                }
        }
    }
    override fun onDestroy() {
        worker.removeCallbacksAndMessages(null); workerThread.quitSafely(); watchdog.shutdownNow(); super.onDestroy()
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}
