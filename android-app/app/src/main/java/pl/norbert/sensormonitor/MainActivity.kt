package pl.norbert.sensormonitor

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val model get() = (application as MonitorApplication).monitor
    private var pendingAddress: String? = null
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingAddress?.let(model::connect)
        pendingAddress = null
    }
    private fun connect(address: String) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingAddress = address
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else model.connect(address)
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (model.bluetoothEnabled()) model.startScan() else model.showError("Bluetooth pozostaje wyłączony")
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (model.permitted()) beginScan() else model.showError("Brak uprawnienia: Urządzenia w pobliżu")
    }

    private fun beginScan() {
        when {
            !model.permitted() -> permissions.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
            !model.bluetoothEnabled() -> enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            else -> model.startScan()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingAddress = savedInstanceState?.getString("pendingAddress")
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            MonitorScreen(state, ::beginScan, model::stopScan, ::connect, model::disconnect, settings = {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")))
            }, openEvent = model::openEvent, closeEvent = model::closeEvent, deleteEvent = model::deleteEvent,
                clearHistory = model::clearHistory, refreshCloud = model::refreshCloud,
                saveCloud = model::saveCloud, retryCloud = model::retryCloud, disableCloud = model::disableCloud,
                saveGatewayName = model::saveGatewayName)
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingAddress", pendingAddress)
        super.onSaveInstanceState(outState)
    }
    override fun onStop() {
        model.stopScan()
        super.onStop()
    }
}

private fun timeText(time: Long?) = time?.let {
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(it))
} ?: "--:--:--"

@Composable
fun MonitorScreen(state: MonitorState, scan: () -> Unit, stop: () -> Unit,
                  connect: (String) -> Unit, disconnect: () -> Unit, settings: () -> Unit,
                  openEvent: (EventKey) -> Unit = {}, closeEvent: () -> Unit = {},
                  deleteEvent: (EventKey) -> Unit = {}, clearHistory: () -> Unit = {},
                  refreshCloud: () -> Unit = {}, saveCloud: (String, String) -> Unit = { _, _ -> },
                  retryCloud: () -> Unit = {}, disableCloud: () -> Unit = {},
                  saveGatewayName: (String) -> Unit = {}) {
    var tab by rememberSaveable { mutableIntStateOf(1) }
    var cloudOpen by remember { mutableStateOf(false) }
    var nameOpen by rememberSaveable { mutableStateOf(false) }
    MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF00796B),
        background = Color(0xFFF7F9F8), surface = Color.White, onSurface = Color(0xFF202725))) {
        if (cloudOpen) CloudDialog(state.cloudEndpoint, state.cloudStatus,
            close = { cloudOpen = false }, save = { url, key -> saveCloud(url, key); cloudOpen = false },
            retry = retryCloud, disable = disableCloud)
        if (nameOpen) GatewayNameDialog(state.gatewayName, close = { nameOpen = false },
            save = { saveGatewayName(it); nameOpen = false })
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            LazyColumn(Modifier.fillMaxSize().safeDrawingPadding(),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Sensors, null, tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Sensor Monitor", style = MaterialTheme.typography.titleLarge)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(state.gatewayName, style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f))
                                IconButton(onClick = { nameOpen = true }) {
                                    Icon(Icons.Outlined.Edit, "Zmień nazwę bramki")
                                }
                            }
                        }
                        IconButton(onClick = settings) { Icon(Icons.Outlined.Settings, "Ustawienia aplikacji") }
                        IconButton(onClick = { refreshCloud(); cloudOpen = true }) {
                            Icon(Icons.Outlined.CloudUpload, "Synchronizacja Azure")
                        }
                    }
                }
                item {
                    HorizontalDivider()
                    Spacer(Modifier.height(16.dp))
                    Text("POŁĄCZENIE", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (state.link == Link.READY) Icons.Outlined.BluetoothConnected else Icons.Outlined.Bluetooth,
                            null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(state.message, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(12.dp))
                    val active = state.link !in listOf(Link.IDLE, Link.SCANNING)
                    Button(onClick = { when { active -> disconnect(); state.link == Link.SCANNING -> stop(); else -> scan() } },
                        shape = RoundedCornerShape(6.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Icon(if (active || state.link == Link.SCANNING) Icons.Outlined.Close else Icons.Outlined.Search, null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (active) "Rozłącz" else if (state.link == Link.SCANNING) "Zatrzymaj skanowanie" else "Szukaj płytki")
                    }
                    if (state.link in listOf(Link.SCANNING, Link.CONNECTING, Link.DISCOVERING)) {
                        Spacer(Modifier.height(8.dp)); LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                state.error?.let { error -> item {
                    Row(Modifier.fillMaxWidth().background(Color(0xFFFFE9DE)).padding(12.dp)) {
                        Icon(Icons.Outlined.ErrorOutline, null, tint = Color(0xFF9C3516))
                        Spacer(Modifier.width(8.dp)); Text(error, color = Color(0xFF9C3516))
                    }
                } }
                if (state.link in listOf(Link.IDLE, Link.SCANNING)) {
                    items(state.devices, key = { it.address }) { device ->
                        OutlinedCard(shape = RoundedCornerShape(6.dp), onClick = { connect(device.address) }) {
                            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(device.name, style = MaterialTheme.typography.titleMedium)
                                    Text("${device.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                                }
                                Icon(Icons.Outlined.ChevronRight, "Połącz z ${device.name}")
                            }
                        }
                    }
                    if (state.devices.isEmpty()) item { Text("Brak znalezionych płytek", color = Color(0xFF68736F)) }
                }
                item {
                    HorizontalDivider()
                    Spacer(Modifier.height(20.dp))
                    Text("CZUJNIK PIR", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    Row(Modifier.fillMaxWidth().heightIn(min = 80.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(state.pir?.toString() ?: "--", fontSize = 44.sp, modifier = Modifier.widthIn(min = 76.dp),
                            color = if (state.pir == 1) Color(0xFFB45A00) else MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(when (state.pir) { 1 -> "Wykryto ruch"; 0 -> "Brak ruchu"; else -> "Brak odczytu" },
                                style = MaterialTheme.typography.titleMedium)
                            Text("Odbiór: ${timeText(state.receivedAt)}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider()
                }
                item {
                    TabRow(selectedTabIndex = tab) {
                        Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Zdarzenia", fontSize = 12.sp, maxLines = 1) })
                        Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("ToF 8x8", fontSize = 12.sp, maxLines = 1) })
                        Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("Kamera", fontSize = 12.sp, maxLines = 1) })
                    }
                }
                if (tab == 1) {
                    item {
                        Text("Pomiar odległości [cm]", style = MaterialTheme.typography.titleMedium)
                        Text(state.tofStatus, style = MaterialTheme.typography.bodySmall)
                        state.tof?.let { frame ->
                            Text("Pomiar #${state.mapNumber ?: "…"}", style = MaterialTheme.typography.bodySmall)
                            Text("Odbiór: ${timeText(state.tofReceivedAt)}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    item { TofMap(state.tof) }
                    item { TofLegend() }
                } else if (tab == 2) {
                    item {
                        Text("Zdjęcie", style = MaterialTheme.typography.titleMedium)
                        Text(state.photoStatus, style = MaterialTheme.typography.bodySmall)
                        state.photoSequence?.let {
                            Text("Zdjęcie #${state.photoNumber ?: "…"} / odbiór: ${timeText(state.photoReceivedAt)}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    item { CameraPhoto(state.photo) }
                } else {
                    item {
                        Text("Zapisane zdarzenia: ${state.events.size}", style = MaterialTheme.typography.titleMedium)
                        Text(state.historyStatus, style = MaterialTheme.typography.bodySmall)
                        ClearHistoryAction(state.events.isNotEmpty(), clearHistory)
                    }
                    if (state.events.isEmpty()) item { Text("Brak zdarzeń", color = Color(0xFF68736F)) }
                    items(state.events, key = { it.key.stableId }) { event ->
                        EventRow(event) { openEvent(event.key) }
                    }
                }
            }
        }
        state.selectedEvent?.let { detail -> EventDialog(detail, closeEvent) { deleteEvent(detail.event.key) } }
    }
}

@Composable
fun CameraPhoto(photo: android.graphics.Bitmap?) {
    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(Color(0xFFE7EDEB)),
        contentAlignment = Alignment.Center) {
        if (photo == null) Text("Brak zdjęcia")
        else Image(photo.asImageBitmap(), "Odebrane zdjęcie z kamery",
            modifier = Modifier.fillMaxSize().testTag("camera-photo"), contentScale = ContentScale.Fit)
    }
}
