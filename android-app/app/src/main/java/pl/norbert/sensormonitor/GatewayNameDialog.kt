package pl.norbert.sensormonitor

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier

@Composable
fun GatewayNameDialog(name: String, close: () -> Unit, save: (String) -> Unit) {
    var value by rememberSaveable { mutableStateOf(name) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = close, title = { Text("Nazwa bramki") }, text = {
        OutlinedTextField(value, { value = it; error = null },
            label = { Text("Nazwa") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            isError = error != null, supportingText = { error?.let { Text(it) } })
    }, confirmButton = {
        TextButton(onClick = {
            val normalized = try { GatewayName.normalize(value) }
                catch (e: IllegalArgumentException) { error = e.message; return@TextButton }
            save(normalized)
        }) { Text("Zapisz") }
    }, dismissButton = { TextButton(onClick = close) { Text("Anuluj") } })
}
