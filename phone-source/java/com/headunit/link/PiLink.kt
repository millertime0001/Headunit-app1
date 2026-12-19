package com.headunit.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Keeps a connection to the head unit. Tries the USB tunnel first (127.0.0.1, set up by the Pi),
 * then the Pi's own Wi-Fi (10.42.0.1). Sockets for the Pi's Wi-Fi are bound to that network on
 * purpose: it has no internet, so Android would otherwise send them over mobile data.
 * The network is also requested (held), so Android doesn't drop it for having no internet.
 */
class PiLink(private val context: Context, private val scope: CoroutineScope) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val base = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .pingInterval(5, TimeUnit.SECONDS)   // notice a dead link in ~10 s instead of ~30
        .build()

    @Volatile private var wifi: Network? = null
    // Keeps the phone's Wi-Fi out of power save while linked to the Pi (power save adds delay and stalls).
    private val wifiLock: WifiManager.WifiLock? = try {
        context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "headunit-link")?.apply { setReferenceCounted(false) }
    } catch (_: Exception) { null }
    @Volatile private var socket: WebSocket? = null
    @Volatile var connected = false
        private set
    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { wifi = network }
        override fun onLost(network: Network) { if (wifi == network) wifi = null }
    }

    // ---- Holding the Pi's Wi-Fi like a smart-home or dashcam app does: ask Android for that exact
    // network (name + password). Android connects to it for this app and keeps it while the request
    // is held, even with no internet, and mobile data stays the phone's internet. The first time,
    // Android shows a one-time "Allow Head Unit Link to connect?" prompt. The Pi sends the name and
    // password whenever the app connects to it.
    // Android does NOT retry an app's Wi-Fi request once that network goes away (car off, Pi reboot),
    // so on every loss we drop the request and file a fresh one; the loop in start() also re-files it
    // every 60 s while there's no Pi Wi-Fi, in case Android gave up on it quietly.
    private var heldSsid: String? = null
    private var specCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastHold = 0L

    private fun releasePiWifi() {
        specCallback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) { } }
        specCallback = null
        heldSsid = null
    }

    private fun reholdSoon() {
        scope.launch { delay(3000); if (wifi == null) holdPiWifi(force = true) }
    }

    private fun holdPiWifi(force: Boolean = false) {
        val prefs = context.getSharedPreferences("link", Context.MODE_PRIVATE)
        val ssid = prefs.getString("hotspot_ssid", null) ?: return
        val pass = prefs.getString("hotspot_pass", null) ?: return
        val bssid = prefs.getString("hotspot_bssid", "") ?: ""
        if (Build.VERSION.SDK_INT < 29 || (ssid == heldSsid && !force)) return
        releasePiWifi()
        try {
            // Name + exact BSSID: Android 11+ then auto-approves after the first "Allow", instead of
            // showing the network picker every time (it only remembers approvals for exact matches).
            val b = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass)
            if (bssid.isNotEmpty()) try { b.setBssid(MacAddress.fromString(bssid)) } catch (_: Exception) { }
            val spec = b.build()
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { wifi = network }
                override fun onLost(network: Network) {
                    if (wifi == network) wifi = null
                    if (specCallback === this) reholdSoon()
                }
                override fun onUnavailable() { if (specCallback === this) reholdSoon() }
            }
            cm.requestNetwork(req, cb)
            specCallback = cb
            heldSsid = ssid
            lastHold = System.currentTimeMillis()
        } catch (_: Exception) { }
    }

    private fun saveHotspot(text: String) {
        try {
            val o = JSONObject(text)
            val ssid = o.getString("ssid"); val pass = o.getString("password"); val bssid = o.optString("bssid", "")
            val prefs = context.getSharedPreferences("link", Context.MODE_PRIVATE)
            if (prefs.getString("hotspot_ssid", null) != ssid || prefs.getString("hotspot_pass", null) != pass ||
                prefs.getString("hotspot_bssid", "") != bssid) {
                prefs.edit().putString("hotspot_ssid", ssid).putString("hotspot_pass", pass)
                    .putString("hotspot_bssid", bssid).apply()
                releasePiWifi()
            }
            holdPiWifi()
        } catch (_: Exception) { }
    }

    fun start() {
        holdPiWifi()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        // requestNetwork (not just a listener) tells Android this app needs the Pi's Wi-Fi, so it
        // stays connected even though that network has no internet. Mobile data stays the default.
        try { cm.requestNetwork(request, netCallback) } catch (_: Exception) {
            try { cm.registerNetworkCallback(request, netCallback) } catch (_: Exception) { }
        }
        scope.launch {
            Bus.status.value = "Looking for the head unit…"
            while (isActive) {
                if (wifi == null && System.currentTimeMillis() - lastHold > 60_000) holdPiWifi(force = true)
                if (!connected) connectOnce()
                delay(3000)
            }
        }
    }

    fun stop() {
        try { wifiLock?.release() } catch (_: Exception) { }
        try { cm.unregisterNetworkCallback(netCallback) } catch (_: Exception) { }
        releasePiWifi()
        socket?.close(1000, null)
    }

    fun send(obj: JSONObject): Boolean = socket?.send(obj.toString()) ?: false

    private suspend fun connectOnce() {
        val candidates = mutableListOf<Triple<String, OkHttpClient, String>>()
        // On the Pi's Wi-Fi, talk to it directly first. 127.0.0.1 is an adb tunnel: over Wi-Fi it rides the same
        // connection as the map video, so a hiccup took both down together. It stays as the USB / fallback path.
        wifi?.let { net ->
            candidates += Triple("ws://10.42.0.1:8080/ws",
                base.newBuilder().socketFactory(net.socketFactory).build(), "Connected over the Pi's Wi-Fi")
        }
        candidates += Triple("ws://127.0.0.1:8080/ws", base, "Connected by USB")
        for ((url, client, label) in candidates) {
            if (attempt(url, client, label)) return
        }
    }

    private suspend fun attempt(url: String, client: OkHttpClient, label: String): Boolean {
        val opened = CompletableDeferred<Boolean>()
        val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket = webSocket
                connected = true
                Bus.status.value = label
                if (url.contains("10.42.0.1")) try { wifiLock?.acquire() } catch (_: Exception) { }
                opened.complete(true)
                onConnected?.invoke()
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                // The Pi's state broadcasts aren't needed here; only its music commands are.
                if (text.startsWith("{\"type\": \"phone_cmd\"")) {
                    try { Music.handle(JSONObject(text)) } catch (_: Exception) { }
                } else if (text.startsWith("{\"type\": \"hotspot\"")) {
                    saveHotspot(text)
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!opened.isCompleted) opened.complete(false) else dropped(webSocket)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket)
        })
        val ok = withTimeoutOrNull(5000) { opened.await() } ?: false
        if (!ok) ws.cancel()
        return ok
    }

    private fun dropped(ws: WebSocket) {
        if (socket == ws) {
            socket = null
            connected = false
            try { wifiLock?.release() } catch (_: Exception) { }
            Bus.status.value = "Looking for the head unit…"
            onDisconnected?.invoke()
        }
    }
}
