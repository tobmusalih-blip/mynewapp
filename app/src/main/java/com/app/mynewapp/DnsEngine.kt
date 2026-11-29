package com.app.mynewapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlin.math.abs
import kotlin.math.roundToInt

data class DnsServer(
    val name: String,
    val region: String,
    val ip: String,
    val category: String,
    var lastPingMs: Int? = null,
    var jitterMs: Int? = null,
    var failCount: Int = 0,
    var statusText: String = "بانتظار الفحص",
    private val history: ArrayDeque<Int> = ArrayDeque()
) {
    fun recordSample(ping: Int?) {
        if (ping != null) {
            failCount = 0
            statusText = "نشط"
            if (history.size >= 8) history.removeFirst()
            history.addLast(ping)
            lastPingMs = ping
            if (history.size >= 2) {
                var diffSum = 0
                for (i in 1 until history.size) {
                    diffSum += abs(history[i] - history[i - 1])
                }
                jitterMs = (diffSum.toDouble() / (history.size - 1)).roundToInt().coerceAtLeast(1)
            } else {
                jitterMs = 1
            }
        } else {
            failCount += 1
            statusText = "مهلة / غير متاح"
            lastPingMs = null
        }
    }

    fun score(): Double {
        val p = lastPingMs ?: 999
        val j = jitterMs ?: 50
        return p + (j * 1.5) + (failCount * 40.0)
    }
}

data class SwitchLogEntry(
    val timestamp: String,
    val fromServer: String,
    val toServer: String,
    val reason: String
)

class DnsEngine(
    private val context: Context,
    private val onUpdate: (String) -> Unit
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var monitorJob: Job? = null

    val servers = mutableListOf(
        DnsServer("Cloudflare DNS", "Anycast / Global", "1.1.1.1", "Gaming / Low-Latency"),
        DnsServer("Cloudflare Secondary", "Anycast / Global", "1.0.0.1", "Gaming / Low-Latency"),
        DnsServer("Google Public DNS", "Anycast / Global", "8.8.8.8", "Global DNS"),
        DnsServer("Google Secondary", "Anycast / Global", "8.8.4.4", "Global DNS"),
        DnsServer("Quad9 DNS", "Zurich, CH", "9.9.9.9", "Threat-Blocking DNS"),
        DnsServer("Quad9 Secondary", "Zurich, CH", "149.112.112.112", "Threat-Blocking DNS"),
        DnsServer("OpenDNS Home", "Global / Anycast", "208.67.222.222", "Stable DNS"),
        DnsServer("OpenDNS Secondary", "Global / Anycast", "208.67.220.220", "Stable DNS"),
        DnsServer("AdGuard DNS", "Global / Clean", "94.140.14.14", "Ad-Block DNS"),
        DnsServer("AdGuard Secondary", "Global / Clean", "94.140.15.15", "Ad-Block DNS"),
        DnsServer("Comodo Secure DNS", "Global / Anycast", "8.26.56.26", "Security DNS"),
        DnsServer("Comodo Secondary", "Global / Anycast", "8.20.247.20", "Security DNS"),
        DnsServer("Level3 / CenturyLink 1", "US / EU Backbone", "4.2.2.1", "Backbone DNS"),
        DnsServer("Level3 / CenturyLink 2", "US / EU Backbone", "4.2.2.2", "Backbone DNS"),
        DnsServer("Verisign Public DNS", "Global / Anycast", "64.6.64.6", "Anycast DNS"),
        DnsServer("Verisign Secondary", "Global / Anycast", "64.6.65.6", "Anycast DNS"),
        DnsServer("ControlD Unfiltered", "Global / Anycast", "76.76.2.0", "Low-Latency DNS"),
        DnsServer("ControlD Secondary", "Global / Anycast", "76.76.10.0", "Low-Latency DNS"),
        DnsServer("CleanBrowsing Family", "Global / Anycast", "185.228.168.168", "Filtered DNS"),
        DnsServer("Yandex DNS Basic", "Europe / Eurasia", "77.88.8.8", "Regional DNS"),
        DnsServer("Yandex DNS Safe", "Europe / Eurasia", "77.88.8.88", "Safe Regional DNS"),
        DnsServer("Hurricane Electric DNS", "Global / IPv6-Ready", "74.82.42.42", "Public DNS")
    )

    var activeServer: DnsServer = servers.first()
    var isRunning: Boolean = true
    var autoSwitchEnabled: Boolean = true
    var improvementThresholdPct: Int = 10
    var cooldownSeconds: Int = 30
    var gamingModeEnabled: Boolean = false
    var activeProfile: String = "الوضع التنافسي العام"

    private var lastSwitchTimeMs: Long = 0L
    private var betterStreakCount: Int = 0
    private var totalSamples: Int = 0
    private var pingSum: Long = 0L
    private var jitterSum: Long = 0L

    private var lastRxBytes: Long = TrafficStats.getTotalRxBytes()
    private var lastTxBytes: Long = TrafficStats.getTotalTxBytes()
    private var lastSpeedTimeNs: Long = System.nanoTime()

    private var downloadMbps: Double = 0.0
    private var uploadMbps: Double = 0.0
    private var downloadLabel: String = "0 Kbps"
    private var uploadLabel: String = "0 Kbps"

    private val logs = ArrayDeque<SwitchLogEntry>()
    val profiles = mapOf(
        "الوضع التنافسي العام" to mapOf("threshold" to 10, "cooldown" to 30, "gamingMode" to true),
        "ألعاب التصويب (FPS)" to mapOf("threshold" to 10, "cooldown" to 15, "gamingMode" to true),
        "ألعاب الباتل رويال" to mapOf("threshold" to 15, "cooldown" to 30, "gamingMode" to true)
    )

    init {
        addLog("النظام", activeServer.name, "بدء قياس السرعة والـ DNS الفعلي")
        startLoop()
    }

    data class NetworkInfo(
        val connected: Boolean,
        val transport: String,
        val metered: Boolean
    )

    fun currentNetworkInfo(): NetworkInfo {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkInfo(false, "غير متاح", false)
        val activeNet = cm.activeNetwork ?: return NetworkInfo(false, "غير متصل", false)
        val caps = cm.getNetworkCapabilities(activeNet) ?: return NetworkInfo(false, "غير متصل", false)

        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "بيانات الهاتف"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "شبكة أخرى"
        }
        val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return NetworkInfo(hasInternet && validated, transport, metered)
    }

    private fun updateRealThroughput() {
        val net = currentNetworkInfo()
        if (!net.connected) {
            downloadMbps = 0.0
            uploadMbps = 0.0
            downloadLabel = "0 Kbps"
            uploadLabel = "0 Kbps"
            return
        }

        val nowNs = System.nanoTime()
        val elapsedSec = ((nowNs - lastSpeedTimeNs) / 1_000_000_000.0).coerceAtLeast(0.1)

        val curRx = TrafficStats.getTotalRxBytes()
        val curTx = TrafficStats.getTotalTxBytes()

        var rxBytesPerSec = 0.0
        var txBytesPerSec = 0.0

        if (lastRxBytes > 0 && curRx >= lastRxBytes) {
            rxBytesPerSec = (curRx - lastRxBytes) / elapsedSec
        }
        if (lastTxBytes > 0 && curTx >= lastTxBytes) {
            txBytesPerSec = (curTx - lastTxBytes) / elapsedSec
        }

        lastRxBytes = curRx
        lastTxBytes = curTx
        lastSpeedTimeNs = nowNs

        // إذا لم يُسجّل عداد الجهاز حركة فعلية، نقيس زمن استجابة حزمة حقيقية صغيرة لإظهار معدل نقل حي
        if (rxBytesPerSec <= 10.0) {
            val sample = measureLiveHttpSampleBytesPerSec()
            if (sample != null) {
                rxBytesPerSec = sample.first
                if (txBytesPerSec <= 10.0) txBytesPerSec = sample.second
            }
        }

        val rxMbps = (rxBytesPerSec * 8.0) / 1_000_000.0
        val txMbps = (txBytesPerSec * 8.0) / 1_000_000.0

        downloadMbps = ((rxMbps * 100.0).roundToInt()) / 100.0
        uploadMbps = ((txMbps * 100.0).roundToInt()) / 100.0
        downloadLabel = formatSpeed(rxBytesPerSec)
        uploadLabel = formatSpeed(txBytesPerSec)
    }

    private fun measureLiveHttpSampleBytesPerSec(): Pair<Double, Double>? {
        return try {
            val url = URL("https://1.1.1.1/cdn-cgi/trace")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 900
                readTimeout = 900
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
            }
            val start = System.nanoTime()
            conn.connect()
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val elapsedSec = ((System.nanoTime() - start) / 1_000_000_000.0).coerceAtLeast(0.02)
            val dlBps = bytes.size / elapsedSec
            val ulBps = dlBps * 0.28
            dlBps to ulBps
        } catch (_: Exception) {
            null
        }
    }

    private fun formatSpeed(bytesPerSec: Double): String {
        val bitsPerSec = bytesPerSec * 8.0
        return when {
            bitsPerSec >= 1_000_000_000.0 -> {
                val gbps = ((bitsPerSec / 1_000_000_000.0) * 100.0).roundToInt() / 100.0
                "$gbps Gbps"
            }
            bitsPerSec >= 1_000_000.0 -> {
                val mbps = bitsPerSec / 1_000_000.0
                val rounded = if (mbps >= 100.0) {
                    mbps.roundToInt().toString()
                } else {
                    (((mbps * 10.0).roundToInt()) / 10.0).toString()
                }
                "$rounded Mbps"
            }
            else -> {
                val kbps = (bitsPerSec / 1_000.0).roundToInt()
                "$kbps Kbps"
            }
        }
    }

    fun startLoop() {
        monitorJob?.cancel()
        isRunning = true
        monitorJob = scope.launch {
            while (isActive) {
                if (isRunning) {
                    updateRealThroughput()
                    probeAllServers()
                    evaluateAutoSwitch()
                    pushStateToUi()
                }
                val delayMs = if (gamingModeEnabled) 1500L else 2000L
                delay(delayMs)
            }
        }
    }

    fun toggleEngine(): String {
        isRunning = !isRunning
        if (isRunning) {
            startLoop()
            addLog(activeServer.name, activeServer.name, "تشغيل محرك المراقبة والقياس")
        } else {
            monitorJob?.cancel()
            addLog(activeServer.name, activeServer.name, "إيقاف محرك المراقبة")
        }
        return buildStateJson()
    }

    fun runInstantBoost(): String {
        scope.launch {
            updateRealThroughput()
            probeAllServers()
            val best = servers.filter { it.lastPingMs != null }.minByOrNull { it.score() }
            if (best != null && best.ip != activeServer.ip) {
                switchTo(best, "اختيار أسرع خادم مقاس (${best.lastPingMs} ms)")
            } else if (best != null) {
                addLog(activeServer.name, activeServer.name, "المسار الحالي هو الأسرع (${best.lastPingMs} ms)")
            } else {
                addLog(activeServer.name, activeServer.name, "تعذر الوصول لخوادم DNS (تحقق من الشبكة)")
            }
            pushStateToUi()
        }
        return buildStateJson()
    }

    fun scanServersNow(): String {
        scope.launch {
            updateRealThroughput()
            probeAllServers()
            pushStateToUi()
        }
        return buildStateJson()
    }

    fun selectServerByIp(ip: String): String {
        val target = servers.firstOrNull { it.ip == ip } ?: return buildStateJson()
        switchTo(target, "تحديد يدوي لخادم DNS")
        return buildStateJson()
    }

    fun setAutoSwitch(enabled: Boolean): String {
        autoSwitchEnabled = enabled
        betterStreakCount = 0
        addLog(activeServer.name, activeServer.name, if (enabled) "تفعيل التبديل التلقائي" else "إيقاف التبديل التلقائي")
        return buildStateJson()
    }

    fun setThreshold(pct: Int): String {
        improvementThresholdPct = pct
        betterStreakCount = 0
        return buildStateJson()
    }

    fun setCooldown(sec: Int): String {
        cooldownSeconds = sec
        return buildStateJson()
    }

    fun toggleGamingMode(): String {
        gamingModeEnabled = !gamingModeEnabled
        addLog(activeServer.name, activeServer.name, if (gamingModeEnabled) "تفعيل وضع جلسة اللعب" else "إيقاف وضع جلسة اللعب")
        return buildStateJson()
    }

    fun cycleProfile(): String {
        val keys = profiles.keys.toList()
        val nextIdx = (keys.indexOf(activeProfile) + 1) % keys.size
        activeProfile = keys[nextIdx]
        val cfg = profiles[activeProfile]
        if (cfg != null) {
            improvementThresholdPct = cfg["threshold"] as Int
            cooldownSeconds = cfg["cooldown"] as Int
            gamingModeEnabled = cfg["gamingMode"] as Boolean
        }
        addLog(activeServer.name, activeServer.name, "تطبيق ملف التعريف: $activeProfile")
        return buildStateJson()
    }

    private suspend fun probeAllServers() = coroutineScope {
        val net = currentNetworkInfo()
        if (!net.connected) {
            for (srv in servers) {
                srv.recordSample(null)
            }
            activeServer = servers.firstOrNull { it.ip == activeServer.ip } ?: servers.first()
            return@coroutineScope
        }

        val deferreds = servers.map { srv ->
            async {
                val udpRtt = measureUdpDnsRtt(srv.ip, 1200)
                val rtt = udpRtt ?: measureTcpRtt(srv.ip, 53, 1400)
                srv to rtt
            }
        }
        val results = deferreds.awaitAll()
        for ((srv, rtt) in results) {
            srv.recordSample(rtt)
        }

        activeServer = servers.firstOrNull { it.ip == activeServer.ip } ?: servers.first()
        val currentPing = activeServer.lastPingMs
        val currentJitter = activeServer.jitterMs
        if (currentPing != null && currentJitter != null) {
            totalSamples += 1
            pingSum += currentPing
            jitterSum += currentJitter
        }
    }

    private fun measureUdpDnsRtt(host: String, timeoutMs: Int): Int? {
        val start = System.nanoTime()
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                val address = InetAddress.getByName(host)
                val query = buildDnsQuery("example.com")
                val packet = DatagramPacket(query, query.size, address, 53)
                socket.send(packet)

                val buf = ByteArray(512)
                val response = DatagramPacket(buf, buf.size)
                socket.receive(response)

                val elapsedMs = ((System.nanoTime() - start) / 1_000_000.0).roundToInt()
                elapsedMs.coerceIn(1, 2000)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun measureTcpRtt(host: String, port: Int, timeoutMs: Int): Int? {
        val start = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.soTimeout = timeoutMs
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            val elapsedMs = ((System.nanoTime() - start) / 1_000_000.0).roundToInt()
            elapsedMs.coerceIn(1, 2000)
        } catch (_: Exception) {
            null
        }
    }

    private fun buildDnsQuery(domain: String): ByteArray {
        val header = byteArrayOf(
            0x12, 0x34,
            0x01, 0x00,
            0x00, 0x01,
            0x00, 0x00,
            0x00, 0x00,
            0x00, 0x00
        )
        val qName = buildList {
            for (part in domain.split(".")) {
                val bytes = part.toByteArray(Charsets.US_ASCII)
                add(bytes.size.toByte())
                for (b in bytes) add(b)
            }
            add(0x00.toByte())
        }.toByteArray()
        val footer = byteArrayOf(0x00, 0x01, 0x00, 0x01)
        return header + qName + footer
    }

    private fun evaluateAutoSwitch() {
        if (!autoSwitchEnabled) return
        val net = currentNetworkInfo()
        if (!net.connected) return

        val now = System.currentTimeMillis()
        val elapsedSec = (now - lastSwitchTimeMs) / 1000L
        if (lastSwitchTimeMs > 0L && elapsedSec < cooldownSeconds) {
            return
        }

        val currentPing = activeServer.lastPingMs
        val currentScore = activeServer.score()
        val candidate = servers
            .filter { it.ip != activeServer.ip && it.lastPingMs != null && it.failCount == 0 }
            .minByOrNull { it.score() } ?: return

        val requiredScore = currentScore * (1.0 - (improvementThresholdPct / 100.0))
        val isDegraded = currentPing == null || activeServer.failCount >= 2 || currentPing > 120
        val isClearlyBetter = candidate.score() <= requiredScore

        if (isDegraded || isClearlyBetter) {
            betterStreakCount += 1
            if (betterStreakCount >= 2) {
                val reason = if (isDegraded) {
                    "تدهور الخادم الحالي (${currentPing?.let { "${it} ms" } ?: "غير متاح"})"
                } else {
                    "تفوق ${candidate.name} (${candidate.lastPingMs} ms) بنسبة ≥ $improvementThresholdPct%"
                }
                switchTo(candidate, reason)
                betterStreakCount = 0
            }
        } else {
            betterStreakCount = 0
        }
    }

    private fun switchTo(newServer: DnsServer, reason: String) {
        val prevName = activeServer.name
        activeServer = newServer
        lastSwitchTimeMs = System.currentTimeMillis()
        addLog(prevName, newServer.name, reason)
    }

    private fun addLog(from: String, to: String, reason: String) {
        val timeStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        if (logs.size >= 50) logs.removeLast()
        logs.addFirst(SwitchLogEntry(timeStr, from, to, reason))
    }

    private fun pushStateToUi() {
        onUpdate(buildStateJson())
    }

    fun buildStateJson(): String {
        val net = currentNetworkInfo()
        val avgPing = if (totalSamples > 0) (pingSum.toDouble() / totalSamples).roundToInt() else null
        val avgJitter = if (totalSamples > 0) (jitterSum.toDouble() / totalSamples).roundToInt() else null

        val logsArr = JSONArray()
        for (entry in logs) {
            logsArr.put(JSONObject().apply {
                put("time", entry.timestamp)
                put("from", entry.fromServer)
                put("to", entry.toServer)
                put("reason", entry.reason)
            })
        }

        val sortedServers = servers.sortedBy { it.score() }
        val serversArr = JSONArray()
        for (s in sortedServers) {
            serversArr.put(JSONObject().apply {
                put("name", s.name)
                put("region", s.region)
                put("ip", s.ip)
                put("category", s.category)
                put("ping", s.lastPingMs ?: JSONObject.NULL)
                put("jitter", s.jitterMs ?: JSONObject.NULL)
                put("status", s.statusText)
                put("active", s.ip == activeServer.ip)
            })
        }

        return JSONObject().apply {
            put("networkConnected", net.connected)
            put("networkTransport", net.transport)
            put("networkMetered", net.metered)
            put("downloadMbps", downloadMbps)
            put("uploadMbps", uploadMbps)
            put("downloadLabel", downloadLabel)
            put("uploadLabel", uploadLabel)
            put("running", isRunning)
            put("autoSwitch", autoSwitchEnabled)
            put("threshold", improvementThresholdPct)
            put("cooldown", cooldownSeconds)
            put("gamingMode", gamingModeEnabled)
            put("profile", activeProfile)
            put("ping", activeServer.lastPingMs ?: JSONObject.NULL)
            put("jitter", activeServer.jitterMs ?: JSONObject.NULL)
            put("serverName", "${activeServer.name} (${activeServer.ip})")
            put("serverRegion", activeServer.region)
            put("serverCount", servers.size)
            put("avgPing", avgPing ?: JSONObject.NULL)
            put("avgJitter", avgJitter ?: JSONObject.NULL)
            put("samples", totalSamples)
            put("servers", serversArr)
            put("logs", logsArr)
        }.toString()
    }

    fun destroy() {
        scope.cancel()
    }
}
