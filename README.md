# TVProxy (Android TV · sing-box libbox + Jetpack Compose for TV)

基于 **sing-box (`libbox.aar`) 内核** 与 **Jetpack Compose for TV** 构建的 Android TV 代理客户端核心框架。

## 核心架构模块

1. **安卓原生壳（Kotlin）**
   - `TVProxyVpnService` (`app/src/main/java/com/tvproxy/app/vpn/TVProxyVpnService.kt`)：继承 `VpnService`，负责 TUN 虚拟网卡申请与建立、`NotificationChannel` + `startForeground`（兼容 Android 14 `FOREGROUND_SERVICE_SPECIAL_USE`）前台保活、sing-box 核心启停与热重载。
   - `LibboxPlatformBridge` (`app/src/main/java/com/tvproxy/app/vpn/LibboxPlatformBridge.kt`)：实现 `io.nekohasekai.libbox.PlatformInterface`，将 `openTun`、`autoDetectInterfaceControl (protect)`、默认网卡监控与 UID/包名映射桥接到 Android 系统。
   - `LanConfigServer` (`app/src/main/java/com/tvproxy/app/server/LanConfigServer.kt`) & `QrCodeGenerator` (`app/src/main/java/com/tvproxy/app/server/QrCodeGenerator.kt`)：基于 NanoHTTPD 在 `0.0.0.0:8080` 提供手机扫码 Web 控制台及 REST 接口（`GET /`、`/api/status`、`/api/config`、`/api/apps`、`POST /api/config`、`POST /api/split-tunnel`），配合 ZXing 在电视大屏生成二维码。

2. **内核通信接口（`127.0.0.1:9090`）**
   - `SingBoxApiClient` (`app/src/main/java/com/tvproxy/app/core/SingBoxApiClient.kt`)：使用 OkHttp + Kotlin Coroutines `Flow` 与本地 sing-box Clash API 通信：
     - REST：`GET /proxies` 定时轮询、`PUT /proxies/{group}` 切换节点、`GET /proxies/{name}/delay` 并发测速、`GET /version` 探测。
     - WebSocket：自动重连订阅 `ws://127.0.0.1:9090/traffic`（实时上下行网速）和 `ws://127.0.0.1:9090/connections`（活跃连接数与累计流量）。

3. **Jetpack Compose for TV 单屏三区布局与焦点锁定**
   - 单屏三区：`TopStatusBar`（顶部状态栏）+ `MasterControlPanel`（左侧主控开关与辅助卡片）+ `ProxyNodeGrid`（右侧 2 列节点网格）。
   - 强焦点反馈：`FocusableTvCard` 选中时平滑触发 **`scale(1.06f)` + `3.dp` 亮色粗边框 + 背景高亮 + 浮起阴影**。
   - 焦点锁死与边界控制：
     - 页面打开时与二维码弹窗关闭后，均强制 `masterSwitchFocusRequester.requestFocus()`，将焦点锁死在主控开关。
     - 左侧控制区锁死左边界（`left = FocusRequester.Cancel`），主控开关与节点网格第一行锁死上边界（`up = FocusRequester.Cancel`），节点网格第一列按左键精准跳回主控开关。

4. **应用级分流逻辑**
   - `InstalledAppsScanner` (`app/src/main/java/com/tvproxy/app/data/InstalledAppsScanner.kt`)：App 启动时在后台扫描已安装的非系统应用列表，排除自身包名后暴露给手机配置网页。
   - `TVProxyVpnService.applySplitTunnelRules`：根据手机端提交的模式调用原生 `VpnService.Builder`：
     - `WHITELIST`：调用 `addAllowedApplication(pkg)`（仅所选应用走代理）。
     - `BLACKLIST`：先调用 `addDisallowedApplication(packageName)` 防回环，再对黑名单包名调用 `addDisallowedApplication(pkg)` 直连。
     - `GLOBAL`：仅排除自身包名防回环。

## 构建准备

1. 编译或获取 `sing-box` Android AAR（`libbox.aar`），放置于 `app/libs/libbox.aar`（详见 `app/libs/README.txt`）。
2. 使用 Android Studio（JDK 17 / Android SDK 35）打开项目并执行 Gradle Sync。
3. 运行到 Android TV 设备或 Android TV 模拟器：
   - 点击左侧「手机扫码配置 / 分流」打开二维码弹窗。
   - 手机连接同一局域网后扫码，上传 sing-box JSON 配置与勾选分流应用。
   - 关闭弹窗（焦点自动回到主开关），按遥控器 OK 键授权并启动代理。

> 注：若使用的 `libbox.aar` 主版本较新或较旧，`LibboxPlatformBridge.kt` 中 `PlatformInterface` 的个别可选回调签名可能需要按所引入的 AAR 版本微调。
