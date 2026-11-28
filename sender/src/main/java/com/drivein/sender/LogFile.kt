package com.drivein.sender

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 把关键步骤写到 App 私有外部目录，方便用户发回来排查 */
object LogFile {
    private const val TAG = "driveInSender"
    private var file: File? = null
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        file = File(context.getExternalFilesDir(null), "mirror.log")
        write("==== app start ====")
    }

    fun write(msg: String) {
        Log.i(TAG, msg)
        runCatching {
            file?.appendText("${fmt.format(Date())}  $msg\n")
        }
    }

    fun path(context: Context): String =
        File(context.getExternalFilesDir(null), "mirror.log").absolutePath
}
