package com.drivein.receiver.control

class ConnectionManager {

    private val sinkProtocolInfo = listOf(
        "http-get:*:video/mp4:*",
        "http-get:*:video/x-matroska:*",
        "http-get:*:video/mpeg:*",
        "http-get:*:video/mp2t:*",
        "http-get:*:video/MP2T:*",
        "http-get:*:application/vnd.apple.mpegurl:*",
        "http-get:*:application/x-mpegURL:*",
        "http-get:*:audio/mpeg:*",
        "http-get:*:audio/mp4:*"
    ).joinToString(",")

    fun invoke(action: String, args: Map<String, String>): Pair<Map<String, String>?, Int> {
        return when (action) {
            "GetProtocolInfo" -> mapOf(
                "Source" to "",
                "Sink" to sinkProtocolInfo
            ) to 0

            "GetCurrentConnectionIDs" -> mapOf("ConnectionIDs" to "0") to 0

            "GetCurrentConnectionInfo" -> mapOf(
                "RcsID" to "0",
                "AVTransportID" to "0",
                "ProtocolInfo" to "",
                "PeerConnectionManager" to "",
                "PeerConnectionID" to "-1",
                "Direction" to "Input",
                "Status" to "OK"
            ) to 0

            else -> null to 401
        }
    }
}
