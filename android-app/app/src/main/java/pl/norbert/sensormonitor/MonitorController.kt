package pl.norbert.sensormonitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import no.nordicsemi.android.ble.observer.ConnectionObserver

enum class Link { IDLE, SCANNING, CONNECTING, DISCOVERING, READY, RECONNECTING }
data class FoundDevice(val address: String, val name: String, val rssi: Int)
data class MonitorState(
    val gatewayName: String = GatewayName.DEFAULT,
    val link: Link = Link.IDLE,
    val message: String = "Gotowy do skanowania",
    val devices: List<FoundDevice> = emptyList(),
    val address: String? = null,
    val pir: Int? = null,
    val receivedAt: Long? = null,
    val events: List<SavedEvent> = emptyList(),
    val selectedEvent: EventDetail? = null,
    val historyStatus: String = "Historia lokalna",
    val error: String? = null,
    val tof: TofMessage.Frame? = null,
    val tofReceivedAt: Long? = null,
    val tofStatus: String = "Brak odczytu ToF",
    val photo: Bitmap? = null,
    val photoSequence: Long? = null,
    val photoReceivedAt: Long? = null,
    val photoStatus: String = "Brak zdjęcia",
    val mapNumber: Long? = null,
    val photoNumber: Long? = null,
    val cloudEndpoint: String = "",
    val cloudStatus: String = "Nie skonfigurowano Azure",
)

@SuppressLint("MissingPermission") // Every entry point checks runtime permissions.
class MonitorController(application: Application) {
    private val app = application
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val handler = Handler(Looper.getMainLooper())
    private val gatewaySettings = GatewaySettings(app)
    private val mutable = MutableStateFlow(MonitorState(gatewayName = gatewaySettings.name()))
    val state = mutable.asStateFlow()
    private var manager: SensorManager? = null
    private var scan: ScanCallback? = null
    private var generation = 0
    private val scanDeadline = Runnable { stopScan("Skanowanie zakończone") }
    private val store = EventStore(application)
    private val disk = Executors.newSingleThreadExecutor()
    private var bootId: String? = null
    // Previews can outlive a connection and even a board restart.
    private var mapKey: EventKey? = null
    private var photoKey: EventKey? = null
    private var selectedKey: EventKey? = null
    private var closed = false
    private val reconnect = ReconnectPolicy()
    private val reconnectTask = Runnable { reconnect.address?.let(::connectNow) }

    private fun diskTask(action: () -> Unit) {
        val selection = selectedKey
        disk.execute {
            try {
                action()
                if (CloudSettings(app).enabled()) { store.queueReady(); CloudSync.schedule(app) }
                val entries = store.list()
                val detail = selection?.let(store::detail)
                handler.post {
                    if (!closed) {
                        fun number(key: EventKey?) = entries.find { it.key == key }?.displayId
                        mutable.value = mutable.value.copy(events = entries,
                            cloudEndpoint = CloudSettings(app).endpoint(), cloudStatus = CloudSettings(app).status(),
                            mapNumber = number(mapKey),
                            photoNumber = number(photoKey),
                            selectedEvent = if (selection == selectedKey) detail else mutable.value.selectedEvent)
                    }
                }
            } catch (e: Exception) {
                Log.e("SensorMonitor", "Event storage failed", e)
                handler.post { if (!closed) mutable.value = mutable.value.copy(historyStatus = "Błąd lokalnego zapisu/odczytu") }
            }
        }
    }
    private fun eventKey(id: Long): EventKey? = bootId?.let { boot ->
        mutable.value.address?.let { EventKey(it, boot, id) }
    }
    fun openEvent(key: EventKey) { selectedKey = key; diskTask {} }
    fun refreshCloud() { diskTask {} }
    fun saveGatewayName(value: String) {
        try {
            gatewaySettings.saveName(value)
            mutable.value = mutable.value.copy(gatewayName = gatewaySettings.name())
        } catch (e: IllegalArgumentException) { showError(e.message ?: "Nieprawidłowa nazwa bramki") }
          catch (_: Exception) { showError("Nie udało się zapisać nazwy bramki") }
    }
    fun saveCloud(endpoint: String, key: String) {
        try {
            CloudSettings(app).save(endpoint, key)
            diskTask { store.retryUploads() }
        } catch (e: IllegalArgumentException) { showError(e.message ?: "Nieprawidłowa konfiguracja Azure") }
          catch (_: Exception) { showError("Nie udało się zapisać konfiguracji Azure") }
    }
    fun retryCloud() { diskTask { store.retryUploads() } }
    fun disableCloud() { CloudSettings(app).disable(); CloudSync.stop(app); diskTask {} }
    fun closeEvent() { selectedKey = null; mutable.value = mutable.value.copy(selectedEvent = null) }
    fun deleteEvent(key: EventKey) { closeEvent(); diskTask { store.delete(key) } }
    fun clearHistory() {
        mapKey = null
        photoKey = null
        closeEvent()
        mutable.value = mutable.value.copy(tof = null, tofReceivedAt = null,
            photo = null, photoSequence = null, photoReceivedAt = null,
            mapNumber = null, photoNumber = null,
            tofStatus = "Historia wyczyszczona / oczekiwanie na nowy pomiar",
            photoStatus = "Historia wyczyszczona / oczekiwanie na nowe zdjęcie")
        diskTask { store.clearHistory() }
    }

    private val radioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_OFF -> if (reconnect.address != null) {
                    connectionLost("Bluetooth wyłączony / oczekiwanie na włączenie")
                } else stopScan()
                BluetoothAdapter.STATE_ON -> if (reconnect.address != null) {
                    handler.removeCallbacks(reconnectTask)
                    handler.post(reconnectTask)
                }
            }
        }
    }
    init {
        app.registerReceiver(radioReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        diskTask {}
    }

    fun permitted() = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        .all { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun bluetoothEnabled() = permitted() && adapter?.isEnabled == true
    fun showError(message: String) { mutable.value = mutable.value.copy(error = message) }

    fun startScan() {
        if (!permitted()) { showError("Brak uprawnienia: Urządzenia w pobliżu"); return }
        if (!bluetoothEnabled()) { showError("Bluetooth jest wyłączony"); return }
        if (mutable.value.link !in listOf(Link.IDLE, Link.SCANNING)) return
        stopScan()
        val scanner = adapter?.bluetoothLeScanner ?: run { showError("Skaner BLE niedostępny"); return }
        mutable.value = mutable.value.copy(link = Link.SCANNING, message = "Skanowanie BLE...",
            devices = emptyList(), error = null)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scan !== this) return@post
                    val found = FoundDevice(result.device.address, result.scanRecord?.deviceName ?: "nRF54L15", result.rssi)
                    mutable.value = mutable.value.copy(devices =
                        (mutable.value.devices.filterNot { it.address == found.address } + found).sortedByDescending { it.rssi })
                }
            }
            override fun onScanFailed(errorCode: Int) {
                handler.post { if (scan === this) { stopScan(); showError("Błąd skanowania BLE ($errorCode)") } }
            }
        }
        scan = callback
        try {
            scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(PirProtocol.service)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            handler.postDelayed(scanDeadline, 15000)
        } catch (e: SecurityException) { stopScan(); showError("Brak uprawnień Bluetooth") }
          catch (e: IllegalStateException) { stopScan(); showError("Skaner Bluetooth niedostępny") }
    }

    fun stopScan(message: String = "Gotowy do skanowania") {
        handler.removeCallbacks(scanDeadline)
        val old = scan
        scan = null
        try { if (old != null && permitted()) adapter?.bluetoothLeScanner?.stopScan(old) }
        catch (_: IllegalStateException) { } catch (_: SecurityException) { }
        if (mutable.value.link == Link.SCANNING) {
            mutable.value = mutable.value.copy(link = Link.IDLE, message = message)
        }
    }

    fun connect(address: String) {
        if (!permitted() || !bluetoothEnabled()) { showError("Sprawdź Bluetooth i uprawnienia"); return }
        try {
            app.startForegroundService(Intent(app, GatewayService::class.java).putExtra("address", address))
        } catch (_: RuntimeException) { showError("Nie można uruchomić odbioru w tle. Otwórz aplikację i spróbuj ponownie.") }
    }

    internal fun startGateway(address: String) {
        if (reconnect.address == address && manager != null) return
        reconnect.start(address)
        handler.removeCallbacks(reconnectTask)
        connectNow(address)
    }

    private fun connectionLost(message: String) {
        stopScan()
        release()
        handler.removeCallbacks(reconnectTask)
        if (reconnect.address == null) return
        mutable.value = mutable.value.copy(link = Link.RECONNECTING, message = message,
            pir = null, receivedAt = null,
            tofStatus = if (mutable.value.tof != null) "Brak połączenia / ostatnia mapa" else "Brak połączenia",
            photoStatus = if (mutable.value.photo != null) "Brak połączenia / ostatnie zdjęcie" else "Brak połączenia")
        Log.i("SensorMonitor", "Gateway reconnect: $message")
        if (bluetoothEnabled()) handler.postDelayed(reconnectTask, reconnect.nextDelayMs())
    }

    private fun connectNow(address: String) {
        if (!permitted()) { disconnect(); showError("Brak uprawnień Bluetooth"); return }
        if (!bluetoothEnabled()) { connectionLost("Oczekiwanie na włączenie Bluetooth"); return }
        stopScan()
        release()
        val token = generation
        val previous = mutable.value
        val preview = if (previous.address == address) previous else {
            mapKey = null
            photoKey = null
            previous.copy(tof = null, tofReceivedAt = null, mapNumber = null,
                photo = null, photoSequence = null, photoReceivedAt = null, photoNumber = null)
        }
        mutable.value = preview.copy(link = Link.CONNECTING, message = "Łączenie...",
            address = address, pir = null, receivedAt = null, error = null,
            historyStatus = "Odczytywanie identyfikatora zdarzeń...",
            tofStatus = "Oczekiwanie na nową mapę...",
            photoStatus = "Oczekiwanie na nowe zdjęcie")
        // Ignore late callbacks from a cancelled or replaced connection.
        fun current(action: () -> Unit) { handler.post { if (generation == token) action() } }
        val ble = SensorManager(app, { bytes -> current { accept(bytes) } }, { error -> current {
            connectionLost(error)
        } }, { frame -> current {
            mapKey = eventKey(frame.sequence)
            mutable.value = mutable.value.copy(tof = frame, mapNumber = null, tofReceivedAt = System.currentTimeMillis(),
                tofStatus = "Mapa odebrana")
            Log.i("SensorMonitor", "ToF #${frame.sequence} PIR=${frame.pir} cells=${frame.millimetres.size} mm=${frame.millimetres.joinToString(",")}")
            eventKey(frame.sequence)?.let { key -> diskTask { store.map(key, frame) } }
        } }, { status -> current { mutable.value = mutable.value.copy(tofStatus = status) } },
            { frame -> current { acceptPhoto(frame) } },
            { status -> current { mutable.value = mutable.value.copy(photoStatus = status) } },
            { boot -> current {
                bootId = boot
                mutable.value = mutable.value.copy(historyStatus = "Zapis lokalny aktywny")
                Log.i("SensorMonitor", "Event boot=$boot")
            } },
            { record -> current {
                eventKey(record.id)?.let { key -> diskTask { store.metadata(key, record) } }
            } },
            { status -> current { mutable.value = mutable.value.copy(historyStatus = status) } })
        manager = ble
        ble.setConnectionObserver(object : ConnectionObserver {
            override fun onDeviceConnecting(device: BluetoothDevice) = Unit
            override fun onDeviceConnected(device: BluetoothDevice) = current {
                mutable.value = mutable.value.copy(link = Link.DISCOVERING, message = "Odczytywanie usług...")
            }
            override fun onDeviceReady(device: BluetoothDevice) = current {
                reconnect.ready()
                mutable.value = mutable.value.copy(link = Link.READY, message = "Połączono")
                Log.i("SensorMonitor", "PIR ready")
            }
            override fun onDeviceFailedToConnect(device: BluetoothDevice, reason: Int) = current {
                connectionLost("Ponawianie połączenia ($reason)")
            }
            override fun onDeviceDisconnecting(device: BluetoothDevice) = Unit
            override fun onDeviceDisconnected(device: BluetoothDevice, reason: Int) = current {
                connectionLost("Utracono połączenie / ponawianie ($reason)")
            }
        })
        try { ble.connect(adapter!!.getRemoteDevice(address)).timeout(20000).retry(1, 300)
            .useAutoConnect(false).enqueue() }
        catch (_: SecurityException) { disconnect(); showError("Brak uprawnień Bluetooth") }
        catch (_: IllegalArgumentException) { disconnect(); showError("Nieprawidłowy adres urządzenia") }
    }

    private fun acceptPhoto(frame: JpegFrame) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frame.bytes, 0, frame.bytes.size, bounds)
        if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..320 || bounds.outHeight !in 1..320) {
            mutable.value = mutable.value.copy(photoStatus = "Nieprawidłowy format lub rozdzielczość JPEG")
            return
        }
        val bitmap = BitmapFactory.decodeByteArray(frame.bytes, 0, frame.bytes.size)
        if (bitmap == null) {
            mutable.value = mutable.value.copy(photoStatus = "Nie można odkodować JPEG")
            return
        }
        photoKey = eventKey(frame.sequence)
        mutable.value = mutable.value.copy(photo = bitmap, photoNumber = null, photoSequence = frame.sequence,
            photoReceivedAt = System.currentTimeMillis(),
            photoStatus = "JPEG ${bitmap.width} x ${bitmap.height} / ${frame.bytes.size} B / CRC32 OK")
        Log.i("SensorMonitor", "JPEG #${frame.sequence} bytes=${frame.bytes.size} ${bitmap.width}x${bitmap.height} CRC32 OK")
        eventKey(frame.sequence)?.let { key -> diskTask { store.photo(key, frame) } }
    }

    private fun accept(bytes: ByteArray?) {
        val value = PirProtocol.decode(bytes) ?: run { showError("Nieprawidłowy pakiet PIR"); return }
        val now = System.currentTimeMillis()
        val old = mutable.value
        mutable.value = old.copy(pir = value, receivedAt = now, error = null)
        Log.i("SensorMonitor", "PIR=$value received")
    }

    private fun release() {
        generation++
        bootId = null
        manager?.let { ble ->
            try { ble.disconnect().done { ble.close() }.fail { _, _ -> ble.close() }.enqueue() }
            catch (_: SecurityException) { ble.close() }
        }
        manager = null
    }
    fun disconnect() {
        GatewayService.clearTarget(app)
        pauseGateway()
        app.stopService(Intent(app, GatewayService::class.java))
    }

    internal fun pauseGateway() {
        reconnect.stop()
        handler.removeCallbacks(reconnectTask)
        stopScan()
        release()
        mutable.value = mutable.value.copy(link = Link.IDLE, message = "Rozłączono", pir = null, receivedAt = null,
            historyStatus = "Historia lokalna / brak połączenia",
            tofStatus = if (mutable.value.tof != null) "Brak połączenia / ostatnia mapa" else "Brak połączenia",
            photoStatus = if (mutable.value.photo != null) "Brak połączenia / ostatnie zdjęcie" else "Brak połączenia")
    }
}
