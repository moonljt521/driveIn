package com.drivein.receiver.control

import com.drivein.receiver.media.PlaybackController

class AvTransport(
    private val player: PlaybackController,
    private val onStateChanged: (String) -> Unit
) {

    var currentUri: String = ""
        private set
    private var currentMetaData: String = ""

    fun invoke(action: String, args: Map<String, String>): Pair<Map<String, String>?, Int> {
        return when (action) {
            "SetAVTransportURI" -> {
                currentUri = args["CurrentURI"].orEmpty()
                currentMetaData = args["CurrentURIMetaData"].orEmpty()
                player.currentUri = currentUri
                player.setUri(currentUri)
                onStateChanged(player.transportState)
                emptyMap<String, String>() to 0
            }

            "SetNextAVTransportURI" -> emptyMap<String, String>() to 0

            "GetMediaInfo" -> mapOf(
                "NrTracks" to "1",
                "MediaDuration" to Soap.formatTime(player.durationMs),
                "CurrentURI" to currentUri,
                "CurrentURIMetaData" to currentMetaData,
                "NextURI" to "",
                "NextURIMetaData" to "",
                "PlayMedium" to "NETWORK",
                "RecordMedium" to "NOT_IMPLEMENTED",
                "WriteStatus" to "NOT_IMPLEMENTED"
            ) to 0

            "GetTransportInfo" -> mapOf(
                "CurrentTransportState" to player.transportState,
                "CurrentTransportStatus" to "OK",
                "CurrentSpeed" to "1"
            ) to 0

            "GetPositionInfo" -> mapOf(
                "Track" to "1",
                "TrackDuration" to Soap.formatTime(player.durationMs),
                "TrackMetaData" to currentMetaData,
                "TrackURI" to currentUri,
                "RelTime" to Soap.formatTime(player.positionMs),
                "AbsTime" to Soap.formatTime(player.positionMs),
                "RelCount" to "2147483647",
                "AbsCount" to "2147483647"
            ) to 0

            "GetDeviceCapabilities" -> mapOf(
                "PlayMedia" to "NETWORK",
                "RecMedia" to "NOT_IMPLEMENTED",
                "RecQualityModes" to "NOT_IMPLEMENTED"
            ) to 0

            "GetTransportSettings" -> mapOf(
                "PlayMode" to "NORMAL",
                "RecQualityMode" to "NOT_IMPLEMENTED"
            ) to 0

            "GetCurrentTransportActions" -> mapOf(
                "Actions" to "Play,Pause,Stop,Seek"
            ) to 0

            "Play" -> {
                player.play()
                onStateChanged(player.transportState)
                emptyMap<String, String>() to 0
            }

            "Pause" -> {
                player.pause()
                onStateChanged(player.transportState)
                emptyMap<String, String>() to 0
            }

            "Stop" -> {
                player.stop()
                onStateChanged(player.transportState)
                emptyMap<String, String>() to 0
            }

            "Seek" -> {
                val target = Soap.parseTime(args["Target"].orEmpty())
                player.seekTo(target)
                onStateChanged(player.transportState)
                emptyMap<String, String>() to 0
            }

            "Next", "Previous", "SetPlayMode" -> emptyMap<String, String>() to 0

            else -> null to 401
        }
    }
}
