package com.tvproxy.app.server

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 局域网 IP 探测与二维码 Bitmap 生成工具，供电视大屏展示给手机扫码配置。
 */
object QrCodeGenerator {

    /**
     * 获取当前电视设备的局域网 IPv4 地址（优先以太网 eth/en 和 Wi-Fi wlan，跳过 tun/loopback）。
     */
    fun getLanIpv4Address(): String {
        val candidates = mutableListOf<Pair<Int, String>>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet")) {
                    continue
                }
                val priority = when {
                    name.startsWith("eth") || name.startsWith("en") -> 0
                    name.startsWith("wlan") || name.startsWith("wifi") -> 1
                    else -> 2
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        addr.hostAddress?.let { ip -> candidates.add(priority to ip) }
                    }
                }
            }
        }
        return candidates.minByOrNull { it.first }?.second ?: "127.0.0.1"
    }

    /**
     * 将局域网 URL 编码为高对比度二维码 Bitmap（白底黑码，便于电视远距离扫码识别）。
     */
    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
        if (content.isBlank()) return null
        return runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val offset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[offset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        }.getOrNull()
    }
}
