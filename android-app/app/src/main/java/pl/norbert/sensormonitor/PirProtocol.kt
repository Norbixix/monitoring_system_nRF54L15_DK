package pl.norbert.sensormonitor

import java.util.UUID

object PirProtocol {
    val service: UUID = UUID.fromString("6a7e1000-4f23-4c91-9d25-4f4d50495201")
    val status: UUID = UUID.fromString("6a7e1001-4f23-4c91-9d25-4f4d50495201")

    fun decode(bytes: ByteArray?): Int? =
        bytes?.takeIf { it.size == 1 }?.first()?.toInt()?.takeIf { it == 0 || it == 1 }
}
