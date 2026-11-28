package com.drivein.receiver.discovery

import android.content.Context
import com.drivein.receiver.core.DeviceConfig

object DeviceDescription {

    fun build(context: Context, ip: String): String {
        val udn = DeviceConfig.udn(context)
        val friendlyName = DeviceConfig.friendlyName(context)
        val port = DeviceConfig.HTTP_PORT
        return """
<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0"
      xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>${escape(friendlyName)}</friendlyName>
    <manufacturer>${escape(DeviceConfig.MANUFACTURER)}</manufacturer>
    <modelDescription>DLNA Media Renderer for car head unit</modelDescription>
    <modelName>${escape(DeviceConfig.MODEL_NAME)}</modelName>
    <modelNumber>${escape(DeviceConfig.MODEL_NUMBER)}</modelNumber>
    <serialNumber>1</serialNumber>
    <UDN>$udn</UDN>
    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
    <presentationURL>http://$ip:$port/</presentationURL>
    <serviceList>
      ${service("AVTransport", "avt")}
      ${service("RenderingControl", "rcs")}
      ${service("ConnectionManager", "cm")}
    </serviceList>
  </device>
</root>
""".trimIndent()
    }

    private fun service(name: String, path: String): String = """
      <service>
        <serviceType>urn:schemas-upnp-org:service:$name:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:$name</serviceId>
        <SCPDURL>/scpd/$path.xml</SCPDURL>
        <controlURL>/ctrl/$path</controlURL>
        <eventSubURL>/event/$path</eventSubURL>
      </service>
""".trimIndent()

    fun escape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
