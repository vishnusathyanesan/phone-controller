package com.vishnu.phonecontroller

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(api: Api, prefs: Prefs) {
    val context = LocalContext.current
    var host by remember { mutableStateOf(prefs.host) }
    var port by remember { mutableStateOf(prefs.port.toString()) }
    var token by remember { mutableStateOf(prefs.token) }
    var msg by remember { mutableStateOf<String?>(null) }
    var updateMsg by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    ScreenColumn {
        Section("Server phone") {
            OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true)
            OutlinedTextField(
                port, { port = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Port") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            OutlinedTextField(
                token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Access token") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
            )
            Button(onClick = {
                prefs.host = host
                prefs.port = port.toIntOrNull() ?: 8091
                prefs.token = token
                scope.launch {
                    msg = try {
                        val s = api.get("/api/status")
                        "Connected to phonectl ${s.optString("version")} · battery ${s.getJSONObject("battery").optStr("level") ?: "?"}%"
                    } catch (e: Exception) {
                        e.message
                    }
                }
            }) { Text("Save and test") }
            msg?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        }

        Section("Updates") {
            Text("App build ${BuildConfig.VERSION_CODE}. The app checks for new builds every 6 hours and installs them by itself. " +
                "Android may ask you to confirm the very first update.", style = MaterialTheme.typography.bodySmall)
            Text("The agent on the server phone also updates itself from GitHub every 6 hours.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    scope.launch { updateMsg = runCatching { Updater.checkAndInstall(context) }.getOrElse { it.message } }
                }) { Text("Update app now") }
                OutlinedButton(enabled = prefs.configured, onClick = {
                    scope.launch {
                        updateMsg = runCatching {
                            api.post("/api/agent/update")
                            "Server phone is checking for an agent update"
                        }.getOrElse { it.message }
                    }
                }) { Text("Update server agent") }
            }
            updateMsg?.let { Text(it) }
        }
    }
}
