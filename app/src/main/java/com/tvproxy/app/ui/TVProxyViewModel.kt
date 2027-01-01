package com.tvproxy.app.ui

import android.app.Application
import android.net.VpnService
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tvproxy.app.TVProxyApplication
import com.tvproxy.app.core.ConnectivityChecker
import com.tvproxy.app.core.CoreKernelProvider
import com.tvproxy.app.core.KernelApiClient
import com.tvproxy.app.model.ConnectionSummary
import com.tvproxy.app.model.OutboundMode
import com.tvproxy.app.model.ProxyGroup
import com.tvproxy.app.model.ProxyNode
import com.tvproxy.app.model.ServiceCheckStatus
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import com.tvproxy.app.model.TVProxyUiState
import com.tvproxy.app.model.TrafficStats
import com.tvproxy.app.model.VpnState
import com.tvproxy.app.server.LanConfigServer
import com.tvproxy.app.server.QrCodeGenerator
import com.tvproxy.app.vpn.TVProxyVpnService
import com.tvproxy.app.vpn.VpnStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * TVProxy 主界面 ViewModel：
 * 1. 启动时扫描 TV 非系统应用列表，并拉起本地 NanoHTTPD 局域网配置服务。
 * 2. 观察 [VpnStateHolder] 状态；VPN 运行时自动连接 `127.0.0.1:9090` REST + WebSocket。
 * 3. 协调节点切换、并发测速、二维码弹窗显隐与配置热重载。
 */
class TVProxyViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as TVProxyApplication
    private val configRepository = app.configRepository
    private val appsScanner = app.installedAppsScanner

    private val apiClient: KernelApiClient = CoreKernelProvider.createApiClient(
        secretProvider = { configRepository.getClashApiSecret() }
    )

    private val _uiState = MutableStateFlow(
        TVProxyUiState(
            activeProfileName = configRepository.getActiveProfile()?.name ?: "默认配置",
            profiles = configRepository.profiles.value,
            activeProfileId = configRepository.activeProfileId.value,
            outboundMode = configRepository.outboundMode.value,
            serviceChecks = ConnectivityChecker.defaultServices(),
            splitTunnelConfig = configRepository.splitTunnelConfig.value,
            lanServerUrl = "http://${QrCodeGenerator.getLanIpv4Address()}:${LanConfigServer.DEFAULT_PORT}"
        )
    )
    val uiState: StateFlow<TVProxyUiState> = _uiState.asStateFlow()

    private var lanServer: LanConfigServer? = null
    private var telemetryJob: Job? = null

    init {
        scanInstalledAppsOnStartup()
        startLanConfigServer()
        observeCoreAndConfigStates()
    }

    /**
     * App 启动时自动读取已安装的非系统应用列表，用于局域网手机端勾选分流名单。
     */
    private fun scanInstalledAppsOnStartup() {
        viewModelScope.launch {
            val apps = appsScanner.scanNonSystemApps()
            _uiState.update { it.copy(installedApps = apps) }
            Log.i(TAG, "Scanned ${apps.size} non-system apps on startup")
        }
    }

    fun refreshInstalledApps() {
        viewModelScope.launch {
            val apps = appsScanner.scanNonSystemApps()
            _uiState.update { it.copy(installedApps = apps) }
            Log.i(TAG, "Refreshed ${apps.size} TV apps")
        }
    }

    private fun startLanConfigServer() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val server = LanConfigServer(
                    port = LanConfigServer.DEFAULT_PORT,
                    configRepository = configRepository,
                    installedAppsProvider = { _uiState.value.installedApps },
                    onRefreshInstalledApps = {
                        kotlinx.coroutines.runBlocking {
                            appsScanner.scanNonSystemApps().also { fresh ->
                                _uiState.update { it.copy(installedApps = fresh) }
                            }
                        }
                    },
                    uiStateProvider = { _uiState.value },
                    onConfigUpdated = {
                        // 手机端导入或更新配置成功后自动收起电视端扫码弹窗，焦点自动回到主控开关
                        _uiState.update { state ->
                            if (state.isQrDialogVisible) state.copy(isQrDialogVisible = false) else state
                        }
                        TVProxyVpnService.reloadIfRunning(app)
                    },
                    onSplitTunnelUpdated = {
                        TVProxyVpnService.reloadIfRunning(app)
                    },
                    onOutboundModeUpdated = { mode ->
                        applyOutboundModeToKernel(mode)
                    },
                    onSelectNode = { groupName, nodeName ->
                        selectNodeByName(nodeName, groupName)
                    },
                    onTestAllDelays = {
                        testAllNodesDelay()
                    },
                    onToggleVpn = {
                        toggleVpnFromLan()
                    },
                    onCheckServices = {
                        checkAllServices()
                    },
                    crashLogProvider = { app.readLastCrashLog() },
                    cacheDir = app.cacheDir
                )
                server.start(30_000, false)
                lanServer = server
                val ip = QrCodeGenerator.getLanIpv4Address()
                _uiState.update {
                    it.copy(lanServerUrl = "http://$ip:${LanConfigServer.DEFAULT_PORT}")
                }
                Log.i(TAG, "LanConfigServer started on http://$ip:${LanConfigServer.DEFAULT_PORT}")
            }.onFailure { err ->
                Log.e(TAG, "Failed to start LanConfigServer", err)
            }
        }
    }

    private fun observeCoreAndConfigStates() {
        viewModelScope.launch {
            combine(
                VpnStateHolder.state,
                VpnStateHolder.message,
                configRepository.splitTunnelConfig,
                configRepository.configUpdatedAt
            ) { vpnState, message, splitConfig, updatedAt ->
                QuadState(vpnState, message, splitConfig, updatedAt)
            }.collect { (vpnState, message, splitConfig, updatedAt) ->
                _uiState.update {
                    it.copy(
                        vpnState = vpnState,
                        statusMessage = message,
                        splitTunnelConfig = splitConfig,
                        lastConfigUpdatedAt = updatedAt
                    )
                }
                if (vpnState == VpnState.RUNNING) {
                    startKernelTelemetry()
                } else {
                    stopKernelTelemetry()
                }
            }
        }

        viewModelScope.launch {
            combine(
                configRepository.profiles,
                configRepository.activeProfileId,
                configRepository.configUpdatedAt
            ) { profiles, activeId, updatedAt ->
                Triple(profiles, activeId, updatedAt)
            }.collect { (profiles, activeId, _) ->
                val activeName = profiles.firstOrNull { it.id == activeId }?.name ?: "默认配置"
                val preview = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    configRepository.getLocalNodesPreview()
                }
                _uiState.update { current ->
                    val delayMap = collectDelayMap(current)
                    val incomingGroups = preview.groups.ifEmpty {
                        if (preview.nodes.isNotEmpty()) {
                            listOf(
                                ProxyGroup(
                                    name = preview.groupName,
                                    type = "Selector",
                                    selectedNode = preview.selectedNode,
                                    nodes = preview.nodes
                                )
                            )
                        } else {
                            emptyList()
                        }
                    }
                    val mergedGroups = applyDelayMapToGroups(incomingGroups, delayMap)
                    val activeGroup = mergedGroups.firstOrNull { it.name == current.activeGroupName }
                        ?: mergedGroups.firstOrNull { it.name == preview.groupName }
                        ?: mergedGroups.firstOrNull()

                    current.copy(
                        profiles = profiles,
                        activeProfileId = activeId,
                        activeProfileName = activeName,
                        proxyGroups = mergedGroups,
                        activeGroupName = activeGroup?.name ?: preview.groupName,
                        selectedNodeName = activeGroup?.selectedNode ?: preview.selectedNode,
                        nodes = activeGroup?.nodes ?: emptyList()
                    )
                }
            }
        }

        viewModelScope.launch {
            configRepository.outboundMode.collect { mode ->
                _uiState.update { it.copy(outboundMode = mode) }
            }
        }
    }

    /**
     * 启动本地 127.0.0.1:9090 REST 轮询 + `/traffic` & `/connections` WebSocket 实时订阅。
     */
    private fun startKernelTelemetry() {
        if (telemetryJob?.isActive == true) return
        telemetryJob = viewModelScope.launch {
            launch {
                apiClient.pollProxySnapshot(intervalMs = 5_000L).collect { result ->
                    result.onSuccess { snapshot ->
                        _uiState.update { current ->
                            // 保留正在测速状态和刚测出的延迟，同时保持用户当前正在浏览的机场分类标签
                            val delayMap = collectDelayMap(current)
                            val testingSet = collectTestingSet(current)
                            val incomingGroups = snapshot.groups.ifEmpty {
                                if (snapshot.nodes.isNotEmpty()) {
                                    listOf(
                                        ProxyGroup(
                                            name = snapshot.groupName,
                                            type = "Selector",
                                            selectedNode = snapshot.selectedNode,
                                            nodes = snapshot.nodes
                                        )
                                    )
                                } else {
                                    emptyList()
                                }
                            }
                            val mergedGroups = incomingGroups.map { group ->
                                group.copy(
                                    nodes = group.nodes.map { node ->
                                        node.copy(
                                            delayMs = node.delayMs ?: delayMap[node.name],
                                            isTesting = node.name in testingSet
                                        )
                                    }
                                )
                            }
                            val activeGroup = mergedGroups.firstOrNull { it.name == current.activeGroupName }
                                ?: mergedGroups.firstOrNull { it.name == snapshot.groupName }
                                ?: mergedGroups.firstOrNull()

                            current.copy(
                                isApiReachable = true,
                                proxyGroups = mergedGroups,
                                activeGroupName = activeGroup?.name ?: snapshot.groupName,
                                selectedNodeName = activeGroup?.selectedNode ?: snapshot.selectedNode,
                                nodes = activeGroup?.nodes ?: emptyList()
                            )
                        }
                    }.onFailure {
                        _uiState.update { it.copy(isApiReachable = false) }
                    }
                }
            }

            launch {
                apiClient.observeTrafficStream().collect { traffic ->
                    _uiState.update { it.copy(traffic = traffic, isApiReachable = true) }
                }
            }

            launch {
                apiClient.observeConnectionsStream().collect { summary ->
                    _uiState.update { it.copy(connections = summary, isApiReachable = true) }
                }
            }
        }
    }

    private fun stopKernelTelemetry() {
        telemetryJob?.cancel()
        telemetryJob = null
        _uiState.update {
            it.copy(
                isApiReachable = false,
                traffic = TrafficStats(),
                connections = ConnectionSummary()
            )
        }
    }

    private fun collectDelayMap(state: TVProxyUiState): Map<String, Int?> {
        val map = mutableMapOf<String, Int?>()
        state.proxyGroups.forEach { g ->
            g.nodes.forEach { n -> if (n.delayMs != null) map[n.name] = n.delayMs }
        }
        state.nodes.forEach { n -> if (n.delayMs != null) map[n.name] = n.delayMs }
        return map
    }

    private fun collectTestingSet(state: TVProxyUiState): Set<String> {
        val set = mutableSetOf<String>()
        state.proxyGroups.forEach { g ->
            g.nodes.forEach { n -> if (n.isTesting) set.add(n.name) }
        }
        state.nodes.forEach { n -> if (n.isTesting) set.add(n.name) }
        return set
    }

    private fun applyDelayMapToGroups(
        groups: List<ProxyGroup>,
        delayMap: Map<String, Int?>
    ): List<ProxyGroup> {
        return groups.map { g ->
            g.copy(nodes = g.nodes.map { n -> n.copy(delayMs = n.delayMs ?: delayMap[n.name]) })
        }
    }

    fun selectGroup(groupName: String) {
        _uiState.update { state ->
            val target = state.proxyGroups.firstOrNull { it.name == groupName } ?: return@update state
            state.copy(
                activeGroupName = target.name,
                selectedNodeName = target.selectedNode,
                nodes = target.nodes
            )
        }
    }

    fun selectNode(node: ProxyNode, groupName: String? = null) {
        val targetGroupName = groupName?.takeIf { it.isNotBlank() } ?: _uiState.value.activeGroupName
        val targetGroup = _uiState.value.proxyGroups.firstOrNull { it.name == targetGroupName }
        // URLTest / Fallback 等自动选优组由内核自动选择，忽略手动覆盖
        if (targetGroup != null && !targetGroup.type.equals("Selector", ignoreCase = true)) {
            return
        }

        // 立即更新 TV 界面选中态并持久化默认节点（未开启代理时也可提前选节点）
        _uiState.update { state ->
            val updatedGroups = state.proxyGroups.map { g ->
                if (g.name == targetGroupName) {
                    g.copy(
                        selectedNode = node.name,
                        nodes = g.nodes.map { it.copy(isSelected = it.name == node.name) }
                    )
                } else {
                    g
                }
            }
            val isCurrentGroup = state.activeGroupName == targetGroupName
            state.copy(
                proxyGroups = updatedGroups,
                selectedNodeName = if (isCurrentGroup) node.name else state.selectedNodeName,
                nodes = if (isCurrentGroup) {
                    state.nodes.map { it.copy(isSelected = it.name == node.name) }
                } else {
                    state.nodes
                }
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            configRepository.updatePreferredNode(targetGroupName, node.name)
            if (_uiState.value.vpnState == VpnState.RUNNING) {
                apiClient.selectProxyNode(targetGroupName, node.name)
            }
        }
    }

    fun selectNodeByName(nodeName: String, groupName: String? = null): Pair<Boolean, String> {
        val state = _uiState.value
        val trimmedNode = nodeName.trim()
        val targetGroupName = groupName?.takeIf { it.isNotBlank() } ?: state.activeGroupName
        val targetGroup = state.proxyGroups.firstOrNull { it.name == targetGroupName }
            ?: state.proxyGroups.firstOrNull { it.name.trim() == targetGroupName.trim() }
        if (targetGroup != null) {
            if (!targetGroup.type.equals("Selector", ignoreCase = true)) {
                return false to "「${targetGroup.name}」为自动选优组，由内核自动选择最快节点"
            }
            val targetNode = targetGroup.nodes.firstOrNull { it.name == nodeName }
                ?: targetGroup.nodes.firstOrNull { it.name.trim() == trimmedNode }
                ?: return false to "未在「${targetGroup.name}」中找到节点「$nodeName」"
            selectNode(targetNode, targetGroup.name)
            return true to "已切换「${targetGroup.name}」至「${targetNode.name}」"
        }
        val fallbackNode = state.nodes.firstOrNull { it.name == nodeName }
            ?: state.nodes.firstOrNull { it.name.trim() == trimmedNode }
            ?: return false to "未找到节点「$nodeName」"
        selectNode(fallbackNode, targetGroupName)
        return true to "已切换至节点「${fallbackNode.name}」"
    }

    fun selectProfile(profileId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            configRepository.selectProfile(profileId).onSuccess {
                TVProxyVpnService.reloadIfRunning(app)
            }
        }
    }

    private fun toggleVpnFromLan(): Pair<Boolean, String> {
        return when (_uiState.value.vpnState) {
            VpnState.RUNNING, VpnState.STARTING -> {
                TVProxyVpnService.stop(app)
                true to "已断开电视端代理"
            }

            VpnState.STOPPED, VpnState.ERROR -> {
                if (VpnService.prepare(app) != null) {
                    false to "首次启动需先在电视端按一次 OK 同意系统 VPN 授权"
                } else {
                    TVProxyVpnService.start(app)
                    true to "正在启动电视端代理..."
                }
            }

            VpnState.STOPPING -> false to "正在断开中，请稍候"
        }
    }

    fun setOutboundMode(mode: OutboundMode) {
        configRepository.saveOutboundMode(mode)
        _uiState.update { it.copy(outboundMode = mode) }
        applyOutboundModeToKernel(mode)
    }

    fun cycleOutboundMode() {
        setOutboundMode(_uiState.value.outboundMode.next())
    }

    private fun applyOutboundModeToKernel(mode: OutboundMode) {
        if (_uiState.value.vpnState != VpnState.RUNNING) return
        viewModelScope.launch(Dispatchers.IO) {
            apiClient.setOutboundMode(mode.apiValue).onFailure {
                // 若当前配置不含 clash_mode 规则，回退到热重载以应用新默认模式
                TVProxyVpnService.reloadIfRunning(app)
            }
        }
    }

    fun testAllNodesDelay() {
        val stateSnapshot = _uiState.value
        if (stateSnapshot.isTestingAllDelays || stateSnapshot.vpnState != VpnState.RUNNING) return

        val nonTestableTypes = setOf("selector", "urltest", "fallback", "loadbalance", "direct", "block")
        val groupNames = stateSnapshot.proxyGroups.map { it.name }.toSet()
        // 优先测当前分类下的真实节点；若当前主分类仅引用子分组，则测全部分组中的所有真实节点
        val currentRealNodes = stateSnapshot.nodes.filter {
            it.type.lowercase() !in nonTestableTypes && it.name !in groupNames && !it.name.equals("direct", ignoreCase = true)
        }
        val targetNames = (if (currentRealNodes.isNotEmpty()) {
            currentRealNodes.map { it.name }
        } else {
            stateSnapshot.proxyGroups.flatMap { it.nodes }
                .filter { it.type.lowercase() !in nonTestableTypes && it.name !in groupNames && !it.name.equals("direct", ignoreCase = true) }
                .map { it.name }
        }).distinct()

        if (targetNames.isEmpty()) return
        val targetSet = targetNames.toSet()

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    isTestingAllDelays = true,
                    proxyGroups = state.proxyGroups.map { g ->
                        g.copy(nodes = g.nodes.map { n -> if (n.name in targetSet) n.copy(isTesting = true) else n })
                    },
                    nodes = state.nodes.map { n -> if (n.name in targetSet) n.copy(isTesting = true) else n }
                )
            }

            // 限制 8 并发防止低功耗电视路由器打满，每测完一个节点即刻回写全部相关分组的 UI（实时渐进反馈）
            val semaphore = Semaphore(8)
            coroutineScope {
                targetNames.map { nodeName ->
                    async(Dispatchers.IO) {
                        val measured = semaphore.withPermit {
                            apiClient.testProxyDelay(
                                nodeName = nodeName,
                                timeoutMs = 3500
                            )
                        }
                        val finalDelay = measured ?: -1
                        _uiState.update { state ->
                            state.copy(
                                proxyGroups = state.proxyGroups.map { g ->
                                    g.copy(
                                        nodes = g.nodes.map { item ->
                                            if (item.name == nodeName) {
                                                item.copy(delayMs = finalDelay, isTesting = false)
                                            } else {
                                                item
                                            }
                                        }
                                    )
                                },
                                nodes = state.nodes.map { item ->
                                    if (item.name == nodeName) {
                                        item.copy(delayMs = finalDelay, isTesting = false)
                                    } else {
                                        item
                                    }
                                }
                            )
                        }
                    }
                }.awaitAll()
            }

            _uiState.update { state ->
                state.copy(
                    isTestingAllDelays = false,
                    proxyGroups = state.proxyGroups.map { g ->
                        g.copy(nodes = g.nodes.map { it.copy(isTesting = false) })
                    },
                    nodes = state.nodes.map { it.copy(isTesting = false) }
                )
            }
        }
    }

    fun checkAllServices() {
        if (_uiState.value.isCheckingServices) return
        viewModelScope.launch {
            val targets = _uiState.value.serviceChecks.ifEmpty { ConnectivityChecker.defaultServices() }
            _uiState.update { state ->
                state.copy(
                    isCheckingServices = true,
                    serviceChecks = targets.map {
                        it.copy(status = ServiceCheckStatus.CHECKING, latencyMs = null, detail = "检测中...")
                    }
                )
            }

            coroutineScope {
                targets.map { item ->
                    async(Dispatchers.IO) {
                        val checked = ConnectivityChecker.probeService(item)
                        _uiState.update { state ->
                            state.copy(
                                serviceChecks = state.serviceChecks.map { cur ->
                                    if (cur.id == checked.id) checked else cur
                                }
                            )
                        }
                    }
                }.awaitAll()
            }

            _uiState.update { it.copy(isCheckingServices = false) }
        }
    }

    fun checkSingleService(serviceId: String) {
        val target = _uiState.value.serviceChecks.firstOrNull { it.id == serviceId } ?: return
        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    serviceChecks = state.serviceChecks.map {
                        if (it.id == serviceId) {
                            it.copy(status = ServiceCheckStatus.CHECKING, latencyMs = null, detail = "检测中...")
                        } else {
                            it
                        }
                    }
                )
            }
            val checked = ConnectivityChecker.probeService(target)
            _uiState.update { state ->
                state.copy(
                    serviceChecks = state.serviceChecks.map {
                        if (it.id == serviceId) checked else it
                    }
                )
            }
        }
    }

    fun cycleSplitTunnelMode() {
        val current = configRepository.splitTunnelConfig.value
        val nextMode = when (current.mode) {
            SplitTunnelMode.GLOBAL -> SplitTunnelMode.WHITELIST
            SplitTunnelMode.WHITELIST -> SplitTunnelMode.BLACKLIST
            SplitTunnelMode.BLACKLIST -> SplitTunnelMode.GLOBAL
        }
        configRepository.saveSplitTunnelConfig(current.copy(mode = nextMode))
        TVProxyVpnService.reloadIfRunning(app)
    }

    fun toggleSplitTunnelPackage(packageName: String) {
        val current = configRepository.splitTunnelConfig.value
        val nextPackages = if (packageName in current.packages) {
            current.packages - packageName
        } else {
            current.packages + packageName
        }
        configRepository.saveSplitTunnelConfig(
            SplitTunnelConfig(mode = current.mode, packages = nextPackages)
        )
        TVProxyVpnService.reloadIfRunning(app)
    }

    fun openQrDialog() {
        val ip = QrCodeGenerator.getLanIpv4Address()
        _uiState.update {
            it.copy(
                lanServerUrl = "http://$ip:${LanConfigServer.DEFAULT_PORT}",
                isQrDialogVisible = true
            )
        }
    }

    fun dismissQrDialog() {
        _uiState.update { it.copy(isQrDialogVisible = false) }
    }

    fun onVpnPermissionDenied() {
        VpnStateHolder.update(VpnState.STOPPED, "已取消 VPN 授权")
    }

    override fun onCleared() {
        stopKernelTelemetry()
        runCatching { lanServer?.stop() }
        lanServer = null
        super.onCleared()
    }

    private data class QuadState(
        val vpnState: VpnState,
        val message: String,
        val splitConfig: com.tvproxy.app.model.SplitTunnelConfig,
        val updatedAt: Long
    )

    companion object {
        private const val TAG = "TVProxyViewModel"
    }
}
