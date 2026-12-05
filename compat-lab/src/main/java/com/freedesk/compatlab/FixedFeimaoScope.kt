package com.freedesk.compatlab

/** Prepared research scope only. Adding this pin does not grant human execution consent. */
internal object FixedFeimaoScope {
    const val CONFIG_URL = "http://xn--z7x900a.net/tv"
    const val CONFIG_SHA = "aaf42a0c8b969e9574c6cbcc3a8e681080043089181ee2dc9275f0154e0aba22"
    const val RUNTIME_URL = "https://img2.tofaka.com/autoupload/f/eja2s/20261016/MmQe/0X0/PandaQ1016.png"
    const val ROOT_SHA = "b169ae61cf618e7637b0687f91e594796546dc2903a6c921eed7404bdfa33007"
    const val CURRENT_CONFIG_SHA = "1fc5356cf5653c093ed240fe5b0c61b46945a211842b3fdbbbb03936525db48c"
    const val CURRENT_RUNTIME_URL = "https://img2.tofaka.com/autoupload/f/eja2s/20261018/jgAC/0X0/PandaQ261018.png"
    const val CURRENT_ROOT_SHA = "6147c81ecbb15a9d77bc606f57382aa0d0434c3da255da8113350d25135c88c2"
    fun knownConfig(hash: String) = hash == CONFIG_SHA || hash == CURRENT_CONFIG_SHA
    fun matches(site: LabSite, keyword: String): Boolean =
        (site.runtime == RUNTIME_URL && site.configHash == CONFIG_SHA || site.runtime == CURRENT_RUNTIME_URL && site.configHash == CURRENT_CONFIG_SHA) &&
        keyword in setOf("斯图尔特未能拯救世界", "庆余年") && when (site.key) {
            "csp_Jpys" -> site.className == "com.github.catvod.spider.Jpys" && site.ext == "https://y2s52n7.com"
            "csp_Gz360" -> site.className == "com.github.catvod.spider.Gz360" && site.ext.isEmpty()
            else -> false
        }
}
