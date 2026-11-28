package com.drivein.receiver.core

import android.content.Context
import java.util.UUID

object DeviceConfig {

    const val FRIENDLY_NAME = "driveIn 车机"
    const val MANUFACTURER = "driveIn"
    const val MODEL_NAME = "driveIn Receiver"
    const val MODEL_NUMBER = "0.1.0"
    const val HTTP_PORT = 8080

    private const val PREF = "drivein_device"
    private const val KEY_UDN = "udn"
    private const val KEY_CODE = "pairing_code"

    /** UDN 必须持久化且稳定，否则手机会把本机当成新设备，列表出现重复条目 */
    fun udn(context: Context): String {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.getString(KEY_UDN, null)?.let { return it }
        val value = "uuid:" + UUID.randomUUID().toString()
        sp.edit().putString(KEY_UDN, value).apply()
        return value
    }

    fun baseUrl(ip: String): String = "http://$ip:$HTTP_PORT"

    /** 4 位投屏码，持久化，用于手动配对 */
    fun pairingCode(context: Context): String {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.getString(KEY_CODE, null)?.let { return it }
        val code = (1000..9999).random().toString()
        sp.edit().putString(KEY_CODE, code).apply()
        return code
    }
}
