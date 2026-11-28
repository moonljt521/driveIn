package com.drivein.sender

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var idleGroup: View
    private lateinit var castingGroup: View
    private lateinit var llDevices: LinearLayout
    private lateinit var etHost: EditText
    private lateinit var tvScanHint: TextView
    private lateinit var tvCastingDevice: TextView
    private lateinit var tvCastingTime: TextView
    private lateinit var tvCastingStatus: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var logoCasting: ImageView

    private var discovery: DeviceDiscovery? = null
    private var selectedHost: String = ""
    private var castingStartedAt = 0L

    private val handler = Handler(Looper.getMainLooper())

    private val poller = object : Runnable {
        override fun run() {
            updateCastingUi()
            handler.postDelayed(this, 500)
        }
    }

    private val projectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        LogFile.init(this)

        idleGroup = findViewById(R.id.idleGroup)
        castingGroup = findViewById(R.id.castingGroup)
        llDevices = findViewById(R.id.llDevices)
        etHost = findViewById(R.id.etHost)
        tvScanHint = findViewById(R.id.tvScanHint)
        tvCastingDevice = findViewById(R.id.tvCastingDevice)
        tvCastingTime = findViewById(R.id.tvCastingTime)
        tvCastingStatus = findViewById(R.id.tvCastingStatus)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        logoCasting = findViewById(R.id.logoCasting)

        etHost.setText(getSharedPreferences("sender", MODE_PRIVATE).getString("host", ""))

        btnStart.setOnClickListener { requestProjection() }
        btnStop.setOnClickListener { stopMirror() }
        findViewById<Button>(R.id.btnScan).setOnClickListener { startDiscovery() }
        findViewById<Button>(R.id.btnLog).setOnClickListener { showLog() }

        startBreathing()
        ensureDiscoveryPermission()
        showIdle()
    }

    // ------------------------------------------------------------ 设备发现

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
            onFound = { device -> runOnUiThread { addDeviceCard(device) } },
            onState = { state -> runOnUiThread { tvScanHint.text = state } }
        ).also { it.start() }
    }

    private fun addDeviceCard(device: MirrorDevice) {
        if (llDevices.findViewWithTag<View>(device.host) != null) return

        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            addView(TextView(this@MainActivity).apply {
                text = device.name
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 16f
            })
            addView(TextView(this@MainActivity).apply {
                text = device.host
                setTextColor(Color.parseColor("#64748B"))
                textSize = 12f
                setPadding(0, dp(4), 0, 0)
            })
        }

        val card = MaterialCardView(this)
        card.apply {
            tag = device.host
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            radius = dp(16).toFloat()
            setCardBackgroundColor(Color.parseColor("#111827"))
            strokeColor = Color.parseColor("#1E293B")
            strokeWidth = dp(1)
            cardElevation = 0f
            addView(inner)
            setOnClickListener { selectDevice(card, device) }
        }
        llDevices.addView(card)
        tvScanHint.text = "已找到 ${llDevices.childCount} 台车机"
    }

    private fun selectDevice(card: MaterialCardView, device: MirrorDevice) {
        for (i in 0 until llDevices.childCount) {
            (llDevices.getChildAt(i) as? MaterialCardView)?.strokeColor = Color.parseColor("#1E293B")
        }
        card.strokeColor = Color.parseColor("#5EEAD4")
        selectedHost = device.host
        etHost.setText(device.host)
        tvScanHint.text = "已选择：${device.name}"
    }

    // ------------------------------------------------------------ 投屏

    private fun requestProjection() {
        val host = normalizeHost(etHost.text.toString())
        if (host.isEmpty()) {
            tvScanHint.text = "请先选择设备或填写 IP"
            return
        }
        etHost.setText(host)
        getSharedPreferences("sender", MODE_PRIVATE).edit().putString("host", host).apply()
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val dm = resources.displayMetrics
            val (w, h) = fitSize(dm)
            val host = normalizeHost(etHost.text.toString())

            val svc = Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_START
                putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
                putExtra(MirrorService.EXTRA_DATA, data)
                putExtra(MirrorService.EXTRA_HOST, host)
                putExtra(MirrorService.EXTRA_WIDTH, w)
                putExtra(MirrorService.EXTRA_HEIGHT, h)
                putExtra(MirrorService.EXTRA_DPI, dm.densityDpi)
            }
            try {
                ContextCompat.startForegroundService(this, svc)
                MirrorService.lastState = "正在连接…"
                showCasting(host)
            } catch (t: Throwable) {
                tvScanHint.text = "启动失败：${t.message}"
                LogFile.write("startForegroundService failed: ${t.message}")
            }
        }
    }

    private fun showIdle() {
        idleGroup.visibility = View.VISIBLE
        castingGroup.visibility = View.GONE
        handler.removeCallbacks(poller)
    }

    private fun showCasting(host: String) {
        idleGroup.visibility = View.GONE
        castingGroup.visibility = View.VISIBLE
        tvCastingDevice.text = "driveIn 车机 · $host"
        castingStartedAt = System.currentTimeMillis()
        handler.removeCallbacks(poller)
        handler.post(poller)
    }

    private fun updateCastingUi() {
        val elapsed = (System.currentTimeMillis() - castingStartedAt) / 1000
        tvCastingTime.text = "%02d:%02d".format(elapsed / 60, elapsed % 60)
        tvCastingStatus.text = MirrorService.lastState
    }

    private fun stopMirror() {
        val svc = Intent(this, MirrorService::class.java).apply { action = MirrorService.ACTION_STOP }
        runCatching { startService(svc) }
        MirrorService.lastState = ""
        showIdle()
    }

    private fun startBreathing() {
        ObjectAnimator.ofPropertyValuesHolder(
            logoCasting,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.06f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.06f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.85f, 1f)
        ).apply {
            duration = 1800
            repeatMode = ObjectAnimator.REVERSE
            repeatCount = ObjectAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        discovery?.stop()
        super.onDestroy()
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_PERMISSION = 1002
    }
}
