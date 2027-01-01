package com.tvproxy.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tvproxy.app.model.VpnState
import com.tvproxy.app.ui.TVProxyViewModel
import com.tvproxy.app.ui.screen.TVProxyHomeScreen
import com.tvproxy.app.ui.theme.TVProxyTheme
import com.tvproxy.app.vpn.TVProxyVpnService

/**
 * TVProxy 主入口 Activity：
 * - 处理 Android 系统 `VpnService.prepare()` TUN 网卡授权弹窗与 Android 13+ 前台通知权限。
 * - 承载 Jetpack Compose for TV 单屏三区界面。
 */
class MainActivity : ComponentActivity() {

    private val viewModel: TVProxyViewModel by viewModels()

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            TVProxyVpnService.start(this)
        } else {
            viewModel.onVpnPermissionDenied()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // 即使未授予通知权限，VPN 服务仍可继续启动（仅前台通知可见性受限）
        requestVpnPermissionAndStart()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            TVProxyTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                TVProxyHomeScreen(
                    uiState = uiState,
                    onToggleVpn = { handleToggleVpn(uiState.vpnState) },
                    onSelectNode = { node -> viewModel.selectNode(node) },
                    onSelectGroup = viewModel::selectGroup,
                    onToggleHideTimeoutNodes = viewModel::toggleHideTimeoutNodes,
                    onTestAllDelays = { viewModel.testAllNodesDelay() },
                    onOpenQrDialog = viewModel::openQrDialog,
                    onDismissQrDialog = viewModel::dismissQrDialog,
                    onCycleOutboundMode = viewModel::cycleOutboundMode,
                    onSelectProfile = viewModel::selectProfile,
                    onCheckAllServices = viewModel::checkAllServices,
                    onCheckSingleService = viewModel::checkSingleService,
                    onRefreshIpInfo = viewModel::refreshIpInfo,
                    onRefreshInstalledApps = viewModel::refreshInstalledApps,
                    onCycleSplitTunnelMode = viewModel::cycleSplitTunnelMode,
                    onToggleSplitTunnelPackage = viewModel::toggleSplitTunnelPackage
                )
            }
        }
    }

    private fun handleToggleVpn(currentState: VpnState) {
        when (currentState) {
            VpnState.RUNNING, VpnState.STARTING -> {
                TVProxyVpnService.stop(this)
            }

            VpnState.STOPPED, VpnState.ERROR -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    requestVpnPermissionAndStart()
                }
            }

            VpnState.STOPPING -> Unit
        }
    }

    private fun requestVpnPermissionAndStart() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            TVProxyVpnService.start(this)
        }
    }
}
