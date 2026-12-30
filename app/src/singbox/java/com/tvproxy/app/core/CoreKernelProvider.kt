package com.tvproxy.app.core

import com.tvproxy.app.vpn.SingBoxKernelController

/**
 * Sing-box flavor 的内核提供者实现。
 * 仅在编译 `singbox` flavor 时参与构建，与 `src/mihomo` 中的同名提供者完全隔离。
 */
object CoreKernelProvider {

    fun createConfigAdapter(): KernelConfigAdapter = SingBoxConfigAdapter()

    fun createApiClient(secretProvider: () -> String): KernelApiClient =
        SingBoxApiClient(secretProvider = secretProvider)

    fun createKernelController(vpnHost: VpnHostCallback): ProxyKernelController =
        SingBoxKernelController(vpnHost)
}
