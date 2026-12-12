package com.vishnu.phonecontroller

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun ControlsScreen(api: Api, prefs: Prefs) {
    if (NotConfigured(prefs)) return
    var meta by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val params = remember { mutableStateMapOf<String, String>() }
    var photo by remember { mutableStateOf<ImageBitmap?>(null) }
    var devices by remember { mutableStateOf<List<JSONObject>?>(null) }
    var cmd by remember { mutableStateOf("") }
    var asRoot by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        try {
            meta = api.get("/api/actions")
        } catch (e: Exception) {
            error = e.message
        }
    }

    fun go(block: suspend () -> Unit) {
        scope.launch {
            busy = true
            error = null
            try {
                block()
            } catch (e: Exception) {
                error = e.message
            }
            busy = false
        }
    }

    ScreenColumn {
        ErrorBox(error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        result?.let { r ->
            Section("Result") {
                SelectionContainer { Text(r, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            }
        }
        val m = meta ?: return@ScreenColumn

        val actions = m.getJSONArray("actions").objects()
        actions.groupBy { it.optString("group", "Other") }.forEach { (group, list) ->
            Section(group) {
                list.forEach { a ->
                    val id = a.getString("id")
                    val names = a.optJSONArray("params")?.strings().orEmpty()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        names.forEach { p ->
                            OutlinedTextField(
                                params["$id.$p"] ?: "", { params["$id.$p"] = it },
                                Modifier.fillMaxWidth(), label = { Text(p) }, singleLine = p != "text",
                            )
                        }
                        Button(enabled = !busy, onClick = {
                            go {
                                val body = JSONObject()
                                names.forEach { p -> body.put(p, params["$id.$p"] ?: "") }
                                val r = api.post("/api/actions/$id", body, timeoutMs = 60000)
                                result = "${a.optString("label")}: " +
                                    (if (r.optInt("code") == 0) "done" else "failed (${r.optInt("code")})") +
                                    r.optString("output").trim().let { if (it.isBlank()) "" else "\n$it" }
                            }
                        }) { Text(a.optString("label")) }
                    }
                }
            }
        }

        val cams = m.optJSONArray("camera")?.strings().orEmpty()
        if (cams.isNotEmpty()) Section("Camera") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                cams.forEach { c ->
                    OutlinedButton(enabled = !busy, onClick = {
                        go {
                            val bytes = api.bytes("/api/camera?cam=$c")
                            photo = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                ?: throw ApiException("Couldn't read the photo")
                        }
                    }) { Text("Take ${c} photo") }
                }
            }
            photo?.let { Image(it, contentDescription = "Camera photo", modifier = Modifier.fillMaxWidth()) }
        }

        Section("Devices on Wi-Fi") {
            OutlinedButton(enabled = !busy, onClick = { go { devices = api.get("/api/devices").getJSONArray("devices").objects() } }) {
                Text(if (devices == null) "Show devices" else "Refresh")
            }
            devices?.let { list ->
                if (list.isEmpty()) Text("No devices seen yet.")
                list.forEach { dv ->
                    Column {
                        Text(dv.optStr("name") ?: dv.getString("ip"))
                        Text(
                            "${dv.getString("ip")} · ${dv.getString("mac")}" + (dv.optStr("state")?.let { " · ${it.lowercase()}" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (m.optBoolean("shell")) Section("Terminal") {
            OutlinedTextField(cmd, { cmd = it }, Modifier.fillMaxWidth(), label = { Text("Command") },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(asRoot, { asRoot = it })
                Text("Run as root", Modifier.weight(1f))
                Button(enabled = !busy && cmd.isNotBlank(), onClick = {
                    go {
                        val r = api.post("/api/shell", JSONObject().put("cmd", cmd).put("root", asRoot).put("timeout", 60), timeoutMs = 70000)
                        result = "$ $cmd\n" + r.optString("output") + "\n[exit ${r.optInt("code")}]"
                    }
                }) { Text("Run") }
            }
            Text(
                "Careful: don't reboot the phone from here. It powers fully off and needs the charger replugged.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
