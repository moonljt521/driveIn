package com.drivein.sender

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * 采集手机正在播放的音频（AudioPlaybackCapture，API 29+），
 * AAC 编码后通过 TCP 发送给车机。
 *
 * 网络中断后会自动重连并重发 AAC 配置，音频与视频的重连互不影响。
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val host: String,
    private val onState: (String) -> Unit = {}
) {
    @Volatile
    private var running = false

    private var socket: Socket? = null
    private var output: DataOutputStream? = null
    private var record: AudioRecord? = null
    private var codec: MediaCodec? = null

    private var cachedCsd: ByteArray? = null

    private val sampleRate = 44100
    private val channels = 2

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            LogFile.write("audio capture requires Android 10+, skipped")
            return
        }
        if (running) return
        running = true
        thread(name = "drivein-audio", isDaemon = true) { loop() }
    }

    private fun loop() {
        val rec = createRecord() ?: return
        record = rec

        val enc = createEncoder() ?: return
        codec = enc
        LogFile.write("audio encoder started")

        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(8192)

        while (running) {
            try {
                if (socket == null && !connect()) {
                    Thread.sleep(1000)
                    continue
                }

                val inIndex = enc.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buf = enc.getInputBuffer(inIndex)
                    if (buf == null) {
                        enc.queueInputBuffer(inIndex, 0, 0, 0, 0)
                    } else {
                        buf.clear()
                        val read = rec.read(
                            pcm, 0, minOf(pcm.size, buf.capacity()),
                            AudioRecord.READ_NON_BLOCKING
                        )
                        if (read > 0) {
                            buf.put(pcm, 0, read)
                            enc.queueInputBuffer(inIndex, 0, read, System.nanoTime() / 1000, 0)
                        } else {
                            enc.queueInputBuffer(inIndex, 0, 0, 0, 0)
                        }
                    }
                }

                while (true) {
                    val outIndex = enc.dequeueOutputBuffer(info, 0)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val csd = enc.outputFormat.getByteBuffer("csd-0")
                        if (csd != null) {
                            val b = ByteArray(csd.remaining())
                            csd.get(b)
                            cachedCsd = b
                            if (output != null) {
                                sendConfig(sampleRate, channels, b)
                            }
                        }
                    } else if (outIndex >= 0) {
                        val buf = enc.getOutputBuffer(outIndex)
                        if (buf != null && info.size > 0) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(data)
                            sendAudio(data)
                        }
                        enc.releaseOutputBuffer(outIndex, false)
                    } else {
                        break
                    }
                }

                if (inIndex < 0) Thread.sleep(5)
            } catch (t: Throwable) {
                LogFile.write("AUDIO SESSION ERROR: ${t.javaClass.simpleName}: ${t.message}")
                closeSocket()
                if (t is java.io.IOException) {
                    LogFile.write("audio reconnect in 1.5s")
                    try {
                        Thread.sleep(1500)
                    } catch (e: InterruptedException) {
                        break
                    }
                    continue
                }
                break
            }
        }
    }

    private fun connect(): Boolean {
        return try {
            socket = Socket().apply {
                connect(InetSocketAddress(host, SenderProtocol.PORT_AUDIO), 3000)
                tcpNoDelay = true
            }
            output = DataOutputStream(BufferedOutputStream(socket!!.getOutputStream(), 64 * 1024))
            LogFile.write("audio socket connected")
            // 重连后必须重发 AAC 配置，车机端才能重建解码器
            cachedCsd?.let { sendConfig(sampleRate, channels, it) }
            true
        } catch (t: Throwable) {
            LogFile.write("audio connect failed: ${t.message}")
            closeSocket()
            false
        }
    }

    private fun closeSocket() {
        runCatching { output?.flush() }
        runCatching { socket?.close() }
        output = null
        socket = null
    }

    private fun createRecord(): AudioRecord? {
        return try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val rec = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                LogFile.write("AudioRecord init failed state=${rec.state}")
                onState("音频采集不可用")
                return null
            }
            rec.startRecording()
            LogFile.write("audio recording started")
            rec
        } catch (t: Throwable) {
            LogFile.write("AudioRecord create failed: ${t.message}")
            null
        }
    }

    private fun createEncoder(): MediaCodec? {
        return try {
            val fmt = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        } catch (t: Throwable) {
            LogFile.write("audio encoder create failed: ${t.message}")
            null
        }
    }

    private fun sendConfig(sampleRate: Int, channels: Int, csd: ByteArray) {
        val payload = ByteBuffer.allocate(12 + csd.size)
        payload.putInt(sampleRate)
        payload.putInt(channels)
        payload.putInt(csd.size)
        payload.put(csd)
        write(SenderProtocol.TYPE_CONFIG, payload.array())
        LogFile.write("audio config sent ${sampleRate}Hz ${channels}ch csd=${csd.size}")
    }

    private fun sendAudio(data: ByteArray) {
        write(SenderProtocol.TYPE_AUDIO, data)
    }

    private fun write(type: Byte, payload: ByteArray) {
        val out = output ?: return
        val header = ByteBuffer.allocate(SenderProtocol.HEADER_SIZE)
        header.put(SenderProtocol.MAGIC_0)
        header.put(SenderProtocol.MAGIC_1)
        header.put(type)
        header.put(0)
        header.putInt(0)
        header.putLong(System.nanoTime() / 1000)
        header.putInt(payload.size)
        out.write(header.array())
        out.write(payload)
        out.flush()
    }

    private fun cleanupCodec() {
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    fun stop() {
        running = false
        cleanupCodec()
        closeSocket()
        LogFile.write("audio stopped")
    }
}
