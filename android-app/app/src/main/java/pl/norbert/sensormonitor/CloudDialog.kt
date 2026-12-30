package pl.norbert.sensormonitor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun CloudDialog(endpoint: String, status: String, close: () -> Unit,
                save: (String, String) -> Unit, retry: () -> Unit, disable: () -> Unit) {
    var url by remember { mutableStateOf(endpoint) }
    // Never persist the plaintext key in SavedState or prefill it from storage.
    var key by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = close, title = { Text("Azure") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(status)
            OutlinedTextField(url, { url = it }, label = { Text("Adres funkcji HTTPS") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(key, { key = it }, label = { Text("Klucz funkcji ingest") },
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Text("Włączenie synchronizacji obejmie również kompletną historię lokalną. " +
                "Usunięcie historii z telefonu nie usuwa kopii w Azure. Rozpoczęta wysyłka może się zakończyć.")
            TextButton(onClick = retry) { Text("Ponów synchronizację") }
            TextButton(onClick = disable) { Text("Wyłącz synchronizację") }
        }
    }, confirmButton = { TextButton(onClick = { save(url, key); key = "" }) { Text("Zapisz i włącz") } },
        dismissButton = { TextButton(onClick = close) { Text("Zamknij") } })
}
