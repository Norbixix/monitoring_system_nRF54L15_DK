package pl.norbert.sensormonitor

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

sealed interface TofMessage {
    data class Frame(val sequence: Long, val pir: Int, val millimetres: List<Int>) : TofMessage
    data class Fault(val sequence: Long, val code: Int) : TofMessage
    data object ReadRequired : TofMessage
    data object Starting : TofMessage
}

object TofProtocol {
    private const val suffix = "-4f23-4c91-9d25-4f4d50495201"
    val service: UUID = UUID.fromString("6a7e1100$suffix")
    val full: UUID = UUID.fromString("6a7e1101$suffix")
    val halves = listOf(UUID.fromString("6a7e1102$suffix"), UUID.fromString("6a7e1103$suffix"))
    private val header = Regex("#([0-9]+) P([01]) mm(?: e=[0-9]+ t=[0-9]+ drop=[0-9]+)?")
    private val fault = Regex("#([0-9]+) P(?:IR=)?([01]) ToF ERROR (-?[0-9]+)")
    private val number = Regex("-?[0-9]{1,5}")

    fun parse(bytes: ByteArray?, rows: Int): TofMessage {
        require(rows == 4 || rows == 8) { "Nieprawidłowy rozmiar mapy" }
        require(bytes != null && bytes.size in 1..512) { "Nieprawidłowy rozmiar pakietu ToF" }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().trim()
        if (text == "Map ready: READ") return TofMessage.ReadRequired
        if (text.startsWith("ToF starting")) return TofMessage.Starting
        val lines = text.lines()
        fault.matchEntire(lines.first())?.let {
            return TofMessage.Fault(sequence(it.groupValues[1]), it.groupValues[3].toInt())
        }
        val match = requireNotNull(header.matchEntire(lines.first())) { "Nieprawidłowy nagłówek ToF" }
        require(lines.size == rows + 1) { "Niepełna mapa ToF" }
        val values = lines.drop(1).flatMap { line ->
            val cells = line.trim().split(Regex("\\s+"))
            require(cells.size == 8) { "Wiersz ToF musi mieć 8 wartości" }
            cells.map { cell ->
                require(number.matches(cell)) { "Nieprawidłowa odległość ToF" }
                cell.toInt().also { require(it in Short.MIN_VALUE..Short.MAX_VALUE) { "Odległość poza int16" } }
            }
        }
        return TofMessage.Frame(sequence(match.groupValues[1]), match.groupValues[2].toInt(), values)
    }

    private fun sequence(text: String): Long = text.toLong().also { require(it in 0..0xffffffffL) }

    fun centimetres(mm: Int): String = ((mm.toLong() + if (mm < 0) -5 else 5) / 10).toString()
}

class TofAssembler {
    private var latest: Long? = null
    private val pending = linkedMapOf<Long, MutableMap<Int, TofMessage.Frame>>()
    val hasPending: Boolean get() = pending.isNotEmpty()
    private fun newer(sequence: Long): Boolean = latest?.let {
        ((sequence - it) and 0xffffffffL) in 1..0x7fffffffL
    } ?: true

    private fun advance(sequence: Long) {
        latest = sequence
        pending.keys.removeAll { !newer(it) }
    }
    fun fault(sequence: Long): Boolean {
        if (!newer(sequence)) return false
        advance(sequence)
        return true
    }
    fun full(frame: TofMessage.Frame): TofMessage.Frame? {
        require(frame.millimetres.size == 64)
        if (!newer(frame.sequence)) return null
        advance(frame.sequence)
        return frame
    }
    fun part(index: Int, frame: TofMessage.Frame): TofMessage.Frame? {
        require(index in 0..1 && frame.millimetres.size == 32)
        if (!newer(frame.sequence)) return null
        val parts = pending.getOrPut(frame.sequence) { mutableMapOf() }
        parts[index] = frame
        while (pending.size > 8) pending.remove(pending.keys.first())
        val first = parts[0] ?: return null
        val second = parts[1] ?: return null
        if (first.pir != second.pir) {
            pending.remove(frame.sequence)
            throw IllegalArgumentException("Niezgodny stan PIR w częściach mapy")
        }
        return full(first.copy(millimetres = first.millimetres + second.millimetres))
    }
}
