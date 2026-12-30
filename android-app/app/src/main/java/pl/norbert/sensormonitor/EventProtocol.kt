package pl.norbert.sensormonitor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

data class EventRecord(val id: Long, val pir: Int, val uptimeMs: Long,
                       val tofState: Int, val cameraState: Int, val tofError: Int, val cameraError: Int)

object EventProtocol {
    private const val suffix = "-4f23-4c91-9d25-4f4d50495201"
    val service: UUID = UUID.fromString("6a7e1300$suffix")
    val boot: UUID = UUID.fromString("6a7e1301$suffix")
    val records: UUID = UUID.fromString("6a7e1302$suffix")
    val refresh: UUID = UUID.fromString("6a7e1303$suffix")

    fun bootId(bytes: ByteArray?): String {
        require(bytes != null && bytes.size == 16) { "Nieprawidłowy identyfikator uruchomienia" }
        return bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun parse(bytes: ByteArray?): List<EventRecord> {
        require(bytes != null && bytes.size in 20..160 && bytes.size % 20 == 0) { "Niepełne metadane zdarzenia" }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return List(bytes.size / 20) {
            require(b.get().toInt() == 1) { "Nieobsługiwana wersja zdarzeń" }
            val pir = b.get().toInt()
            val tof = b.get().toInt()
            val cam = b.get().toInt()
            val id = b.int.toLong() and 0xffffffffL
            val uptime = b.long
            val tofError = b.short.toInt()
            val cameraError = b.short.toInt()
            require(pir in 0..1 && tof in 0..3 && cam in 0..3 && uptime >= 0) { "Nieprawidłowe metadane" }
            EventRecord(id, pir, uptime, tof, cam, tofError, cameraError)
        }
    }
}
