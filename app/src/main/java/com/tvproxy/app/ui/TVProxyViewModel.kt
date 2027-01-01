package com.tvproxy.app.ui

import android.app.Application
import android.net.VpnService
import android.os.Debug
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tvproxy.app.TVProxyApplication
import com.tvproxy.app.core.ConnectivityChecker
import com.tvproxy.app.core.CoreKernelProvider
import com.tvproxy.app.core.KernelApiClient
import com.tvproxy.app.model.ConnectionSummary
import com.tvproxy.app.model.IpInfoState
import com.tvproxy.app.model.OutboundMode
import com.tvproxy.app.model.ProxyGroup
import com.tvproxy.app.model.ProxyNode
import com.tvproxy.app.model.ServiceCheckStatus
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import com.tvproxy.app.model.TVProxyUiState
import com.tvproxy.app.model.TrafficSample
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
import kotlinx.coroutines.delay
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
            hideTimeoutNodes = configRepository.hideTimeoutNodes.value,
            serviceChecks = ConnectivityChecker.defaultServices(),
            splitTunnelConfig = configRepository.splitTunnelConfig.value,
            lanServerUrl = "http://${QrCodeGenerator.getLanIpv4Address()}:${LanConfigServer.DEFAULT_PORT}"
        )
    )
    val uiState: StateFlow<TVProxyUiState> = _uiState.asStateFlow()

    private var lanServer: LanConfigServer? = null
    private var telemetryJob: Job? = null
    private var ipRefreshJob: Job? = null
    private var delayTestJob: Job? = null

    @Volatile
    private var sortByDelayEnabled: Boolean = false

    init {
        scanInstalledAppsOnStartup()
        startLanConfigServer()
        observeCoreAndConfigStates()
        refreshIpInfo()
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
                    onTestAllDelays = { priorityGroup ->
                        testAllNodesDelay(priorityGroup)
                    },
                    onSetHideTimeoutNodes = { hide ->
                        setHideTimeoutNodes(hide)
                    },
                    onToggleVpn = {
                        toggleVpnFromLan()
                    },
                    onCheckServices = {
                        checkAllServices()
                    },
                    onRefreshIpInfo = {
                        refreshIpInfo()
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
                    val wasStopped = telemetryJob?.isActive != true
                    startKernelTelemetry()
                    if (wasStopped) {
                        scheduleDelayedIpRefresh(1_200L)
                    }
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
                    val switchedProfile = current.activeProfileId != activeId
                    if (switchedProfile) sortByDelayEnabled = false
                    val delayMap = if (switchedProfile) emptyMap() else collectDelayMap(current)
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
                    val mergedGroups = finalizeGroups(
                        groups = applyDelayMapToGroups(incomingGroups, delayMap),
                        applySort = sortByDelayEnabled && !current.isTestingAllDelays
                    )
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
                        nodes = activeGroup?.nodes ?: emptyList(),
                        isSortedByDelay = sortByDelayEnabled
                    )
                }
            }
        }

        viewModelScope.launch {
            configRepository.outboundMode.collect { mode ->
                _uiState.update { it.copy(outboundMode = mode) }
            }
        }

        viewModelScope.launch {
            configRepository.hideTimeoutNodes.collect { hide ->
                _uiState.update { it.copy(hideTimeoutNodes = hide) }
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
                            val rawMergedGroups = incomingGroups.map { group ->
                                group.copy(
                                    nodes = group.nodes.map { node ->
                                        node.copy(
                                            delayMs = delayMap[node.name] ?: node.delayMs,
                                            isTesting = node.name in testingSet
                                        )
                                    }
                                )
                            }
                            val mergedGroups = finalizeGroups(
                                groups = rawMergedGroups,
                                applySort = sortByDelayEnabled
                            )
                            val activeGroup = mergedGroups.firstOrNull { it.name == current.activeGroupName }
                                ?: mergedGroups.firstOrNull { it.name == snapshot.groupName }
                                ?: mergedGroups.firstOrNull()

                            current.copy(
                                isApiReachable = true,
                                isSortedByDelay = sortByDelayEnabled,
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
                    val sample = TrafficSample(
                        timestampMs = System.currentTimeMillis(),
                        uploadBps = traffic.uploadBytesPerSec,
                        downloadBps = traffic.downloadBytesPerSec
                    )
                    val memBytes = currentProcessMemoryBytes()
                    _uiState.update { state ->
                        val nextHistory = (state.trafficHistory + sample).takeLast(MAX_TRAFFIC_SAMPLES)
                        state.copy(
                            traffic = traffic,
                            trafficHistory = nextHistory,
                            memoryUsageBytes = memBytes,
                            isApiReachable = true
                        )
                    }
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
            g.copy(nodes = g.nodes.map { n -> n.copy(delayMs = delayMap[n.name] ?: n.delayMs) })
        }
    }

    /**
     * 1. 为主策略组中引用的子策略组（如「香港节点」「自动选择」）自动汇总代表延迟（优先取其当前选中节点延迟，其次取组内最快有效延迟）；
     * 2. 当 [applySort] 为 true 时，对每个分组按延迟升序排序：有效低延迟排最前，未测速/直连居中，超时节点（-1）沉底。
     */
    private fun finalizeGroups(
        groups: List<ProxyGroup>,
        applySort: Boolean
    ): List<ProxyGroup> {
        if (groups.isEmpty()) return emptyList()

        // 计算每个子分组的代表延迟，使「节点选择」里的子分组卡片也能显示真实延迟并参与排序
        val groupRepresentativeDelay = mutableMapOf<String, Int>()
        groups.forEach { g ->
            val selectedDelay = g.nodes.firstOrNull { it.name == g.selectedNode }?.delayMs
            val fastestValid = g.nodes.mapNotNull { it.delayMs }.filter { it > 0 }.minOrNull()
            val allTimedOut = g.nodes.isNotEmpty() &&
                g.nodes.all { (it.delayMs ?: 0) < 0 || it.name.equals("direct", ignoreCase = true) } &&
                g.nodes.any { (it.delayMs ?: 0) < 0 }
            val rep = when {
                selectedDelay != null && selectedDelay > 0 -> selectedDelay
                fastestValid != null -> fastestValid
                allTimedOut -> -1
                else -> null
            }
            if (rep != null) groupRepresentativeDelay[g.name] = rep
        }

        return groups.map { g ->
            val enrichedNodes = g.nodes.map { node ->
                val repDelay = groupRepresentativeDelay[node.name]
                if (repDelay != null) {
                    node.copy(delayMs = repDelay)
                } else {
                    node
                }
            }
            val finalNodes = if (applySort) sortNodesByDelay(enrichedNodes) else enrichedNodes
            g.copy(nodes = finalNodes)
        }
    }

    private fun sortNodesByDelay(nodes: List<ProxyNode>): List<ProxyNode> {
        return nodes.withIndex()
            .sortedWith(
                compareBy<IndexedValue<ProxyNode>>(
                    { item ->
                        val d = item.value.delayMs
                        when {
                            d != null && d > 0 -> 0 // 有效测速节点优先排在最前
                            d == null -> 1          // 未测速/直连居中
                            else -> 2               // 超时(-1)沉底
                        }
                    },
                    { item ->
                        val d = item.value.delayMs
                        if (d != null && d > 0) d else Int.MAX_VALUE
                    },
                    { item -> item.index } // 相同条件下保持原顺序稳定
                )
            )
            .map { it.value }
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
                scheduleDelayedIpRefresh(900L)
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

    fun setHideTimeoutNodes(hide: Boolean) {
        configRepository.saveHideTimeoutNodes(hide)
        _uiState.update { it.copy(hideTimeoutNodes = hide) }
    }

    fun toggleHideTimeoutNodes() {
        setHideTimeoutNodes(!_uiState.value.hideTimeoutNodes)
    }

    fun testAllNodesDelay(priorityGroupName: String? = null) {
        val stateSnapshot = _uiState.value
        if (stateSnapshot.vpnState != VpnState.RUNNING) return

        val nonTestableTypes = setOf("selector", "urltest", "fallback", "loadbalance", "direct", "block")
        val groupNames = stateSnapshot.proxyGroups.map { it.name }.toSet()
        val isRealProxyNode: (ProxyNode) -> Boolean = { node ->
            node.type.lowercase() !in nonTestableTypes &&
                node.name !in groupNames &&
                !node.name.equals("direct", ignoreCase = true)
        }

        // 优先测当前屏幕（手机指定分组或电视当前分组）下的真实节点，随后测全部分组剩余节点
        val priorityGroup = priorityGroupName?.takeIf { it.isNotBlank() }?.let { gName ->
            stateSnapshot.proxyGroups.firstOrNull { it.name == gName }
        }
        val priorityNodes = (priorityGroup?.nodes ?: stateSnapshot.nodes)
            .filter(isRealProxyNode)
            .map { it.name }
            .distinct()
        val prioritySet = priorityNodes.toSet()

        val remainingNodes = stateSnapshot.proxyGroups.flatMap { it.nodes }
            .filter(isRealProxyNode)
            .map { it.name }
            .distinct()
            .filter { it !in prioritySet }

        val allTargets = priorityNodes + remainingNodes
        if (allTargets.isEmpty()) return
        val allTargetSet = allTargets.toSet()

        // 若上一次测速仍未结束，安全取消后立即重测，避免测速按钮“假死”失效
        delayTestJob?.cancel()
        delayTestJob = viewModelScope.launch {
            try {
                _uiState.update { state ->
                    state.copy(
                        isTestingAllDelays = true,
                        proxyGroups = state.proxyGroups.map { g ->
                            g.copy(nodes = g.nodes.map { n -> if (n.name in allTargetSet) n.copy(isTesting = true) else n })
                        },
                        nodes = state.nodes.map { n -> if (n.name in allTargetSet) n.copy(isTesting = true) else n }
                    )
                }

                // 16 并发 + 2.5 秒超时（配合 ClashApiClient 32 并发池，测速速度提升 3~4 倍）
                val semaphore = Semaphore(16)
                suspend fun probeBatch(batch: List<String>) {
                    if (batch.isEmpty()) return
                    coroutineScope {
                        batch.map { nodeName ->
                            async(Dispatchers.IO) {
                                val measured = semaphore.withPermit {
                                    apiClient.testProxyDelay(
                                        nodeName = nodeName,
                                        timeoutMs = 2500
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
                }

                // 第一阶段：先测完当前查看的分组，立刻生效排序（约 2~3 秒即刻看到排序与筛选结果）
                probeBatch(priorityNodes)
                sortByDelayEnabled = true
                applySortedSnapshot(keepTestingFlag = remainingNodes.isNotEmpty())

                // 第二阶段：继续测完其他所有分组，完成后全量汇总子分组延迟并排序
                probeBatch(remainingNodes)
                sortByDelayEnabled = true
                applySortedSnapshot(keepTestingFlag = false)
            } finally {
                _uiState.update { state ->
                    if (!state.isTestingAllDelays) {
                        state
                    } else {
                        val clearedGroups = state.proxyGroups.map { g ->
                            g.copy(nodes = g.nodes.map { it.copy(isTesting = false) })
                        }
                        val sortedGroups = finalizeGroups(clearedGroups, applySort = sortByDelayEnabled)
                        val activeGroup = sortedGroups.firstOrNull { it.name == state.activeGroupName }
                        state.copy(
                            isTestingAllDelays = false,
                            isSortedByDelay = sortByDelayEnabled,
                            proxyGroups = sortedGroups,
                            nodes = activeGroup?.nodes ?: state.nodes.map { it.copy(isTesting = false) }
                        )
                    }
                }
            }
        }
    }

    private fun applySortedSnapshot(keepTestingFlag: Boolean) {
        _uiState.update { state ->
            val groups = if (keepTestingFlag) {
                state.proxyGroups
            } else {
                state.proxyGroups.map { g ->
                    g.copy(nodes = g.nodes.map { it.copy(isTesting = false) })
                }
            }
            val sortedGroups = finalizeGroups(groups, applySort = true)
            val activeGroup = sortedGroups.firstOrNull { it.name == state.activeGroupName }
            val sortedActiveNodes = activeGroup?.nodes
                ?: sortNodesByDelay(
                    if (keepTestingFlag) state.nodes else state.nodes.map { it.copy(isTesting = false) }
                )
            state.copy(
                isTestingAllDelays = keepTestingFlag,
                isSortedByDelay = true,
                proxyGroups = sortedGroups,
                nodes = sortedActiveNodes
            )
        }
    }

    fun refreshIpInfo() {
        ipRefreshJob?.cancel()
        ipRefreshJob = viewModelScope.launch {
            _uiState.update { state ->
                state.copy(ipInfo = state.ipInfo.copy(isLoading = true))
            }
            coroutineScope {
                val exitDeferred = async(Dispatchers.IO) { ConnectivityChecker.fetchExitIp() }
                val entryDeferred = async(Dispatchers.IO) { ConnectivityChecker.fetchEntryIp() }
                val exit = exitDeferred.await()
                val entry = entryDeferred.await()
                _uiState.update { state ->
                    state.copy(
                        ipInfo = IpInfoState(
                            isLoading = false,
                            exitIp = exit,
                            entryIp = entry,
                            updatedAtMs = System.currentTimeMillis()
                        ),
                        memoryUsageBytes = currentProcessMemoryBytes()
                    )
                }
            }
        }
    }

    private fun scheduleDelayedIpRefresh(delayMs: Long) {
        ipRefreshJob?.cancel()
        ipRefreshJob = viewModelScope.launch {
            delay(delayMs)
            refreshIpInfo()
        }
    }

    private fun currentProcessMemoryBytes(): Long {
        val rt = Runtime.getRuntime()
        val jvmUsed = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        val nativeUsed = runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(0L)
        return jvmUsed + nativeUsed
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
        private const val MAX_TRAFFIC_SAMPLES = 60
    }
}
