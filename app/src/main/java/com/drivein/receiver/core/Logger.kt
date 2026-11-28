package com.drivein.receiver.core

import android.util.Log

object Logger {
    private const val TAG = "driveIn"
    private const val MAX_LINES = 200
    private val buffer = ArrayDeque<String>()

    private fun record(level: String, msg: String) {
        synchronized(buffer) {
            buffer.addLast("$level $msg")
            while (buffer.size > MAX_LINES) buffer.removeFirst()
        }
    }

    fun recent(): String = synchronized(buffer) { buffer.joinToString("\n") }

    fun d(msg: String) { Log.d(TAG, msg); record("D", msg) }
    fun i(msg: String) { Log.i(TAG, msg); record("I", msg) }
    fun w(msg: String) { Log.w(TAG, msg); record("W", msg) }
    fun w(msg: String, t: Throwable) { Log.w(TAG, msg, t); record("W", "$msg (${t.javaClass.simpleName}: ${t.message})") }
    fun e(msg: String, t: Throwable? = null) {
        if (t != null) Log.e(TAG, msg, t) else Log.e(TAG, msg)
        record("E", if (t != null) "$msg (${t.javaClass.simpleName}: ${t.message})" else msg)
    }
}
