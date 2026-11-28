package com.drivein.receiver.control

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

object Soap {

    /** 解析 SOAP Body 里 action 元素的子参数，如 <InstanceID>0</InstanceID> */
    fun parseArgs(body: ByteArray): Map<String, String> {
        if (body.isEmpty()) return emptyMap()
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = true
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(body))
            val bodyNodes = doc.getElementsByTagNameNS("*", "Body")
            if (bodyNodes.length == 0) return emptyMap()
            val bodyEl = bodyNodes.item(0) as? Element ?: return emptyMap()
            val actionEl = firstChildElement(bodyEl) ?: return emptyMap()

            val map = mutableMapOf<String, String>()
            var node: Node? = actionEl.firstChild
            while (node != null) {
                if (node.nodeType == Node.ELEMENT_NODE) {
                    val el = node as Element
                    val name = el.localName ?: el.tagName.substringAfter(':')
                    map[name] = el.textContent ?: ""
                }
                node = node.nextSibling
            }
            map
        } catch (t: Throwable) {
            emptyMap()
        }
    }

    private fun firstChildElement(parent: Element): Element? {
        var node: Node? = parent.firstChild
        while (node != null) {
            if (node.nodeType == Node.ELEMENT_NODE) return node as Element
            node = node.nextSibling
        }
        return null
    }

    fun response(service: String, action: String, params: Map<String, String>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n")
        sb.append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
        sb.append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\r\n")
        sb.append("<s:Body>\r\n")
        sb.append("<u:").append(action).append("Response xmlns:u=\"").append(service).append("\">\r\n")
        params.forEach { (k, v) ->
            sb.append("<").append(k).append(">").append(escape(v)).append("</").append(k).append(">\r\n")
        }
        sb.append("</u:").append(action).append("Response>\r\n")
        sb.append("</s:Body>\r\n</s:Envelope>\r\n")
        return sb.toString()
    }

    fun fault(code: Int = 401, description: String = "Invalid Action"): String {
        return """
<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>$code</errorCode>
          <errorDescription>${escape(description)}</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>
""".trimIndent()
    }

    fun escape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return "%02d:%02d:%02d".format(h, m, s)
    }

    fun parseTime(text: String): Long {
        val parts = text.trim().split(":")
        if (parts.isEmpty()) return 0
        return try {
            when (parts.size) {
                3 -> parts[0].toLong() * 3_600_000 +
                    parts[1].toLong() * 60_000 +
                    (parts[2].toDoubleOrNull() ?: 0.0).toLong() * 1000
                2 -> parts[0].toLong() * 60_000 +
                    (parts[1].toDoubleOrNull() ?: 0.0).toLong() * 1000
                else -> (parts[0].toDoubleOrNull() ?: 0.0).toLong() * 1000
            }
        } catch (e: NumberFormatException) {
            0
        }
    }
}
