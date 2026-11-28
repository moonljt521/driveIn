package com.drivein.receiver.event

import com.drivein.receiver.control.Soap
import com.drivein.receiver.core.Logger
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * GENA 事件订阅。
 * 很多视频 App 投屏后会 SUBSCRIBE 状态事件，收不到 NOTIFY 就认为"投屏失败"，
 * 所以这一层是必需的，不能省。
 */
class GenaManager {

    private data class Subscription(
        val sid: String,
        val callbacks: List<String>,
        val timeoutSec: Int,
        var seq: Int
    )

    private val subs = ConcurrentHashMap<String, Subscription>()

    fun subscribe(callbackHeader: String?, timeoutHeader: String?): Pair<String, Int> {
        val urls = parseCallbacks(callbackHeader)
        val timeout = parseTimeout(timeoutHeader)
        val sid = "uuid:" + UUID.randomUUID().toString()
        subs[sid] = Subscription(sid, urls, timeout, 0)
        Logger.i("GENA subscribed $sid -> $urls")
        return sid to timeout
    }

    fun renew(sid: String, timeoutHeader: String?): Int? {
        val sub = subs[sid] ?: return null
        val timeout = parseTimeout(timeoutHeader)
        subs[sid] = sub.copy(timeoutSec = timeout)
        return timeout
    }

    fun unsubscribe(sid: String): Boolean = subs.remove(sid) != null

    fun notifyState(state: String, uri: String, durationMs: Long, positionMs: Long) {
        if (subs.isEmpty()) return
        val lastChange = buildLastChange(state, uri, durationMs, positionMs)
        subs.values.forEach { sub ->
            val seq = sub.seq
            sub.seq++
            thread(isDaemon = true) { sendNotify(sub, seq, lastChange) }
        }
    }

    private fun buildLastChange(state: String, uri: String, duration: Long, position: Long): String {
        return buildString {
            append("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">")
            append("<InstanceID val=\"0\">")
            append("<TransportState val=\"").append(state).append("\"/>")
            append("<CurrentTrackURI val=\"").append(Soap.escape(uri)).append("\"/>")
            append("<CurrentTrackDuration val=\"").append(Soap.formatTime(duration)).append("\"/>")
            append("<RelativeTimePosition val=\"").append(Soap.formatTime(position)).append("\"/>")
            append("</InstanceID></Event>")
        }
    }

    private fun sendNotify(sub: Subscription, seq: Int, lastChange: String) {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n")
            append("<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">")
            append("<e:property><LastChange>")
            append(Soap.escape(lastChange))
            append("</LastChange></e:property>")
            append("</e:propertyset>")
        }
        sub.callbacks.forEach { url ->
            runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "NOTIFY"
                    connectTimeout = 3000
                    readTimeout = 3000
                    doOutput = true
                    setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                    setRequestProperty("NT", "upnp:event")
                    setRequestProperty("NTS", "upnp:propchange")
                    setRequestProperty("SID", sub.sid)
                    setRequestProperty("SEQ", seq.toString())
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
            }.onFailure { Logger.w("GENA notify failed: $url", it) }
        }
    }

    private fun parseCallbacks(header: String?): List<String> {
        if (header.isNullOrBlank()) return emptyList()
        return Regex("<([^>]+)>").findAll(header).map { it.groupValues[1] }.toList()
    }

    private fun parseTimeout(header: String?): Int {
        val match = Regex("Second-(\\d+)").find(header.orEmpty())
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 1800
    }
}
