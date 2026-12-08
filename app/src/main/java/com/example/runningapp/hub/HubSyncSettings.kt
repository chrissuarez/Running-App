package com.example.runningapp.hub

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > Home hub (#564): the backup line ("All backed up ✓" / "N Runs waiting" / what stops it),
 * the hub address, the token's Client ID and Client secret (own boxes, value only, secret hidden until "Show"), and "Send everything again".
 */
@Composable
fun HubSyncSettings(sync: HubSync, store: CredentialStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val finished by sync.runs.collectAsState()
    var status by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var address by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var clientSecret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmAgain by remember { mutableStateOf(false) }

    LaunchedEffect(finished, refresh) {
        val saved = withContext(Dispatchers.IO) { store.load() }
        if (address.isEmpty() && saved != null) address = saved.hubAddress
        status = syncStatusText(withContext(Dispatchers.IO) { sync.status() })
    }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(status ?: "…", style = MaterialTheme.typography.bodyLarge)
        OutlinedTextField(
            value = address, onValueChange = { address = it },
            label = { Text("Hub address") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = clientId, onValueChange = { clientId = it },
            label = { Text("Client ID") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = clientSecret, onValueChange = { clientSecret = it },
            label = { Text("Client secret") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = { TextButton(onClick = { showSecret = !showSecret }) { Text(if (showSecret) "Hide" else "Show") } },
            modifier = Modifier.fillMaxWidth(),
        )
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                when (val read = credentialsInput(address, clientId, clientSecret)) {
                    is CredentialsInput.Invalid -> message = read.message
                    is CredentialsInput.Ok -> scope.launch {
                        withContext(Dispatchers.IO) { store.save(read.credentials) }
                        address = read.credentials.hubAddress
                        clientId = ""
                        clientSecret = ""
                        showSecret = false
                        message = "Saved. Sending your Runs…"
                        HubSyncSchedule.now(context)
                        refresh++
                    }
                }
            }) { Text("Save") }
            OutlinedButton(onClick = { confirmAgain = true }) { Text("Send everything again") }
        }
    }

    if (confirmAgain) {
        AlertDialog(
            onDismissRequest = { confirmAgain = false },
            title = { Text("Send everything again?") },
            text = { Text("Every Run goes to the hub once more. Nothing on the phone changes, and the hub keeps the newest copy of each Run.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmAgain = false
                    scope.launch {
                        if (sync.sendEverythingAgain()) {
                            HubSyncSchedule.now(context)
                            message = "Sending every Run again…"
                        } else {
                            message = "Add the hub first."
                        }
                        refresh++
                    }
                }) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { confirmAgain = false }) { Text("Cancel") } },
        )
    }
}
