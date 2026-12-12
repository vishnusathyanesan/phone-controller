package com.vishnu.phonecontroller

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/** "7:5" -> "07:05"; returns null if not a valid 24-hour time. */
fun normalizeTime(s: String): String? {
    val m = Regex("^\\s*(\\d{1,2})[:.](\\d{1,2})\\s*$").find(s) ?: return null
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].toInt()
    if (h > 23 || min > 59) return null
    return "%02d:%02d".format(h, min)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParentalScreen(api: Api, prefs: Prefs) {
    if (NotConfigured(prefs)) return
    var data by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        try {
            data = api.get("/api/parental")
        } catch (e: Exception) {
            error = e.message
        }
    }

    fun save(patch: JSONObject) {
        scope.launch {
            saving = true
            try {
                val r = api.put("/api/parental", patch)
                data = r
                error = null
                val reload = r.optJSONObject("apply")?.optJSONObject("reload")
                note = if (reload != null && reload.optInt("code") != 0) {
                    "Saved, but the DNS reload failed: ${reload.optString("output").take(200)}"
                } else null
            } catch (e: Exception) {
                error = e.message
            }
            saving = false
        }
    }

    ScreenColumn {
        ErrorBox(error)
        ErrorBox(note)
        val d = data ?: run {
            if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            return@ScreenColumn
        }
        val rules = d.getJSONObject("rules")
        val cats = d.getJSONArray("categories").objects()
        val catRules = rules.getJSONObject("categories")
        val active = d.optJSONObject("state")?.optJSONArray("active")?.strings().orEmpty()
        val enabled = rules.optBoolean("enabled", true)

        Section("Parental controls") {
            Text(
                "Blocks sites for every device that uses the server phone as its DNS. " +
                    "Make sure your router hands out 192.168.1.251 as DNS.",
                style = MaterialTheme.typography.bodySmall,
            )
            SwitchRow("Parental controls on", enabled) { save(JSONObject().put("enabled", it)) }
            Text(
                if (!enabled) "Off" else if (active.isEmpty()) "Nothing blocked right now"
                else "Blocking now: " + active.joinToString(", ") { id -> cats.firstOrNull { it.getString("id") == id }?.optString("label") ?: id },
                color = MaterialTheme.colorScheme.primary,
            )
            if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        Section("Block categories") {
            cats.forEachIndexed { i, c ->
                if (i > 0) HorizontalDivider()
                val id = c.getString("id")
                val cr = catRules.optJSONObject(id) ?: JSONObject()
                CategoryRow(
                    label = c.getString("label"),
                    count = c.optInt("domains"),
                    rule = cr,
                    onChange = { newRule -> save(JSONObject().put("categories", JSONObject().put(id, newRule))) },
                )
            }
            OutlinedButton(onClick = {
                scope.launch {
                    saving = true
                    try {
                        val r = api.post("/api/parental/update-lists", timeoutMs = 180000)
                        note = "Lists updated: " + r.getJSONObject("lists").let { l -> l.keys().asSequence().joinToString { "$it ${l.get(it)}" } }
                        data = api.get("/api/parental")
                    } catch (e: Exception) {
                        error = e.message
                    }
                    saving = false
                }
            }) { Text("Download latest block lists") }
        }

        Section("Safe browsing") {
            SwitchRow("Force SafeSearch (Google, Bing, DuckDuckGo)", rules.optBoolean("safesearch")) {
                save(JSONObject().put("safesearch", it))
            }
            SwitchRow("YouTube restricted mode", rules.optBoolean("youtube_restricted")) {
                save(JSONObject().put("youtube_restricted", it))
            }
        }

        val bt = rules.optJSONObject("bedtime") ?: JSONObject()
        Section("Bedtime") {
            Text("During these hours, the categories picked here are blocked too.", style = MaterialTheme.typography.bodySmall)
            SwitchRow("Bedtime on", bt.optBoolean("enabled")) { save(JSONObject().put("bedtime", JSONObject().put("enabled", it))) }
            WindowEditor(bt) { w -> save(JSONObject().put("bedtime", w)) }
            val extra = bt.optJSONArray("extra")?.strings().orEmpty().toSet()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                cats.forEach { c ->
                    val id = c.getString("id")
                    FilterChip(
                        selected = id in extra,
                        onClick = {
                            val next = if (id in extra) extra - id else extra + id
                            save(JSONObject().put("bedtime", JSONObject().put("extra", JSONArray(next.toList()))))
                        },
                        label = { Text(c.getString("label")) },
                    )
                }
            }
        }

        DomainList(
            title = "Always block these sites",
            hint = "e.g. instagram.com",
            items = rules.optJSONArray("custom_block")?.strings().orEmpty(),
        ) { save(JSONObject().put("custom_block", JSONArray(it))) }

        DomainList(
            title = "Never block these sites",
            hint = "e.g. khanacademy.org",
            items = rules.optJSONArray("allow")?.strings().orEmpty(),
        ) { save(JSONObject().put("allow", JSONArray(it))) }

        d.optJSONObject("state")?.let { st ->
            st.optStr("last_apply")?.let { Text("Last applied $it", style = MaterialTheme.typography.bodySmall) }
            st.optStr("last_error")?.let { ErrorBox("Last error: $it") }
        }
    }
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun CategoryRow(label: String, count: Int, rule: JSONObject, onChange: (JSONObject) -> Unit) {
    val on = rule.optBoolean("enabled")
    val sched = rule.optJSONObject("schedule")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label)
                Text(
                    (if (count > 0) "$count sites" else "list not downloaded yet") +
                        if (on) (if (sched == null) " · always" else " · ${sched.optString("start")}–${sched.optString("end")}") else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = on, onCheckedChange = { onChange(JSONObject().put("enabled", it).put("schedule", sched ?: JSONObject.NULL)) })
        }
        if (on) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = sched == null, onClick = {
                    onChange(JSONObject().put("enabled", true).put("schedule", JSONObject.NULL))
                }, label = { Text("Always") })
                FilterChip(selected = sched != null, onClick = {
                    if (sched == null) onChange(
                        JSONObject().put("enabled", true).put(
                            "schedule",
                            JSONObject().put("start", "09:00").put("end", "17:00").put("days", JSONArray((0..6).toList())),
                        )
                    )
                }, label = { Text("Only at set times") })
            }
            if (sched != null) WindowEditor(sched) { w ->
                val merged = JSONObject(sched.toString())
                w.keys().forEach { k -> merged.put(k, w.get(k)) }
                onChange(JSONObject().put("enabled", true).put("schedule", merged))
            }
        }
    }
}

/** Edits {start, end, days}; calls onChange with only the changed keys. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WindowEditor(window: JSONObject, onChange: (JSONObject) -> Unit) {
    var start by remember(window.optString("start")) { mutableStateOf(window.optString("start", "22:00")) }
    var end by remember(window.optString("end")) { mutableStateOf(window.optString("end", "06:00")) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(start, { start = it }, Modifier.width(100.dp), label = { Text("From") }, singleLine = true,
            isError = normalizeTime(start) == null)
        OutlinedTextField(end, { end = it }, Modifier.width(100.dp), label = { Text("To") }, singleLine = true,
            isError = normalizeTime(end) == null)
        val s = normalizeTime(start)
        val e = normalizeTime(end)
        Button(
            enabled = s != null && e != null && (s != window.optString("start") || e != window.optString("end")),
            onClick = { onChange(JSONObject().put("start", s).put("end", e)) },
        ) { Text("Set") }
    }
    val days = window.optJSONArray("days")?.let { a -> (0 until a.length()).map { a.getInt(it) } }?.toSet() ?: (0..6).toSet()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        DAY_NAMES.forEachIndexed { i, n ->
            FilterChip(selected = i in days, onClick = {
                val next = if (i in days) days - i else days + i
                onChange(JSONObject().put("days", JSONArray(next.sorted())))
            }, label = { Text(n) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DomainList(title: String, hint: String, items: List<String>, onChange: (List<String>) -> Unit) {
    var input by remember { mutableStateOf("") }
    Section(title) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text(hint) }, singleLine = true)
            Button(enabled = input.isNotBlank(), onClick = {
                onChange(items + input.split(',', ' ', '\n').filter { it.isNotBlank() })
                input = ""
            }) { Text("Add") }
        }
        if (items.isEmpty()) Text("None", color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items.forEach { d ->
                InputChip(selected = false, onClick = { onChange(items - d) }, label = { Text("$d  ✕") })
            }
        }
    }
}
