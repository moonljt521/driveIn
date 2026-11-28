package com.drivein.receiver

import android.animation.ObjectAnimator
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
import android.widget.ProgressBar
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
    private lateinit var progressBar: ProgressBar
    private lateinit var logo: ImageView

    private var lastVideoW = 0
    private var lastVideoH = 0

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
        progressBar = findViewById(R.id.progressBar)
        logo = findViewById(R.id.logo)

        startBreathing()
        btnPlayPause.setOnClickListener { ReceiverCore.togglePlayPause() }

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

        startReceiverService()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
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

    private fun render() {
        ReceiverCore.refreshUi()
        val state = ReceiverCore.uiState

        val active = state.playing ||
            state.status == "已暂停" ||
            state.status == "缓冲中…" ||
            state.status == "正在镜像"

        if (active) {
            idlePanel.visibility = View.GONE
            playBar.visibility = View.VISIBLE
            controlBar.visibility = View.VISIBLE

            tvPlayStatus.text = state.status
            tvPlayTime.text = "${format(state.positionMs)} / ${format(state.durationMs)}"
            tvPosition.text = format(state.positionMs)
            progressBar.progress = if (state.durationMs > 0) {
                (state.positionMs * 100 / state.durationMs).toInt().coerceIn(0, 100)
            } else 0
            btnPlayPause.setImageResource(
                if (ReceiverCore.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )

            // 竖屏内容在横屏容器里需要保持比例，避免拉伸
            applyAspect(state.videoWidth, state.videoHeight)
        } else {
            idlePanel.visibility = View.VISIBLE
            playBar.visibility = View.GONE
            controlBar.visibility = View.GONE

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
