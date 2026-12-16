package com.github.catvod.crawler

import android.content.Context
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Independently implemented basic CatVod JVM ABI. Extensions fail explicitly. */
open class Spider {
    @JvmField var siteKey: String? = null
    protected var hostApi: SpiderApi? = null
    open fun initApi(api: SpiderApi) { hostApi = api }
    open fun init(context: Context) { mContext = context }
    open fun init(context: Context, extend: String) = init(context)
    open fun homeContent(filter: Boolean): String = unsupported()
    open fun homeVideoContent(): String = ""
    open fun categoryContent(tid: String, pg: String, filter: Boolean, extend: HashMap<String, String>): String = unsupported()
    open fun detailContent(ids: List<String>): String = unsupported()
    open fun searchContent(key: String, quick: Boolean): String = unsupported()
    open fun searchContent(key: String, quick: Boolean, pg: String): String = searchContent(key, quick)
    open fun playerContent(flag: String, id: String, vipFlags: List<String>): String = unsupported()
    open fun isVideoFormat(url: String): Boolean = false
    open fun manualVideoCheck(): Boolean = false
    open fun liveContent(url: String): String = unsupported()
    open fun localProxy(params: Map<String, String>): Array<Any> = unsupported()
    open fun proxyLocal(params: Map<String, String>): Array<Any> = localProxy(params)
    open fun proxy(params: Map<String, String>): Array<Any> = proxyLocal(params)
    open fun action(action: String): String = unsupported()
    open fun cancelByTag() {}
    open fun destroy() {}
    private fun unsupported(): Nothing = throw UnsupportedOperationException("CatVod method not implemented by this source/profile")
    companion object {
        @JvmField protected var mContext: Context? = null
        private val sharedPool = okhttp3.ConnectionPool(24, 3, TimeUnit.MINUTES)
        private val http = OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            })
            .dns(com.freedesk.tv.Ipv4FirstDns)
            .retryOnConnectionFailure(true)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
        @JvmStatic fun safeDns(): Dns = com.freedesk.tv.Ipv4FirstDns
        @JvmStatic fun client(): OkHttpClient = http
    }
}
