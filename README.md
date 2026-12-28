# Freedesk-TV

> **声明：本软件由 AI 从零独立架构设计、编写代码并经多轮真机调试打磨而成。**  
> **Freedesk-TV 是一个纯开源空壳媒体播放器客户端，不托管、不提供任何影视内容或视频源；所有内容源均由用户自行导入与管理。源码仅含少量经摘要固定的运行时兼容档案，用于校验用户自行导入的特定第三方运行包，不包含任何第三方影视接口或解析服务。**

[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%2F%20Box%20%2F%20Pad%20%2F%20Phone-3DDC84?logo=android&logoColor=white)](#安装包版本说明)
[![ABI](https://img.shields.io/badge/ABI-armeabi--v7a%20%2F%20arm64--v8a-blue)](#安装包版本说明)
[![Version](https://img.shields.io/badge/Version-V2.1.1-orange)](#安装包版本说明与自动更新索引)
[![Built by AI](https://img.shields.io/badge/Built%20From%20Scratch-By%20AI-8A2BE2)](#项目简介)

---

## 项目简介

**Freedesk-TV** 是原生 Android TV 媒体聚合播放器客户端（开源仓库：[cwe88108/Freedesk-TV](https://github.com/cwe88108/Freedesk-TV)），基于 **Kotlin + Jetpack Compose + Material for TV + Media3 (ExoPlayer) + NextLib** 构建，兼顾老旧电视盒子与新一代大屏设备的极致流畅体验。

### V2.1.1 核心特性

- **极致流畅与冷启动深度优化（实测冷启动 ≤ 300ms）**
  - 首帧延迟拉起播放服务与重对象初始化、高频状态拆分零整页重组、Rust 零拷贝杜比视界 RPU 整帧融合引擎（16KB 页对齐）、目录磁盘 SWR 缓存与批量预热，低配老盒子与大屏设备均保持丝滑跟手。
- **平板 / 手机触屏与电视遥控器双栖深度适配**
  - 平板/手机侧栏默认折叠（`72dp` 极简图标栏），点左上角 `FD ›` 按需展开，选定模块、点击右侧遮罩/界面或按返回键立即自动收回，彻底杜绝遮挡与焦点漂移误弹；TV 遥控器仍保持方向键移入即展、移回即收的原味体验。
  - 全应用弹窗与右侧抽屉支持点击外部暗幕关闭、窄屏响应式宽度与触屏无伪焦点输入体验；全屏视频播放器新增左上角触屏返回按钮、跳过片头轻点撤销以及横滑调进度 / 左滑调亮度 / 右滑调音量手势，直播小窗支持轻点直入全屏。
- **播放屏幕常亮保护与克制静默提示**
  - 视频播放与直播预览期间自动维持屏幕常亮防休眠暗屏，暂停/退出/纯音乐页及时释放防烧屏；精简全应用常规成功态悬浮提示与播放器冗余胶囊，聚焦关键错误与需确认动作。
- **六大视觉主题与影院级拟态玻璃 UI**
  - 内置两套旗舰液态玻璃主题（**黑金曜石 / 晴空棱镜**，支持按时段日夜自动切换）与四套轻量极简四季纯色主题（**霜月银幕 / 青岚初醒 / 生如夏花 / 琥珀暮影**），零实时模糊、首页静置 0 帧渲染，并提供低配模式实底降级。
  - 统一四态焦点视觉解耦、8 主页最左列一键左方向键直入侧栏、详情页返回原海报不跑偏，以及左源右海报双栏流式搜索体验。
- **全能播放内核、4K 网盘原画与蓝光原盘直解**
  - 集成 **NextLib `FfmpegAudioRenderer`（E-AC3 / AC-3 / DTS / TrueHD 全制式音频软解 + 旧设备 5.1/7.1 立体声下混）** 与 **`libdav1d` AV1 视频软解兜底**。
  - 内置纯 Kotlin **蓝光原盘 `.iso` / BDMV（UDF 1.02–2.60 / ISO-9660）音视频解析引擎**、**4K 网盘多线程 4× Range 分片加速**、**M3U8 切片去广告（带 60% 误删护栏）** 与 HDR 色彩校正。
  - 影院级播放器 5 大右侧抽屉：选集 / 换源 / 弹幕（默认关闭、多源解析平滑渲染）/ 字幕（内嵌 + 本地 + 在线搜字幕）/ 更多调控（倍速、画面比例、片头片尾跨源记忆、音画同步延迟调节与实时播放信息）。
- **深度兼容主流 TVBox / 影视仓接口生态**
  - 支持标准 TVBox JSON 配置、多仓并行管理与修订历史恢复、M3U / 分组 TXT 直播源（含多路线自动换线、IPTV 组播 `udpxy` 重写与 EPG 节目单）、单文件 JS（drpy）与 CatVod DEX 动态运行包（含保护壳与远程引导壳）。
  - 内置 **4K 网盘原生扫码配置中心**（支持主流网盘扫码直连与隔离存储）以及 **云盘 / 局域网影音专区**（AList v3 / WebDAV / SMB 局域网 NAS 浏览与同目录外挂字幕自动匹配）。
- **免码手机远程助手与 DLNA 投屏接收端**
  - 局域网手机扫码即连（免配对码），支持 **HTTP/1.1 Keep-Alive 高频连点与按住连发虚拟遥控器**、手机快速推送配置/搜片/推流，并支持关闭弹窗后后台保持连接。
  - 内置按需启停的 **DLNA / UPnP 投屏接收端**（默认关闭零耗电），以及本地无损音乐播放（CUE 分轨、均衡器、持久迷你播放条）与独立内置 YouTube TV 客户端。
- **独立安全隔离与双版本全设备覆盖**
  - 第三方动态运行包隔离运行于独立 `:sources` 进程，按文件 **SHA-256 原子授权**（变更自动失效），网页嗅探按单源默认关闭。
  - **标准版（`minSdk = 26`）**：面向 Android 8.0 及以上电视盒子、智能电视、平板与手机。
  - **低版本兼容版（`Android5-7`，`minSdk = 21`）**：专为 Android 5.0 / 5.1 / 6.0 / 7.0 / 7.1 老电视与老盒子打造，完整同步主干全部特性。

---

## 软件真实截图（V2.0.0）

以下截图均采集自电视盒子真机运行 **`V2.0.0` 正式版**（`1920×1080`，黑金曜石液态玻璃主题；接口地址与局域网 IP 已作示例脱敏处理）：

### 1. 影视海报墙主界面
![影视海报墙主界面](docs/assets/screenshots/01-vod-home.png)

### 2. 宽屏 3 列切源弹窗（自动聚焦当前子源）
![宽屏 3 列切源弹窗](docs/assets/screenshots/02-source-picker.png)

### 3. 影片详情、多线路清晰度切换与剧集选择
![影片详情与多线路选集](docs/assets/screenshots/03-detail-lines.png)

### 4. 左源右图双栏多源聚合搜索
![双栏多源聚合搜索](docs/assets/screenshots/07-search-dual-pane.png)

### 5. 来源管理、仓库管理与一键运行包预检
![来源管理与仓库管理](docs/assets/screenshots/04-sources-import.png)

### 6. 免码手机扫码远程助手与配置推送
![手机扫码远程助手与配置推送](docs/assets/screenshots/05-qr-pairing.png)

### 7. 六大主题外观与设置中心（旗舰液态玻璃 + 四季纯色）
![六大主题外观与设置中心](docs/assets/screenshots/06-themes-settings.png)

---

## 如何导入 TVBox 接口与使用远程助手

软件提供 **4 种配置导入方式**，其中 **「手机扫码推送 / 远程助手」** 最适合电视遥控器场景：

### 方式一：手机扫码远程助手（免码直连，推荐）

1. 打开 Freedesk-TV，进入左侧导航栏 **「来源」 → 「仓库管理」 → 「扫码推送」**（也可在 **「设置」 → 「网络」** 开启手机远程助手）。
2. 确保手机与电视处于**同一局域网（Wi-Fi）**，使用手机浏览器或微信扫描电视屏幕二维码（自动免配对码直连，例如 `http://192.168.1.100:9979`）。
3. 在手机页面中即可直接：
   - **推送配置链接 / 本地配置文件（`.json` / `.m3u` / `.txt`）/ JSON 文本**；
   - **虚拟遥控器操控**（支持高频连点与长按连发方向/音量/确认/返回）；
   - **手机打字搜片与单链接推流播放**；
   - 在电视端可选择 **「后台保持运行」** 关闭二维码弹窗并保持持续连接，需要时随时停止服务释放端口。
4. 电视端确认收到的链接或文件后，点击 **「导入这些来源」** 即可自动完成去重预检与启用。

### 方式二：遥控器直接添加配置地址

1. 进入 **「来源」 → 「仓库管理」 → 「添加配置地址」**。
2. 填入接口 URL 并确认，在导入预览页点击 **「导入这些来源」** 即可。

### 方式三：本地文件 / 配置目录导入

1. 将 `.json` / `.m3u` / `.txt` 配置文件拷贝到电视盒子本地存储或 U 盘。
2. 进入 **「来源」 → 「仓库管理」**，点击 **「选择 JSON 文件」** 或 **「配置目录导入」**（绕过部分电视 ROM 缺失系统文件选择器的问题）。

---

## 安装包版本说明与自动更新索引

请前往公开仓库 **[Releases (v2.1.1)](https://github.com/cwe88108/Freedesk-TV/releases)** 下载对应架构的正式签名安装包（不确定设备位数时：主流 32 位电视盒子优先选 `armeabi-v7a`，较新 64 位盒子/平板/手机选 `arm64-v8a`）：

| 版本分支 | 适用系统 | 架构（ABI） | 版本号 | Release 安装包文件名 | 内置自动更新索引 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **标准版（推荐）** | Android 8.0+（`minSdk = 26`） | `armeabi-v7a` | `V2.1.1` (`code 20101`) | `Freedesk-TV-V2.1.1-armeabi-v7a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update.json` |
| **标准版（推荐）** | Android 8.0+（`minSdk = 26`） | `arm64-v8a` | `V2.1.1` (`code 20101`) | `Freedesk-TV-V2.1.1-arm64-v8a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update.json` |
| **低版本兼容版** | Android 5.0–7.1+（`minSdk = 21`） | `armeabi-v7a` | `V2.1.1-android5-7` (`code 20101`) | `Freedesk-TV-V2.1.1-android5-7-armeabi-v7a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update-android5-7.json` |
| **低版本兼容版** | Android 5.0–7.1+（`minSdk = 21`） | `arm64-v8a` | `V2.1.1-android5-7` (`code 20101`) | `Freedesk-TV-V2.1.1-android5-7-arm64-v8a-release.apk` | `https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update-android5-7.json` |

> 各安装包精确字节数、SHA-256 校验值与签名指纹均随每次 Release 附带在 `SHA256SUMS.txt`、`update.json` 与 `update-android5-7.json` 中；应用内 **「设置」 → 「更新」** 会自动校验 HTTPS 清单、ABI 架构、SHA-256 与签名证书一致性后执行升级。
>
> 低版本兼容版的详细 API 21–25 改造说明参见 [Android5-7/README.md](Android5-7/README.md)。

---

## 从源码构建

环境要求：**JDK 17**、**Android SDK**（设置 `ANDROID_HOME` 或在根目录配置 `local.properties`）。

### 构建标准版（Android 8.0+）

```powershell
# 运行全部主机单元测试（405 项）
.\gradlew.bat --no-daemon :app:checkCatalog

# 构建指定架构 Release 包（未提供签名环境变量时可构建 assemblePerformanceOptimized 测试包）
.\gradlew.bat --no-daemon "-PtargetAbi=armeabi-v7a" :app:assembleRelease
.\gradlew.bat --no-daemon "-PtargetAbi=arm64-v8a" :app:assembleRelease
```

### 构建低版本兼容版（Android 5.0–7.1+）

```powershell
Set-Location Android5-7
# 运行全部主机单元测试（408 项）
.\gradlew.bat --no-daemon :app:checkCatalog

# 构建指定架构 Release 包
.\gradlew.bat --no-daemon "-PtargetAbi=armeabi-v7a" :app:assembleRelease
.\gradlew.bat --no-daemon "-PtargetAbi=arm64-v8a" :app:assembleRelease
```

---

## 仓库目录结构

- `app/`：主工程源码（Android 8.0+，`minSdk = 26`）
- `Android5-7/`：独立低版本兼容工程（Android 5.0–7.1+，`minSdk = 21`）
- `native/dovi-rpu/`：Rust 原生杜比视界 RPU 零拷贝解析与融合库（16KB 页对齐）
- `compat-lab/`：第三方运行包兼容测试实验室模块
- `scripts/`：本地构建、更新清单生成（`generate_update_feed.py`）与 ADB 辅助脚本
- `docs/assets/screenshots/`：软件脱敏真机界面截图

---

## 免责声明

1. 本项目仅作为开源的本地与网络流媒体播放框架进行技术交流与学习，**软件本体不包含、不提供、不推荐任何第三方视频源、直播源或解析接口；仅对少量用户自行导入的运行包保留摘要固定的兼容校验档案**。
2. 用户通过本软件导入和访问的所有外部配置、运行包与媒体内容均由用户自行选择并承担相应法律责任，请严格遵守所在国家与地区的法律法规及版权保护规定。
3. 若任何内容涉及版权或合法权益问题，请联系对应第三方内容提供方处理。
