package com.drivein.receiver

import android.animation.ObjectAnimator
import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.animation.PropertyValuesHolder
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.drivein.receiver.core.Logger
import com.drivein.receiver.service.ReceiverService

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvDevice: TextView
    private lateinit var tvPlayStatus: TextView
    private lateinit var tvPlayTime: TextView
    private lateinit var tvPosition: TextView
    private lateinit var idlePanel: View
    private lateinit var playBar: View
    private lateinit var controlBar: View
    private lateinit var surfaceView: SurfaceView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var logo: ImageView
    private lateinit var touchLayer: View
    private lateinit var osd: View
    private lateinit var tvOsd: TextView

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var startBrightness = 0.5f
    private var startVolume = 0
    private var maxVolume = 15

    private val audioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private val hideOsdRunnable = Runnable { osd.visibility = View.GONE }

    private var lastVideoW = 0
    private var lastVideoH = 0

    private var dragging = false
    private var controlsVisible = false
    private var wasActive = false

    private val hideHandler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hideControls() }

    private val handler = Handler(Looper.getMainLooper())

    private val ticker = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvDevice = findViewById(R.id.tvDevice)
        tvPlayStatus = findViewById(R.id.tvPlayStatus)
        tvPlayTime = findViewById(R.id.tvPlayTime)
        tvPosition = findViewById(R.id.tvPosition)
        idlePanel = findViewById(R.id.idlePanel)
        playBar = findViewById(R.id.playBar)
        controlBar = findViewById(R.id.controlBar)
        surfaceView = findViewById(R.id.surfaceView)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        seekBar = findViewById(R.id.seekBar)
        logo = findViewById(R.id.logo)
        touchLayer = findViewById(R.id.touchLayer)
        osd = findViewById(R.id.osd)
        tvOsd = findViewById(R.id.tvOsd)

        startBreathing()
        btnPlayPause.setOnClickListener {
            ReceiverCore.togglePlayPause()
            showControls()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val state = ReceiverCore.uiState
                    tvPosition.text = format(state.durationMs * progress / 100)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                dragging = true
                hideHandler.removeCallbacks(hideRunnable)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                dragging = false
                val state = ReceiverCore.uiState
                if (state.durationMs > 0) {
                    ReceiverCore.seekTo(state.durationMs * (sb?.progress ?: 0) / 100)
                }
                showControls()
            }
        })

        setupGestureLayer()

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                ReceiverCore.attachSurface(surfaceView)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                ReceiverCore.onSurfaceDestroyed()
            }
        })

        // 长按空白处查看车机端日志
        idlePanel.setOnLongClickListener {
            AlertDialog.Builder(this)
                .setTitle("车机端日志")
                .setMessage(Logger.recent().ifEmpty { "暂无日志" })
                .setPositiveButton("关闭", null)
                .show()
            true
        }

        findViewById<View>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        startReceiverService()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        hideHandler.removeCallbacks(hideRunnable)
    }

    private fun startReceiverService() {
        startForegroundService(Intent(this, ReceiverService::class.java))
    }

    private fun startBreathing() {
        ObjectAnimator.ofPropertyValuesHolder(
            logo,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.08f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.08f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.8f, 1f)
        ).apply {
            duration = 1800
            repeatMode = ObjectAnimator.REVERSE
            repeatCount = ObjectAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** 左半屏上下滑调亮度，右半屏上下滑调音量；轻点切换控制栏 */
    private fun setupGestureLayer() {
        touchLayer.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = SystemClock.elapsedRealtime()
                    startBrightness = currentBrightness()
                    startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        .coerceAtLeast(1)
                }

                MotionEvent.ACTION_MOVE -> {
                    val totalDy = downY - event.y
                    val height = v.height.toFloat().coerceAtLeast(1f)
                    val delta = totalDy / height

                    if (event.x < v.width / 2f) {
                        val value = (startBrightness + delta).coerceIn(0.01f, 1f)
                        applyBrightness(value)
                        showOsd("☀ 亮度 ${(value * 100).toInt()}%")
                    } else {
                        val value = (startVolume + delta * maxVolume)
                            .toInt().coerceIn(0, maxVolume)
                        if (value != startVolume || totalDy != 0f) {
                            runCatching {
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
                            }
                            showOsd("🔊 音量 ${(value * 100 / maxVolume)}%")
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    val dt = SystemClock.elapsedRealtime() - downTime
                    val moved = kotlin.math.abs(event.y - downY) + kotlin.math.abs(event.x - downX)
                    if (dt < 250 && moved < 24) {
                        toggleControls()
                    }
                    hideHandler.postDelayed(hideOsdRunnable, 700)
                }
            }
            true
        }
    }

    private fun currentBrightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0f) return b
        val sys = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        return (sys / 255f).coerceIn(0.01f, 1f)
    }

    private fun applyBrightness(value: Float) {
        runCatching {
            val lp = window.attributes
            lp.screenBrightness = value
            window.attributes = lp
        }
    }

    private fun showOsd(text: String) {
        tvOsd.text = text
        osd.visibility = View.VISIBLE
        hideHandler.removeCallbacks(hideOsdRunnable)
    }

    private fun showControls() {
        controlsVisible = true
        playBar.visibility = View.VISIBLE
        controlBar.visibility = View.VISIBLE
        hideHandler.removeCallbacks(hideRunnable)
        hideHandler.postDelayed(hideRunnable, 3000)
    }

    private fun hideControls() {
        if (dragging) return
        controlsVisible = false
        playBar.visibility = View.GONE
        controlBar.visibility = View.GONE
    }

    private fun toggleControls() {
        if (controlsVisible) hideControls() else showControls()
    }

    private fun render() {
        ReceiverCore.refreshUi()
        val state = ReceiverCore.uiState

        val active = state.playing ||
            state.status == "已暂停" ||
            state.status == "缓冲中…" ||
            state.status == "正在镜像"

        if (active) {
            idlePanel.visibility = View.GONE

            if (!wasActive) {
                wasActive = true
                showControls()
            }

            // 有节目标题就显示标题，否则回退到状态
            tvPlayStatus.text = state.title.ifBlank { state.status }
            tvPlayTime.text = "${format(state.positionMs)} / ${format(state.durationMs)}"
            if (!dragging) {
                tvPosition.text = format(state.positionMs)
                seekBar.progress = if (state.durationMs > 0) {
                    (state.positionMs * 100 / state.durationMs).toInt().coerceIn(0, 100)
                } else 0
            }
            btnPlayPause.setImageResource(
                if (ReceiverCore.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )

            // 竖屏内容在横屏容器里需要保持比例，避免拉伸
            applyAspect(state.videoWidth, state.videoHeight)
        } else {
            idlePanel.visibility = View.VISIBLE

            if (wasActive) {
                wasActive = false
                hideHandler.removeCallbacks(hideRunnable)
            }
            playBar.visibility = View.GONE
            controlBar.visibility = View.GONE
            controlsVisible = false

            tvStatus.text = state.status
            tvDevice.text = if (state.ip.isNotEmpty()) {
                "driveIn 车机  ·  ${state.ip}"
            } else {
                "未连接局域网 · 请先连接 Wi-Fi"
            }
        }
    }

    /** 按视频宽高比缩放 SurfaceView，居中显示（letterbox） */
    private fun applyAspect(videoW: Int, videoH: Int) {
        if (videoW <= 0 || videoH <= 0) return
        if (videoW == lastVideoW && videoH == lastVideoH) return

        val parent = surfaceView.parent as? FrameLayout ?: return
        val cw = parent.width
        val ch = parent.height
        if (cw == 0 || ch == 0) return

        lastVideoW = videoW
        lastVideoH = videoH

        val videoRatio = videoW.toFloat() / videoH
        val containerRatio = cw.toFloat() / ch

        val lp = FrameLayout.LayoutParams(
            if (videoRatio > containerRatio) cw else (ch * videoRatio).toInt(),
            if (videoRatio > containerRatio) (cw / videoRatio).toInt() else ch
        )
        lp.gravity = Gravity.CENTER
        surfaceView.layoutParams = lp
    }

    private fun format(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
