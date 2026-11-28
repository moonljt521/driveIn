package com.drivein.receiver.discovery

import android.content.Context
import android.net.wifi.WifiManager
import com.drivein.receiver.core.DeviceConfig
import com.drivein.receiver.core.Logger
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import kotlin.concurrent.thread

/**
 * SSDP：让手机视频 App 在"投屏设备列表"里发现本机。
 * 核心是响应 M-SEARCH 组播查询（客户端主动搜索），NOTIFY 作为补充。
 */
class SsdpServer(
    private val context: Context,
    private val ipProvider: () -> String?
) {
    companion object {
        private const val SSDP_ADDR = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
        private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
        private const val RCS = "urn:schemas-upnp-org:service:RenderingControl:1"
        private const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"
    }

    private var socket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true

        // Android 默认过滤组播包，必须持有 MulticastLock 才收得到
        runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("driveIn-ssdp").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Logger.w("multicast lock failed", it) }

        runCatching {
            val iface = wifiInterface()
            socket = MulticastSocket(SSDP_PORT).apply {
                reuseAddress = true
                if (iface != null) {
                    networkInterface = iface
                    joinGroup(InetSocketAddress(InetAddress.getByName(SSDP_ADDR), SSDP_PORT), iface)
                    Logger.i("SSDP joined on ${iface.name}")
                } else {
                    joinGroup(InetAddress.getByName(SSDP_ADDR))
                    Logger.w("SSDP joined on default interface")
                }
            }
        }.onFailure {
            Logger.e("SSDP socket bind failed", it)
            return
        }

        thread(name = "ssdp-loop", isDaemon = true) { loop() }
        thread(name = "ssdp-notify", isDaemon = true) { notifyLoop() }
        Logger.i("SSDP started")
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
        runCatching { multicastLock?.release() }
        multicastLock = null
        Logger.i("SSDP stopped")
    }

    private fun loop() {
        val buffer = ByteArray(2048)
        while (running) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket?.receive(packet)
                val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (message.startsWith("M-SEARCH", ignoreCase = true)) {
                    handleSearch(packet, message)
                }
            } catch (t: Throwable) {
                if (!running) break
                Logger.w("ssdp receive error", t)
            }
        }
    }

    private fun handleSearch(packet: DatagramPacket, message: String) {
        Logger.d("SSDP M-SEARCH from ${packet.address.hostAddress}")
        val st = message.lineSequence()
            .firstOrNull { it.startsWith("ST:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()
            ?: "ssdp:all"

        val ip = ipProvider() ?: return
        val udn = DeviceConfig.udn(context)

        val targets = when {
            st == "ssdp:all" || st == "*" -> listOf(
                "upnp:rootdevice", udn, MEDIA_RENDERER, AVT, RCS, CM
            )
            else -> listOf(st)
        }

        targets.forEach { target ->
            if (!isSupported(target, udn)) return@forEach
            val usn = when {
                target == udn -> udn
                target == "upnp:rootdevice" -> "$udn::upnp:rootdevice"
                else -> "$udn::$target"
            }
            val response = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("EXT:\r\n")
                append("LOCATION: http://$ip:${DeviceConfig.HTTP_PORT}/description.xml\r\n")
                append("SERVER: Android/9 UPnP/1.0 driveIn/0.1\r\n")
                append("ST: $target\r\n")
                append("USN: $usn\r\n")
                append("BOOTID.UPNP.ORG: 1\r\n")
                append("CONFIGID.UPNP.ORG: 1\r\n")
                append("\r\n")
            }
            runCatching {
                val data = response.toByteArray(Charsets.UTF_8)
                socket?.send(DatagramPacket(data, data.size, packet.address, packet.port))
                Logger.d("SSDP reply ST=$target -> ${packet.address.hostAddress}")
            }
        }
    }

    private fun isSupported(target: String, udn: String): Boolean =
        target == "upnp:rootdevice" ||
            target == udn ||
            target == MEDIA_RENDERER ||
            target == AVT || target == RCS || target == CM

    private fun wifiInterface(): java.net.NetworkInterface? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .firstOrNull { ni ->
                ni.name.startsWith("wlan") &&
                    ni.inetAddresses.toList()
                        .any { it is java.net.Inet4Address && it.isSiteLocalAddress }
            }
    }.getOrNull()

    /** 定期广播存活，让已经缓存的客户端保持刷新 */
    private fun notifyLoop() {
        while (running) {
            runCatching { sendNotify() }
            try {
                Thread.sleep(30_000)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun sendNotify() {
        val ip = ipProvider() ?: return
        val udn = DeviceConfig.udn(context)
        val targets = listOf("upnp:rootdevice", udn, MEDIA_RENDERER, AVT, RCS, CM)
        targets.forEach { target ->
            val usn = when {
                target == udn -> udn
                target == "upnp:rootdevice" -> "$udn::upnp:rootdevice"
                else -> "$udn::$target"
            }
            val message = buildString {
                append("NOTIFY * HTTP/1.1\r\n")
                append("HOST: 239.255.255.250:1900\r\n")
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("LOCATION: http://$ip:${DeviceConfig.HTTP_PORT}/description.xml\r\n")
                append("NT: $target\r\n")
                append("NTS: ssdp:alive\r\n")
                append("SERVER: Android/9 UPnP/1.0 driveIn/0.1\r\n")
                append("USN: $usn\r\n")
                append("BOOTID.UPNP.ORG: 1\r\n")
                append("\r\n")
            }
            runCatching {
                val data = message.toByteArray(Charsets.UTF_8)
                socket?.send(
                    DatagramPacket(
                        data, data.size,
                        InetAddress.getByName(SSDP_ADDR), SSDP_PORT
                    )
                )
            }.onSuccess {
                Logger.d("SSDP NOTIFY sent NT=$target")
            }.onFailure {
                Logger.w("SSDP NOTIFY failed NT=$target", it)
            }
        }
    }
}
