package com.drivein.receiver.airplay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.drivein.receiver.core.Logger
import com.drivein.receiver.mirror.MirrorProtocol
import java.net.NetworkInterface

object MacAddress {

    fun get(context: Context): String {
        val mac = runCatching {
            NetworkInterface.getByName("wlan0")
                ?.hardwareAddress
                ?.joinToString(":") { "%02X".format(it) }
        }.getOrNull()
        return mac ?: "AA:BB:CC:DD:EE:FF"
    }
}

/**
 * 同时广播两个服务：
 *   _airplay._tcp  → 让腾讯视频等 App 出现在投屏列表
 *   _drivein._tcp  → 让 driveIn 手机端自动发现车机（镜像用）
 */
class MdnsPublisher(
    private val context: Context,
    private val httpPort: Int
) {
    private var nsdManager: NsdManager? = null
    private val listeners = mutableListOf<NsdManager.RegistrationListener>()

    fun start() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: run {
            Logger.e("NsdManager unavailable")
            return
        }
        nsdManager = nsd

        val mac = MacAddress.get(context)
        val name = com.drivein.receiver.core.DeviceConfig.friendlyName(context)

        register(
            nsd, "_airplay._tcp", "$name airplay", httpPort,
            mapOf(
                "deviceid" to mac,
                "model" to "Xbmc,1",
                "srcvers" to "220.68",
                "features" to "0x20F7"
            )
        )

        register(
            nsd, "_drivein._tcp", name, MirrorProtocol.PORT_VIDEO,
            mapOf(
                "version" to "0.1.0",
                "path" to "/mirror"
            )
        )
    }

    private fun register(
        nsd: NsdManager,
        type: String,
        name: String,
        port: Int,
        attributes: Map<String, String>
    ) {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = type
            this.port = port
            attributes.forEach { (k, v) -> setAttribute(k, v) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Logger.i("mDNS registered: ${info.serviceName} on ${info.port}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Logger.e("mDNS register failed: $type code=$errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Logger.i("mDNS unregistered: $type")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Logger.w("mDNS unregister failed: $type code=$errorCode")
            }
        }
        listeners += listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Logger.e("mDNS register exception: $type", it) }
    }

    fun stop() {
        val nsd = nsdManager ?: return
        listeners.forEach { l -> runCatching { nsd.unregisterService(l) } }
        listeners.clear()
        Logger.i("mDNS stopped")
    }
}
