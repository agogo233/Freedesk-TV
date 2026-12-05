package com.freedesk.tv

import android.content.Context
import java.lang.reflect.Modifier

/** One initialization contract for the recorded package's declared entries. */
internal object EggpDexProfile {
    const val ID = "eggp-guazi-application-v1"
    const val PACKAGE = "eggp-application-package-v2"
    const val ROOT_SHA = "ea4b41508b55c6bbb04628dc35634a565c1a1fda6f4226e85e810ed01bc5d65b"
    const val RUNTIME_URL = "http://47.120.41.246:8025/vip/jar/lubin.php"
    private const val ENTRY = "com.github.catvod.spider.Gz360"
    // BEGIN DECLARED ENTRIES
    private val entries = mapOf(
        "com.github.catvod.spider.App99" to setOf("剧圈99"),
        "com.github.catvod.spider.AppDrama" to setOf("华谊", "天堂", "苹果"),
        "com.github.catvod.spider.AppRJ" to setOf("热播影视"),
        "com.github.catvod.spider.Bili" to setOf("初中课堂", "小学课堂", "少儿教育", "高中教育"),
        "com.github.catvod.spider.Config" to setOf("配置中心"),
        "com.github.catvod.spider.Duboku" to setOf("独播影视"),
        "com.github.catvod.spider.Gz360" to setOf("瓜子影视"),
        "com.github.catvod.spider.Ikanbot" to setOf("爱看机器人"),
        "com.github.catvod.spider.JianPian" to setOf("荐片"),
        "com.github.catvod.spider.LocalFile" to setOf("本地"),
        "com.github.catvod.spider.PanWebShare" to setOf("多多", "快映", "木偶", "至臻", "虎斑"),
        "com.github.catvod.spider.Push" to setOf("push_agent"),
        "com.github.catvod.spider.ShuangXing" to setOf("双星"),
        "com.github.catvod.spider.TingShijie" to setOf("世界听书"),
    )
    // END DECLARED ENTRIES

    fun identify(sha256: String, className: String): String = if (sha256 == ROOT_SHA && className in entries) {
        if (className == ENTRY) ID else PACKAGE
    } else ""

    fun policyTag(source: Source): String = if (source.kind == 3) runCatching {
        val reference = RuntimeReference.from(source)
        if (reference.url == RUNTIME_URL && source.siteKey in entries[reference.className].orEmpty())
            identify(ROOT_SHA, reference.className) else ""
    }.getOrDefault("") else ""

    fun validate(source: Source, inspection: RuntimeInspection) {
        val reference = RuntimeReference.from(source)
        val policy = policyTag(source)
        require(policy.isNotEmpty() && inspection.eggpDexExecutable && inspection.eggpDexProfile == policy &&
            identify(inspection.sha256, reference.className) == policy) { "eggp 初始化档案的站点、地址或运行包不匹配" }
    }

    fun bindApplication(loader: ClassLoader, context: Context) {
        // The unchanged archive's native process helper runs only at targetSdk < 29.
        // Enforce that precondition even if a future app build lowers its target.
        require(context.applicationInfo.targetSdkVersion >= 29) { "此初始化档案要求 targetSdk 至少为29" }
        val init = loader.loadClass("com.github.catvod.spider.Init")
        require(init.classLoader === loader) { "初始化类并非来自已审核运行包" }
        val fields = init.declaredFields.filter { !Modifier.isStatic(it.modifiers) && Context::class.java.isAssignableFrom(it.type) }
        require(fields.size == 1) { "初始化 Application 字段不匹配" }
        fields.single().apply { isAccessible = true }.set(init.getMethod("get").invoke(null), context.applicationContext)
        // Each entry owns its own initialization. Gz360 calls Init.init itself; the host
        // must not add a second package-init call. No code or identity checks are patched.
    }
}
