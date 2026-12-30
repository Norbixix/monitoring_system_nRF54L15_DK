package pl.norbert.sensormonitor

import android.graphics.BitmapFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun eventTime(time: Long): String = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(time))
fun captureLabel(received: Boolean, state: Int?, error: Int?): String = when {
    received -> "Zapisano"
    state == 2 -> "Błąd czujnika ($error)"
    state == 3 -> "Pominięto"
    state == 0 -> "Brak danych / oczekiwano pomiaru"
    else -> "Nie odebrano"
}

@Composable
fun EventRow(event: SavedEvent, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(eventTime(event.firstSeen), style = MaterialTheme.typography.titleSmall)
            Text("Zdarzenie #${event.displayId} / PIR: ${event.pir ?: "?"}")
            Text("ToF: ${captureLabel(event.hasMap, event.tofState, event.tofError)}",
                style = MaterialTheme.typography.bodySmall)
            Text("JPEG: ${captureLabel(event.photoBytes > 0, event.cameraState, event.cameraError)}",
                style = MaterialTheme.typography.bodySmall)
        }
        Icon(Icons.Outlined.ChevronRight, "Otwórz zdarzenie ${event.displayId}")
    }
    HorizontalDivider()
}

@Composable
fun EventDialog(detail: EventDetail, close: () -> Unit, delete: () -> Unit) {
    var confirm by remember(detail.event.key) { mutableStateOf(false) }
    val event = detail.event
    val bitmap = remember(detail.jpeg) {
        detail.jpeg?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close) { Icon(Icons.Outlined.ArrowBack, "Zamknij zdarzenie") }
                    Text("Zdarzenie #${event.displayId}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = { confirm = true }) { Icon(Icons.Outlined.Delete, "Usuń zdarzenie") }
                }
                HorizontalDivider()
                LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        Text("Pierwszy odbiór: ${eventTime(event.firstSeen)}")
                        Text("PIR: ${event.pir ?: "brak metadanych"}")
                        event.uptimeMs?.let { Text("Czas od uruchomienia płytki: ${it / 1000} s") }
                    }
                    item {
                        Text("JPEG / ${event.photoBytes} B", style = MaterialTheme.typography.titleMedium)
                        Text(captureLabel(event.photoBytes > 0, event.cameraState, event.cameraError))
                    }
                    if (bitmap != null) item { CameraPhoto(bitmap) }
                    item {
                        Text("ToF 8x8 / cm", style = MaterialTheme.typography.titleMedium)
                        Text(captureLabel(event.hasMap, event.tofState, event.tofError))
                    }
                    detail.map?.let { map ->
                        item { TofMap(TofMessage.Frame(event.key.id, event.pir ?: 0, map)) }
                        item { TofLegend() }
                    }
                }
            }
        }
        if (confirm) AlertDialog(onDismissRequest = { confirm = false },
            title = { Text("Usuń zdarzenie?") },
            text = { Text("Zdjęcie i mapa zostaną usunięte z telefonu.") },
            confirmButton = { TextButton(onClick = delete) { Text("Usuń") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Anuluj") } })
    }
}
