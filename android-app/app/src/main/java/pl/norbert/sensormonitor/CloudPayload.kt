package pl.norbert.sensormonitor

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

object CloudPayload {
    fun encode(detail: EventDetail): String {
        val e = detail.event
        require(e.pir == 0)
        return JSONObject().apply {
            put("schema", 1)
            put("device", e.key.device); put("boot", e.key.boot); put("eventId", e.key.id)
            put("receivedAtMs", e.firstSeen); put("uptimeMs", e.uptimeMs)
            put("pir", 0); put("tofState", e.tofState); put("cameraState", e.cameraState)
            put("tofError", e.tofError); put("cameraError", e.cameraError)
            put("distancesMm", detail.map?.let { JSONArray(it) } ?: JSONObject.NULL)
            put("jpegBase64", detail.jpeg?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: JSONObject.NULL)
        }.toString()
    }
}
