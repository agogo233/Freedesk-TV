# Freedesk-TV Android 5.0–7.1 低版本兼容分支（V2.0.0-android5-7 / code 20000）

本目录为基于主干 **V2.0.0 / code 20000** 同步维护的独立低版本兼容工程（`minSdk = 21`，覆盖 **Android 5.0 / 5.1 / 6.0 / 7.0 / 7.1**，并向上兼容至最新 Android 系统），与主工程（`minSdk = 26`）完全隔离、互不污染，可直接在当前目录独立构建。

## 一、发布安装包与自动更新索引

正式签名安装包发布于公开仓库 **[Releases (v2.0.0)](https://github.com/cwe88108/Freedesk-TV/releases)**，并随 Release 提供对应更新清单 `update-android5-7.json` 与 `SHA256SUMS.txt`：

| 版本分支 | 适用设备 | 架构（ABI） | 文件名 | 内置更新清单 |
| :--- | :--- | :--- | :--- | :--- |
| **V2.0.0-android5-7 (32 位)** | Android 5.0–7.1+ 32 位老电视/盒子（最常见） | `armeabi-v7a` | `Freedesk-TV-V2.0.0-android5-7-armeabi-v7a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update-android5-7.json` |
| **V2.0.0-android5-7 (64 位)** | Android 5.0–7.1+ 64 位设备 | `arm64-v8a` | `Freedesk-TV-V2.0.0-android5-7-arm64-v8a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update-android5-7.json` |

## 二、兼容版核心改造与 V2.0.0 全量同步特性

1. **全链原生 `minSdk = 21` 依赖组合（零 `tools:overrideLibrary` 强行覆写）**：
   - `androidx.compose:compose-bom:2025.05.01`（Compose `1.8.2`）
   - `androidx.tv:tv-material:1.0.0`
   - `androidx.media3:media3-*:1.8.1` + `io.github.anilbeesetti:nextlib-media3ext:1.8.0-0.9.0`（完整提供 E-AC3 / AC-3 / DTS / TrueHD 音频软解与 `LegacyMultichannelDownmixProcessor` 5.1/7.1 立体声下混，彻底解决 Android 5–7 老设备 4K 影片无声问题）
   - `wang.harlon.quickjs:wrapper-android:3.2.3` 与 `coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")`
2. **全代码库 API 21–25 彻底适配（Android Lint `NewApi` / `InlinedApi` = `0` 错误）**：
   - `CompatBase64.kt`、`AndroidCompat.kt`（`CompatFuture`、`CompatKeyStore`、`compatConcurrentSet`、`compatIs64Bit`、`compatIsTreeUri`）；
   - 全量 API 分级降级保护（通知渠道、网络探测、HDR 检测、Coil 硬件位图开关、纯 Kotlin HTML 实体解码引擎等）。
3. **100% 同步主干 V2.0.0 全部功能**：
   - 六大主题（黑金曜石 / 晴空棱镜液态玻璃 + 四季纯色）与全屏遮罩实底展开侧栏；
   - 4K 网盘多线程 4× Range 加速、10 大原生网盘扫码配置中心、蓝光 ISO / BDMV 音视频全解与 M3U8 去广告；
   - 播放器 5 大影院抽屉（选集 / 换源 / 弹幕 / 字幕 / 更多调控）与 HDR 色彩兼容；
   - 双栏流式搜索、免码手机远程助手（HTTP Keep-Alive 连点连发与后台保活）、DLNA 投屏接收端、云盘 AList / WebDAV / SMB 专区与内置 YouTube TV 客户端。

## 三、质量验证记录

- **主机单元测试（`:app:checkCatalog`）**：**380 / 380 全部通过**（含 API 21–25 兼容基础件、5.1/7.1 下混处理器及 V2.0.0 全部新增回归）；
- **Android Lint `NewApi` / `InlinedApi`（`:app:lintDebug`）**：**0 错误**。

## 四、本地重新构建命令

```powershell
Set-Location Android5-7
.\gradlew.bat --no-daemon :app:checkCatalog :app:lintDebug
.\gradlew.bat --no-daemon "-PtargetAbi=armeabi-v7a" :app:assembleRelease
.\gradlew.bat --no-daemon "-PtargetAbi=arm64-v8a" :app:assembleRelease
```
