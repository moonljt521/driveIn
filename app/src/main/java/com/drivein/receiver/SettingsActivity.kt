package com.drivein.receiver

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.drivein.receiver.core.DeviceConfig

class SettingsActivity : AppCompatActivity() {

    private lateinit var etDeviceName: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        etDeviceName = findViewById(R.id.etDeviceName)
        etDeviceName.setText(DeviceConfig.friendlyName(this))

        findViewById<TextView>(R.id.tvVersion).text =
            "driveIn ${BuildConfig.VERSION_NAME}"

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val name = etDeviceName.text.toString().trim()
                .ifEmpty { DeviceConfig.DEFAULT_FRIENDLY_NAME }
            DeviceConfig.setFriendlyName(this, name)

            // 重启投屏服务让设置生效
            ReceiverCore.stop()
            ReceiverCore.start(applicationContext)
            finish()
        }
    }
}
