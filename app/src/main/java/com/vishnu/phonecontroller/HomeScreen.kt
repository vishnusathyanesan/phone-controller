package com.vishnu.phonecontroller

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun HomeScreen(api: Api, prefs: Prefs) {
    if (NotConfigured(prefs)) return
    var status by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        try {
            status = api.get("/api/status")
            error = null
        } catch (e: Exception) {
            error = e.message
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            refresh()
            delay(10_000)
        }
    }

    fun serviceOp(id: String, op: String) {
        scope.launch {
            busy = id
            try {
                val r = api.post("/api/services/$id/$op")
                if (r.optInt("code") != 0) error = r.optString("output").ifBlank { "$op failed" }
                refresh()
            } catch (e: Exception) {
                error = e.message
            }
            busy = null
        }
    }

    ScreenColumn {
        ErrorBox(error)
        val s = status
        if (s == null) {
            if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            return@ScreenColumn
        }
        val b = s.getJSONObject("battery")
        Section("Battery") {
            val level = b.optStr("level")?.toDoubleOrNull()?.toInt()
            Text(
                if (level != null) "$level%" else "Unknown",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
            )
            if (level != null) LinearProgressIndicator(progress = { level / 100f }, modifier = Modifier.fillMaxWidth())
            InfoRow("State", b.optStr("status") ?: "Unknown")
            b.optStr("temp_c")?.toDoubleOrNull()?.let { InfoRow("Temperature", "%.1f °C".format(it)) }
            b.optStr("current_ma")?.toDoubleOrNull()?.let { InfoRow("Current", "%.0f mA".format(it)) }
            InfoRow(
                "Charging allowed",
                when (b.optStr("charging_enabled")) { "1" -> "Yes"; "0" -> "No (charge limit)"; else -> "Unknown" },
            )
        }
        Section("System") {
            InfoRow("Address", s.optStr("ip") ?: "?")
            InfoRow("Up for", formatUptime(s.optLong("uptime_s")))
            s.optJSONArray("load")?.let { InfoRow("Load", it.strings().joinToString("  ")) }
            s.optJSONObject("mem_mb")?.let { InfoRow("Memory free", "${it.optInt("available")} of ${it.optInt("total")} MB") }
            s.optJSONObject("storage_gb")?.let { InfoRow("Storage free", "${it.optDouble("free")} of ${it.optDouble("total")} GB") }
            val active = s.optJSONArray("parental_active")?.strings().orEmpty()
            InfoRow("Parental blocks now", if (active.isEmpty()) "None" else active.joinToString(", "))
            InfoRow("Agent", "phonectl ${s.optString("version")}")
        }
        Section("Services") {
            val services = s.optJSONArray("services")?.objects().orEmpty()
            if (services.isEmpty()) Text("No services configured on the phone.")
            services.forEach { sv ->
                val id = sv.getString("id")
                val running = sv.optBoolean("running")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("●  ", color = if (running) Color(0xFF2E9D5B) else Color(0xFFC62828))
                    Text(sv.optString("label"), Modifier.weight(1f))
                    if (busy == id) {
                        Text("…")
                    } else if (running) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedButton(onClick = { serviceOp(id, "restart") }) { Text("Restart") }
                            if (!sv.optBoolean("protected")) {
                                OutlinedButton(onClick = { confirm = id to sv.optString("label") }) { Text("Stop") }
                            }
                        }
                    } else {
                        Button(onClick = { serviceOp(id, "start") }) { Text("Start") }
                    }
                }
            }
        }
    }

    confirm?.let { (id, label) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Stop $label?") },
            text = { Text("It stays off until you start it again or the phone restarts.") },
            confirmButton = { TextButton(onClick = { confirm = null; serviceOp(id, "stop") }) { Text("Stop") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

fun formatUptime(seconds: Long): String {
    if (seconds <= 0) return "?"
    val d = seconds / 86400
    val h = (seconds % 86400) / 3600
    val m = (seconds % 3600) / 60
    return buildString {
        if (d > 0) append("${d}d ")
        if (d > 0 || h > 0) append("${h}h ")
        append("${m}m")
    }
}
