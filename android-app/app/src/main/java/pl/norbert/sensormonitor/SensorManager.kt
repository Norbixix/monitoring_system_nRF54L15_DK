package pl.norbert.sensormonitor

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.os.Handler
import android.os.Looper
import no.nordicsemi.android.ble.BleManager

class SensorManager(context: Context, private val received: (ByteArray?) -> Unit,
                    private val failure: (String) -> Unit,
                    private val tofFrame: (TofMessage.Frame) -> Unit,
                    private val tofStatus: (String) -> Unit,
                    private val jpegFrame: (JpegFrame) -> Unit,
                    private val jpegStatus: (String) -> Unit,
                    private val bootReady: (String) -> Unit,
                    private val eventRecord: (EventRecord) -> Unit,
                    private val historyStatus: (String) -> Unit) : BleManager(context) {
    private var bootCharacteristic: BluetoothGattCharacteristic? = null
    private var eventsCharacteristic: BluetoothGattCharacteristic? = null
    private var refreshCharacteristic: BluetoothGattCharacteristic? = null
    private var fresh = FreshSession()
    private var waitingJpeg: JpegFrame? = null
    private var jpegData: BluetoothGattCharacteristic? = null
    private var jpegControl: BluetoothGattCharacteristic? = null
    private var jpeg = JpegAssembler()
    private var jpegRetries = 0
    private var jpegSequence: Long? = null
    private var retryPending = false
    private var awaitingJpegStart = false
    private val jpegTimeout = Runnable { retryJpeg("Przekroczono czas odbioru") }
    private val jpegRetry = Runnable {
        retryPending = false
        if (active) writeCharacteristic(jpegControl, byteArrayOf(1),
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            .done { handler.postDelayed(jpegTimeout, 10000) }
            .fail { _, code -> jpegStatus("Błąd ponowienia JPEG ($code)") }.enqueue()
    }
    private var characteristic: BluetoothGattCharacteristic? = null
    private var fullMap: BluetoothGattCharacteristic? = null
    private var parts: List<BluetoothGattCharacteristic> = emptyList()
    private var assembler = TofAssembler()
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var reading = false
    private var readAgain = false
    private var recoveryAttempts = 0
    private val refresh = Runnable { readFullMap() }
    private val recoverPartial = Runnable {
        if (assembler.hasPending && recoveryAttempts < 2) {
            recoveryAttempts++
            tofStatus("Niepełna mapa / ponowny odczyt")
            readFullMap()
        }
    }

    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        characteristic = gatt.getService(PirProtocol.service)?.getCharacteristic(PirProtocol.status)
        val tof = gatt.getService(TofProtocol.service)
        val camera = gatt.getService(JpegProtocol.service)
        val events = gatt.getService(EventProtocol.service)
        refreshCharacteristic = events?.getCharacteristic(EventProtocol.refresh)?.takeIf {
            it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        }
        bootCharacteristic = events?.getCharacteristic(EventProtocol.boot)?.takeIf {
            it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0
        }
        eventsCharacteristic = events?.getCharacteristic(EventProtocol.records)?.takeIf {
            it.properties and (BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY) ==
                (BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY)
        }
        jpegData = camera?.getCharacteristic(JpegProtocol.data)?.takeIf {
            it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        }
        jpegControl = camera?.getCharacteristic(JpegProtocol.control)?.takeIf {
            it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        }
        fullMap = tof?.getCharacteristic(TofProtocol.full)?.takeIf {
            it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0
        }
        parts = TofProtocol.halves.mapNotNull { uuid -> tof?.getCharacteristic(uuid)?.takeIf {
            it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        } }
        val required = BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY
        return characteristic?.let { it.properties and required == required } == true
    }

    override fun initialize() {
        active = true
        assembler = TofAssembler()
        fresh = FreshSession()
        waitingJpeg = null
        if (refreshCharacteristic == null || bootCharacteristic == null || eventsCharacteristic == null) {
            failure("Zaktualizuj firmware płytki: brak obsługi świeżego pomiaru po połączeniu")
            return
        }
        requestMtu(517).with { _, mtu ->
            android.util.Log.i("SensorMonitor", "Negotiated ATT MTU=$mtu")
        }.fail { _, code ->
            android.util.Log.w("SensorMonitor", "MTU request failed ($code); using negotiated default")
        }.enqueue()
        if (bootCharacteristic != null && eventsCharacteristic != null) {
            readCharacteristic(bootCharacteristic).with { _, data ->
                try { bootReady(EventProtocol.bootId(data.value)) }
                catch (e: IllegalArgumentException) { historyStatus(e.message ?: "Błąd identyfikatora") }
            }.fail { _, code -> historyStatus("Historia niedostępna: identyfikator ($code)") }.enqueue()
            // Read only the watermark, not old events into the live view/history.
            readCharacteristic(eventsCharacteristic).with { _, data ->
                try { fresh.begin(EventProtocol.parse(data.value)) }
                catch (e: IllegalArgumentException) { failure("Nie można ustalić aktualności pomiarów") }
            }.fail { _, code -> failure("Błąd odczytu granicy pomiarów ($code)") }.enqueue()
            setNotificationCallback(eventsCharacteristic).with { _, data -> acceptEvents(data.value) }
            enableNotifications(eventsCharacteristic).fail { _, code ->
                historyStatus("Błąd subskrypcji zdarzeń ($code)")
            }.enqueue()
        } else historyStatus("Starszy firmware: podgląd bez zapisu nowych zdarzeń")
        setNotificationCallback(characteristic).with { _, data -> received(data.value) }
        enableNotifications(characteristic)
            .fail { _, status -> failure("Nie udało się włączyć Notify ($status)") }.enqueue()
        readCharacteristic(characteristic).with { _, data -> received(data.value) }
            .fail { _, status -> failure("Błąd odczytu PIR ($status)") }.enqueue()
        if (jpegData != null) {
            setNotificationCallback(jpegData).with { _, data -> acceptJpeg(data.value) }
            enableNotifications(jpegData)
                .done { jpegStatus("Oczekiwanie na zdjęcie") }
                .fail { _, code -> jpegStatus("Błąd subskrypcji JPEG ($code)") }.enqueue()
        } else jpegStatus("Brak usługi kamery w firmware")
        if (fullMap == null || parts.size != 2) {
            tofStatus("Brak usługi ToF w firmware")
            return
        }
        parts.forEachIndexed { index, part ->
            setNotificationCallback(part).with { _, data -> acceptTof(data.value, index) }
            enableNotifications(part).fail { _, status ->
                tofStatus("Błąd subskrypcji ToF ($status)")
            }.enqueue()
        }
        // All notifications are enabled before a fresh paired capture is requested.
        writeCharacteristic(refreshCharacteristic, byteArrayOf(1), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            .done {
                tofStatus("Oczekiwanie na nowy pomiar / stabilne PIR 0")
                jpegStatus("Oczekiwanie na nowe zdjęcie / stabilne PIR 0")
                android.util.Log.i("SensorMonitor", "Fresh snapshot requested")
            }.fail { _, code -> failure("Nie udało się zażądać nowego pomiaru ($code)") }.enqueue()
    }

    private fun acceptEvents(bytes: ByteArray?) {
        if (!active) return
        try { EventProtocol.parse(bytes).forEach { record ->
            if (fresh.accept(record)) {
                eventRecord(record)
                if (record.tofState == 2) tofStatus("Błąd ToF ${record.tofError} / pomiar #${record.id}")
                if (record.tofState == 3) tofStatus("Pomiar anulowany: zmiana PIR podczas pomiaru")
                if (record.cameraState == 2) jpegStatus("Błąd kamery ${record.cameraError}")
                if (record.cameraState == 3) jpegStatus("Zdjęcie anulowane: zmiana PIR podczas pomiaru")
                waitingJpeg?.takeIf { it.sequence == record.id }?.let {
                    waitingJpeg = null; jpegFrame(it)
                }
            }
        } }
        catch (e: IllegalArgumentException) { historyStatus(e.message ?: "Błąd metadanych zdarzeń") }
    }

    private fun acceptJpeg(bytes: ByteArray?) {
        if (!active || retryPending) return
        try {
            // Reset retry budget only for a new image, not for each fragment.
            if (bytes != null && bytes.size >= 13 && bytes[0] == 0x4a.toByte()) {
                val h = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val seq = h.getInt(1).toLong() and 0xffffffffL
                if (!fresh.isNew(seq)) return
                // A queued resend may start only after the old transfer's tail.
                if (awaitingJpegStart && h.getInt(9) != 0) return
                if (h.getInt(9) == 0) awaitingJpegStart = false
                if (h.getInt(9) == 0 && seq != jpegSequence) {
                    jpegSequence = seq; jpegRetries = 0
                }
            }
            val frame = jpeg.feed(bytes)
            handler.removeCallbacks(jpegTimeout)
            if (frame != null) {
                if (fresh.isIdle(frame.sequence)) jpegFrame(frame) else waitingJpeg = frame
            } else if (jpeg.pending) {
                jpegStatus("Odbiór JPEG: ${jpeg.received} / ${jpeg.total} B")
                handler.postDelayed(jpegTimeout, 10000)
            }
        } catch (e: IllegalArgumentException) { retryJpeg(e.message ?: "Błąd JPEG") }
    }

    private fun retryJpeg(reason: String) {
        handler.removeCallbacks(jpegTimeout)
        if (!active || retryPending) return
        if (jpegControl == null || jpegRetries >= 2) {
            jpegStatus("$reason / odbiór przerwany")
            return
        }
        jpegRetries++
        retryPending = true
        awaitingJpegStart = true
        jpegStatus("$reason / ponowienie $jpegRetries z 2")
        handler.postDelayed(jpegRetry, 500)
    }

    private fun acceptTof(bytes: ByteArray?, half: Int?) {
        if (!active) return
        try {
            when (val message = TofProtocol.parse(bytes, if (half == null) 8 else 4)) {
                TofMessage.ReadRequired -> if (half != null) scheduleRefresh()
                TofMessage.Starting -> tofStatus("Inicjalizacja ToF...")
                is TofMessage.Fault -> if (fresh.isNew(message.sequence) && assembler.fault(message.sequence)) {
                    tofStatus("Błąd ToF ${message.code} / pomiar #${message.sequence}")
                }
                is TofMessage.Frame -> {
                    if (!fresh.isNew(message.sequence) || message.pir != 0) return
                    if (half != null) recoveryAttempts = 0
                    val complete = if (half == null) assembler.full(message) else assembler.part(half, message)
                    complete?.let(tofFrame)
                    handler.removeCallbacks(recoverPartial)
                    if (assembler.hasPending && recoveryAttempts < 2) handler.postDelayed(recoverPartial, 1500)
                }
            }
        } catch (e: Exception) {
            tofStatus(e.message ?: "Nieprawidłowy pakiet ToF")
            // Never loop on an invalid full Read; a later event can retry.
            if (half != null) scheduleRefresh()
        }
    }

    private fun scheduleRefresh() {
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, 100)
    }
    private fun finishRead() {
        reading = false
        if (readAgain && active) { readAgain = false; scheduleRefresh() }
    }
    private fun readFullMap() {
        if (!active || fullMap == null) return
        if (reading) { readAgain = true; return }
        reading = true
        readCharacteristic(fullMap).with { _, data -> acceptTof(data.value, null) }
            .done { finishRead() }.fail { _, status ->
                if (active) tofStatus("Błąd odczytu mapy ($status)")
                finishRead()
            }.enqueue()
    }

    override fun onServicesInvalidated() {
        active = false
        handler.removeCallbacksAndMessages(null)
        reading = false
        readAgain = false
        recoveryAttempts = 0
        characteristic = null
        bootCharacteristic = null
        eventsCharacteristic = null
        refreshCharacteristic = null
        waitingJpeg = null
        fresh = FreshSession()
        fullMap = null
        parts = emptyList()
        assembler = TofAssembler()
        jpeg = JpegAssembler()
        jpegData = null
        jpegControl = null
        jpegRetries = 0
        jpegSequence = null
        retryPending = false
        awaitingJpegStart = false
    }
}
