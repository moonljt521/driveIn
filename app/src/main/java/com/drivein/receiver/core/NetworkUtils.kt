package com.drivein.receiver.core

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    /**
     * 取本机局域网 IPv4。
     * 车机/平板可能有多个网卡（Wi-Fi、蜂窝、USB 共享），按优先级挑：
     * wlan0 > ap0 > eth0 > 其他
     */
    fun localIpAddress(): String? {
        val candidates = mutableListOf<Pair<Int, String>>()
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList().forEach { ni ->
                if (!ni.isUp || ni.isLoopback) return@forEach
                val score = when {
                    ni.name.startsWith("wlan") -> 0
                    ni.name.startsWith("ap") -> 1
                    ni.name.startsWith("eth") -> 2
                    ni.name.startsWith("rndis") || ni.name.startsWith("usb") -> 3
                    else -> 9
                }
                ni.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }
                    .forEach { candidates += score to it.hostAddress }
            }
        }
        return candidates.minByOrNull { it.first }?.second
    }
}
