package pl.norbert.sensormonitor

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun ClearHistoryAction(enabled: Boolean, clear: () -> Unit) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { confirm = true }, enabled = enabled) {
        Icon(Icons.Outlined.DeleteSweep, null)
        Spacer(Modifier.width(8.dp))
        Text("Wyczyść historię")
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Wyczyść całą historię?") },
        text = { Text("Wszystkie zapisane zdarzenia, zdjęcia i mapy zostaną usunięte z telefonu. Tej operacji nie można cofnąć.") },
        confirmButton = {
            TextButton(onClick = { confirm = false; clear() }, enabled = enabled) { Text("Usuń wszystko") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Anuluj") } })
}
