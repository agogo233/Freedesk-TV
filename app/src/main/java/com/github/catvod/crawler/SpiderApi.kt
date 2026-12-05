package com.github.catvod.crawler

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import com.github.catvod.Proxy
import com.google.gson.JsonArray
import java.net.URLEncoder
import java.util.Base64

/** TVBox host ABI, independently implemented with the host's bounded HTTP/redirect policy. */
open class SpiderApi @JvmOverloads constructor(private val context: Context? = null) {
    open fun getAddress(local: Boolean): String {
        val host = if (local || Proxy.getLanHost().isBlank()) "127.0.0.1" else Proxy.getLanHost()
        return "http://$host:${getPort()}/"
    }
    open fun getPort(): String = Proxy.getPort().also { check(it > 0) { "Source proxy is not active" } }.toString()
    open fun log(message: String?) = SpiderDebug.log(message)
    open fun getScreenOrientation(): Int = when (context?.resources?.configuration?.orientation) {
        Configuration.ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        Configuration.ORIENTATION_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    open fun multiReq(array: JsonArray): String = CatVodRequests.execute(array)
    open fun webParse(url: String, flag: String?): String {
        val target = CatVodHttp.httpUrl(url)
        require(target.length <= 16 * 1024 && flag.orEmpty().length <= 512)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(target.toByteArray(Charsets.UTF_8))
        return "proxy://go=SuperParse&flag=${URLEncoder.encode(flag.orEmpty(), "UTF-8")}&url=$encoded"
    }
}
