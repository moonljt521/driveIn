package com.drivein.receiver.media

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.drivein.receiver.core.Logger

class PlaybackEngine(
    context: Context,
    private val onStateChanged: (String) -> Unit
) : PlaybackController {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedState: String = "NO_MEDIA_PRESENT"

    @Volatile
    private var hasMedia: Boolean = false

    /** 主动停止期间忽略播放器回调，避免"已停止"被"已暂停"覆盖 */
    @Volatile
    private var stopping: Boolean = false

    private val player: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (stopping && playbackState != Player.STATE_IDLE) return
                when (playbackState) {
                    Player.STATE_IDLE -> emit(if (hasMedia) "STOPPED" else "NO_MEDIA_PRESENT")
                    Player.STATE_BUFFERING -> emit("TRANSITIONING")
                    Player.STATE_READY -> emit(if (isPlaying) "PLAYING" else "PAUSED_PLAYBACK")
                    Player.STATE_ENDED -> emit("STOPPED")
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (stopping) return
                if (playbackState == Player.STATE_READY) {
                    emit(if (isPlaying) "PLAYING" else "PAUSED_PLAYBACK")
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                Logger.e("player error: ${error.errorCodeName}", error)
                emit("STOPPED")
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                Logger.i("videoSize ${videoSize.width}x${videoSize.height}")
            }

            override fun onRenderedFirstFrame() {
                Logger.i("first frame rendered")
            }
        })
    }

    private fun emit(state: String) {
        cachedState = state
        onStateChanged(state)
    }

    override var currentUri: String = ""

    override val transportState: String
        get() = cachedState

    override val durationMs: Long
        get() = runCatching { player.duration }.getOrDefault(0L).coerceAtLeast(0L)

    override val positionMs: Long
        get() = runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)

    fun attachSurface(surfaceView: SurfaceView) {
        mainHandler.post { player.setVideoSurfaceView(surfaceView) }
    }

    override fun setUri(url: String) {
        if (url.isBlank()) return
        stopping = false
        Logger.i("setUri($url)")
        mainHandler.post {
            runCatching {
                hasMedia = true
                cachedState = "TRANSITIONING"
                player.setMediaItem(MediaItem.fromUri(url))
                player.prepare()
            }.onFailure { Logger.e("setUri failed", it) }
        }
    }

    override fun play() {
        mainHandler.post { runCatching { player.play() } }
    }

    override fun pause() {
        mainHandler.post { runCatching { player.pause() } }
    }

    override fun stop() {
        stopping = true
        mainHandler.post {
            runCatching {
                Logger.i("player stop: clearing media")
                player.pause()
                player.clearMediaItems()
                hasMedia = false
                emit("NO_MEDIA_PRESENT")
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        mainHandler.post { runCatching { player.seekTo(positionMs) } }
    }

    fun release() {
        mainHandler.post { runCatching { player.release() } }
    }
}
