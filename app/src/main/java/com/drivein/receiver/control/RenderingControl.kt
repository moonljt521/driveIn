package com.drivein.receiver.control

import android.content.Context
import android.media.AudioManager

class RenderingControl(private val context: Context) {

    private val audioManager: AudioManager
        get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val maxVolume: Int
        get() = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun currentVolume(): Int {
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (current * 100 / maxVolume).coerceIn(0, 100)
    }

    fun invoke(action: String, args: Map<String, String>): Pair<Map<String, String>?, Int> {
        return when (action) {
            "GetVolume" -> mapOf("CurrentVolume" to currentVolume().toString()) to 0

            "SetVolume" -> {
                val desired = args["DesiredVolume"]?.toIntOrNull() ?: currentVolume()
                val target = (desired.coerceIn(0, 100) * maxVolume / 100)
                runCatching {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                }
                emptyMap<String, String>() to 0
            }

            "GetMute" -> mapOf(
                "CurrentMute" to if (audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) "1" else "0"
            ) to 0

            "SetMute" -> {
                val mute = args["DesiredMute"] == "1"
                runCatching {
                    audioManager.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                        0
                    )
                }
                emptyMap<String, String>() to 0
            }

            "ListPresets" -> mapOf("CurrentPresetNameList" to "FactoryDefaults") to 0
            "SelectPreset" -> emptyMap<String, String>() to 0

            else -> null to 401
        }
    }
}
