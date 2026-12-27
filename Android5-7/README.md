# Freedesk-TV Android 5.0–7.1+ 低版本兼容分支（V2.1.1-android5-7 / code 20101）

本目录为基于主干最新 **V2.1.1 / code 20101** 同步维护的独立低版本兼容分支工程（`minSdk = 21`，覆盖 **Android 5.0 / 5.1 / 6.0 / 7.0 / 7.1**，并向上兼容至 Android 16+），与主干（`minSdk = 26`）完全隔离、互不污染，可直接在当前目录独立构建。

## 一、正式安装包获取

请前往公开仓库 **[Releases (v2.1.1)](https://github.com/cwe88108/Freedesk-TV/releases)** 下载对应架构的正式签名安装包：

| 版本 | 适用设备 | 架构（ABI） | Release 安装包文件名 | 内置自动更新索引 |
| :--- | :--- | :---: | :--- | :--- |
| **V2.1.1-android5-7（32 位）** | Android 5.0+ 32 位老电视/盒子（推荐） | `armeabi-v7a` | `Freedesk-TV-V2.1.1-android5-7-armeabi-v7a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update-android5-7.json` |
| **V2.1.1-android5-7（64 位）** | Android 5.0+ 64 位盒子/平板/手机 | `arm64-v8a` | `Freedesk-TV-V2.1.1-android5-7-arm64-v8a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update-android5-7.json` |

## 二、相对主干的低版本兼容性改造要点

1. **全链原生 `minSdk = 21` 依赖组合（零强行 `tools:overrideLibrary` 覆写）**：
   - `androidx.compose:compose-bom:2025.05.01`（Compose `1.8.2`）
   - `androidx.tv:tv-material:1.0.0`
   - `androidx.media3:media3-*:1.8.1`（同步适配 `MediaSession.Callback.onConnect` 与 `MediaCodecInfo.isFormatSupported(format)`）
   - 复用原生支持 API 21 的 `wang.harlon.quickjs:wrapper-android:3.2.3`，精简重复 `.so` 大幅缩小包体
   - 保留 `coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")` 支撑 `java.time.*` 与 Gradle 供应链 SHA-256 校验
2. **全代码库 API 22–26 调用点彻底适配**：
   - [CompatBase64.kt](app/src/main/java/com/freedesk/tv/CompatBase64.kt)：纯 Kotlin RFC 4648 Base64 编解码替代 API 26 `java.util.Base64`；
   - [AndroidCompat.kt](app/src/main/java/com/freedesk/tv/AndroidCompat.kt)：提供 `CompatFuture<T>`、`compatConcurrentSet()`、`CompatKeyStore`（Android 6.0+ 走 `AndroidKeyStore` AES-GCM，Android 5.0–5.1 自动降级应用私有 AES-GCM 密钥存储）、`compatIs64Bit()`、`compatIsTreeUri()`；
   - 针对通知渠道、网络探测、`MediaDataSource`、WebView 回调、HDR 检测、Coil 硬件位图及状态栏样式做了完整 API 分级保护。
3. **完整同步主干 V2.1.1 全部特性与修复**：
   - 冷启动深度优化（≤ 300ms 目标）、高频状态拆分零整页重组、Rust 零拷贝杜比视界 RPU 整帧融合库（16KB 页对齐）；
   - 六大液态玻璃/四季纯色主题、4K 网盘多线程 4× Range 加速、蓝光 ISO/BDMV 音视频直解、NextLib 全制式音频软解与 5.1/7.1 立体声下混；
   - 播放与直播预览屏幕常亮保护、克制通知精简策略，以及平板/手机触屏全套适配（左侧功能栏自动收回防遮挡、弹窗/抽屉点击外部关闭、播放器左上角触屏返回与亮度/音量/进度手势、直播小窗轻点直入全屏）。

## 三、质量验证记录

- **主机单元测试（`:app:checkCatalog`）**：**408/408 全部通过**（含 `compatBase64AndCompatFutureWorkAcrossApi21To25` 与 V2.1.1 全部新增回归测试）；
- **双架构正式签名包**：`armeabi-v7a` 与 `arm64-v8a` 均通过 R8 混淆、Baseline Profile 内嵌、`apksigner verify` 签名校验与单架构 `.so` 纯净性校验。

## 四、从源码本地构建

```powershell
Set-Location Android5-7
.\gradlew.bat --no-daemon :app:checkCatalog
.\gradlew.bat --no-daemon "-PtargetAbi=armeabi-v7a" :app:assembleRelease
.\gradlew.bat --no-daemon "-PtargetAbi=arm64-v8a" :app:assembleRelease
```
