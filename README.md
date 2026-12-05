# Freedesk-TV

> **声明：本软件由 AI 从零独立架构设计、编写代码并经多轮真机调试打磨而成。**  
> **Freedesk-TV 是一个纯开源空壳媒体播放器客户端，不内置、不提供、不托管任何第三方影视接口或视频内容；所有内容源均由用户自行导入与管理。**

[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%2F%20Box%20%2F%20Pad%20%2F%20Phone-3DDC84?logo=android&logoColor=white)](#安装包版本说明)
[![ABI](https://img.shields.io/badge/ABI-armeabi--v7a%20%2B%20arm64--v8a-blue)](#安装包版本说明)
[![Version](https://img.shields.io/badge/Version-V1.0.204-orange)](#安装包版本说明)
[![Built by AI](https://img.shields.io/badge/Built%20From%20Scratch-By%20AI-8A2BE2)](#项目简介)

---

## 项目简介

**Freedesk-TV** 是 [free-new-desk](https://github.com/cwe88108/Freedesk-TV) 生态下的原生 Android TV 媒体聚合客户端，基于 **Kotlin + Jetpack Compose + Material for TV + Media3 (ExoPlayer)** 构建，兼顾老旧电视盒子与新一代大屏设备的流畅体验。

### 核心特性

- **深度兼容主流 TVBox 接口生态**
  - 支持标准 TVBox JSON 配置、多仓管理、M3U / 分组 TXT 直播源、直连点播源、单文件 JS（drpy）源与 CatVod DEX 动态运行包。
  - 支持 **标准 DEX、通用保护壳 DEX（含原生解密库）与远程引导保护壳 DEX（如 Amns / Aowu 等轻量一级引导壳）**，确认导入后自动按包去重预检并一键批量启用兼容源。
  - 兼容主流插件本地代理规范（优先绑定 `127.0.0.1:9978..9999`、内置 `/proxy?do=ck` 探活、`localProxy` / `proxyLocal` 兼容、HLS / MPEG-DASH 本地代理流自动识别）。
  - 兼容豆瓣/推荐榜单索引源（`indexs: 1`），点击影片自动跨源全站聚合搜索可播线路。
- **高容错播控与蓝光原盘直解**
  - 内置纯 Kotlin **蓝光原盘 `.iso`（UDF 1.02–2.60 / ISO-9660）直解引擎**，零额外 `.so` 体积即可硬解播放并支持精确 Seek。
  - 支持多解析器健康记忆与自动轮询切换；点播首帧遇到坏清单、失效域名或未登录网盘线路时，自动跳过同族网盘并优先切换至可用直连备用线路。
  - 支持无后缀本地代理流的 `HLS → DASH` 容器自愈重建、断流无感续播、断点记忆、画质/音轨/字幕切换与倍速控制。
- **独立安全隔离与极致流畅体验**
  - 第三方动态运行包运行在独立 `:sources` 进程中，按文件 **SHA-256 原子授权**（包更新自动失效），网页嗅探按单源默认关闭、按需开启。
  - 动态源磁盘 SWR 缓存秒开、内置 ART Baseline Profile（安装即 AOT 编译）、大屏遥控高对比四态焦点与多设备（电视 / 投影仪 / 平板 / 手机横竖屏）自适应比例布局。
- **双版本全设备覆盖**
  - **标准版（`minSdk = 26`）**：面向 Android 8.0 及以上电视盒子、智能电视、平板与手机。
  - **低版本兼容版（`Android5-7`，`minSdk = 21`）**：专为 Android 5.0 / 5.1 / 6.0 / 7.0 / 7.1 老电视与老盒子打造，向上兼容至最新 Android 系统。

---

## 软件真实截图

以下截图均采集自电视盒子真机（`1920×1080`，接口地址与局域网 IP 已作示例脱敏处理）：

### 1. 影视海报墙主界面
![影视海报墙主界面](docs/assets/screenshots/01-vod-home.png)

### 2. 宽屏 3 列切源弹窗（自动聚焦当前子源）
![宽屏 3 列切源弹窗](docs/assets/screenshots/02-source-picker.png)

### 3. 影片详情、多线路切换与剧集选择
![影片详情与多线路选集](docs/assets/screenshots/03-detail-lines.png)

### 4. 来源管理、仓库管理与一键运行包预检
![来源管理与仓库管理](docs/assets/screenshots/04-sources-import.png)

### 5. 手机扫码推送配置（链接 / 文件 / JSON）
![手机扫码推送配置](docs/assets/screenshots/05-qr-pairing.png)

---

## 如何导入 TVBox 接口

软件提供 **3 种常用导入方式**，其中 **「手机扫码推送」** 最适合电视遥控器场景：

### 方式一：手机扫码推送（推荐）

1. 打开 Freedesk-TV，按遥控器左方向键进入左侧导航栏的 **「来源」**。
2. 移动焦点至右上角，点击 **「仓库管理」** 展开导入工具栏。
3. 点击 **「扫码推送」**，电视屏幕会弹出二维码、局域网访问地址（例如 `http://192.168.1.100:37123`）以及 **6 位配对短码**。
4. 确保手机与电视盒子处于**同一局域网（Wi-Fi）**，用手机扫描二维码（或直接在手机浏览器打开屏幕显示的地址）。
5. 在手机页面中输入 **6 位配对短码**，选择任意一种推送模式：
   - **配置链接**：粘贴你的 TVBox 接口 URL（支持含中文路径的 `http://` / `https://` 链接）；
   - **本地文件**：直接从手机上传 `.json` / `.m3u` / `.txt` 配置文件（最大 4 MB）；
   - **JSON 文本**：直接粘贴配置 JSON 内容。
6. 点击提交后，电视端弹窗会立即显示收到的链接或文件，按遥控器确认键点击 **「确认导入」** → 在导入预览窗口核对站点数量后点击 **「导入这些来源」**。

### 方式二：遥控器直接添加配置地址

1. 进入 **「来源」 → 「仓库管理」 → 「添加配置地址」**。
2. 使用输入法填入接口 URL 并确认，在导入预览页点击 **「导入这些来源」** 即可。

### 方式三：本地文件 / 配置目录导入

1. 将 `.json` / `.m3u` / `.txt` 配置文件拷贝到电视盒子本地存储或 U 盘。
2. 进入 **「来源」 → 「仓库管理」**，点击 **「选择 JSON 文件」**（调用系统文件选择器）或 **「配置目录导入」**（读取应用专属配置目录，绕过部分电视 ROM 缺失文件选择器的问题）。

### 导入后自动预检与使用提示

- **自动预检与启用**：点击「导入这些来源」后，软件会在后台自动对动态运行包去重下载、校验本机架构与安全契约，并自动启用全部兼容子源，顶部状态栏会实时提示启用数量；完成后切回 **「影视」** 或 **「直播」** 页即可直接使用。
- **切换子源**：在「影视」页右上角点击当前子源名称，即可打开宽屏 3 列切源弹窗快速切换。
- **网页嗅探源说明**：出于安全边界策略，需加载网页嗅探（`parse=1`）的子源默认关闭网页嗅探；若播放时提示「此来源未开启网页嗅探」，进入 **「来源」 → 找到对应子源 → 「管理此源」** 手动开启该源的网页嗅探开关即可。
- **多仓库切换**：若导入了多个接口仓，可在 **「来源」 → 「仓库管理」 → 「切换仓库」** 中管理或停用单个仓库。

---

## 安装包版本说明

请前往本仓库的 **[Releases](https://github.com/cwe88108/Freedesk-TV/releases)** 页面下载对应安装包。两套版本均提供 **32 位 + 64 位双架构兼用包（`armeabi-v7a` + `arm64-v8a`）**，不确定设备位数时直接安装即可：

| 版本分支 | 适用系统 | 包含架构 | 当前版本 | 体积 | 归档文件名 & SHA-256 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **标准版（推荐）** | Android 8.0+（`minSdk = 26`） | `armeabi-v7a`, `arm64-v8a` | `V1.0.204` (`code 205`) | `43.06 MiB` | `Freedesk-TV-V1.0.204-code205-performanceOptimized-armeabi-v7a-arm64-v8a.apk`<br>`acbf540272baf7b04d1ccf119b7da7494505fba6cc5cf06e88e6cbef72bb582b` |
| **低版本兼容版** | Android 5.0–7.1+（`minSdk = 21`） | `armeabi-v7a`, `arm64-v8a` | `V1.0.204-android5-7` (`code 205`) | `18.65 MiB` | `Freedesk-TV-V1.0.204-android5-7-armeabi-v7a-arm64-v8a-performanceOptimized.apk`<br>`99e8484221b96b70c51deb21a056276eb92f807fb7ded1316035ad8e46d092b6` |

> 低版本兼容版的详细 API 21–25 改造说明参见 [Android5-7/README.md](Android5-7/README.md)。

---

## 从源码构建

环境要求：**JDK 17**、**Android SDK**（设置 `ANDROID_HOME` 或在根目录配置 `local.properties`）。

### 构建标准版（Android 8.0+，双架构）

```powershell
# 运行全部主机单元测试（331 项）
.\gradlew.bat --no-daemon :app:checkCatalog

# 构建 32 位 + 64 位双架构优化包
.\gradlew.bat --no-daemon "-PtargetAbi=armeabi-v7a,arm64-v8a" :app:assemblePerformanceOptimized
```

### 构建低版本兼容版（Android 5.0–7.1+，双架构）

```powershell
Set-Location Android5-7
# 运行全部主机单元测试（332 项）与 API 21 NewApi/InlinedApi Lint 检查
.\gradlew.bat --no-daemon :app:checkCatalog :app:lintDebug

# 构建 32 位 + 64 位双架构优化包
.\gradlew.bat --no-daemon "-PtargetAbi=armeabi-v7a,arm64-v8a" :app:assemblePerformanceOptimized
```

---

## 仓库目录结构

- `app/`：主工程源码（Android 8.0+，`minSdk = 26`）
- `Android5-7/`：独立低版本兼容工程（Android 5.0–7.1+，`minSdk = 21`）与兼容版产物目录
- `compat-lab/`：第三方运行包兼容测试实验室模块
- `scripts/`：本地构建与 ADB 辅助脚本
- `docs/assets/screenshots/`：软件真机界面截图

---

## 免责声明

1. 本项目仅作为开源的本地与网络流媒体播放框架进行技术交流与学习，**软件本体不包含、不提供、不推荐任何第三方视频源、直播源或解析接口**。
2. 用户通过本软件导入和访问的所有外部配置、运行包与媒体内容均由用户自行选择并承担相应法律责任，请严格遵守所在国家与地区的法律法规及版权保护规定。
3. 若任何内容涉及版权或合法权益问题，请联系对应第三方内容提供方处理。

