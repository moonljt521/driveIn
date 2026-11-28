package com.drivein.receiver.media

/** 播放能力抽象，隔离协议层与 ExoPlayer 实现 */
interface PlaybackController {
    val transportState: String   // STOPPED / PLAYING / PAUSED_PLAYBACK / TRANSITIONING / NO_MEDIA_PRESENT
    val durationMs: Long
    val positionMs: Long
    var currentUri: String

    fun setUri(url: String)
    fun play()
    fun pause()
    fun stop()
    fun seekTo(positionMs: Long)
}
