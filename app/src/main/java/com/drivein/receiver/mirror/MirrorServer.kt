package com.drivein.receiver.mirror

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.drivein.receiver.core.Logger
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * 镜像接收端：监听 TCP，收 H.264 帧，硬解后渲染到 Surface。
 */
class MirrorServer(private val onState: (String) -> Unit) {

    @Volatile
    private var running = false

    @Volatile
    private var active = false

    private var serverSocket: ServerSocket? = null
    private var decoder: MediaCodec? = null
    private var surface: Surface? = null
    private var cachedConfig: ByteArray? = null

    @Volatile
    private var lastDataAt: Long = 0L

    @Volatile
    private var receivedBytes: Long = 0L

    @Volatile
    private var feedbackRunning = false

    private var audioServerSocket: ServerSocket? = null
    private var audioDecoder: MediaCodec? = null
    private var audioTrack: AudioTrack? = null

    fun setSurface(s: Surface?) {
        surface = s
        if (s == null) {
            Logger.i("mirror surface destroyed, release decoder")
            releaseDecoder()
        } else {
            // Surface 重建（切后台回来、尺寸变化）后需要重新初始化解码器
            val cfg = cachedConfig
            if (cfg != null && decoder == null) {
                Logger.i("mirror surface recreated, re-applying config")
                applyConfig(cfg)
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        thread(name = "mirror-audio-accept", isDaemon = true) { acceptAudioLoop() }
        thread(name = "mirror-watchdog", isDaemon = true) { watchdog() }

        thread(name = "mirror-accept", isDaemon = true) {
            try {
                serverSocket = ServerSocket(MirrorProtocol.PORT_VIDEO).apply { reuseAddress = true }
                Logger.i("Mirror listening on ${MirrorProtocol.PORT_VIDEO}")
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    Logger.i("Mirror client: ${client.inetAddress.hostAddress}")
                    thread(name = "mirror-client", isDaemon = true) { handleClient(client) }
                }
            } catch (t: Throwable) {
                if (running) Logger.e("Mirror accept failed", t)
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { audioServerSocket?.close() }
        audioServerSocket = null
        releaseDecoder()
        releaseAudio()
        Logger.i("Mirror stopped")
    }

    val isActive: Boolean get() = active

    @Volatile
    var videoWidth: Int = 0
        private set

    @Volatile
    var videoHeight: Int = 0
        private set

    private fun handleClient(socket: Socket) {
        socket.inetAddress?.hostAddress?.let { startFeedback(it) }
        try {
            socket.use { s ->
                s.tcpNoDelay = true
                val input = DataInputStream(s.getInputStream().buffered())
                while (running) {
                    val header = ByteArray(MirrorProtocol.HEADER_SIZE)
                    input.readFully(header)
                    if (header[0] != MirrorProtocol.MAGIC_0 || header[1] != MirrorProtocol.MAGIC_1) {
                        Logger.w("Mirror bad magic")
                        break
                    }
                    val type = header[2]
                    val flags = header[3]
                    val ptsUs = readLong(header, 8)
                    val len = readInt(header, 16)
                    if (len < 0 || len > 8 * 1024 * 1024) {
                        Logger.w("Mirror invalid length $len")
                        break
                    }
                    val payload = ByteArray(len)
                    input.readFully(payload)
                    lastDataAt = System.currentTimeMillis()
                    receivedBytes += payload.size

                    when (type) {
                        MirrorProtocol.TYPE_CONFIG -> applyConfig(payload)
                        MirrorProtocol.TYPE_KEYFRAME -> feed(payload, ptsUs, true)
                        MirrorProtocol.TYPE_FRAME -> feed(payload, ptsUs, (flags.toInt() and 1) != 0)
                        MirrorProtocol.TYPE_CONTROL -> Logger.i("Mirror control")
                        else -> Logger.w("Mirror unknown type $type")
                    }
                }
            }
        } catch (e: EOFException) {
            Logger.i("Mirror client disconnected")
        } catch (t: Throwable) {
            Logger.w("Mirror client error", t)
        }
        releaseDecoder()
        onState("STOPPED")
    }

    /** 每 500ms 把实测吞吐（kbps）回传给手机，用于码率自适应 */
    private fun startFeedback(clientIp: String) {
        if (feedbackRunning) return
        feedbackRunning = true
        thread(name = "mirror-feedback", isDaemon = true) {
            var s: Socket? = null
            try {
                s = Socket().apply {
                    connect(InetSocketAddress(clientIp, MirrorProtocol.PORT_CONTROL), 3000)
                    tcpNoDelay = true
                }
                val out = s.getOutputStream()
                var last = receivedBytes
                var lastTime = System.currentTimeMillis()
                Logger.i("feedback channel -> $clientIp")
                while (running) {
                    Thread.sleep(500)
                    val now = System.currentTimeMillis()
                    val cur = receivedBytes
                    val elapsed = (now - lastTime).coerceAtLeast(1)
                    val kbps = (((cur - last) * 8) / elapsed).toInt()
                    out.write("bw=$kbps\n".toByteArray())
                    out.flush()
                    last = cur
                    lastTime = now
                }
            } catch (t: Throwable) {
                Logger.w("feedback channel closed", t)
            } finally {
                runCatching { s?.close() }
                feedbackRunning = false
            }
        }
    }

    /** 断网时 TCP 缓冲会让画面继续播放十几秒，这里主动检测并清屏 */
    private fun watchdog() {
        while (running) {
            try {
                Thread.sleep(1000)
            } catch (e: InterruptedException) {
                break
            }
            if (active && lastDataAt > 0 &&
                System.currentTimeMillis() - lastDataAt > 3000
            ) {
                Logger.w("Mirror: no data for 3s, stopping")
                releaseDecoder()
                onState("STOPPED")
            }
        }
    }

    private fun applyConfig(payload: ByteArray) {
        if (payload.size < 16) return
        cachedConfig = payload
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val width = bb.int
        val height = bb.int
        val spsLen = bb.int
        if (spsLen <= 0 || spsLen > payload.size) return
        val sps = ByteArray(spsLen).also { bb.get(it) }
        val ppsLen = bb.int
        if (ppsLen <= 0 || ppsLen > payload.size) return
        val pps = ByteArray(ppsLen).also { bb.get(it) }

        videoWidth = width
        videoHeight = height
        Logger.i("Mirror config ${width}x${height} sps=$spsLen pps=$ppsLen")

        val surf = surface
        if (surf == null) {
            Logger.w("Mirror config arrived but no surface bound")
            return
        }

        releaseDecoder()
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))

            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, surf, null, 0)
            codec.start()
            decoder = codec
            active = true
            onState("PLAYING")
        } catch (t: Throwable) {
            Logger.e("Mirror decoder init failed", t)
        }
    }

    private fun feed(payload: ByteArray, ptsUs: Long, key: Boolean) {
        val codec = decoder ?: return
        try {
            val inIndex = codec.dequeueInputBuffer(10_000)
            if (inIndex >= 0) {
                val buf = codec.getInputBuffer(inIndex) ?: return
                buf.clear()
                buf.put(payload)
                codec.queueInputBuffer(
                    inIndex, 0, payload.size, ptsUs,
                    if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                )
            }
            drain(codec)
        } catch (t: Throwable) {
            Logger.w("Mirror feed error", t)
        }
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, 0)
            if (outIndex >= 0) {
                codec.releaseOutputBuffer(outIndex, true)
            } else {
                break
            }
        }
    }

    // ------------------------------------------------------------ 音频

    private fun acceptAudioLoop() {
        try {
            audioServerSocket = ServerSocket(MirrorProtocol.PORT_AUDIO).apply { reuseAddress = true }
            Logger.i("Mirror audio listening on ${MirrorProtocol.PORT_AUDIO}")
            while (running) {
                val client = audioServerSocket?.accept() ?: break
                Logger.i("Mirror audio client: ${client.inetAddress.hostAddress}")
                thread(name = "mirror-audio-client", isDaemon = true) { handleAudioClient(client) }
            }
        } catch (t: Throwable) {
            if (running) Logger.e("Mirror audio accept failed", t)
        }
    }

    private fun handleAudioClient(socket: Socket) {
        try {
            socket.use { s ->
                val input = DataInputStream(s.getInputStream().buffered())
                while (running) {
                    val header = ByteArray(MirrorProtocol.HEADER_SIZE)
                    input.readFully(header)
                    if (header[0] != MirrorProtocol.MAGIC_0 || header[1] != MirrorProtocol.MAGIC_1) break
                    val type = header[2]
                    val ptsUs = readLong(header, 8)
                    val len = readInt(header, 16)
                    if (len < 0 || len > 1024 * 1024) break
                    val payload = ByteArray(len)
                    input.readFully(payload)
                    when (type) {
                        MirrorProtocol.TYPE_CONFIG -> applyAudioConfig(payload)
                        MirrorProtocol.TYPE_AUDIO -> feedAudio(payload, ptsUs)
                    }
                }
            }
        } catch (e: EOFException) {
            Logger.i("Mirror audio disconnected")
        } catch (t: Throwable) {
            Logger.w("Mirror audio client error", t)
        }
        releaseAudio()
    }

    private fun applyAudioConfig(payload: ByteArray) {
        if (payload.size < 12) return
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val sampleRate = bb.int
        val channels = bb.int
        val csdLen = bb.int
        if (csdLen <= 0 || csdLen > payload.size) return
        val csd = ByteArray(csdLen).also { bb.get(it) }

        releaseAudio()
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, 0)
            codec.start()
            audioDecoder = codec

            val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) {
                Logger.e("audio minBuffer invalid=$minBuf, skip audio")
                return
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes((minBuf * 4).coerceAtLeast(minBuf))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            audioTrack = track
            Logger.i("audio decoder ready ${sampleRate}Hz ${channels}ch")
        } catch (t: Throwable) {
            Logger.e("audio decoder init failed", t)
        }
    }

    private fun feedAudio(payload: ByteArray, ptsUs: Long) {
        val codec = audioDecoder ?: return
        try {
            val inIndex = codec.dequeueInputBuffer(10_000)
            if (inIndex >= 0) {
                val buf = codec.getInputBuffer(inIndex) ?: return
                buf.clear()
                buf.put(payload)
                codec.queueInputBuffer(inIndex, 0, payload.size, ptsUs, 0)
            }
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(info, 0)
                if (outIndex >= 0) {
                    val buf = codec.getOutputBuffer(outIndex)
                    if (buf != null && info.size > 0) {
                        val pcm = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(pcm)
                        audioTrack?.write(pcm, 0, pcm.size)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                } else {
                    break
                }
            }
        } catch (t: Throwable) {
            Logger.w("audio feed error", t)
        }
    }

    private fun releaseAudio() {
        runCatching { audioDecoder?.stop() }
        runCatching { audioDecoder?.release() }
        audioDecoder = null
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
    }

    private fun releaseDecoder() {
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        decoder = null
        active = false
    }

    private fun readInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun readLong(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }
}
