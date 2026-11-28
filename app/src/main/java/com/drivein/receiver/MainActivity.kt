package com.drivein.receiver

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.drivein.receiver.service.ReceiverService

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvDevice: TextView
    private lateinit var tvOverlay: TextView
    private lateinit var idlePanel: View
    private lateinit var surfaceView: SurfaceView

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
        tvOverlay = findViewById(R.id.tvOverlay)
        idlePanel = findViewById(R.id.idlePanel)
        surfaceView = findViewById(R.id.surfaceView)

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                ReceiverCore.attachSurface(surfaceView)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        })

        // 长按空白处查看日志
        findViewById<View>(R.id.idlePanel).setOnLongClickListener {
            AlertDialog.Builder(this)
                .setTitle("车机端日志")
                .setMessage(com.drivein.receiver.core.Logger.recent().ifEmpty { "暂无日志" })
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
        val intent = Intent(this, ReceiverService::class.java)
        startForegroundService(intent)
    }

    private fun render() {
        ReceiverCore.refreshUi()
        val state = ReceiverCore.uiState

        tvStatus.text = state.status
        tvDevice.text = if (state.ip.isNotEmpty()) {
            "设备名：driveIn 车机\nIP：${state.ip}\n端口：8080"
        } else {
            "未连接局域网\n请先连接 Wi-Fi"
        }

        val active = state.playing ||
            state.status == "已暂停" ||
            state.status == "缓冲中…"

        if (active) {
            idlePanel.visibility = View.GONE
            tvOverlay.visibility = View.VISIBLE
            tvOverlay.text = "${state.status}  ${format(state.positionMs)} / ${format(state.durationMs)}"
        } else {
            idlePanel.visibility = View.VISIBLE
            tvOverlay.visibility = View.GONE
        }
    }

    private fun format(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
