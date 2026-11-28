package com.drivein.sender

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.view.Display
import android.view.Surface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

object SenderProtocol {
    const val MAGIC_0: Byte = 0xD1.toByte()
    const val MAGIC_1: Byte = 0x0F
    const val TYPE_CONFIG: Byte = 1
    const val TYPE_KEYFRAME: Byte = 2
    const val TYPE_FRAME: Byte = 3
    const val TYPE_AUDIO: Byte = 4
    const val HEADER_SIZE = 20
    const val PORT_VIDEO = 9638
    const val PORT_AUDIO = 9640
    const val PORT_CONTROL = 9637
    const val BITRATE = 6_000_000
    const val FPS = 24
    const val I_FRAME_INTERVAL = 1
}

class MirrorSender(
    private val context: Context,
    private val projection: MediaProjection,
    private val host: String,
    private var width: Int,
    private var height: Int,
    private val dpi: Int,
    private val onState: (String) -> Unit
) {
    @Volatile
    private var running = false

    private var codec: MediaCodec? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var socket: Socket? = null
    private var output: DataOutputStream? = null
    private var encodeThread: Thread? = null

    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private var cachedWidth = 0
    private var cachedHeight = 0

    @Volatile
    private var currentKbps = SenderProtocol.BITRATE / 1000
    private var stableCount = 0

    private var feedbackServer: java.net.ServerSocket? = null

    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    @Volatile
    private var lastRotation = -1

    @Volatile
    private var rebuilding = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || rebuilding) return
            val rotation = runCatching {
                displayManager.getDisplay(Display.DEFAULT_DISPLAY).rotation
            }.getOrDefault(-1)
            if (rotation < 0 || rotation == lastRotation) return
            lastRotation = rotation
            val landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
            rebuild(landscape)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    fun start() {
        if (running) return
        onState("正在连接 $host:${SenderProtocol.PORT_VIDEO}")
        LogFile.write("connecting $host:${SenderProtocol.PORT_VIDEO}")
        thread(name = "drivein-start", isDaemon = true) { doStart() }
    }

    /** 网络与编解码都在后台线程，避免 NetworkOnMainThreadException */
    private fun doStart() {
        try {
            socket = Socket().apply {
                connect(InetSocketAddress(host, SenderProtocol.PORT_VIDEO), 5000)
                tcpNoDelay = true
            }
            output = DataOutputStream(BufferedOutputStream(socket!!.getOutputStream(), 256 * 1024))
            LogFile.write("socket connected")
            onState("已连接，初始化编码器")

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, SenderProtocol.BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, SenderProtocol.FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, SenderProtocol.I_FRAME_INTERVAL)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                // 关闭 B 帧：消除快速滑动时的拖影与额外延迟
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
                }
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (t: Throwable) {
                LogFile.write("configure(maxBFrames=0) failed, retry base: ${t.message}")
                c.reset()
                val base = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, SenderProtocol.BITRATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, SenderProtocol.FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, SenderProtocol.I_FRAME_INTERVAL)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                }
                c.configure(base, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val inputSurface = c.createInputSurface()
            c.start()
            codec = c
            LogFile.write("codec started ${width}x$height")

            // Android 14 起：必须先注册回调，才能开始捕获
            try {
                projection.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        LogFile.write("MediaProjection stopped by system")
                        stop()
                    }
                }, mainHandler)
                LogFile.write("projection callback registered")
            } catch (t: Throwable) {
                LogFile.write("registerCallback failed: ${t.message}")
            }

            virtualDisplay = projection.createVirtualDisplay(
                "driveIn",
                width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, mainHandler
            )

            running = true
            lastRotation = runCatching {
                displayManager.getDisplay(Display.DEFAULT_DISPLAY).rotation
            }.getOrDefault(-1)
            displayManager.registerDisplayListener(displayListener, mainHandler)

            encodeThread = thread(name = "drivein-encode", isDaemon = true) { encodeLoop() }
            LogFile.write("virtualDisplay created, streaming")
            onState("投屏中 ${width}×$height")
        } catch (t: Throwable) {
            LogFile.write("START FAILED: ${t.javaClass.simpleName}: ${t.message}")
            onState("启动失败：${t.message}")
            stop()
        }
    }

    private fun encodeLoop() {
        val info = MediaCodec.BufferInfo()
        var configSent = false
        while (running) {
            if (rebuilding) {
                Thread.sleep(20)
                continue
            }
            val c = codec
            if (c == null) {
                Thread.sleep(20)
                continue
            }
            try {
                val index = c.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = c.outputFormat
                        val sps = readBuffer(fmt.getByteBuffer("csd-0"))
                        val pps = readBuffer(fmt.getByteBuffer("csd-1"))
                        if (sps != null && pps != null) {
                            cachedWidth = fmt.getInteger(MediaFormat.KEY_WIDTH)
                            cachedHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                            cachedSps = sps
                            cachedPps = pps
                            sendConfig(cachedWidth, cachedHeight, sps, pps)
                            configSent = true
                            LogFile.write("config frame sent")
                        }
                    }

                    index >= 0 -> {
                        val buf = c.getOutputBuffer(index)
                        if (buf != null && info.size > 0) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(data)
                            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            if (configSent) sendFrame(data, key)
                        }
                        c.releaseOutputBuffer(index, false)
                    }
                }
            } catch (t: Throwable) {
                LogFile.write("ENCODE LOOP ERROR: ${t.javaClass.simpleName}: ${t.message}")
                if (t is java.io.IOException) {
                    if (reconnect()) continue
                }
                break
            }
        }
    }

    /**
     * 屏幕旋转后切换编码尺寸。
     * 关键：不能 release VirtualDisplay —— 那会让系统认为投影结束并停掉 MediaProjection。
     * 正确做法是保留虚拟屏，用 resize + setSurface 平滑切换。
     */
    private fun rebuild(landscape: Boolean) {
        thread(name = "drivein-rotate", isDaemon = true) {
            rebuilding = true
            var oldCodec: MediaCodec? = null
            try {
                Thread.sleep(120)

                val longSide = maxOf(width, height)
                val shortSide = minOf(width, height)
                val newW = if (landscape) longSide else shortSide
                val newH = if (landscape) shortSide else longSide

                LogFile.write("rotation rebuild -> " + newW + "x" + newH)

                val format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, newW, newH
                ).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, currentKbps * 1000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, SenderProtocol.FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, SenderProtocol.I_FRAME_INTERVAL)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
                    }
                }
                val newCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                newCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val newSurface = newCodec.createInputSurface()
                newCodec.start()

                // 先换 surface 再改尺寸，避免中间出现空帧
                virtualDisplay?.surface = newSurface
                virtualDisplay?.resize(newW, newH, dpi)

                oldCodec = codec
                codec = newCodec
                width = newW
                height = newH
                cachedSps = null
                cachedPps = null

                LogFile.write("rotation rebuild done")
                onState(if (landscape) "已切换为横屏" else "已切换为竖屏")
            } catch (t: Throwable) {
                LogFile.write("rotation rebuild failed: " + t.javaClass.simpleName + ": " + t.message)
            } finally {
                // 旧的编码器在切换完成后释放
                runCatching { oldCodec?.stop() }
                runCatching { oldCodec?.release() }
                rebuilding = false
            }
        }
    }

    /** 监听车机回传的实测带宽，动态调整编码码率 */
    private fun acceptFeedback() {
        try {
            feedbackServer = java.net.ServerSocket(SenderProtocol.PORT_CONTROL).apply { reuseAddress = true }
            LogFile.write("feedback listening on ${SenderProtocol.PORT_CONTROL}")
            while (running) {
                val client = feedbackServer?.accept() ?: break
                thread(isDaemon = true) {
                    try {
                        client.getInputStream().bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.startsWith("bw=")) {
                                    line.substringAfter("bw=").toIntOrNull()?.let { adaptBitrate(it) }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        // 通道关闭，忽略
                    }
                }
            }
        } catch (t: Throwable) {
            if (running) LogFile.write("feedback server error: ${t.message}")
        }
    }

    private fun adaptBitrate(measuredKbps: Int) {
        if (measuredKbps <= 0) return
        val codec = codec ?: return

        // measured 是「实际到达速率」。带宽够时它约等于当前码率，
        // 只有明显低于当前码率才说明拥塞 —— 不能用 measured*0.85 直接当目标，否则会一路下探。
        val ratio = measuredKbps.toFloat() / currentKbps

        when {
            // 拥塞：降到实测值的 90%
            ratio < 0.8f -> {
                val target = (measuredKbps * 0.9).toInt().coerceIn(1500, 6000)
                currentKbps = target
                stableCount = 0
                applyBitrate(codec, target)
                LogFile.write("bitrate down -> ${target}kbps (measured ${measuredKbps})")
            }

            // 带宽充足且未到上限：每 2 秒尝试升 500kbps
            ratio >= 0.95f && currentKbps < 6000 -> {
                if (++stableCount >= 4) {
                    val target = (currentKbps + 500).coerceAtMost(6000)
                    currentKbps = target
                    stableCount = 0
                    applyBitrate(codec, target)
                    LogFile.write("bitrate up -> ${target}kbps")
                }
            }

            else -> stableCount = 0
        }
    }

    private fun applyBitrate(codec: MediaCodec, kbps: Int) {
        runCatching {
            codec.setParameters(android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000)
            })
        }.onFailure { LogFile.write("applyBitrate failed: ${it.message}") }
    }

    /** 网络中断后尝试重连 3 次；编码器保持不动，继续推流 */
    private fun reconnect(): Boolean {
        for (i in 1..3) {
            if (!running) return false
            LogFile.write("reconnect attempt $i/3")
            try {
                Thread.sleep(1500)
                runCatching { socket?.close() }
                socket = Socket().apply {
                    connect(InetSocketAddress(host, SenderProtocol.PORT_VIDEO), 3000)
                    tcpNoDelay = true
                }
                output = DataOutputStream(BufferedOutputStream(socket!!.getOutputStream(), 256 * 1024))
                LogFile.write("reconnected")
                // 车机端可能已经重建了解码器，重新下发 SPS/PPS
                val sps = cachedSps
                val pps = cachedPps
                if (sps != null && pps != null) {
                    sendConfig(cachedWidth, cachedHeight, sps, pps)
                    LogFile.write("config resent after reconnect")
                }
                onState("已重连")
                return true
            } catch (t: Throwable) {
                LogFile.write("reconnect $i failed: ${t.message}")
            }
        }
        onState("连接已断开，请重新投屏")
        return false
    }

    private fun sendConfig(width: Int, height: Int, sps: ByteArray, pps: ByteArray) {
        val payload = ByteBuffer.allocate(16 + sps.size + pps.size)
        payload.putInt(width)
        payload.putInt(height)
        payload.putInt(sps.size)
        payload.put(sps)
        payload.putInt(pps.size)
        payload.put(pps)
        write(SenderProtocol.TYPE_CONFIG, payload.array(), true)
        Log.i(TAG, "config sent ${width}x$height sps=${sps.size} pps=${pps.size}")
    }

    private fun sendFrame(data: ByteArray, key: Boolean) {
        write(if (key) SenderProtocol.TYPE_KEYFRAME else SenderProtocol.TYPE_FRAME, data, key)
    }

    private fun write(type: Byte, payload: ByteArray, key: Boolean) {
        val out = output ?: return
        val header = ByteBuffer.allocate(SenderProtocol.HEADER_SIZE)
        header.put(SenderProtocol.MAGIC_0)
        header.put(SenderProtocol.MAGIC_1)
        header.put(type)
        header.put(if (key) 1 else 0)
        header.putInt(0)
        header.putLong(System.nanoTime() / 1000)
        header.putInt(payload.size)
        out.write(header.array())
        out.write(payload)
        out.flush()
    }

    private fun readBuffer(bb: ByteBuffer?): ByteArray? {
        if (bb == null) return null
        val b = ByteArray(bb.remaining())
        bb.get(b)
        return b
    }

    fun stop() {
        running = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { feedbackServer?.close() }
        feedbackServer = null
        runCatching { output?.flush() }
        runCatching { socket?.close() }
        socket = null
        output = null

    }

    companion object {
        private const val TAG = "driveInSender"
    }
}
