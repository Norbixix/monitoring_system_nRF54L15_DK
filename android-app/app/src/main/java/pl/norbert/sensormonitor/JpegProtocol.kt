package pl.norbert.sensormonitor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

object JpegProtocol {
    private const val suffix = "-4f23-4c91-9d25-4f4d50495201"
    val service: UUID = UUID.fromString("6a7e1200$suffix")
    val data: UUID = UUID.fromString("6a7e1202$suffix")
    val control: UUID = UUID.fromString("6a7e1203$suffix")
}

data class JpegFrame(val sequence: Long, val bytes: ByteArray)

class JpegAssembler {
    private var sequence: Long? = null
    private var buffer = ByteArray(0)
    var received = 0; private set
    val total get() = buffer.size
    private var completed: Long? = null
    val pending get() = sequence != null && sequence != completed

    fun feed(packet: ByteArray?): JpegFrame? {
        require(packet != null && packet.size >= 13) { "Krótki pakiet JPEG" }
        val header = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        require(header.get().toInt() == 0x4a) { "Nieprawidłowy nagłówek JPEG" }
        val seq = header.int.toLong() and 0xffffffffL
        val size = header.int.toLong() and 0xffffffffL
        val offset = header.int.toLong() and 0xffffffffL
        require(size in 4..32768 && offset <= size) { "Nieprawidłowy rozmiar JPEG" }
        if (seq == completed) return null
        if (offset == 0L) {
            sequence = seq
            buffer = ByteArray(size.toInt())
            received = 0
        }
        require(seq == sequence && size.toInt() == total && offset.toInt() == received) {
            "Brak fragmentu JPEG"
        }
        val count = packet.size - 13
        if (offset == size) {
            require(count == 4 && CRC32().apply { update(buffer) }.value ==
                (header.int.toLong() and 0xffffffffL)) { "Błąd CRC32 JPEG" }
            require(buffer[0] == 0xff.toByte() && buffer[1] == 0xd8.toByte() &&
                buffer[total - 2] == 0xff.toByte() && buffer[total - 1] == 0xd9.toByte()) {
                "Nieprawidłowe znaczniki JPEG"
            }
            completed = seq
            return JpegFrame(seq, buffer)
        }
        require(count > 0 && received + count <= total) { "Fragment poza JPEG" }
        packet.copyInto(buffer, received, 13)
        received += count
        return null
    }
}
