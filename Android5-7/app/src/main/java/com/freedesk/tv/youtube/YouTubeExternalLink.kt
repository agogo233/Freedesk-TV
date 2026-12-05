package com.freedesk.tv.youtube

/** Google TV may expose this no-op browser stub as the default HTTPS handler. */
internal const val YOUTUBE_BROWSER_STUB_PACKAGE = "com.google.android.tv.frameworkpackagestubs"

/** Returns a user-facing reason when the system cannot open a YouTube link in a real app. */
internal fun youtubeExternalHandlerProblem(packageName: String?): String? = when {
    packageName.isNullOrBlank() -> "没有检测到可用的 YouTube 应用或浏览器，请安装并启用后重试"
    packageName == YOUTUBE_BROWSER_STUB_PACKAGE -> "电视系统只提供浏览器占位组件，请安装并启用可用浏览器或 YouTube 应用"
    else -> null
}
