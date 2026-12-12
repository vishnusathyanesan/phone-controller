package com.vishnu.phonecontroller

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

data class RouterRule(val mac: String, val devname: String)
data class RouterState(val loginNeeded: Boolean, val enabled: Boolean, val blacklist: Boolean, val rules: List<RouterRule>)
data class WifiClient(val mac: String, val band: String, val signal: String)

/** "AA-bb-CC-dd-ee-FF" -> "aa:bb:cc:dd:ee:ff", or null. */
fun normalizeMac(s: String): String? {
    val m = s.trim().lowercase().replace('-', ':')
    return if (Regex("^([0-9a-f]{2}:){5}[0-9a-f]{2}$").matches(m)) m else null
}

/**
 * Drives the router's own admin pages in a hidden WebView, so its page scripts build the exact
 * requests (csrf tokens, encodings). The router remembers the signed-in phone by IP address.
 * After each job the WebView goes back to about:blank, because router pages log out after
 * 5 idle minutes by script.
 */
@SuppressLint("SetJavaScriptEnabled")
class RouterWeb(context: Context, private val base: () -> String) {
    private var pending: CompletableDeferred<String>? = null
    var lastAlert: String? = null
        private set

    val web: WebView = WebView(context).apply { configure(this) }

    companion object {
        const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

        fun configure(w: WebView, onFinished: ((String) -> Unit)? = null, onAlert: ((String) -> Unit)? = null) {
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.userAgentString = DESKTOP_UA
            w.settings.useWideViewPort = true
            w.settings.loadWithOverviewMode = true
            w.settings.builtInZoomControls = true
            w.settings.displayZoomControls = false
            w.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    onFinished?.invoke(url)
                }
            }
            w.webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                    onAlert?.invoke(message)
                    result.confirm()
                    return true
                }

                override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                    result.confirm()
                    return true
                }
            }
        }
    }

    init {
        configure(web, onFinished = { url -> pending?.let { pending = null; it.complete(url) } }, onAlert = { lastAlert = it })
    }

    private suspend fun load(path: String): String? {
        val d = CompletableDeferred<String>()
        pending = d
        web.loadUrl(base() + path)
        val url = withTimeoutOrNull(15000) { d.await() } ?: throw ApiException("Router didn't answer at ${base()}")
        delay(400)
        return url
    }

    private suspend fun js(code: String): String = suspendCancellableCoroutine { c ->
        web.evaluateJavascript(code) { raw ->
            val v = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
            c.resume(v as? String ?: raw ?: "")
        }
    }

    /** Runs [action] and waits for the page it triggers to load; null if nothing loaded. */
    private suspend fun navigation(timeoutMs: Long, action: suspend () -> String): Pair<String, String?> {
        val d = CompletableDeferred<String>()
        pending = d
        val r = action()
        val url = withTimeoutOrNull(timeoutMs) { d.await() }
        if (url == null) pending = null else delay(400)
        return r to url
    }

    fun blank() {
        pending = null
        web.loadUrl("about:blank")
    }

    private val stateJs = """
        (function(){try{
          if (document.querySelector('input[name=psd1]') || typeof rules === 'undefined') return JSON.stringify({login:true});
          var r=[]; for (var i=0;i<rules.length;i++){ r.push({mac:String(rules[i].mac||''), devname:String(rules[i].devname||'')}); }
          var on = document.querySelector('input[name=macFilterEnble][value=on]');
          var wl = document.querySelector('input[name=macFilterMode][value=on]');
          var enabled = (typeof cgi!=='undefined' && typeof cgi.macFilterEnble!=='undefined') ? !!cgi.macFilterEnble : !!(on&&on.checked);
          return JSON.stringify({login:false, enabled:enabled, blacklist:!(wl&&wl.checked), rules:r});
        }catch(e){return JSON.stringify({error:String(e)});}})()
    """.trimIndent()

    private fun parseState(s: String): RouterState {
        val o = JSONObject(s)
        if (o.has("error")) throw ApiException("Router page changed: ${o.getString("error")}")
        if (o.optBoolean("login")) return RouterState(true, false, true, emptyList())
        val rules = o.getJSONArray("rules").objects().mapNotNull { r ->
            normalizeMac(r.optString("mac"))?.let { RouterRule(it, r.optString("devname")) }
        }
        return RouterState(false, o.optBoolean("enabled"), o.optBoolean("blacklist", true), rules)
    }

    private suspend fun readState(): RouterState {
        load("/secu_macfilter_src.asp")
        return parseState(js(stateJs))
    }

    suspend fun state(): RouterState = try { readState() } finally { blank() }

    suspend fun wifiClients(): List<WifiClient>? = try {
        load("/status_wlan_info_11n.asp")
        val s = js(
            """
            (function(){ if (document.querySelector('input[name=psd1]')) return JSON.stringify({login:true});
              var out=[]; var rows=document.querySelectorAll('tr');
              for (var i=0;i<rows.length;i++){ var td=rows[i].querySelectorAll('td'); if (td.length<2) continue;
                var m=(td[0].innerText||'').trim();
                if (/^([0-9a-f]{2}[:-]){5}[0-9a-f]{2}$/i.test(m)) out.push({mac:m, band:(td[1].innerText||'').trim(), signal: td.length>5 ? (td[5].innerText||'').trim() : ''}); }
              return JSON.stringify({login:false, clients:out}); })()
            """.trimIndent()
        )
        val o = JSONObject(s)
        if (o.optBoolean("login")) null
        else o.getJSONArray("clients").objects().mapNotNull { c ->
            normalizeMac(c.optString("mac"))?.let { WifiClient(it, c.optString("band"), c.optString("signal")) }
        }
    } finally {
        blank()
    }

    /** Turns the MAC filter on or off (whole feature). */
    private suspend fun setEnabled(on: Boolean) {
        val value = if (on) "on" else "off"
        val (r, url) = navigation(5000) {
            js(
                """
                (function(){ var r=document.querySelector('input[name=macFilterEnble][value=$value]');
                  if(!r) return 'noradio'; if(r.checked) return 'same'; r.click(); return 'clicked'; })()
                """.trimIndent()
            )
        }
        if (r == "noradio") throw ApiException("Couldn't find the MAC filter switch on the router page")
        if (r == "clicked" && url == null) {
            // the radio didn't submit by itself: submit like the page does
            navigation(8000) {
                js(
                    """
                    (function(){ var f=document.forms['form']||document.forms[0];
                      var a=f.querySelector('input[name=action]'); if(a) a.value='sw'; f.submit(); return 'ok'; })()
                    """.trimIndent()
                )
            }
        }
    }

    suspend fun block(mac: String): RouterState = try {
        lastAlert = null
        var st = readState()
        if (st.loginNeeded) throw ApiException("Sign in to the router first")
        if (!st.blacklist) throw ApiException("The router's MAC filter is in whitelist mode. Switch it to blacklist on the router page first.")
        if (st.rules.none { it.mac == mac }) {
            if (st.rules.size >= 16) throw ApiException("The router can block at most 16 devices")
            load("/secu_macfilter_src_add.asp")
            val (r, _) = navigation(8000) {
                js(
                    """
                    (function(){ var i=document.querySelector('input[name=mac]'); if(!i) return 'nofield';
                      var f=i.form; i.value='$mac';
                      var a=f.querySelector('input[name=action]'); if(a) a.value='ad';
                      var bs=f.querySelectorAll('input[type=submit],input[type=button],button');
                      for (var k=0;k<bs.length;k++){ var t=(bs[k].value||bs[k].innerText||''); if(/apply|add|save|ok|submit/i.test(t)){ bs[k].click(); return 'clicked'; } }
                      f.submit(); return 'submitted'; })()
                    """.trimIndent()
                )
            }
            if (r == "nofield") throw ApiException("Router page changed: no MAC field")
            st = readState()
            if (st.rules.none { it.mac == mac }) {
                throw ApiException("Router didn't add the device" + (lastAlert?.let { ": $it" } ?: ""))
            }
        }
        if (!st.enabled) {
            setEnabled(true)
            st = readState()
        }
        st
    } finally {
        blank()
    }

    suspend fun allow(mac: String): RouterState = try {
        lastAlert = null
        var st = readState()
        if (st.loginNeeded) throw ApiException("Sign in to the router first")
        if (st.rules.any { it.mac == mac }) {
            val (r, _) = navigation(8000) {
                js(
                    """
                    (function(){ var mac='$mac'; var hit=false; var cbs=document.querySelectorAll('input[type=checkbox]');
                      for (var k=0;k<cbs.length;k++){ var tr=cbs[k].closest('tr'); if(!tr) continue;
                        var t=(tr.innerText||'').toLowerCase().replace(/-/g,':');
                        if (t.indexOf(mac)>=0){ cbs[k].checked=false; cbs[k].click(); hit=true; } }
                      if(!hit){ for (var j=0;j<rules.length;j++){ if(String(rules[j].mac).toLowerCase().replace(/-/g,':')==mac){ rules[j].select=true; hit=true; } } }
                      if(!hit) return 'notfound';
                      var bs=document.querySelectorAll('input[type=submit],input[type=button],button');
                      for (var b=0;b<bs.length;b++){ var t2=(bs[b].value||bs[b].innerText||''); if(/delete|remove/i.test(t2) && !/all/i.test(t2)){ bs[b].click(); return 'clicked'; } }
                      return 'nobutton'; })()
                    """.trimIndent()
                )
            }
            if (r == "nobutton") throw ApiException("Router page changed: no Delete button")
            st = readState()
            if (st.rules.any { it.mac == mac }) {
                throw ApiException("Router didn't remove the device" + (lastAlert?.let { ": $it" } ?: ""))
            }
        }
        if (st.rules.isEmpty() && st.enabled) {
            setEnabled(false)
            st = readState()
        }
        st
    } finally {
        blank()
    }

    /** Unblocks every device, one by one, then turns the filter off. */
    suspend fun allowAll(): RouterState {
        var st = state()
        if (st.loginNeeded) throw ApiException("Sign in to the router first")
        for (r in st.rules) st = allow(r.mac)
        if (st.enabled) st = try { setEnabledAndRead(false) } finally { blank() }
        return st
    }

    private suspend fun setEnabledAndRead(on: Boolean): RouterState {
        readState()
        setEnabled(on)
        return readState()
    }
}
