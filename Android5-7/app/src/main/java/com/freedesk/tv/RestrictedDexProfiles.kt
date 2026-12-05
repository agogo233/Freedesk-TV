package com.freedesk.tv

import org.json.JSONObject

/** Fixed reviewed execution plan; package-declared profile names are never trusted. */
internal object RestrictedDexProfiles {
    const val JPYS = "feimao-jpys-no-global-v2"
    const val JPYS_CURRENT = "feimao-jpys-no-global-v3"
    const val GZ360_CURRENT = "feimao-gz360-no-global-v1"
    const val OWNED = "owned-restricted-boundary-v1"
    private const val OWNED_ROOT = "982d1daf035d78552ba0f9067f9ca484ddc6dff8ce8562d0b2e5cc0887c044ba"
    private const val ROOT = "b169ae61cf618e7637b0687f91e594796546dc2903a6c921eed7404bdfa33007"
    private const val URL = "https://img2.tofaka.com/autoupload/f/eja2s/20261016/MmQe/0X0/PandaQ1016.png"
    private const val CURRENT_ROOT = "6147c81ecbb15a9d77bc606f57382aa0d0434c3da255da8113350d25135c88c2"
    private const val CURRENT_URL = "https://img2.tofaka.com/autoupload/f/eja2s/20261018/jgAC/0X0/PandaQ261018.png"
    private const val ENTRY = "com.github.catvod.spider.Jpys"
    fun deniedClasses(profile: String): Set<String> = when (profile) {
        JPYS, JPYS_CURRENT, GZ360_CURRENT -> setOf("com.github.catvod.spider.GoProxy", "com.github.catvod.spider.merge.G.a")
        OWNED -> setOf("com.github.catvod.spider.FreedeskBoundaryFixture\$Denied")
        else -> error("未知受限DEX档案")
    }
    fun identify(sha256: String, className: String): String = when {
        sha256 == ROOT && className == ENTRY -> JPYS
        sha256 == CURRENT_ROOT && className == ENTRY -> JPYS_CURRENT
        sha256 == CURRENT_ROOT && className == "com.github.catvod.spider.Gz360" -> GZ360_CURRENT
        sha256 == OWNED_ROOT && className == "com.github.catvod.spider.FreedeskBoundaryFixture" -> OWNED
        else -> ""
    }
    fun policyTag(source: Source): String = if (matchesJpysSource(source)) {
        if (RuntimeReference.from(source).url == CURRENT_URL) JPYS_CURRENT else JPYS
    } else if (matchesGz360Source(source)) GZ360_CURRENT else if (source.kind == 3 &&
        source.siteKey == "owned-restricted" && source.url == "csp_FreedeskBoundaryFixture" && source.spider == "https://example.org/owned-boundary.jar") OWNED else ""
    fun matchesSource(source: Source): Boolean = policyTag(source).isNotEmpty()
    private fun matchesJpysSource(source: Source): Boolean = source.kind == 3 && source.siteKey == "csp_Jpys" &&
        source.url in setOf("csp_Jpys", "class:$ENTRY") && runCatching {
            val reference = RuntimeReference.from(source)
            reference.url in setOf(URL, CURRENT_URL) && JSONObject(source.siteConfig).opt("ext") == "https://y2s52n7.com"
        }.getOrDefault(false)
    private fun matchesGz360Source(source: Source): Boolean = source.kind == 3 && source.siteKey == "csp_Gz360" &&
        source.url in setOf("csp_Gz360", "class:com.github.catvod.spider.Gz360") && runCatching {
            val extension = JSONObject(source.siteConfig.ifBlank { "{}" }).opt("ext")
            RuntimeReference.from(source).url == CURRENT_URL && (extension == null || extension == JSONObject.NULL || extension == "")
        }.getOrDefault(false)
    fun validate(source: Source, inspection: RuntimeInspection) {
        require(inspection.restrictedDexExecutable && inspection.restrictedDexProfile == policyTag(source) && matchesSource(source) &&
            identify(inspection.sha256, RuntimeReference.from(source).className) == inspection.restrictedDexProfile) {
            "此受限DEX档案的入口、运行包摘要、地址或扩展参数不匹配"
        }
    }
}
