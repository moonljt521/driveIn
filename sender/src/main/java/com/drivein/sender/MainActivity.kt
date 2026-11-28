package com.drivein.sender

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import androidx.core.content.ContextCompat
import android.os.Handler
import android.os.Looper

class MainActivity : AppCompatActivity() {

    private lateinit var etHost: EditText
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnScan: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvScanHint: TextView
    private lateinit var llDevices: LinearLayout

    private var discovery: DeviceDiscovery? = null

    private val projectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        LogFile.init(this)

        etHost = findViewById(R.id.etHost)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnScan = findViewById(R.id.btnScan)
        tvStatus = findViewById(R.id.tvStatus)
        tvScanHint = findViewById(R.id.tvScanHint)
        llDevices = findViewById(R.id.llDevices)

        etHost.setText(getSharedPreferences("sender", MODE_PRIVATE).getString("host", ""))

        btnStart.setOnClickListener { requestProjection() }
        btnStop.setOnClickListener { stopMirror() }
        btnScan.setOnClickListener { startDiscovery() }
        findViewById<Button>(R.id.btnLog).setOnClickListener { showLog() }

        ensureDiscoveryPermission()
    }

    // ------------------------------------------------------------ 发现

    private fun ensureDiscoveryPermission() {
        val needNearby = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) !=
            PackageManager.PERMISSION_GRANTED
        val needLocation = Build.VERSION.SDK_INT < 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED

        when {
            needNearby -> requestPermissions(arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES), REQ_PERMISSION)
            needLocation -> requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_PERMISSION)
            else -> startDiscovery()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSION) startDiscovery()
    }

    private fun startDiscovery() {
        llDevices.removeAllViews()
        discovery?.stop()
        tvScanHint.text = "正在搜索…"
        discovery = DeviceDiscovery(
            context = this,
            onFound = { device -> runOnUiThread { addDevice(device) } },
            onState = { state -> runOnUiThread { tvScanHint.text = state } }
        ).also { it.start() }
    }

    private fun addDevice(device: MirrorDevice) {
        if (llDevices.findViewWithTag<View>(device.host) != null) return
        val b = Button(this).apply {
            text = "${device.name}  ·  ${device.host}"
            tag = device.host
            isAllCaps = false
            setOnClickListener {
                etHost.setText(device.host)
                tvStatus.text = "已选择：${device.name}"
            }
        }
        llDevices.addView(
            b,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        tvScanHint.text = "已找到 ${llDevices.childCount} 台车机"
    }

    private fun showLog() {
        val f = File(getExternalFilesDir(null), "mirror.log")
        val text = runCatching { f.readText().takeLast(4000) }.getOrDefault("暂无日志")
        AlertDialog.Builder(this)
            .setTitle("运行日志")
            .setMessage(text.ifEmpty { "暂无日志" })
            .setPositiveButton("关闭", null)
            .show()
    }

    // ------------------------------------------------------------ 投屏

    private fun requestProjection() {
        val host = etHost.text.toString().trim()
        if (host.isEmpty()) {
            tvStatus.text = "请先选择或填写车机 IP"
            return
        }
        val cleanHost = normalizeHost(host)
        etHost.setText(cleanHost)
        getSharedPreferences("sender", MODE_PRIVATE).edit().putString("host", cleanHost).apply()
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val dm = resources.displayMetrics
            val (w, h) = fitSize(dm)
            val svc = Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_START
                putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
                putExtra(MirrorService.EXTRA_DATA, data)
                putExtra(MirrorService.EXTRA_HOST, normalizeHost(etHost.text.toString()))
                putExtra(MirrorService.EXTRA_WIDTH, w)
                putExtra(MirrorService.EXTRA_HEIGHT, h)
                putExtra(MirrorService.EXTRA_DPI, dm.densityDpi)
            }
            try {
                ContextCompat.startForegroundService(this, svc)
                btnStart.isEnabled = false
                btnStop.isEnabled = true
                startStatePolling()
            } catch (t: Throwable) {
                tvStatus.text = "启动失败：${t.message}"
                LogFile.write("startForegroundService failed: ${t.message}")
            }
        } else {
            tvStatus.text = "已取消"
        }
    }

    private fun fitSize(dm: DisplayMetrics): Pair<Int, Int> {
        val w = dm.widthPixels
        val h = dm.heightPixels
        val scale = minOf(1f, 1280f / maxOf(w, h).toFloat())
        val vw = ((w * scale).toInt() / 2) * 2
        val vh = ((h * scale).toInt() / 2) * 2
        return vw.coerceAtLeast(2) to vh.coerceAtLeast(2)
    }

    private fun normalizeHost(raw: String): String {
        var h = raw.trim()
        h = h.removePrefix("http://").removePrefix("https://")
        h = h.substringBefore('/')
        h = h.substringBefore(':')
        return h.trim()
    }

    private fun stopMirror() {
        val svc = Intent(this, MirrorService::class.java).apply { action = MirrorService.ACTION_STOP }
        runCatching { startService(svc) }
        btnStart.isEnabled = true
        btnStop.isEnabled = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private val statePoller = object : Runnable {
        override fun run() {
            val s = MirrorService.lastState
            if (s.isNotEmpty()) tvStatus.text = s
            handler.postDelayed(this, 500)
        }
    }

    private fun startStatePolling() {
        handler.removeCallbacks(statePoller)
        handler.post(statePoller)
    }

    override fun onDestroy() {
        handler.removeCallbacks(statePoller)
        discovery?.stop()
        super.onDestroy()
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_PERMISSION = 1002
    }
}
