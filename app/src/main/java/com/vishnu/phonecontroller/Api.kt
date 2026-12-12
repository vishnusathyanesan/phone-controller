package com.vishnu.phonecontroller

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class ApiException(message: String) : Exception(message)

/** Saved connection to the phonectl agent on the server phone. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("phonectl", Context.MODE_PRIVATE)
    var host: String
        get() = sp.getString("host", "192.168.1.251") ?: "192.168.1.251"
        set(v) = sp.edit().putString("host", v.trim()).apply()
    var port: Int
        get() = sp.getInt("port", 8091)
        set(v) = sp.edit().putInt("port", v).apply()
    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit().putString("token", v.trim()).apply()
    val configured get() = token.isNotBlank() && host.isNotBlank()
}

class Api(private val prefs: Prefs) {
    private val base get() = "http://${prefs.host}:${prefs.port}"

    suspend fun get(path: String, timeoutMs: Int = 15000): JSONObject = request("GET", path, null, timeoutMs)
    suspend fun post(path: String, body: JSONObject = JSONObject(), timeoutMs: Int = 30000): JSONObject =
        request("POST", path, body, timeoutMs)
    suspend fun put(path: String, body: JSONObject, timeoutMs: Int = 60000): JSONObject =
        request("PUT", path, body, timeoutMs)

    suspend fun bytes(path: String, timeoutMs: Int = 45000): ByteArray = withContext(Dispatchers.IO) {
        val c = open("GET", path, timeoutMs)
        try {
            if (c.responseCode != 200) throw ApiException(errorText(c))
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun open(method: String, path: String, timeoutMs: Int): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 5000
        c.readTimeout = timeoutMs
        c.setRequestProperty("Authorization", "Bearer ${prefs.token}")
        return c
    }

    private fun errorText(c: HttpURLConnection): String {
        val raw = runCatching { c.errorStream?.bufferedReader()?.readText() }.getOrNull()
        val msg = runCatching { JSONObject(raw ?: "").optString("error") }.getOrNull()
        return when (c.responseCode) {
            401 -> "Wrong access token. Check Settings."
            else -> msg?.takeIf { it.isNotBlank() } ?: "Server error ${c.responseCode}"
        }
    }

    private suspend fun request(method: String, path: String, body: JSONObject?, timeoutMs: Int): JSONObject =
        withContext(Dispatchers.IO) {
            val c = try {
                open(method, path, timeoutMs).also { conn ->
                    if (body != null) {
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.outputStream.use { it.write(body.toString().toByteArray()) }
                    }
                }
            } catch (e: Exception) {
                throw ApiException("Can't reach ${prefs.host}:${prefs.port}. Are you on home Wi-Fi?")
            }
            try {
                val code = try {
                    c.responseCode
                } catch (e: Exception) {
                    throw ApiException("Can't reach ${prefs.host}:${prefs.port}. Are you on home Wi-Fi?")
                }
                if (code !in 200..299) throw ApiException(errorText(c))
                JSONObject(c.inputStream.bufferedReader().readText())
            } finally {
                c.disconnect()
            }
        }
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
fun JSONObject.optStr(key: String): String? = if (isNull(key) || !has(key)) null else optString(key)
