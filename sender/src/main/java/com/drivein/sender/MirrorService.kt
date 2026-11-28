package com.drivein.sender

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.media.AudioManager
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * 前台服务承载 MediaProjection。
 * Android 14 起必须在 startForeground() 之后才能 getMediaProjection()，否则直接抛异常。
 */
class MirrorService : Service() {

    companion object {
        const val ACTION_START = "com.drivein.sender.START"
        const val ACTION_STOP = "com.drivein.sender.STOP"

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_HOST = "host"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DPI = "dpi"

        private const val CHANNEL_ID = "drivein_mirror"
        private const val NOTIF_ID = 2001

        @Volatile
        var lastState: String = ""
    }

    private var sender: MirrorSender? = null
    private var audio: AudioCapture? = null

    private var originalMusicVolume = -1
    private var projection: android.media.projection.MediaProjection? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cleanup()
            stopSelf()
            return START_NOT_STICKY
        }

        // 必须先进入前台，再拿 MediaProjection
        startForeground(NOTIF_ID, buildNotification())
        LogFile.write("service onStartCommand")

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        val host = normalizeHost(intent?.getStringExtra(EXTRA_HOST).orEmpty())
        val width = intent?.getIntExtra(EXTRA_WIDTH, 1280) ?: 1280
        val height = intent?.getIntExtra(EXTRA_HEIGHT, 720) ?: 720
        val dpi = intent?.getIntExtra(EXTRA_DPI, 320) ?: 320

        if (data == null || host.isEmpty()) {
            lastState = "启动参数缺失"
            cleanup()
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            LogFile.write("getting MediaProjection resultCode=$resultCode")
            val projection = mpm.getMediaProjection(resultCode, data)
            this.projection = projection
            LogFile.write("projection=${if (projection == null) "null" else "ok"}")
            if (projection == null) {
                lastState = "录屏授权失败"
                cleanup()
                stopSelf()
                return START_NOT_STICKY
            }
            sender = MirrorSender(this, projection, host, width, height, dpi) { state ->
                lastState = state
            }.also { it.start() }

            audio = AudioCapture(projection, host) { msg ->
                LogFile.write(msg)
            }.also { it.start() }

            // 车机已经出声，手机这边静音，避免双声道
            mutePhone()
        } catch (t: Throwable) {
            lastState = "启动失败：${t.message}"
            LogFile.write("SERVICE FAILED: ${t.javaClass.simpleName}: ${t.message}")
            cleanup()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** 允许用户粘贴完整 URL，这里统一提取纯 IP */
    private fun normalizeHost(raw: String): String {
        var h = raw.trim()
        h = h.removePrefix("http://").removePrefix("https://")
        h = h.substringBefore('/')
        h = h.substringBefore(':')
        return h.trim()
    }

    /** 投屏期间把手机媒体音量降到 0（AudioPlaybackCapture 不受音量影响） */
    private fun mutePhone() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (originalMusicVolume < 0) {
                originalMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            LogFile.write("phone muted (was ${originalMusicVolume})")
        }.onFailure { LogFile.write("mute failed: ${it.message}") }
    }

    private fun restorePhoneVolume() {
        if (originalMusicVolume < 0) return
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, originalMusicVolume, 0)
            LogFile.write("phone volume restored to $originalMusicVolume")
        }
        originalMusicVolume = -1
    }

    private fun cleanup() {
        restorePhoneVolume()
        runCatching { audio?.stop() }
        audio = null
        runCatching { sender?.stop() }
        sender = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("driveIn 投屏")
            .setContentText("正在把屏幕投到车机")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }
}
