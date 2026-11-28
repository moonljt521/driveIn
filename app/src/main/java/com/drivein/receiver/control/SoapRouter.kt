package com.drivein.receiver.control

import com.drivein.receiver.core.HttpResponse

class SoapRouter(
    private val avt: AvTransport,
    private val rcs: RenderingControl,
    private val cm: ConnectionManager
) {

    fun handle(service: String, action: String, args: Map<String, String>): HttpResponse {
        val result = when {
            service.contains("AVTransport") -> avt.invoke(action, args)
            service.contains("RenderingControl") -> rcs.invoke(action, args)
            service.contains("ConnectionManager") -> cm.invoke(action, args)
            else -> null to 401
        }
        val (params, error) = result
        return if (error != 0 || params == null) {
            HttpResponse.ok(Soap.fault(error, "Invalid Action"))
        } else {
            HttpResponse.ok(Soap.response(service, action, params))
        }
    }
}
