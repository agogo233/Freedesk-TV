# Freedesk-TV Android 5.0–7.0 低版本兼容分支（V1.0.204-android5-7 / code205）

本目录为基于主干最新 **V1.0.204 / code205** 同步生成的独立低版本兼容分支工程（`minSdk = 21`，覆盖 **Android 5.0 / 5.1 / 6.0 / 7.0 / 7.1**，并向上兼容至 Android 16+），与主干（`minSdk = 26`）完全隔离、互不污染，可直接在当前目录独立构建。

## 一、成品安装包（`apk/` 目录）

所有安装包均已通过 `aapt2` 核验 `minSdk = 21`、解包核验 `lib/` ABI、`zipalign` 对齐、v1+v2 签名及 SHA-256 校验：

| 版本 | 适用设备 | 包含 ABI | 体积 | 文件 | SHA-256 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **V1.0.204 双架构通用版（最新）** | Android 5.0+ 全架构设备（32 位 / 64 位兼用） | `armeabi-v7a`, `arm64-v8a` | `18.65 MiB` | [Freedesk-TV-V1.0.204-android5-7-armeabi-v7a-arm64-v8a-performanceOptimized.apk](apk/Freedesk-TV-V1.0.204-android5-7-armeabi-v7a-arm64-v8a-performanceOptimized.apk) | `99e8484221b96b70c51deb21a056276eb92f807fb7ded1316035ad8e46d092b6` |
| V1.0.192 32 位版（历史） | Android 5.0–7.0 32 位设备 | `armeabi-v7a` | `11.89 MiB` | [Freedesk-TV-V1.0.192-android5-7-armeabi-v7a-performanceOptimized.apk](apk/Freedesk-TV-V1.0.192-android5-7-armeabi-v7a-performanceOptimized.apk) | `72c92bb7e9dc82e828dcb767e0b537e5d8756bcfa657e38a9c083996095edab2` |
| V1.0.192 64 位版（历史） | Android 5–7 64 位设备 | `arm64-v8a` | `12.70 MiB` | [Freedesk-TV-V1.0.192-android5-7-arm64-v8a-performanceOptimized.apk](apk/Freedesk-TV-V1.0.192-android5-7-arm64-v8a-performanceOptimized.apk) | `d12e1fd787cb79270f2f619fa103a1e74bb735e351cd079980e2a9c657042273` |
| V1.0.192 双架构版（历史） | Android 5–7 双架构 | `armeabi-v7a`, `arm64-v8a` | `18.62 MiB` | [Freedesk-TV-V1.0.192-android5-7-armeabi-v7a-arm64-v8a-performanceOptimized.apk](apk/Freedesk-TV-V1.0.192-android5-7-armeabi-v7a-arm64-v8a-performanceOptimized.apk) | `41af19c97433695b34c58b619372babdb483d0675b59f1cf5adf89551f20f37e` |

校验清单：[apk/apk-sha256.txt](apk/apk-sha256.txt)

## 二、相对主干 V1.0.192 的兼容性改造清单

1. **全链原生 `minSdk = 21` 依赖组合（零强行 `tools:overrideLibrary` 覆写）**：
   - `androidx.compose:compose-bom:2025.05.01`（Compose `1.8.2`）
   - `androidx.tv:tv-material:1.0.0`
   - `androidx.media3:media3-*:1.8.1`（同步适配 `MediaSession.Callback.onConnect` 与 `MediaCodecInfo.isFormatSupported(format)`）
   - 统一复用原生支持 API 21 的 `wang.harlon.quickjs:wrapper-android:3.2.3` 替代 `minSdk = 23` 的 `dokar3:quickjs-kt-android`，消除重复 `.so` 使包体减小约 44%
   - 保留 `coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")` 完整支撑 `java.time.*` 与刷新后的 Gradle 供应链 SHA-256 校验（`gradle/verification-metadata.xml`）
2. **全代码库 API 22–26 调用点彻底适配（Android Lint `NewApi` / `InlinedApi` = `0` 错误）**：
   - 新增 [CompatBase64.kt](app/src/main/java/com/freedesk/tv/CompatBase64.kt)：纯 Kotlin RFC 4648 Base64 编解码替代全部 7 处 API 26 `java.util.Base64`；
   - 新增 [AndroidCompat.kt](app/src/main/java/com/freedesk/tv/AndroidCompat.kt)：
     - `CompatFuture<T>` 替代全部 API 24 `CompletableFuture`；
     - `compatConcurrentSet()` 替代 API 24 `ConcurrentHashMap.newKeySet()`；
     - `CompatKeyStore`：Android 6.0+ 走 `AndroidKeyStore` AES-GCM，Android 5.0–5.1 自动降级应用私有 `MODE_PRIVATE` 256-bit AES-GCM 密钥存储；
     - `compatIs64Bit()` 替代 API 23 `Process.is64Bit()`；
     - `compatIsTreeUri()` 替代 API 24 `DocumentsContract.isTreeUri()`；
   - 适配 `Reminders.kt` / `MainActivity.kt`（通知渠道、通知权限与闹钟按 API 23/24/26 分级降级）、`LiveRouting.kt`（网络探测按 API 23 降级）、`MusicMetadata.kt` / `MusicAssets.kt`（`@RequiresApi(23)` 隔离 `MediaDataSource`）、`PlaybackScreen.kt`（API 24 `PixelCopy` 提示改用兼容显示截图）、`WebViewSniffer.kt` / `YouTubePlayer.kt`（API 23/26 WebView 回调与版本检测降级）、`YouTubeTvProvider.kt` / `YouTubeHdmiHdr.kt`（API 24 HDR 检测保护）、`ConfigFileBrowser.kt`（`ActivityCompat.requestPermissions`）、`Update.kt`（API 24 `minSdkVersion`）、`LibraryStore.kt`（Coil 仅在 API 26+ 启用 `allowHardware`）、`res/values-v23/styles.xml`（分离 API 23 `windowLightStatusBar`）。
3. **完整同步主干 V1.0.193–V1.0.204 全部功能与修复**：
   - 多设备显示比例与分辨率自适应（手机/平板/投影仪/电视盒子）、全链路性能重构与动态源磁盘 SWR 缓存；
   - 推荐榜单源无感聚合搜索、多画质数组兼容、韩剧 HLS 分片直通与返回秒退、4K 原盘/网盘 60s 播放读超时与 302 跳转兼容；
   - Cloudflare 开源仓下载超时与双栈 DNS 重试、TVBox 本地代理 `9978` 端口探测与 `do=ck` / `localProxy` 兼容、`parse=1` 直连流放行与 R8 安全提示透传；
   - MPEG-DASH 代理识别、R8 强类型容器自愈（`setMediaItems` 重建媒体源）、大体积详情 `ParcelFileDescriptor` 跨进程传输、远程保护壳（Amns/Aowu 等）通用引导支持、首帧坏清单/失效域名自动换线与谐音网盘跳过优先直连线。

## 三、质量验证记录

- **主机单元测试（`:app:checkCatalog`）**：**332/332 全部通过**（含 `compatBase64AndCompatFutureWorkAcrossApi21To25` 与 V1.0.193–V1.0.204 全部新增回归）；
- **Android Lint `NewApi` / `InlinedApi`（`:app:lintDebug`）**：**0 错误 / 0 警告**；
- **注意事项**：
  - Android 5.0–7.0 设备自带的旧版系统 WebView 可能不支持现代网页语法，涉及网页嗅探/YouTube 网页播放时建议先升级设备上的 Android System WebView；
  - 第三方动态源运行包（`.jar`）若其内含的第三方 `.so` 自身依赖高版本系统符号或仅提供 64 位库，将在自动预检阶段如实提示不兼容，不会造成宿主崩溃。

## 四、本地重新构建命令

```powershell
Set-Location Android5-7
$env:JAVA_OPTS = '-Xmx3g -XX:ReservedCodeCacheSize=512m -Dfile.encoding=UTF-8'
.\gradlew.bat --offline :app:checkCatalog :app:lintDebug
.\gradlew.bat --offline '-PtargetAbi=armeabi-v7a' :app:assemblePerformanceOptimized
.\gradlew.bat --offline '-PtargetAbi=arm64-v8a' :app:assemblePerformanceOptimized
.\gradlew.bat --offline '-PtargetAbi=armeabi-v7a,arm64-v8a' :app:assemblePerformanceOptimized
```

