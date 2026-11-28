package com.drivein.receiver.mirror

/**
 * 镜像通道协议（手机 sender ↔ 车机 receiver）。
 *
 * 帧结构（16 字节头 + 负载）：
 *   [0..1]  magic  0xD1 0x0F
 *   [2]     type   1=配置 2=关键帧 3=P帧 4=音频 5=控制
 *   [3]     flags  bit0=关键帧
 *   [4..7]  seq    单调递增
 *   [8..15] ptsUs  采集时间戳（微秒）
 *   [16..19] length 负载长度（大端）
 *
 * 简化实现：配置帧与关键帧都带 SPS/PPS（Annex-B），解码器随时可从关键帧开始。
 */
object MirrorProtocol {

    const val MAGIC_0: Byte = 0xD1.toByte()
    const val MAGIC_1: Byte = 0x0F

    const val TYPE_CONFIG: Byte = 1
    const val TYPE_KEYFRAME: Byte = 2
    const val TYPE_FRAME: Byte = 3
    const val TYPE_AUDIO: Byte = 4
    const val TYPE_CONTROL: Byte = 5

    const val HEADER_SIZE = 20

    const val PORT_VIDEO = 9638
    const val PORT_CONTROL = 9637
    const val PORT_AUDIO = 9640

    // 编码参数（按秦PLUS 低配基线设计）
    const val DEFAULT_WIDTH = 1280
    const val DEFAULT_HEIGHT = 720
    const val DEFAULT_FPS = 24
    const val DEFAULT_BITRATE = 4_000_000
    const val KEY_FRAME_INTERVAL_SEC = 2
}
