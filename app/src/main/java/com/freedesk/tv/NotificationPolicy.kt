package com.freedesk.tv

internal const val FLOATING_TOAST_DURATION_MS = 2_200L
internal const val TOP_BANNER_DURATION_MS = 1_800L

/** 过滤常规操作成功态与列表态冗余轻提示，仅保留异常、警告与待用户确认提示。 */
internal fun shouldShowFloatingToast(message: String): Boolean {
    val text = message.trim()
    if (text.isEmpty()) return false
    val routineSuccessPrefixes = listOf(
        "已切换内容仓库", "已停用", "已启用", "已取消搜索", "已批准", "已批量批准", "已一键批量批准",
        "已撤销运行包", "已恢复 ", "已保存目录", "已添加", "已重绑", "已绑定所选曲目",
        "已挂载外挂字幕", "已重新读取", "已重新抓取", "已停止手机远程助手", "已执行「",
        "诊断已导出", "已加入 ", "检测到同目录字幕",
    )
    val criticalWarningKeywords = listOf(
        "失败", "错误", "超时", "无法", "不能", "不可用", "无效",
        "未通过", "未开启", "未安装", "未找到", "未返回", "请确认", "请重新",
        "请检查", "已失效", "已变化", "冲突", "受限", "门控", "警告", "另有",
    )
    if (criticalWarningKeywords.any { it in text }) return true
    return routineSuccessPrefixes.none { text.startsWith(it) }
}
