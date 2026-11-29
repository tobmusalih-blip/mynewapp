package com.app.mynewapp

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var dnsEngine: DnsEngine

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startDnsVpn(dnsEngine.activeServer.ip)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.mediaPlaybackRequiresUserGesture = false

        dnsEngine = DnsEngine(applicationContext) { stateJson ->
            runOnUiThread {
                val escaped = stateJson.replace("\\", "\\\\").replace("'", "\\'")
                webView.evaluateJavascript("if(window.onNativeStateUpdate){window.onNativeStateUpdate('$escaped');}", null)
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                val initial = dnsEngine.buildStateJson().replace("\\", "\\\\").replace("'", "\\'")
                view?.evaluateJavascript("if(window.onNativeStateUpdate){window.onNativeStateUpdate('$initial');}", null)
            }
        }
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun ensureVpnAndStart(dnsIp: String) {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
        } else {
            startDnsVpn(dnsIp)
        }
    }

    private fun startDnsVpn(dnsIp: String) {
        val serviceIntent = Intent(this, WahshVpnService::class.java).apply {
            putExtra("dns_ip", dnsIp)
        }
        startService(serviceIntent)
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun getState(): String = dnsEngine.buildStateJson()

        @JavascriptInterface
        fun toggleEngine(): String = dnsEngine.toggleEngine()

        @JavascriptInterface
        fun instantBoost(): String {
            ensureVpnAndStart(dnsEngine.activeServer.ip)
            return dnsEngine.runInstantBoost()
        }

        @JavascriptInterface
        fun scanServers(): String = dnsEngine.scanServersNow()

        @JavascriptInterface
        fun selectServer(ip: String): String {
            val res = dnsEngine.selectServerByIp(ip)
            ensureVpnAndStart(ip)
            return res
        }

        @JavascriptInterface
        fun setAutoSwitch(enabled: Boolean): String = dnsEngine.setAutoSwitch(enabled)

        @JavascriptInterface
        fun setThreshold(pct: Int): String = dnsEngine.setThreshold(pct)

        @JavascriptInterface
        fun setCooldown(sec: Int): String = dnsEngine.setCooldown(sec)

        @JavascriptInterface
        fun toggleGamingMode(): String = dnsEngine.toggleGamingMode()

        @JavascriptInterface
        fun cycleProfile(): String = dnsEngine.cycleProfile()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        dnsEngine.destroy()
        super.onDestroy()
    }
}
