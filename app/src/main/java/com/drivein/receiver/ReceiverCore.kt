package com.drivein.receiver

import android.content.Context
import android.view.SurfaceView
import com.drivein.receiver.airplay.AirPlayHandler
import com.drivein.receiver.airplay.MdnsPublisher
import com.drivein.receiver.control.AvTransport
import com.drivein.receiver.control.ConnectionManager
import com.drivein.receiver.control.RenderingControl
import com.drivein.receiver.control.Soap
import com.drivein.receiver.control.SoapRouter
import com.drivein.receiver.core.DeviceConfig
import com.drivein.receiver.core.HttpRequest
import com.drivein.receiver.core.HttpResponse
import com.drivein.receiver.core.Logger
import com.drivein.receiver.core.NetworkUtils
import com.drivein.receiver.core.SimpleHttpServer
import com.drivein.receiver.discovery.DeviceDescription
import com.drivein.receiver.discovery.ScpdDocuments
import com.drivein.receiver.discovery.SsdpServer
import com.drivein.receiver.event.GenaManager
import com.drivein.receiver.media.PlaybackEngine
import com.drivein.receiver.mirror.MirrorServer

data class UiState(
    val ip: String = "",
    val status: String = "等待投屏",
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val uri: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val title: String = ""
)

object ReceiverCore {

    @Volatile
    var uiState = UiState()
        private set

    private var appContext: Context? = null
    private var httpServer: SimpleHttpServer? = null
    private var ssdp: SsdpServer? = null
    private val gena = GenaManager()
    private var avt: AvTransport? = null
    private var engine: PlaybackEngine? = null
    private var airPlay: AirPlayHandler? = null
    private var mdns: MdnsPublisher? = null
    private var mirror: MirrorServer? = null

    @Volatile
    private var started = false

    /** SurfaceView 可能比 Service 先就绪，先存下来，engine 建好后再绑定 */
    private var pendingSurface: SurfaceView? = null

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        appContext = app

        val playback = PlaybackEngine(app) { state -> handleState(state) }
        engine = playback
        pendingSurface?.let {
            Logger.i("binding pending surface")
            playback.attachSurface(it)
        }

        val transport = AvTransport(playback) { state -> handleState(state) }
        avt = transport
        airPlay = AirPlayHandler(app, playback)

        val router = SoapRouter(transport, RenderingControl(app), ConnectionManager())

        httpServer = SimpleHttpServer(DeviceConfig.HTTP_PORT) { request ->
            route(request, router, app)
        }.also { it.start() }

        ssdp = SsdpServer(app) { NetworkUtils.localIpAddress() }.also { it.start() }
        mdns = MdnsPublisher(app, DeviceConfig.HTTP_PORT).also { it.start() }
        mirror = MirrorServer { state -> handleMirrorState(state) }.also { it.start() }
        pendingSurface?.let { sv ->
            Logger.i("binding pending surface to mirror")
            runCatching { mirror?.setSurface(sv.holder.surface) }
        }

        uiState = uiState.copy(ip = NetworkUtils.localIpAddress() ?: "")
        Logger.i("ReceiverCore started")
    }

    fun stop() {
        if (!started) return
        started = false
        httpServer?.stop()
        httpServer = null
        ssdp?.stop()
        ssdp = null
        mdns?.stop()
        mdns = null
        mirror?.stop()
        mirror = null
        airPlay = null
        engine?.release()
        engine = null
        avt = null
        Logger.i("ReceiverCore stopped")
    }

    fun attachSurface(surfaceView: SurfaceView) {
        Logger.i("attachSurface (engine=${if (engine == null) "null" else "ready"})")
        pendingSurface = surfaceView
        engine?.attachSurface(surfaceView)
        runCatching { mirror?.setSurface(surfaceView.holder.surface) }
    }

    val isPlaying: Boolean
        get() = engine?.transportState == "PLAYING"

    fun togglePlayPause() {
        val p = engine ?: return
        if (p.transportState == "PLAYING") p.pause() else p.play()
    }

    fun seekTo(positionMs: Long) {
        engine?.seekTo(positionMs)
    }

    fun onSurfaceDestroyed() {
        runCatching { mirror?.setSurface(null) }
    }

    fun refreshUi() {
        val playback = engine ?: return
        uiState = uiState.copy(
            ip = NetworkUtils.localIpAddress() ?: uiState.ip,
            positionMs = playback.positionMs,
            durationMs = playback.durationMs,
            videoWidth = mirror?.videoWidth ?: uiState.videoWidth,
            videoHeight = mirror?.videoHeight ?: uiState.videoHeight
        )
    }

    // ---------------------------------------------------------------- routing

    private fun route(req: HttpRequest, router: SoapRouter, app: Context): HttpResponse {
        // AirPlay 端点（/play、/rate、/server-info 等）与 DLNA 路径不冲突，优先处理
        airPlay?.handle(req)?.let { return it }

        return when {
            req.method == "GET" && req.path == "/description.xml" -> {
                val ip = NetworkUtils.localIpAddress() ?: "0.0.0.0"
                HttpResponse.ok(DeviceDescription.build(app, ip))
            }

            req.method == "GET" && (req.path == "/" || req.path == "/index.html") ->
                HttpResponse.ok(statusPage(), "text/html; charset=\"utf-8\"")

            req.method == "GET" && req.path.startsWith("/scpd/") -> {
                val scpd = ScpdDocuments.forPath(req.path)
                if (scpd != null) {
                    Logger.d("SCPD served: ${req.path}")
                    HttpResponse.ok(scpd)
                } else {
                    Logger.w("SCPD not found: ${req.path}")
                    HttpResponse.notFound()
                }
            }

            req.method == "POST" && req.path.startsWith("/ctrl/") -> handleSoap(req, router)

            req.method == "SUBSCRIBE" && req.path.startsWith("/event/") -> handleSubscribe(req)

            req.method == "UNSUBSCRIBE" && req.path.startsWith("/event/") -> handleUnsubscribe(req)

            req.method == "HEAD" -> HttpResponse.empty()

            else -> {
                Logger.w("404 ${req.method} ${req.path}")
                HttpResponse.notFound()
            }
        }
    }

    private fun handleSoap(req: HttpRequest, router: SoapRouter): HttpResponse {
        val raw = req.header("soapaction")
        val soapAction = raw?.trim()?.trim('"')
        if (soapAction.isNullOrBlank()) {
            Logger.w("SOAP request without SOAPACTION header")
            return HttpResponse.badRequest()
        }
        val idx = soapAction.indexOf('#')
        if (idx < 0) return HttpResponse.badRequest()
        val service = soapAction.substring(0, idx)
        val action = soapAction.substring(idx + 1)
        val args = Soap.parseArgs(req.body)
        Logger.i("SOAP $action args=${args.keys}")
        return router.handle(service, action, args)
    }

    private fun handleSubscribe(req: HttpRequest): HttpResponse {
        val sid = req.header("sid")
        return if (sid != null) {
            val timeout = gena.renew(sid, req.header("timeout"))
                ?: return HttpResponse.empty(412, "Precondition Failed")
            HttpResponse.empty(200, "OK")
                .header("SID", sid)
                .header("TIMEOUT", "Second-$timeout")
        } else {
            val (newSid, timeout) = gena.subscribe(req.header("callback"), req.header("timeout"))
            HttpResponse.empty(200, "OK")
                .header("SID", newSid)
                .header("TIMEOUT", "Second-$timeout")
        }
    }

    private fun handleUnsubscribe(req: HttpRequest): HttpResponse {
        val sid = req.header("sid") ?: return HttpResponse.badRequest()
        return if (gena.unsubscribe(sid)) HttpResponse.empty() else HttpResponse.empty(412, "Precondition Failed")
    }

    // ---------------------------------------------------------------- state

    private fun handleState(state: String) {
        val playback = engine ?: return
        val uri = avt?.currentUri ?: ""
        uiState = uiState.copy(
            status = statusText(state),
            title = avt?.currentTitle?.takeIf { it.isNotBlank() } ?: uiState.title,
            playing = state == "PLAYING",
            positionMs = playback.positionMs,
            durationMs = playback.durationMs,
            uri = uri
        )
        gena.notifyState(state, uri, playback.durationMs, playback.positionMs)
    }

    private fun handleMirrorState(state: String) {
        val playing = state == "PLAYING"
        uiState = uiState.copy(
            status = if (playing) "正在镜像" else "等待投屏",
            playing = playing
        )
        Logger.i("Mirror state: $state")
    }

    private fun statusText(state: String): String = when (state) {
        "PLAYING" -> "正在播放"
        "PAUSED_PLAYBACK" -> "已暂停"
        "TRANSITIONING" -> "缓冲中…"
        "STOPPED" -> "已停止"
        else -> "等待投屏"
    }

    private fun statusPage(): String {
        val s = uiState
        return """
<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>driveIn</title></head>
<body style="background:#0B0F14;color:#E2E8F0;font-family:-apple-system,sans-serif;padding:40px">
<h1 style="color:#5EEAD4">driveIn</h1>
<p>状态：${s.status}</p>
<p>IP：${s.ip}</p>
<p>当前媒体：${s.uri.ifEmpty { "无" }}</p>
<p style="color:#64748B">DLNA MediaRenderer · 端口 ${DeviceConfig.HTTP_PORT}</p>
</body></html>
""".trimIndent()
    }
}
