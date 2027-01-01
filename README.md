<p align="center">
  <img src="app/src/main/res/drawable-xhdpi/tv_banner_img.png" alt="TVproxy Banner" width="520" />
</p>

<h1 align="center">TVproxy</h1>

<p align="center">
  专为 <strong>Android TV / 投影仪 / 电视盒子</strong> 打造的极简代理客户端<br/>
  基于 <strong>Sing-box (libbox)</strong> 内核 + <strong>Jetpack Compose for TV</strong> + <strong>手机局域网四栏 Web 控制台</strong>
</p>

---

## 快速下载（GitHub Releases）

每次推送至 `main` 分支均由 GitHub Actions 自动编译并发布至 [`singbox-latest`](https://github.com/franklove777/TVProxy/releases/tag/singbox-latest)：

| 设备架构 | 适用设备 | 直链下载 |
| --- | --- | --- |
| **arm64-v8a（推荐）** | 主流 64 位 Android TV、智能投影仪、新款电视盒子 | [TVProxy-singbox-arm64-v8a.apk](https://github.com/franklove777/TVProxy/releases/download/singbox-latest/TVProxy-singbox-arm64-v8a.apk) |
| **armeabi-v7a** | 老款 32 位电视与电视盒子 | [TVProxy-singbox-armeabi-v7a.apk](https://github.com/franklove777/TVProxy/releases/download/singbox-latest/TVProxy-singbox-armeabi-v7a.apk) |

---

## 界面预览与动态演示

### 动态演示（电视主屏 / 流量曲线 / 出口与入口 IP / 暖白主题 / 手机四栏控制台）

<p align="center">
  <img src="docs/assets/tvproxy-demo.gif" alt="TVproxy 动态演示" width="820" />
</p>

### 电视端大屏主界面（单屏三区 + 自由看板 + 机场策略组 + 测速排序）

<p align="center">
  <img src="docs/assets/tv-home-dark.png" alt="TVproxy 电视端主界面" width="820" />
</p>

### 电视端「流量统计」与「出口 / 入口 IP 信息」弹窗

<p align="center">
  <img src="docs/assets/tv-ip-traffic.png" alt="TVproxy 流量统计与 IP 信息" width="820" />
</p>

### 手机端局域网四栏 Web 控制台（免装 App，扫码直达）

<p align="center">
  <img src="docs/assets/mobile-webui.png" alt="TVproxy 手机端四栏 Web 控制台" width="820" />
</p>

---

## 核心特性

### 1. 专为遥控器与客厅大屏设计
- **单屏三区布局**：顶部实时状态栏 + 可定制自由看板 + 左侧主控面板 / 右侧代理节点网格，所有高频操作一屏直达。
- **模块化自由看板**：支持遥控器勾选增减与排序 **运行模式、流量统计、IP 信息、外网连通、当前订阅、电视应用、连接与流量** 等功能卡片。
- **防眩光双主题**：内置**防眩光深色**（投影仪 / 暗光客厅友好）与**暖白明亮**双主题，首帧预加载无闪动。
- **闭合焦点导航**：页面与弹窗焦点路径完整闭环，告别遥控器丢焦。

### 2. 多格式订阅解析与机场原始分类保留
- **全格式兼容**：支持原生 **Sing-box JSON**、**Clash / FlClash YAML**（含多行块状与单行 `{...}` 流式写法）以及 **Base64 / 明文分享链接**（SS / VMess / VLESS / Trojan / Hysteria2 / TUIC / Socks5 / HTTP）。
- **完整保留机场策略组**：自动解析 Clash YAML 中的 `proxy-groups`（含 `select`、`url-test`、`fallback`、`load-balance` 及 `include-all` / `filter` / `exclude-filter` 正则分组），在**电视端节点网格上方**和**手机端「代理」页顶部**原样展示机场分类标签，自动打破循环引用。
- **Sing-box v1.12 兼容清洗**：导入与启动前自动将 TUN 协议栈规范为无 Root 电视标配的纯用户态 `gvisor`，并自动清理订阅中常见的 `flow: null`、非法 uTLS 指纹、非法 Reality `short_id` 及不兼容的 `obfs` 字段。

### 3. 手机局域网四栏 Web 控制台（免装手机 App）
电视端打开「手机扫码导入」，同局域网手机扫码即可打开暖白风格控制面板（默认端口 `8080`），导入成功后电视二维码弹窗自动收起并将焦点归位至主控开关：
- **配置**：多订阅档案管理、流量与到期日解析、URL 订阅导入（含超时快速失败与「手机直拉推送 / 手机浏览器下载 / 本地文件导入」一键兜底）、摄像头直接扫码识别（内置 ZXing，不弹图库）、手动配置编辑。
- **代理**：按机场分类浏览并切换节点，一键发起**全分组真实节点 8 并发测速**；测速中逐个实时亮出延迟，测完后自动汇总子分组代表延迟并**按延迟升序排序**（最快节点置顶、超时节点沉底）。
- **仪表盘**：
  - **流量统计**：平滑双曲线实时上传/下载折线图 + 6 宫格核心指标（上传速度、下载速度、活跃连接、上传量、下载量、内核占用）；
  - **IP 信息**：同步探测**代理出口 IP**（国旗、国家/地区、ASN 自治域、ISP 服务商、组织、位置、时区）与**本地宽带入口 IP**，支持一键隐藏/显示 IP；
  - **出站模式热切换**：规则模式（国内常见域名与局域网直连、海外走代理）/ 全局模式 / 直连模式；
  - **外网与流媒体连通检测**：一键并发实测 Google、YouTube、GitHub、Netflix、Disney+、ChatGPT、Claude、Spotify 连通状态与出口地区。
- **分流**：自动扫描电视端可启动与非系统应用（电视端与手机端均可查看勾选），支持**全局代理 / 白名单 / 黑名单**应用级分流并热重建 TUN。

---

## 快速上手（3 步）

1. **安装并启动**：将对应架构的 APK 安装到 Android TV / 投影仪，打开 **TVproxy**。
2. **手机扫码导入订阅**：遥控器选中左侧「手机扫码配置」，用手机浏览器扫描屏幕二维码（或直接访问屏幕显示的 `http://电视IP:8080`），在「配置」页点击右上角 `+` 导入你的机场订阅链接或本地 `.yaml`/`.json` 文件；导入成功后电视二维码会自动收起。
3. **开启代理与测速**：回到电视主界面直接按 OK 开启代理（首次启动同意系统 VPN 授权），随后按需在电视或手机端执行「全部节点测速」并切换最快节点。

> **提示**：若机场订阅域名在电视直连环境下被拦截导致拉取超时，直接在手机导入弹窗里点击「手机浏览器打开下载」下载配置文件，再点击「选择刚下载的文件导入」即可 1 秒同步到电视。

---

## 项目结构与双核架构

项目在 [app/build.gradle.kts](app/build.gradle.kts) 中通过 `flavorDimensions += "core"` 划分了 `singbox` 与 `mihomo` 两个独立 Product Flavors：

```text
app/src/
├── main/                       # 内核无关公共层（UI、VPN 壳、订阅转换、LAN 控制台）
│   ├── java/com/tvproxy/app/
│   │   ├── core/               # ProxyCoreContracts、ClashApiClient (127.0.0.1:9090)、ConnectivityChecker
│   │   ├── data/               # ConfigRepository、SubscriptionConverter、InstalledAppsScanner
│   │   ├── model/              # TVProxyModels（状态、节点、策略组、IP 信息、流量采样）
│   │   ├── server/             # LanConfigServer (NanoHTTPD :8080)、QrCodeGenerator
│   │   ├── ui/                 # TVProxyViewModel、TVProxyHomeScreen、组件与主题
│   │   └── vpn/                # TVProxyVpnService（原生 VpnService + 分应用分流）
│   └── res/                    # 自适应图标 (ic_launcher)、16:9 TV Banner (tv_banner) 等资源
├── singbox/                    # Sing-box 生产变体（已接入 libbox.aar 与 GitHub Actions CI）
│   └── java/.../               # CoreKernelProvider、SingBoxConfigAdapter、SingBoxApiClient、LibboxPlatformBridge、SingBoxKernelController
└── mihomo/                     # Mihomo 扩展变体骨架（已解耦 YAML 适配与控制面，预留内核 AAR 接入）
    └── java/.../               # CoreKernelProvider、MihomoConfigAdapter、MihomoApiClient、MihomoPlatformBridge、MihomoKernelController
```

---

## 本地构建与 CI 说明

### 环境要求
- **JDK 17** + **Android SDK 35**（`minSdk 24`、`targetSdk 35`）
- **Sing-box 内核包**：将 `libbox.aar` 放入 `app/src/singbox/libs/libbox.aar`（详见 [app/src/singbox/libs/README.txt](app/src/singbox/libs/README.txt)）

### 常用构建命令
```bash
# 编译 Sing-box 变体（自动按 arm64-v8a / armeabi-v7a 分包）
./gradlew :app:assembleSingboxDebug

# 编译 Release 包
./gradlew :app:assembleSingboxRelease
```

### GitHub Actions 自动构建
工作流配置位于 [.github/workflows/build-singbox.yml](.github/workflows/build-singbox.yml)，推送至 `main` 后会自动拉取/构建 `libbox.aar`、打包双架构 APK 并更新 `singbox-latest` Release。

---

## 诊断与排查

- **查看内核报错**：若代理启动失败，左侧主控卡片与手机端仪表盘会完整保留内核原始错误信息。
- **获取崩溃堆栈**：应用内置本地未捕获异常记录器，如偶发闪退，重启电视端后用手机访问 `http://电视IP:8080/api/crash` 即可查看最近一次完整堆栈。
