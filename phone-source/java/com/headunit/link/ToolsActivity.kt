package com.headunit.link

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Uses the same named-tool WebSocket API as the Pi's built-in Tools screen.
 * No browser, phone-wide network binding, shell command or new Pi privilege is needed. */
class ToolsActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false)
        .pingInterval(10, TimeUnit.SECONDS).build()
    private lateinit var controls: LinearLayout
    private lateinit var result: TextView
    private lateinit var listStatus: TextView
    private var route: Pair<OkHttpClient, String>? = null
    private var socket: WebSocket? = null
    private var generation = 0
    private var busy = false
    private var closed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply { text = "Head Unit Tools"; textSize = 25f })
        root.addView(TextView(this).apply {
            text = "Repair the Pi from your phone. Keep the car parked while running maintenance."
            textSize = 15f
        })
        listStatus = TextView(this).also { root.addView(it) }
        root.addView(button("Refresh connection") { loadTools() })
        result = TextView(this).apply {
            text = "Tool output will appear here."
            setTextIsSelectable(true)
            setPadding(0, pad, 0, pad)
        }
        root.addView(result)
        root.addView(button("Copy report") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(
                ClipData.newPlainText("Head Unit report", result.text))
        })
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(controls)
        setContentView(ScrollView(this).apply { addView(root) })
        loadTools()
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun routes(): List<Pair<OkHttpClient, String>> {
        val out = mutableListOf<Pair<OkHttpClient, String>>()
        val cm = getSystemService(ConnectivityManager::class.java)
        for (net in cm.allNetworks) {
            if (cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                out += client.newBuilder().socketFactory(net.socketFactory).build() to "10.42.0.1:8080"
            }
        }
        out += client to "127.0.0.1:8080"
        return out
    }

    private fun loadTools() {
        if (busy) return
        val gen = ++generation
        route = null
        controls.removeAllViews()
        listStatus.text = "Connecting to the Pi…"
        Thread {
            for (candidate in routes()) {
                try {
                    val list = candidate.first.newCall(Request.Builder()
                        .url("http://${candidate.second}/tool").build()).execute().use { response ->
                        if (!response.isSuccessful) null else JSONObject(response.body!!.string()).getJSONArray("tools")
                    } ?: continue
                    val entries = (0 until list.length()).map {
                        val row = list.getJSONArray(it)
                        row.getString(0) to row.getString(1)
                    }.filter { it.first !in setOf("phone_update", "claude_code") }
                        .sortedBy { when (it.first) { "touch_fix" -> 0; "touch_report" -> 1; "restart" -> 2; "reboot" -> 3; else -> 4 } }
                    ui.post {
                        if (closed || generation != gen) return@post
                        route = candidate
                        listStatus.text = if (candidate.second.startsWith("10.")) "Connected over Pi Wi-Fi" else "Connected through ADB"
                        for ((id, label) in entries) {
                            controls.addView(button(label) {
                                if (id in setOf("restart", "reboot", "usb_update", "clear_cache", "clean_boot", "fix_boot", "early_hdmi", "early_hdmi_off", "fast_boot", "fast_boot_off", "fix_internet", "wireless_maps_off")) {
                                    AlertDialog.Builder(this).setTitle(label)
                                        .setMessage("This may interrupt the head unit. Continue?")
                                        .setNegativeButton("Cancel", null).setPositiveButton("Run") { _, _ -> runTool(id, label) }.show()
                                } else runTool(id, label)
                            })
                        }
                    }
                    return@Thread
                } catch (_: Exception) { }
            }
            ui.post {
                if (!closed && generation == gen) listStatus.text =
                    "Can't reach the Pi. Join its Wi-Fi or connect by USB, then refresh."
            }
        }.start()
    }

    private fun setBusy(value: Boolean) {
        busy = value
        for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = !value
    }

    private fun runTool(id: String, label: String) {
        val candidate = route ?: return
        if (busy) return
        val gen = ++generation
        setBusy(true)
        result.text = "$label\nConnecting…"
        fun finish(message: String) {
            ui.post {
                if (closed || generation != gen || !busy) return@post
                result.text = "$label\n$message"
                setBusy(false)
                socket?.cancel()
                socket = null
            }
        }
        socket = candidate.first.newWebSocket(Request.Builder()
            .url("ws://${candidate.second}/ws").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send(JSONObject().put("cmd", "tool").put("tool", id).toString()))
                    finish("Couldn't send the command. Refresh and try again.")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    if (msg.optString("type") != "tool_result" || msg.optString("tool") != id) return
                    if (msg.optBoolean("running")) ui.post {
                        if (!closed && generation == gen && busy) result.text = "$label\nRunning…"
                    } else finish((if (msg.optBoolean("ok")) "Completed" else "Reported a problem") +
                        "\n" + msg.optString("out"))
                } catch (_: Exception) { }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish("Connection ended before a result arrived. The command may have run; check the Pi before retrying.")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish("Connection closed before a result arrived. Check the Pi before retrying.")
            }
        })
        ui.postDelayed({ if (!closed && generation == gen && busy) finish("No result after 2 minutes; the command may still be running.") }, 120000)
    }

    override fun onDestroy() {
        closed = true
        socket?.cancel()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
