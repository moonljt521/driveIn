package com.drivein.receiver.airplay

import android.content.Context
import com.dd.plist.NSDictionary
import com.dd.plist.PropertyListParser
import com.drivein.receiver.core.HttpRequest
import com.drivein.receiver.core.HttpResponse
import com.drivein.receiver.core.Logger
import com.drivein.receiver.media.PlaybackController

/**
 * AirPlay v1 视频接收。
 * 协议参考 Kodi 的 AirPlayServer.cpp（GPL 仅作参考，此处为独立实现）。
 * 腾讯视频等国产 App 的投屏设备列表依赖 AirPlay 发现，而不是标准 DLNA。
 */
class AirPlayHandler(
    private val context: Context,
    private val player: PlaybackController
) {

    fun handle(req: HttpRequest): HttpResponse? {
        return when (req.path) {
            "/server-info" -> serverInfo()
            "/play" -> play(req)
            "/stop" -> {
                Logger.i("AIRPLAY /stop")
                player.stop()
                plain()
            }
            "/rate" -> rate(req)
            "/scrub" -> scrub(req)
            "/playback-info" -> playbackInfo()
            "/photo", "/slideshow-features", "/authorize" -> plain()
            "/reverse" -> reverse()
            "/setProperty", "/getProperty" -> HttpResponse.empty(404, "Not Found")
            "/fp-setup" -> HttpResponse.empty(412, "Precondition Failed")
            else -> null
        }
    }

    // ------------------------------------------------------------ endpoints

    private fun serverInfo(): HttpResponse {
        Logger.i("AIRPLAY /server-info")
        val body = """
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
<key>deviceid</key>
<string>${MacAddress.get(context)}</string>
<key>features</key>
<integer>119</integer>
<key>model</key>
<string>Kodi,1</string>
<key>protovers</key>
<string>1.0</string>
<key>srcvers</key>
<string>220.68</string>
</dict>
</plist>
""".trimIndent()
        return HttpResponse.ok(body, "text/x-apple-plist+xml")
    }

    private fun play(req: HttpRequest): HttpResponse {
        var location: String? = null
        var position = 0.0
        var rate = 1.0

        val contentType = req.header("content-type") ?: ""

        if (contentType.contains("binary-plist") || req.body.isNotEmpty()) {
            val dict = parsePlist(req.body)
            if (dict != null) {
                location = stringOf(dict, "Content-Location")
                position = doubleOf(dict, "Start-Position", 0.0)
                rate = doubleOf(dict, "rate", 1.0)
                if (location.isNullOrEmpty()) {
                    val host = stringOf(dict, "host")
                    val path = stringOf(dict, "path")
                    if (!host.isNullOrEmpty()) {
                        location = "http://$host${path ?: ""}"
                    }
                }
            } else {
                // 退化为文本解析（老协议）
                val text = String(req.body, Charsets.UTF_8)
                location = Regex("Content-Location:\\s*(\\S+)").find(text)?.groupValues?.get(1)
                position = Regex("Start-Position:\\s*([\\d.]+)").find(text)
                    ?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            }
        }

        Logger.i("AIRPLAY /play location=$location position=$position rate=$rate")

        if (location.isNullOrBlank()) {
            return HttpResponse.empty(400, "Bad Request")
        }

        player.currentUri = location
        player.setUri(location)
        if (rate > 0) player.play() else player.pause()
        if (position > 0) player.seekTo((position * 1000).toLong())

        return plain()
    }

    private fun rate(req: HttpRequest): HttpResponse {
        val value = queryParam(req.query, "value")?.toDoubleOrNull() ?: 1.0
        Logger.i("AIRPLAY /rate value=$value")
        if (value == 0.0) player.pause() else player.play()
        return plain()
    }

    private fun scrub(req: HttpRequest): HttpResponse {
        return if (req.method == "GET") {
            val body = "duration: %.6f\r\nposition: %.6f\r\n".format(
                player.durationMs / 1000.0,
                player.positionMs / 1000.0
            )
            HttpResponse.ok(body, "text/parameters")
        } else {
            val position = queryParam(req.query, "position")?.toDoubleOrNull()
            if (position != null) player.seekTo((position * 1000).toLong())
            plain()
        }
    }

    private fun playbackInfo(): HttpResponse {
        val ready = player.transportState != "NO_MEDIA_PRESENT"
        val body = if (!ready) {
            """
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>readyToPlay</key><false/></dict></plist>
""".trimIndent()
        } else {
            val duration = player.durationMs / 1000.0
            val position = player.positionMs / 1000.0
            val rate = if (player.transportState == "PLAYING") 1 else 0
            """
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
<key>duration</key><real>$duration</real>
<key>loadedTimeRanges</key><array><dict><key>duration</key><real>$duration</real><key>start</key><real>0.0</real></dict></array>
<key>playbackBufferEmpty</key><true/>
<key>playbackBufferFull</key><false/>
<key>playbackLikelyToKeepUp</key><true/>
<key>position</key><real>$position</real>
<key>rate</key><real>$rate</real>
<key>readyToPlay</key><true/>
<key>seekableTimeRanges</key><array><dict><key>duration</key><real>$duration</real><key>start</key><real>0.0</real></dict></array>
</dict>
</plist>
""".trimIndent()
        }
        return HttpResponse.ok(body, "text/x-apple-plist+xml")
    }

    /** reverse HTTP 通道：客户端升级后在此 socket 上接收事件。当前版本先应答升级头。 */
    private fun reverse(): HttpResponse {
        Logger.i("AIRPLAY /reverse upgrade requested")
        return HttpResponse.empty(101, "Switching Protocols")
            .header("Upgrade", "PTTH/1.0")
            .header("Connection", "Upgrade")
    }

    private fun plain(): HttpResponse = HttpResponse.ok("", "text/plain")

    // ------------------------------------------------------------ helpers

    private fun parsePlist(body: ByteArray): NSDictionary? {
        if (body.isEmpty()) return null
        return runCatching {
            PropertyListParser.parse(body) as? NSDictionary
        }.onFailure { Logger.w("plist parse failed", it) }.getOrNull()
    }

    private fun stringOf(dict: NSDictionary, key: String): String? =
        runCatching { dict.objectForKey(key)?.toString() }.getOrNull()

    private fun doubleOf(dict: NSDictionary, key: String, fallback: Double): Double {
        val obj = runCatching { dict.objectForKey(key) }.getOrNull() ?: return fallback
        return obj.toString().toDoubleOrNull() ?: fallback
    }

    private fun queryParam(query: String, name: String): String? =
        query.split("&")
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter("=")
}
