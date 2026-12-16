package com.freedesk.tv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Original 24-unit rounded outline artwork, shared by Compose and native file dialogs. */
enum class ActionGlyph(val outline: String) {
    HOME("M3 10 L12 3 L21 10 V21 H15 V15 H9 V21 H3 Z"),
    FILM("M3 3 H21 V21 H3 Z M3 8 H21 M3 16 H21 M8 3 V8 M16 3 V8 M8 16 V21 M16 16 V21"),
    LIVE("M3 7 H21 V21 H3 Z M8 2 L12 6 L16 2 M10 11 L15 14 L10 17 Z"),
    YOUTUBE("M3 5 H21 V19 H3 Z M10 9 L16 12 L10 15 Z"),
    MUSIC("M9 18 V5 L21 3 V16 M9 9 L21 7 M9 18 A3 2 0 1 1 3 18 A3 2 0 1 1 9 18 M21 16 A3 2 0 1 1 15 16 A3 2 0 1 1 21 16"),
    SEARCH("M17 10 A7 7 0 1 1 3 10 A7 7 0 1 1 17 10 M15 15 L22 22"),
    USER("M16 7 A4 4 0 1 1 8 7 A4 4 0 1 1 16 7 M3 21 C3 12 21 12 21 21 Z"),
    SOURCES("M3 3 H10 V10 H3 Z M14 3 H21 V10 H14 Z M3 14 H10 V21 H3 Z M14 14 H21 V21 H14 Z"),
    SETTINGS("M12 2 V5 M12 19 V22 M2 12 H5 M19 12 H22 M5 5 L7 7 M17 17 L19 19 M5 19 L7 17 M17 7 L19 5 M19 12 A7 7 0 1 1 5 12 A7 7 0 1 1 19 12 M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12"),
    PLAY("M7 3 L21 12 L7 21 Z"), PAUSE("M6 3 H9 V21 H6 Z M15 3 H18 V21 H15 Z"),
    STOP("M5 5 H19 V19 H5 Z"),
    DISABLE("M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 M6 6 L18 18"),
    MIC("M15 6 A3 3 0 0 0 9 6 V11 A3 3 0 0 0 15 11 Z M6 11 A6 6 0 0 0 18 11 M12 17 V21 M8 21 H16"),
    REWIND("M12 5 L3 12 L12 19 Z M22 5 L13 12 L22 19 Z"),
    FORWARD("M2 5 L11 12 L2 19 Z M12 5 L21 12 L12 19 Z"),
    PREVIOUS("M4 3 V21 M20 4 L7 12 L20 20 Z"), NEXT("M20 3 V21 M4 4 L17 12 L4 20 Z"),
    EPISODES("M8 5 H22 M8 12 H22 M8 19 H22 M2 5 H3 M2 12 H3 M2 19 H3"),
    LINK("M9 15 L15 9 M9 8 L12 5 C18 -1 25 6 19 12 L16 15 M15 16 L12 19 C6 25 -1 18 5 12 L8 9"),
    SUBTITLE("M3 4 H21 V20 H3 Z M11 9 H7 V15 H11 M19 9 H15 V15 H19"),
    AUDIO("M12 3 V21 M8 7 V17 M4 10 V14 M16 6 V18 M20 9 V15"),
    FULLSCREEN("M8 3 H3 V8 M16 3 H21 V8 M3 16 V21 H8 M21 16 V21 H16"),
    ASPECT("M2 5 H22 V19 H2 Z M6 8 H18 V16 H6 Z"),
    SPEED("M4 20 A10 10 0 1 1 20 20 M12 14 L18 7 M5 12 H6 M12 4 V5 M18 12 H19"),
    VOLUME("M3 9 H7 L13 4 V20 L7 15 H3 Z M17 8 Q22 12 17 16 M19 4 Q28 12 19 20"),
    MUTE("M3 9 H7 L13 4 V20 L7 15 H3 Z M17 9 L23 15 M23 9 L17 15"),
    STAR("M12 2 L15 8 L22 9 L17 14 L18 22 L12 18 L6 22 L7 14 L2 9 L9 8 Z"),
    HISTORY("M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 M12 6 V12 L16 15"),
    FOLDER("M2 6 V21 H22 V6 H12 L9 3 H2 Z"),
    NETWORK("M8 2 H16 V8 H8 Z M12 8 V13 M4 13 H20 M4 13 V17 M20 13 V17 M1 17 H7 V23 H1 Z M17 17 H23 V23 H17 Z"),
    IMPORT("M3 12 V21 H21 V12 M12 2 V16 M7 11 L12 16 L17 11"),
    EXPORT("M3 12 V21 H21 V12 M12 16 V2 M7 7 L12 2 L17 7"),
    REFRESH("M20 7 A9 9 0 0 0 4 6 M20 2 V7 H15 M4 17 A9 9 0 0 0 20 18 M4 22 V17 H9"),
    DATABASE("M3 6 C3 0 21 0 21 6 C21 12 3 12 3 6 V18 C3 24 21 24 21 18 V6 M3 12 C3 18 21 18 21 12"),
    FILTER("M2 3 H22 L15 11 V20 L9 23 V11 Z"),
    SORT("M3 5 H14 M3 12 H11 M3 19 H8 M18 3 V22 M14 18 L18 22 L22 18"),
    QR("M2 2 H9 V9 H2 Z M15 2 H22 V9 H15 Z M2 15 H9 V22 H2 Z M15 15 H18 V18 H22 V22 H15 Z"),
    LOGIN("M13 3 H22 V21 H13 M2 12 H17 M12 7 L17 12 L12 17"),
    LOGOUT("M11 3 H2 V21 H11 M7 12 H22 M17 7 L22 12 L17 17"),
    BACK("M21 12 H3 M10 5 L3 12 L10 19"),
    DOWNLOAD("M3 18 V22 H21 V18 M12 2 V16 M7 11 L12 16 L17 11"),
    DELETE("M3 6 H21 M9 6 V2 H15 V6 M5 6 L6 22 H18 L19 6 M10 10 V18 M14 10 V18"),
    CLOSE("M5 5 L19 19 M19 5 L5 19"), CHECK("M3 12 L9 18 L21 5"),
    PLUS("M12 3 V21 M3 12 H21"), MINUS("M3 12 H21"),
    UP("M5 16 L12 8 L19 16"), DOWN("M5 8 L12 16 L19 8"),
    INFO("M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 M12 11 V18 M12 6 V7"),
    EDIT("M4 16 L16 4 L21 9 L9 21 H4 Z M13 7 L18 12"),
    SAVE("M3 3 H18 L22 7 V22 H3 Z M7 3 V10 H17 V3 M7 22 V15 H17 V22"),
    RESTORE("M3 9 A9 9 0 1 1 4 18 M3 2 V9 H10 M12 7 V13 L16 16"),
    SHUFFLE("M2 5 H6 L18 19 H22 M18 15 L22 19 L18 23 M2 19 H6 L18 5 H22 M18 1 L22 5 L18 9"),
    REPEAT("M4 8 H21 M17 4 L21 8 L17 12 M20 16 H3 M7 12 L3 16 L7 20"),
    LYRICS("M4 2 H20 V22 H4 Z M8 7 H16 M8 12 H16 M8 17 H13"),
    EQUALIZER("M5 2 V22 M12 2 V22 M19 2 V22 M2 8 H8 M9 16 H15 M16 7 H22"),
    IMAGE("M2 3 H22 V21 H2 Z M2 17 L8 10 L15 17 L18 13 L22 17 M18 7 H18.1"),
    CAMERA("M2 6 H7 L9 3 H15 L17 6 H22 V21 H2 Z M17 13 A5 5 0 1 1 7 13 A5 5 0 1 1 17 13"),
    PIP("M2 3 H22 V21 H2 Z M12 12 H20 V19 H12 Z"),
    DISPLAY("M2 3 H22 V18 H2 Z M8 23 H16 M12 18 V23"),
    SUN("M17 12 A5 5 0 1 1 7 12 A5 5 0 1 1 17 12 M12 1 V4 M12 20 V23 M1 12 H4 M20 12 H23 M4 4 L6 6 M18 18 L20 20 M4 20 L6 18 M18 6 L20 4"),
    LOCK("M4 10 H20 V22 H4 Z M7 10 V6 A5 5 0 0 1 17 6 V10 M12 14 V18"),
    OPEN("M3 12 H21 M14 5 L21 12 L14 19");

    internal val drawingPath by lazy { PathParser().parsePathString(outline).toPath() }
}

private val navigationGlyphs = mapOf("首页" to ActionGlyph.HOME, "影视" to ActionGlyph.FILM, "直播" to ActionGlyph.LIVE,
    "浏览影视" to ActionGlyph.FILM, "浏览直播" to ActionGlyph.LIVE,
    "YouTube" to ActionGlyph.YOUTUBE, "音乐" to ActionGlyph.MUSIC, "搜索" to ActionGlyph.SEARCH,
    "我的" to ActionGlyph.USER, "来源" to ActionGlyph.SOURCES, "设置" to ActionGlyph.SETTINGS)
private val episodeGlyphLabel = Regex("^第[0-9]+集")
private val actionGlyphStroke = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** Labels remain the accessible action name; data labels never determine application behavior. */
fun actionGlyph(text: String): ActionGlyph {
    val label = text.trim().removePrefix("▶ ")
    navigationGlyphs[label]?.let { return it }
    fun has(vararg words: String) = words.any { label.contains(it, true) }
    return when {
        has("全屏") -> ActionGlyph.FULLSCREEN
        has("上一级", "上级目录") -> ActionGlyph.UP
        has("返回") -> ActionGlyph.BACK
        has("取消", "关闭", "放弃") -> ActionGlyph.CLOSE
        has("撤销", "恢复", "重置") -> ActionGlyph.RESTORE
        has("删除", "移除", "清除", "清空") -> ActionGlyph.DELETE
        has("二维码", "扫码", "配对") -> ActionGlyph.QR
        has("退出", "注销") -> ActionGlyph.LOGOUT
        has("授权", "登录", "验证") -> ActionGlyph.LOGIN
        has("导入", "推送", "添加配置") -> ActionGlyph.IMPORT
        has("导出", "迁移包") -> ActionGlyph.EXPORT
        has("截图") -> ActionGlyph.CAMERA
        has("画中画") -> ActionGlyph.PIP
        has("暂停") -> ActionGlyph.PAUSE
        has("快退", "后退") -> ActionGlyph.REWIND
        has("快进", "前进") -> ActionGlyph.FORWARD
        has("上一", "上集") -> ActionGlyph.PREVIOUS
        has("下一", "下集") -> ActionGlyph.NEXT
        has("选集", "剧集", "分段") || episodeGlyphLabel.containsMatchIn(label) -> ActionGlyph.EPISODES
        has("歌词", "LRC") -> ActionGlyph.LYRICS
        has("均衡", "频段", "低音") -> ActionGlyph.EQUALIZER
        has("封面", "图片", "专辑") -> ActionGlyph.IMAGE
        has("字幕") -> ActionGlyph.SUBTITLE
        has("音轨", "声道") -> ActionGlyph.AUDIO
        has("静音") -> ActionGlyph.MUTE
        has("音量") -> ActionGlyph.VOLUME
        has("倍速", "速度", "测速") -> ActionGlyph.SPEED
        has("画幅", "比例", "拉伸") -> ActionGlyph.ASPECT
        has("语音") -> ActionGlyph.MIC
        has("播放", "续播", "试播") -> ActionGlyph.PLAY
        has("停用", "禁用") -> ActionGlyph.DISABLE
        has("停止") -> ActionGlyph.STOP
        has("收藏") -> ActionGlyph.STAR
        has("历史", "最近") -> ActionGlyph.HISTORY
        has("仓库") -> ActionGlyph.DATABASE
        has("线路", "解析器", "链接") -> ActionGlyph.LINK
        has("刷新", "重新", "重试", "重抓", "核查") -> ActionGlyph.REFRESH
        has("筛选", "过滤", "不限", "全部") -> ActionGlyph.FILTER
        has("排序", "正序", "倒序") -> ActionGlyph.SORT
        has("随机") -> ActionGlyph.SHUFFLE
        has("循环", "顺序") -> ActionGlyph.REPEAT
        has("目录", "文件夹", "本地", "选择器", "文件") -> ActionGlyph.FOLDER
        has("局域网", "SMB", "WebDAV", "NAS", "网络", "DNS") -> ActionGlyph.NETWORK
        has("下载", "更新包") -> ActionGlyph.DOWNLOAD
        has("亮度", "背景") -> ActionGlyph.SUN
        has("显示", "分辨率", "字体", "界面", "主题") -> ActionGlyph.DISPLAY
        has("说明", "诊断", "关于", "信息", "知道了") -> ActionGlyph.INFO
        has("编辑", "修改", "自定义", "绑定", "输入") -> ActionGlyph.EDIT
        has("保存") -> ActionGlyph.SAVE
        has("确认", "确定", "应用", "启用", "选择") -> ActionGlyph.CHECK
        has("添加", "加入", "新建", "提高", "增加") -> ActionGlyph.PLUS
        has("降低", "减少") -> ActionGlyph.MINUS
        else -> ActionGlyph.OPEN
    }
}

@Composable
internal fun ActionIcon(glyph: ActionGlyph, tint: Color, modifier: Modifier = Modifier) {
    val path = glyph.drawingPath
    Canvas(modifier.size(24.dp)) {
        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
            drawPath(path, tint, style = actionGlyphStroke)
        }
    }
}

internal fun android.app.AlertDialog.Builder.showWithActionIcons(): android.app.AlertDialog = show().also { dialog ->
    for (which in intArrayOf(-1, -2, -3)) dialog.getButton(which)?.let { button ->
        val glyph = actionGlyph(button.text.toString())
        if (glyph == ActionGlyph.OPEN) return@let
        val icon = object : android.graphics.drawable.Drawable() {
            val path = androidx.core.graphics.PathParser.createPathFromPathData(glyph.outline)!!
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE; strokeWidth = 1.8f
                strokeCap = android.graphics.Paint.Cap.ROUND; strokeJoin = android.graphics.Paint.Join.ROUND
                color = button.currentTextColor
            }
            override fun draw(canvas: android.graphics.Canvas) {
                val save = canvas.save(); canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                canvas.scale(bounds.width() / 24f, bounds.height() / 24f); canvas.drawPath(path, paint); canvas.restoreToCount(save)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Deprecated in Android") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            override fun getIntrinsicWidth() = (24 * button.resources.displayMetrics.density).toInt()
            override fun getIntrinsicHeight() = intrinsicWidth
        }
        button.compoundDrawablePadding = (8 * button.resources.displayMetrics.density).toInt()
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
    }
}
