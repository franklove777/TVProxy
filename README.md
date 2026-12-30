# TVProxy (Android TV · Sing-box / Mihomo 双核 + Jetpack Compose for TV)

基于 **Sing-box (`libbox.aar`) / Mihomo (Clash.Meta) 双核 Product Flavors** 与 **Jetpack Compose for TV** 构建的 Android TV 代理客户端核心框架。

## 双核编译与目录结构

项目在 `app/build.gradle.kts` 中配置了 `flavorDimensions += "core"` 及 `singbox`、`mihomo` 两个 Product Flavors，编译变体互不干扰：

- **构建变体**：`singboxDebug` / `singboxRelease`（包名后缀 `.singbox`）、`mihomoDebug` / `mihomoRelease`（包名后缀 `.mihomo`），支持同机共存安装。
- **公共层 (`app/src/main`)**：完全不依赖任何具体代理内核库。
  - `ProxyCoreContracts.kt`：定义内核无关的 `TunConfig`、`VpnHostCallback`、`ProxyKernelController`、`KernelConfigAdapter`、`KernelApiClient` 契约。
  - `ClashApiClient.kt`：共享 `127.0.0.1:9090` Clash REST + WebSocket 遥测客户端基类。
  - `TVProxyVpnService.kt`：原生 `VpnService` 壳，统一负责前台保活通知、TUN 网卡建立与应用级白名单/黑名单分流。
  - `ConfigRepository.kt`、`LanConfigServer.kt`、`TVProxyViewModel.kt` 及 Compose for TV 单屏三区 UI。
- **Sing-box 独立 Source Set (`app/src/singbox`)**：
  - `libs/libbox.aar`：通过 `singboxImplementation` 仅在 `singbox` flavor 引入。
  - `java/.../core/CoreKernelProvider.kt`、`SingBoxConfigAdapter.kt`（JSON 校验与 `experimental.clash_api` 注入）、`SingBoxApiClient.kt`。
  - `java/.../vpn/LibboxPlatformBridge.kt`、`SingBoxKernelController.kt`。
  - `res/values/strings.xml`：独立应用名称与通知描述。
- **Mihomo 独立 Source Set (`app/src/mihomo`)**：
  - `libs/mihomo.aar`（及可选 `jniLibs/<abi>/`）：通过 `mihomoImplementation` 仅在 `mihomo` flavor 引入。
  - `java/.../core/CoreKernelProvider.kt`、`MihomoConfigAdapter.kt`（YAML 校验与 `external-controller` 注入）、`MihomoApiClient.kt`（支持 `PUT /configs?force=true` 热重载）。
  - `java/.../vpn/MihomoPlatformBridge.kt`、`MihomoKernelController.kt`。
  - `res/values/strings.xml`：独立应用名称与通知描述。

## 核心架构特性

1. **内核通信接口（`127.0.0.1:9090`）**
   - REST：`GET /proxies` 定时轮询、`PUT /proxies/{group}` 切换节点、`GET /proxies/{name}/delay` 并发测速、`GET /version` 探测。
   - WebSocket：自动重连订阅 `ws://127.0.0.1:9090/traffic`（实时上下行网速）和 `ws://127.0.0.1:9090/connections`（活跃连接数与累计流量）。

2. **Jetpack Compose for TV 单屏三区布局与焦点锁定**
   - 单屏三区：`TopStatusBar`（顶部状态栏，含当前内核徽标）+ `MasterControlPanel`（左侧主控开关与辅助卡片）+ `ProxyNodeGrid`（右侧 2 列节点网格）。
   - 强焦点反馈与边界锁死：页面打开及弹窗关闭后自动聚焦主控开关，防止 TV 遥控器丢焦。

3. **应用级分流逻辑**
   - `InstalledAppsScanner`：启动时后台扫描非系统应用并暴露给局域网手机端 Web 控制台（`0.0.0.0:8080`）。
   - `TVProxyVpnService.applySplitTunnelRules`：支持 `GLOBAL` / `WHITELIST`（`addAllowedApplication`） / `BLACKLIST`（`addDisallowedApplication`）。

## 构建准备

1. 按需准备目标内核库（两者互不依赖，可只放需要编译的内核）：
   - **Sing-box 变体**：放置 `libbox.aar` 至 `app/src/singbox/libs/libbox.aar`（详见 `app/src/singbox/libs/README.txt`）。
   - **Mihomo 变体**：放置 `mihomo.aar`（或 `libclash.aar`）至 `app/src/mihomo/libs/`（详见 `app/src/mihomo/libs/README.txt`）。
2. 使用 Android Studio（JDK 17 / Android SDK 35）打开项目并执行 Gradle Sync，在 Build Variants 中选择 `singboxDebug` 或 `mihomoDebug` 编译运行：
   - 命令行构建示例：`./gradlew :app:assembleSingboxDebug` 或 `./gradlew :app:assembleMihomoDebug`。
3. 在 Android TV 设备或模拟器上运行后，点击「手机扫码配置 / 分流」，手机扫码上传对应内核配置（Sing-box JSON 或 Mihomo YAML）并授权启动 VPN。
