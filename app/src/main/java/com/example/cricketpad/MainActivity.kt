package com.example.cricketpad

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var multicastLock: WifiManager.MulticastLock? = null
    private var controlSocket: DatagramSocket? = null

    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val heartbeatExecutor = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var isRunning = true
    @Volatile private var discovering = false
    @Volatile private var targetIp: String? = null
    @Volatile private var targetAddr: InetAddress? = null
    @Volatile private var controlPort: Int = DEFAULT_CONTROL_PORT

    companion object {
        private const val DISCOVERY_PORT = 5555
        private const val DEFAULT_CONTROL_PORT = 5556
        private const val DISCOVERY_MSG = "DISCOVER_CRICKET_PAD"
        private const val PREFS_NAME = "cricket_pad_prefs"
        private const val KEY_LAST_IP = "last_ip"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifi?.createMulticastLock("cricket_pad_lock")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        webView = WebView(this)
        setContentView(webView)
        hideSystemBars()

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(GamepadBridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                startDiscovery()
            }
        }
        webView.loadUrl("file:///android_asset/index.html")

        heartbeatExecutor.scheduleAtFixedRate({
            if (isRunning && targetAddr != null) {
                sendUdp("""{"type":"hb"}""")
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun updateUiStatus(state: String, detail: String = "") {
        val safeDetail = detail.replace("'", "")
        runOnUiThread {
            webView.evaluateJavascript(
                "window.onNativeStatus && window.onNativeStatus('$state','$safeDetail')",
                null
            )
        }
    }

    private fun getBroadcastTargets(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        try {
            val savedIp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(KEY_LAST_IP, null)
            if (!savedIp.isNullOrBlank()) {
                targets.add(InetAddress.getByName(savedIp))
            }
            targets.add(InetAddress.getByName("255.255.255.255"))

            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifAddr in iface.interfaceAddresses) {
                    ifAddr.broadcast?.let { targets.add(it) }
                }
            }
        } catch (_: Exception) {}
        return targets.toList()
    }

    private fun startDiscovery() {
        if (discovering || !isRunning) return
        discovering = true
        updateUiStatus("searching")

        thread(start = true) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 1500
                }
                val msgBytes = DISCOVERY_MSG.toByteArray(Charsets.UTF_8)
                val recvBuf = ByteArray(256)

                while (isRunning && targetAddr == null) {
                    for (dest in getBroadcastTargets()) {
                        try {
                            socket.send(DatagramPacket(msgBytes, msgBytes.size, dest, DISCOVERY_PORT))
                        } catch (_: Exception) {}
                    }

                    try {
                        val resp = DatagramPacket(recvBuf, recvBuf.size)
                        socket.receive(resp)
                        val text = String(resp.data, 0, resp.length, Charsets.UTF_8).trim()
                        if (text.startsWith("CRICKET_PAD_HOST:")) {
                            val ip = resp.address.hostAddress ?: continue
                            controlPort = text.substringAfter(":").toIntOrNull()
                                ?: DEFAULT_CONTROL_PORT
                            targetIp = ip
                            targetAddr = resp.address

                            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                                .edit()
                                .putString(KEY_LAST_IP, ip)
                                .apply()

                            sendUdp("""{"type":"hb"}""")
                            updateUiStatus("connected", ip)
                            break
                        }
                    } catch (_: Exception) {
                    }
                    Thread.sleep(500)
                }
            } catch (_: Exception) {
            } finally {
                socket?.close()
                discovering = false
            }
        }
    }

    private fun sendUdp(payload: String) {
        val addr = targetAddr ?: return
        val port = controlPort
        sendExecutor.execute {
            try {
                val sock = controlSocket ?: DatagramSocket().also { controlSocket = it }
                val bytes = payload.toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(bytes, bytes.size, addr, port))
            } catch (_: Exception) {}
        }
    }

    private fun triggerVibration() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(12, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(12)
            }
        } catch (_: Exception) {}
    }

    inner class GamepadBridge {
        @JavascriptInterface
        fun send(json: String) {
            sendUdp(json)
        }

        @JavascriptInterface
        fun vibrate() {
            triggerVibration()
        }

        @JavascriptInterface
        fun rediscover() {
            targetIp = null
            targetAddr = null
            startDiscovery()
        }

        @JavascriptInterface
        fun setManualIp(ip: String) {
            sendExecutor.execute {
                try {
                    val addr = InetAddress.getByName(ip.trim())
                    targetIp = addr.hostAddress ?: ip.trim()
                    targetAddr = addr
                    controlPort = DEFAULT_CONTROL_PORT
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_IP, targetIp)
                        .apply()
                    sendUdp("""{"type":"hb"}""")
                    updateUiStatus("connected", targetIp ?: ip)
                } catch (_: Exception) {
                    updateUiStatus("error", "Invalid IP")
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        sendUdp("""{"type":"reset"}""")
    }

    override fun onDestroy() {
        isRunning = false
        heartbeatExecutor.shutdownNow()
        sendExecutor.shutdownNow()
        controlSocket?.close()
        multicastLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
