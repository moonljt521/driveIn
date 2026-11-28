package com.drivein.sender

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class MirrorDevice(val name: String, val host: String, val port: Int)

/**
 * 双通道发现：
 *   1) mDNS（_drivein._tcp）—— 快，但 Android 14 的 resolveService 经常不回调
 *   2) 网段端口扫描（9638）—— 慢 1~2 秒，但一定可靠
 */
class DeviceDiscovery(
    context: Context,
    private val onFound: (MirrorDevice) -> Unit,
    private val onState: (String) -> Unit = {}
) {
    companion object {
        private const val SERVICE_TYPE = "_drivein._tcp"
        private const val TAG = "driveInDiscovery"
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val seen = java.util.Collections.synchronizedSet(HashSet<String>())

    @Volatile private var resolving = false
    @Volatile private var running = false

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String?) {
            LogFile.write("mdns discovery started")
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            LogFile.write("mdns discovery stopped")
        }

        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            LogFile.write("mdns start failed code=$errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            LogFile.write("mdns stop failed code=$errorCode")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
            serviceInfo ?: return
            LogFile.write("mdns found ${serviceInfo.serviceName}")
            resolve(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo?) = Unit
    }

    fun start() {
        if (running) return
        running = true
        startMdns()
        startScan()
    }

    fun stop() {
        running = false
        runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
    }

    // ------------------------------------------------------------ mDNS

    private fun startMdns() {
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.onFailure {
            LogFile.write("discoverServices exception: ${it.message}")
        }
    }

    private fun resolve(info: NsdServiceInfo) {
        if (resolving) return
        resolving = true

        // 兜底：3 秒内没回调就解锁，避免永久卡死
        thread(isDaemon = true) {
            Thread.sleep(3000)
            if (resolving) {
                resolving = false
                LogFile.write("mdns resolve timeout, unlocked")
            }
        }

        runCatching {
            nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    LogFile.write("mdns resolve failed $errorCode")
                    resolving = false
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo?) {
                    resolving = false
                    val host = serviceInfo?.host?.hostAddress ?: return
                    val name = serviceInfo.serviceName ?: "driveIn"
                    publish(MirrorDevice(name, host, serviceInfo.port))
                }
            })
        }.onFailure {
            resolving = false
            LogFile.write("resolveService exception: ${it.message}")
        }
    }

    // ------------------------------------------------------------ 端口扫描

    private fun startScan() {
        thread(name = "drivein-scan", isDaemon = true) {
            val localIp = localIpv4()
            if (localIp == null) {
                onState("未连接 Wi-Fi，请手动填写 IP")
                return@thread
            }
            val prefix = localIp.substringBeforeLast('.') + "."
            LogFile.write("scanning ${prefix}1-254 :9638")

            val pool = Executors.newFixedThreadPool(48)
            for (i in 1..254) {
                val ip = "$prefix$i"
                pool.execute {
                    if (!running) return@execute
                    if (portOpen(ip, SenderProtocol.PORT_VIDEO, 250)) {
                        publish(MirrorDevice("driveIn 车机", ip, SenderProtocol.PORT_VIDEO))
                    }
                }
            }
            pool.shutdown()
            pool.awaitTermination(20, TimeUnit.SECONDS)

            if (seen.isEmpty()) {
                onState("没找到车机，请确认在同一 Wi-Fi")
            } else {
                onState("已找到车机")
            }
        }
    }

    private fun publish(device: MirrorDevice) {
        val key = device.host
        if (seen.add(key)) {
            LogFile.write("device found: ${device.name} @ ${device.host}")
            onFound(device)
        }
    }

    private fun portOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (t: Throwable) {
            false
        }
    }

    private fun localIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .firstOrNull { ni ->
                ni.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
            }
            ?.inetAddresses?.toList()
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()
}
