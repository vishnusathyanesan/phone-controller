package com.vishnu.phonecontroller

import android.content.Context
import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Router address and the names you give devices (MAC -> name), kept on this phone. */
class RouterPrefs(context: Context) {
    private val sp = context.getSharedPreferences("router", Context.MODE_PRIVATE)
    var address: String
        get() = sp.getString("address", "192.168.1.1") ?: "192.168.1.1"
        set(v) = sp.edit().putString("address", v.trim().removeSuffix("/")).apply()

    fun names(): Map<String, String> {
        val o = JSONObject(sp.getString("names", "{}") ?: "{}")
        return o.keys().asSequence().associateWith { o.getString(it) }
    }

    fun setName(mac: String, name: String) {
        val o = JSONObject(sp.getString("names", "{}") ?: "{}")
        if (name.isBlank()) o.remove(mac) else o.put(mac, name.trim())
        sp.edit().putString("names", o.toString()).apply()
    }

    val base get() = address.let { if (it.startsWith("http")) it else "http://$it" }
}

private data class DeviceRow(
    val mac: String,
    val name: String?,
    val detail: String,
    val online: Boolean,
    val blocked: Boolean,
)

@Composable
fun RouterScreen(api: Api, prefs: Prefs) {
    val context = LocalContext.current
    val rp = remember { RouterPrefs(context) }
    val router = remember { RouterWeb(context) { rp.base } }
    val mutex = remember { Mutex() }
    var state by remember { mutableStateOf<RouterState?>(null) }
    var clients by remember { mutableStateOf<List<WifiClient>>(emptyList()) }
    val agentDevices = remember { mutableStateMapOf<String, JSONObject>() }
    var names by remember { mutableStateOf(rp.names()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var signingIn by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var confirmAllowAll by remember { mutableStateOf(false) }
    var editAddress by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) { onDispose { router.blank() } }

    suspend fun refresh(showBusy: Boolean = true) {
        mutex.withLock {
            if (showBusy) busy = "refresh"
            try {
                val st = router.state()
                state = st
                if (!st.loginNeeded) {
                    clients = router.wifiClients() ?: clients
                    if (prefs.configured) runCatching {
                        api.get("/api/devices").getJSONArray("devices").objects().forEach { d ->
                            normalizeMac(d.optString("mac"))?.let { agentDevices[it] = d }
                        }
                    }
                }
                error = null
            } catch (e: Exception) {
                error = e.message
            }
            if (showBusy) busy = null
        }
    }

    fun change(mac: String?, op: suspend () -> RouterState) {
        scope.launch {
            mutex.withLock {
                busy = mac ?: "all"
                try {
                    state = op()
                    error = null
                } catch (e: Exception) {
                    error = e.message
                }
                busy = null
            }
        }
    }

    // keep the router login alive while this tab is open (it signs out after ~5 idle minutes)
    LaunchedEffect(signingIn) {
        if (signingIn) return@LaunchedEffect
        refresh()
        while (true) {
            delay(120_000)
            if (state?.loginNeeded == false) refresh(showBusy = false)
        }
    }

    if (signingIn) {
        LoginView(rp.base + "/admin/login.asp") { signingIn = false }
        return
    }

    ScreenColumn {
        ErrorBox(error)
        if (busy == "refresh") LinearProgressIndicator(Modifier.fillMaxWidth())
        val st = state

        Section("Router") {
            Text(
                "Block a device here and the router cuts its internet within seconds, like the Jio app. " +
                    "Works while this phone is on home Wi-Fi.",
                style = MaterialTheme.typography.bodySmall,
            )
            InfoRow("Router", rp.address)
            InfoRow(
                "Status",
                when {
                    st == null -> "Checking…"
                    st.loginNeeded -> "Sign-in needed"
                    else -> "Signed in"
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (st?.loginNeeded != false) Button(onClick = { signingIn = true }) { Text("Sign in to router") }
                OutlinedButton(enabled = busy == null, onClick = { scope.launch { refresh() } }) { Text("Refresh") }
                TextButton(onClick = { editAddress = true }) { Text("Change address") }
            }
        }

        if (st != null && !st.loginNeeded) {
            val blocked = if (st.enabled) st.rules.map { it.mac }.toSet() else emptySet()
            val online = clients.associateBy { it.mac }
            val macs = (st.rules.map { it.mac } + clients.map { it.mac } + names.keys).distinct()
            val rows = macs.map { mac ->
                val c = online[mac]
                val a = agentDevices[mac]
                val detail = listOfNotNull(
                    a?.optStr("ip"),
                    c?.let { "Wi-Fi ${it.band}" + if (it.signal.isNotBlank()) " · ${it.signal}" else "" },
                    if (c == null && mac !in blocked) "not connected now" else null,
                    mac,
                ).joinToString(" · ")
                DeviceRow(mac, names[mac] ?: a?.optStr("name"), detail, c != null, mac in blocked)
            }.sortedWith(compareByDescending<DeviceRow> { it.blocked }.thenByDescending { it.name != null }.thenByDescending { it.online })

            Section("Devices") {
                if (!st.blacklist) ErrorBox("The router's MAC filter is set to whitelist mode. Blocking from here only works in blacklist mode.")
                Text(
                    "${blocked.size} blocked (router limit 16). Tap a name to rename it.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (rows.isEmpty()) Text("No devices seen yet.")
                rows.forEachIndexed { i, d ->
                    if (i > 0) HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            TextButton(onClick = { renaming = d.mac }, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                                Text(
                                    d.name ?: "Unnamed device",
                                    fontWeight = FontWeight.Medium,
                                    color = if (d.blocked) Color(0xFFC62828) else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Text(d.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (d.blocked) Text("Blocked", style = MaterialTheme.typography.labelMedium, color = Color(0xFFC62828))
                        }
                        if (busy == d.mac) {
                            Text("…")
                        } else {
                            Switch(
                                checked = !d.blocked,
                                enabled = busy == null && st.blacklist,
                                onCheckedChange = { allowed ->
                                    change(d.mac) { if (allowed) router.allow(d.mac) else router.block(d.mac) }
                                },
                            )
                        }
                    }
                }
                if (blocked.isNotEmpty()) {
                    OutlinedButton(enabled = busy == null, onClick = { confirmAllowAll = true }) { Text("Unblock everyone") }
                }
                Text("Switch on = internet allowed. Switch off = blocked.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    renaming?.let { mac ->
        var text by remember(mac) { mutableStateOf(names[mac] ?: "") }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Name this device") },
            text = {
                Column {
                    Text(mac, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("e.g. Living room TV") })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    rp.setName(mac, text)
                    names = rp.names()
                    renaming = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    if (confirmAllowAll) {
        AlertDialog(
            onDismissRequest = { confirmAllowAll = false },
            title = { Text("Unblock everyone?") },
            text = { Text("Every blocked device gets its internet back.") },
            confirmButton = {
                TextButton(onClick = { confirmAllowAll = false; change(null) { router.allowAll() } }) { Text("Unblock") }
            },
            dismissButton = { TextButton(onClick = { confirmAllowAll = false }) { Text("Cancel") } },
        )
    }

    if (editAddress) {
        var text by remember { mutableStateOf(rp.address) }
        AlertDialog(
            onDismissRequest = { editAddress = false },
            title = { Text("Router address") },
            text = { OutlinedTextField(text, { text = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    rp.address = text
                    editAddress = false
                    scope.launch { refresh() }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editAddress = false }) { Text("Cancel") } },
        )
    }
}

/** The router's own login page. You type the password and the code shown on the page yourself. */
@Composable
private fun LoginView(url: String, onDone: () -> Unit) {
    var web by remember { mutableStateOf<WebView?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            // router pages sign out after 5 idle minutes by script, so never leave one loaded
            web?.loadUrl("about:blank")
            web?.destroy()
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Sign in with the router's password and the code shown on its page, then tap Done.",
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = onDone) { Text("Done") }
        }
        AndroidView(
            factory = { ctx ->
                WebView(ctx).also {
                    RouterWeb.configure(it)
                    it.loadUrl(url)
                    web = it
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}
