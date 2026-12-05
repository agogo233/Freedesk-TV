package com.freedesk.tv

/** Fixed complete root plus declared site/key pairs; no package-supplied execution claims. */
internal object ProtectedDexProfiles {
    const val NEWWEX = "newwex-protected-v1"
    const val ROOT_SHA = "3fc5cfd4cb2d9eaa30dc7e0da13aaf4cdfc27a6e4d3df2e42560258441cc57ff"
    const val RUNTIME_URL = "http://oss4liview.moji.com/thd_file/2026/10/17/5e08f8d3205a77afbac8474bb5982bfe.jpg"
    // Recorded configuration SHA256 cea30b...; 99 declarations, grouped by wrapper class.
    private val entries = mapOf(
        "com.github.catvod.spider.AListGuard" to setOf("AList"),
        "com.github.catvod.spider.AiNewDuoDuoGuard" to setOf("AiNewDuoDuo"),
        "com.github.catvod.spider.AiNewGuanYingGuard" to setOf("AiNewGuanYing"),
        "com.github.catvod.spider.AiNewHuBanGuard" to setOf("AiNewHuBan"),
        "com.github.catvod.spider.AiNewHuaJuanGuard" to setOf("花卷"),
        "com.github.catvod.spider.AiNewJuTouGuard" to setOf("AiNewJuTou"),
        "com.github.catvod.spider.AiNewKuaiYingGuard" to setOf("AiNewKuaiYing"),
        "com.github.catvod.spider.AiNewLaBiGuard" to setOf("AiNewLaBi"),
        "com.github.catvod.spider.AiNewLibvioGuard" to setOf("AiNewLibvio"),
        "com.github.catvod.spider.AiNewMuOuGuard" to setOf("AiNewMuOu"),
        "com.github.catvod.spider.AiNewPianKuGuard" to setOf("AiNewPianKu"),
        "com.github.catvod.spider.AiNewShanDianGuard" to setOf("AiNewShanDian"),
        "com.github.catvod.spider.AiNewWoNiu4KGuard" to setOf("蜗牛"),
        "com.github.catvod.spider.AiNewWoggGuard" to setOf("玩偶"),
        "com.github.catvod.spider.AiNewYiDong4KGuard" to setOf("AiNewYiDong4K"),
        "com.github.catvod.spider.AiNewZhiNan4KGuard" to setOf("原盘"),
        "com.github.catvod.spider.AiPan1MeGuard" to setOf("AiPan1Me"),
        "com.github.catvod.spider.AiQwMkvGuard" to setOf("AiQwMkv"),
        "com.github.catvod.spider.AnimeAiMoDuGuard" to setOf("AnimeAiMoDu"),
        "com.github.catvod.spider.AnimeCiYuanChengGuard" to setOf("AnimeCiYuanCheng"),
        "com.github.catvod.spider.AnimeXiFanGuard" to setOf("AnimeXiFan"),
        "com.github.catvod.spider.BiliGuard" to setOf("bilibili", "bilixiqu", "biliych", "初中课堂", "小学课堂", "少儿教育", "高中教育"),
        "com.github.catvod.spider.BiliYsGuard" to setOf("biliys"),
        "com.github.catvod.spider.BookAi23TingShuGuard" to setOf("BookAi23TingShu"),
        "com.github.catvod.spider.BookAiShiJieGuard" to setOf("BookAiShiJie"),
        "com.github.catvod.spider.BookAiYueTingGuard" to setOf("BookAiYueTing"),
        "com.github.catvod.spider.BookHeMaGuard" to setOf("BookHeMa"),
        "com.github.catvod.spider.BookHongGuoGuard" to setOf("BookHongGuo"),
        "com.github.catvod.spider.ChildrenAiBaoBaoGuard" to setOf("ChildrenAiBaoBao"),
        "com.github.catvod.spider.ChildrenAiBeiWaGuard" to setOf("ChildrenAiBeiWa"),
        "com.github.catvod.spider.ChildrenAiTuTuGuard" to setOf("ChildrenAiTuTu"),
        "com.github.catvod.spider.DiyVodGuard" to setOf("DiyVod"),
        "com.github.catvod.spider.DuanJuAiHaoKanGuard" to setOf("DuanJuAiHaoKan"),
        "com.github.catvod.spider.DuanJuAiQiMiaoGuard" to setOf("DuanJuAiQiMiao"),
        "com.github.catvod.spider.DuanJuAiWeiGuanGuard" to setOf("DuanJuAiWeiGuan"),
        "com.github.catvod.spider.DuanJuAiXingYaGuard" to setOf("DuanJuAiXingYa"),
        "com.github.catvod.spider.EmbyDiyGuard" to setOf("Emby001"),
        "com.github.catvod.spider.EmbyGuard" to setOf("Emby"),
        "com.github.catvod.spider.FakeAi115ShareGuard" to setOf("FakeAi115Share"),
        "com.github.catvod.spider.LiveAiBiLiGuard" to setOf("LiveAiBiLi"),
        "com.github.catvod.spider.LiveAiDouYuGuard" to setOf("LiveAiDouYu"),
        "com.github.catvod.spider.LiveAiHuYaGuard" to setOf("LiveAiHuYa"),
        "com.github.catvod.spider.ManJuAiHeMaGuard" to setOf("ManJuAiHeMa"),
        "com.github.catvod.spider.ManJuAiHongGuoGuard" to setOf("ManJuAiHongGuo"),
        "com.github.catvod.spider.ManJuAiHuoLongGuard" to setOf("ManJuAiHuoLong"),
        "com.github.catvod.spider.ManJuAiQiMaoGuard" to setOf("ManJuAiQiMao"),
        "com.github.catvod.spider.ManJuAiXiFanGuard" to setOf("ManJuAiXiFan"),
        "com.github.catvod.spider.MusicAi163Guard" to setOf("MusicAi163"),
        "com.github.catvod.spider.MusicAiIKtvGuard" to setOf("MusicAiIKtv"),
        "com.github.catvod.spider.MusicAiKuWoGuard" to setOf("MusicAiKuWo"),
        "com.github.catvod.spider.MusicAiKuWoaGuard" to setOf("MusicAiKuWoa"),
        "com.github.catvod.spider.MusicAiLiYuanGuard" to setOf("MusicAiLiYuan"),
        "com.github.catvod.spider.MusicAiLunHuiGuard" to setOf("MusicAiLunHui"),
        "com.github.catvod.spider.MusicAiQingTingGuard" to setOf("MusicAiQingTing"),
        "com.github.catvod.spider.MusicAiTangDouGuard" to setOf("MusicAiTangDou"),
        "com.github.catvod.spider.MyPanGuard" to setOf("MyPan"),
        "com.github.catvod.spider.NewDouBanGuard" to setOf("Douban", "Doubanaaaa"),
        "com.github.catvod.spider.PanConfigGuard" to setOf("Wexconfig"),
        "com.github.catvod.spider.PushGuard" to setOf("push_agent"),
        "com.github.catvod.spider.SoAiAiPanSoGuard" to setOf("SoAiAiPanSo"),
        "com.github.catvod.spider.SoAiHaiYinGuard" to setOf("SoAiHaiYin"),
        "com.github.catvod.spider.SoAiPanSooGuard" to setOf("SoAiPanSoo"),
        "com.github.catvod.spider.SoAiQuPanSheGuard" to setOf("SoAiQuPanShe"),
        "com.github.catvod.spider.SoKaKaGuard" to setOf("SoKaKa"),
        "com.github.catvod.spider.SportAiFeiQiuGuard" to setOf("SportAiFeiQiu"),
        "com.github.catvod.spider.SportAiGuaZiGuard" to setOf("SportAiGuaZi"),
        "com.github.catvod.spider.SportAiKaFeiGuard" to setOf("SportAiKaFei"),
        "com.github.catvod.spider.SportAiKanQiuTongGuard" to setOf("SportAiKanQiuTong"),
        "com.github.catvod.spider.SportAiKanqiuGuard" to setOf("SportAiKanqiu"),
        "com.github.catvod.spider.SportAiWweGuard" to setOf("SportAiWwe"),
        "com.github.catvod.spider.WebDAVGuard" to setOf("webdav"),
        "com.github.catvod.spider.WexAiBoBoGuard" to setOf("WexAiBoBo"),
        "com.github.catvod.spider.WexAiDuBoKuGuard" to setOf("WexAiDuBoKu"),
        "com.github.catvod.spider.WexAiGuaZiGuard" to setOf("WexAiGuaZi"),
        "com.github.catvod.spider.WexAiHanXiaoQuanGuard" to setOf("WexHanXiaoQuan"),
        "com.github.catvod.spider.WexAiIkanBotGuard" to setOf("WexAiIkanBot"),
        "com.github.catvod.spider.WexAiJianPianGuard" to setOf("賤賤"),
        "com.github.catvod.spider.WexAiReBoGuard" to setOf("WexAiReBo"),
        "com.github.catvod.spider.WexAiWenCaiGuard" to setOf("WexAiWenCai"),
        "com.github.catvod.spider.WexAiYiYsGuard" to setOf("WexAiYiYs"),
        "com.github.catvod.spider.WexAiYueYueGuard" to setOf("WexAiYueYue"),
        "com.github.catvod.spider.WexAppV7Guard" to setOf("AppV7 | 咸鱼", "AppV7 | 大师兄", "AppV7 | 小柚子", "AppV7 | 小柠檬", "AppV7 | 小柿子", "AppV7 | 小黄人", "AppV7 | 粉猪追剧", "AppV7 | 蒙太奇", "AppV7 | 追剧达人", "AppV7 | 零零七影视"),
        "com.github.catvod.spider.WexFengYe4KGuard" to setOf("WexFengYe4K")
    )
    const val CURRENT = "newwex-20261104-v1"
    const val CURRENT_SHA = "eb611e89f6190aceb5a09e8ef10e398106d2402325dcadfa809b8dd7619831b2"
    const val CURRENT_URL = "http://oss4liview.moji.com/thd_file/2026/11/04/690e7f13e63718e6ea88add0c59d4289.jpg"
    // Explicit opt-in compatibility candidate. Structural checks passed; device playback is not certified.
    private val currentEntries = mapOf(
        "com.github.catvod.spider.NewDouBanGuard" to setOf("Douban", "Doubanaaaa"),
        "com.github.catvod.spider.PanConfigGuard" to setOf("Wexconfig"),
        "com.github.catvod.spider.MyPanGuard" to setOf("MyPan"),
        "com.github.catvod.spider.AiNewHuaJuanGuard" to setOf("花卷"),
        "com.github.catvod.spider.AiNewWoggGuard" to setOf("玩偶"),
        "com.github.catvod.spider.AiNewGuanYingGuard" to setOf("AiNewGuanYing"),
        "com.github.catvod.spider.AiQwMkvGuard" to setOf("AiQwMkv"),
        "com.github.catvod.spider.AiNewPianKuGuard" to setOf("AiNewPianKu"),
        "com.github.catvod.spider.AiNewHuBanGuard" to setOf("AiNewHuBan"),
        "com.github.catvod.spider.AiNewMuOuGuard" to setOf("AiNewMuOu"),
        "com.github.catvod.spider.AiNewDuoDuoGuard" to setOf("AiNewDuoDuo"),
        "com.github.catvod.spider.AiNewKuaiYingGuard" to setOf("AiNewKuaiYing"),
        "com.github.catvod.spider.AiNewLaBiGuard" to setOf("AiNewLaBi"),
        "com.github.catvod.spider.AiNewShanDianGuard" to setOf("AiNewShanDian"),
        "com.github.catvod.spider.AiNewJuTouGuard" to setOf("AiNewJuTou"),
        "com.github.catvod.spider.AiNewLibvioGuard" to setOf("AiNewLibvio"),
        "com.github.catvod.spider.AiNewZhiNan4KGuard" to setOf("原盘"),
        "com.github.catvod.spider.AiNewWoNiu4KGuard" to setOf("蜗牛"),
        "com.github.catvod.spider.AiPan1MeGuard" to setOf("AiPan1Me"),
        "com.github.catvod.spider.AiNewYiDong4KGuard" to setOf("AiNewYiDong4K"),
        "com.github.catvod.spider.WexAiHanXiaoQuanGuard" to setOf("WexHanXiaoQuan"),
        "com.github.catvod.spider.WexAiGuaZiGuard" to setOf("WexAiGuaZi"),
        "com.github.catvod.spider.WexAiDuBoKuGuard" to setOf("WexAiDuBoKu"),
        "com.github.catvod.spider.WexAiYueYueGuard" to setOf("WexAiYueYue"),
        "com.github.catvod.spider.WexAiWenCaiGuard" to setOf("WexAiWenCai"),
        "com.github.catvod.spider.WexFengYe4KGuard" to setOf("WexFengYe4K"),
        "com.github.catvod.spider.WexAiJianPianGuard" to setOf("賤賤"),
        "com.github.catvod.spider.WexAppV7Guard" to setOf("AppV7 | 大师兄", "AppV7 | 粉猪追剧", "AppV7 | 咸鱼", "AppV7 | 追剧达人", "AppV7 | 小柚子", "AppV7 | 小柠檬", "AppV7 | 蒙太奇", "AppV7 | 零零七影视", "AppV7 | 小柿子", "AppV7 | 小黄人"),
        "com.github.catvod.spider.WexAiYiYsGuard" to setOf("WexAiYiYs"),
        "com.github.catvod.spider.WexAiReBoGuard" to setOf("WexAiReBo"),
        "com.github.catvod.spider.WexAiBoBoGuard" to setOf("WexAiBoBo"),
        "com.github.catvod.spider.WexAiIkanBotGuard" to setOf("WexAiIkanBot"),
        "com.github.catvod.spider.LiveAiHuYaGuard" to setOf("LiveAiHuYa"),
        "com.github.catvod.spider.LiveAiDouYuGuard" to setOf("LiveAiDouYu"),
        "com.github.catvod.spider.LiveAiBiLiGuard" to setOf("LiveAiBiLi"),
        "com.github.catvod.spider.ManJuAiHongGuoGuard" to setOf("ManJuAiHongGuo"),
        "com.github.catvod.spider.ManJuAiHuoLongGuard" to setOf("ManJuAiHuoLong"),
        "com.github.catvod.spider.ManJuAiQiMaoGuard" to setOf("ManJuAiQiMao"),
        "com.github.catvod.spider.ManJuAiXiFanGuard" to setOf("ManJuAiXiFan"),
        "com.github.catvod.spider.ManJuAiHeMaGuard" to setOf("ManJuAiHeMa"),
        "com.github.catvod.spider.DuanJuAiHaoKanGuard" to setOf("DuanJuAiHaoKan"),
        "com.github.catvod.spider.DuanJuAiQiMiaoGuard" to setOf("DuanJuAiQiMiao"),
        "com.github.catvod.spider.DuanJuAiXingYaGuard" to setOf("DuanJuAiXingYa"),
        "com.github.catvod.spider.DuanJuAiWeiGuanGuard" to setOf("DuanJuAiWeiGuan"),
        "com.github.catvod.spider.AnimeAiGongHeGuoGuard" to setOf("AnimeAiGongHeGuo"),
        "com.github.catvod.spider.AnimeXiFanGuard" to setOf("AnimeXiFan"),
        "com.github.catvod.spider.AnimeCiYuanChengGuard" to setOf("AnimeCiYuanCheng"),
        "com.github.catvod.spider.AnimeAiMoDuGuard" to setOf("AnimeAiMoDu"),
        "com.github.catvod.spider.BookHongGuoGuard" to setOf("BookHongGuo"),
        "com.github.catvod.spider.BookHeMaGuard" to setOf("BookHeMa"),
        "com.github.catvod.spider.BookAiYueTingGuard" to setOf("BookAiYueTing"),
        "com.github.catvod.spider.BookAi23TingShuGuard" to setOf("BookAi23TingShu"),
        "com.github.catvod.spider.ChildrenAiBaoBaoGuard" to setOf("ChildrenAiBaoBao"),
        "com.github.catvod.spider.ChildrenAiBeiWaGuard" to setOf("ChildrenAiBeiWa"),
        "com.github.catvod.spider.ChildrenAiTuTuGuard" to setOf("ChildrenAiTuTu"),
        "com.github.catvod.spider.MusicAiTangDouGuard" to setOf("MusicAiTangDou"),
        "com.github.catvod.spider.MusicAiLiYuanGuard" to setOf("MusicAiLiYuan"),
        "com.github.catvod.spider.MusicAiQingTingGuard" to setOf("MusicAiQingTing"),
        "com.github.catvod.spider.MusicAiIKtvGuard" to setOf("MusicAiIKtv"),
        "com.github.catvod.spider.MusicAiKuWoaGuard" to setOf("MusicAiKuWoa"),
        "com.github.catvod.spider.MusicAi163Guard" to setOf("MusicAi163"),
        "com.github.catvod.spider.MusicAiKuWoGuard" to setOf("MusicAiKuWo"),
        "com.github.catvod.spider.MusicAiLunHuiGuard" to setOf("MusicAiLunHui"),
        "com.github.catvod.spider.SportAiFeiQiuGuard" to setOf("SportAiFeiQiu"),
        "com.github.catvod.spider.SportAiGuaZiGuard" to setOf("SportAiGuaZi"),
        "com.github.catvod.spider.SportAiKanQiuTongGuard" to setOf("SportAiKanQiuTong"),
        "com.github.catvod.spider.SportAiKanqiuGuard" to setOf("SportAiKanqiu"),
        "com.github.catvod.spider.SportAiKaFeiGuard" to setOf("SportAiKaFei"),
        "com.github.catvod.spider.SportAiWweGuard" to setOf("SportAiWwe"),
        "com.github.catvod.spider.FakeAi115ShareGuard" to setOf("FakeAi115Share"),
        "com.github.catvod.spider.EmbyGuard" to setOf("Emby"),
        "com.github.catvod.spider.EmbyDiyGuard" to setOf("Emby001"),
        "com.github.catvod.spider.AListGuard" to setOf("AList"),
        "com.github.catvod.spider.WebDAVGuard" to setOf("webdav"),
        "com.github.catvod.spider.DiyVodGuard" to setOf("DiyVod"),
        "com.github.catvod.spider.BiliYsGuard" to setOf("biliys"),
        "com.github.catvod.spider.BiliGuard" to setOf("bilibili", "bilixiqu", "biliych", "少儿教育", "小学课堂", "初中课堂", "高中教育"),
        "com.github.catvod.spider.SoAiHaiYinGuard" to setOf("SoAiHaiYin"),
        "com.github.catvod.spider.SoAiPanSooGuard" to setOf("SoAiPanSoo"),
        "com.github.catvod.spider.SoAiAiPanSoGuard" to setOf("SoAiAiPanSo"),
        "com.github.catvod.spider.SoKaKaGuard" to setOf("SoKaKa"),
        "com.github.catvod.spider.PushGuard" to setOf("push_agent")
    )
    fun identify(sha256: String, className: String): String = when {
        sha256 == ROOT_SHA && className in entries -> NEWWEX
        sha256 == CURRENT_SHA && className in currentEntries -> CURRENT
        else -> ""
    }

    fun matches(inspection: RuntimeInspection): Boolean = when (inspection.protectedDexProfile) {
        NEWWEX -> inspection.sha256 == ROOT_SHA
        CURRENT -> inspection.sha256 == CURRENT_SHA &&
            inspection.protectedPayloads.map { it.entry to it.sha256 }.toMap() == mapOf(
                "assets/wexshinidie.guard" to "95bb250339c2af0f03abe1674e90054574650bad2a4223bf19d7c963fd8c1c23") &&
            inspection.nativeLibraries.map { it.entry to it.sha256 }.toMap() == mapOf(
                "assets/wexguard_v7.so" to "0614b7b18ca30b41450fed4dd3ed9150cea1c94dc62960e4151a3a87d43a1b5e",
                "assets/wexguard_v8.so" to "646f8bb4dda60536f8d71f537892f4631053e9cc2a21d458015bd0bb143a1fb5")
        else -> false
    }

    fun validate(source: Source, inspection: RuntimeInspection) {
        val reference = RuntimeReference.from(source)
        val profile = identify(inspection.sha256, reference.className)
        require(inspection.protectedDexExecutable && profile == inspection.protectedDexProfile) { "保护加载档案不匹配" }
        val expectedUrl = if (profile == CURRENT) CURRENT_URL else RUNTIME_URL
        val allowed = if (profile == CURRENT) currentEntries else entries
        require(reference.url == expectedUrl) { "保护运行包地址已变化，请重新核查" }
        require(source.siteKey in allowed[reference.className].orEmpty()) { "原始站点 key 与保护档案不匹配，请使用修复后的合并配置" }
    }
}
