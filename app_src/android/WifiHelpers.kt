package com.touchshare.touchshare

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Wi-Fi network the sender offers. method = "hotspot" or "direct". */
data class Creds(
    val method: String,
    val ssid: String,
    val pass: String,
    val owner: String,
    val ips: List<String>
)

private fun nap(ms: Long) {
    try { Thread.sleep(ms) } catch (_: InterruptedException) {}
}

/** Human-readable names for WifiP2pManager ActionListener / connect failure codes. */
private fun p2pReason(reason: Int): String = when (reason) {
    WifiP2pManager.ERROR -> "ERROR(0) stale group / internal error – try removeGroup"
    WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED(1) Wi-Fi Direct disabled or Wi-Fi off"
    WifiP2pManager.BUSY -> "BUSY(2) framework still discovering or previous op in progress – wait then retry"
    WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS(3) connect called before discovery finished"
    else -> "UNKNOWN($reason)"
}

/** Private IPv4 addresses of this device (candidates for the sender's address on its own hotspot). */
fun localIpv4s(): List<String> {
    val out = ArrayList<String>()
    try {
        val all = NetworkInterface.getNetworkInterfaces() ?: return out
        for (nif in Collections.list(all)) {
            if (!nif.isUp || nif.isLoopback) continue
            val n = nif.name.lowercase()
            if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") || n.startsWith("dummy")) continue
            for (a in Collections.list(nif.inetAddresses)) {
                if (a is Inet4Address && a.isSiteLocalAddress) {
                    val h = a.hostAddress
                    if (h != null) out.add(h)
                }
            }
        }
    } catch (_: Exception) {}
    return out
}

/** Sender side, main mode: Android "local-only hotspot" (a normal Wi-Fi access point). */
@SuppressLint("MissingPermission")
class HotspotHost(private val ctx: Context, private val log: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var stopped = false

    @Suppress("DEPRECATION")
    fun start(timeoutMs: Long): Creds? {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            log("hotspot: no WifiManager")
            return null
        }
        if (!wm.isWifiEnabled) {
            log("hotspot: Wi-Fi is off – LocalOnlyHotspot usually needs Wi-Fi enabled")
        }
        val latch = CountDownLatch(1)
        val out = AtomicReference<Creds?>(null)
        main.post {
            try {
                wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation?) {
                        if (stopped) {
                            // we already timed out / were cancelled: don't leave a stray hotspot running
                            try { r?.close() } catch (_: Exception) {}
                            latch.countDown()
                            return
                        }
                        reservation = r
                        try {
                            var ssid: String? = null
                            var pass: String? = null
                            if (r != null) {
                                if (Build.VERSION.SDK_INT >= 30) {
                                    val c = r.softApConfiguration
                                    ssid = c.ssid
                                    pass = c.passphrase
                                } else {
                                    val c = r.wifiConfiguration
                                    ssid = c?.SSID?.trim('"')
                                    pass = c?.preSharedKey?.trim('"')
                                }
                            }
                            if (!ssid.isNullOrEmpty() && !pass.isNullOrEmpty()) {
                                log("hotspot: started SSID='$ssid' (pass len=${pass!!.length})")
                                out.set(Creds("hotspot", ssid, pass, "", emptyList()))
                            } else {
                                log("hotspot: started but no credentials available")
                            }
                        } catch (e: Exception) {
                            log("hotspot: reading credentials failed: ${e.javaClass.simpleName} ${e.message}")
                        }
                        latch.countDown()
                    }

                    override fun onStopped() {
                        log("hotspot: stopped by system")
                    }

                    override fun onFailed(reason: Int) {
                        val why = when (reason) {
                            1 -> "NO_CHANNEL"
                            2 -> "GENERIC"
                            3 -> "INCOMPATIBLE_MODE (Wi-Fi Direct / SoftAP conflict?)"
                            4 -> "TETHERING_DISALLOWED (carrier or policy)"
                            else -> "code=$reason"
                        }
                        log("hotspot: failed, reason=$reason ($why)")
                        latch.countDown()
                    }
                }, main)
            } catch (e: Exception) {
                log("hotspot: start threw ${e.javaClass.simpleName}: ${e.message}")
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (out.get() == null && !stopped) log("hotspot: timed out waiting for start")
        return out.get()
    }

    fun stop() {
        stopped = true
        try { reservation?.close() } catch (_: Exception) {}
        reservation = null
    }
}

/**
 * Sender side, first fallback: a Wi-Fi Direct group.
 * Strong cleanup (cancelConnect → removeGroup → wait) before createGroup to avoid
 * ERROR / BUSY from stale groups that are common when switching Android 10 ↔ 15.
 */
@SuppressLint("MissingPermission")
class DirectHost(private val ctx: Context, private val log: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var p2p: WifiP2pManager? = null
    @Volatile private var channel: WifiP2pManager.Channel? = null

    private fun listen(tag: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
            log("direct: $tag ok")
        }
        override fun onFailure(reason: Int) {
            log("direct: $tag failed → ${p2pReason(reason)}")
        }
    }

    private fun clearState(m: WifiP2pManager, ch: WifiP2pManager.Channel, then: () -> Unit) {
        // Exact sequence that clears most stale / busy P2P states
        m.cancelConnect(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                log("direct: cancelConnect ok")
                removeThen(m, ch, then)
            }
            override fun onFailure(reason: Int) {
                log("direct: cancelConnect → ${p2pReason(reason)} (continuing)")
                removeThen(m, ch, then)
            }
        })
    }

    private fun removeThen(m: WifiP2pManager, ch: WifiP2pManager.Channel, then: () -> Unit) {
        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                log("direct: removeGroup ok")
                main.postDelayed(then, 1000)
            }
            override fun onFailure(reason: Int) {
                log("direct: removeGroup → ${p2pReason(reason)} (continuing after delay)")
                main.postDelayed(then, 1200)
            }
        })
    }

    fun start(timeoutMs: Long): Creds? {
        // 0 = pending, 1 = created, 2 = failed
        val state = AtomicInteger(0)
        main.post {
            try {
                val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
                val ch = m?.initialize(ctx, Looper.getMainLooper(), null)
                if (m == null || ch == null) {
                    log("direct: Wi-Fi Direct not available (manager or channel null)")
                    state.set(2)
                    return@post
                }
                p2p = m
                channel = ch

                fun attempt(n: Int) {
                    try {
                        log("direct: createGroup attempt ${n + 1}")
                        m.createGroup(ch, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                log("direct: createGroup success (we are Group Owner)")
                                state.set(1)
                            }
                            override fun onFailure(reason: Int) {
                                log("direct: createGroup failed → ${p2pReason(reason)} (attempt ${n + 1})")
                                if (n < 2) {
                                    // full cleanup again before retry
                                    clearState(m, ch) { attempt(n + 1) }
                                } else {
                                    state.set(2)
                                }
                            }
                        })
                    } catch (e: Exception) {
                        log("direct: createGroup threw ${e.javaClass.simpleName}: ${e.message}")
                        state.set(2)
                    }
                }

                // Always start with a clean slate
                clearState(m, ch) { attempt(0) }
            } catch (e: Exception) {
                log("direct: setup threw ${e.javaClass.simpleName}: ${e.message}")
                state.set(2)
            }
        }

        val found = AtomicReference<Creds?>(null)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline && found.get() == null) {
            if (state.get() == 2) break
            if (state.get() == 1) {
                main.post {
                    try {
                        val m = p2p
                        val ch = channel
                        if (m != null && ch != null) {
                            m.requestGroupInfo(ch) { g ->
                                if (g != null) {
                                    val name = g.networkName
                                    val pw = g.passphrase
                                    val owner = g.owner?.deviceAddress ?: ""
                                    log("direct: group info name='$name' owner=$owner isGO=${g.isGroupOwner} clients=${g.clientList?.size}")
                                    if (!name.isNullOrEmpty() && !pw.isNullOrEmpty()) {
                                        found.set(Creds("direct", name, pw, owner, emptyList()))
                                    }
                                } else {
                                    log("direct: requestGroupInfo returned null")
                                }
                            }
                        }
                    } catch (e: Exception) {
                        log("direct: requestGroupInfo threw ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
            nap(700)
        }
        if (found.get() == null) log("direct: no group info (state=${state.get()})")
        return found.get()
    }

    fun stop() {
        main.post {
            try {
                val m = p2p
                val ch = channel
                if (m != null && ch != null) {
                    m.cancelConnect(ch, listen("stop-cancelConnect"))
                    m.removeGroup(ch, listen("stop-removeGroup"))
                }
            } catch (_: Exception) {}
            p2p = null
            channel = null
        }
    }
}

/** Receiver side: join the sender's Wi-Fi. */
@SuppressLint("MissingPermission")
class WifiJoiner(private val ctx: Context, private val log: (String) -> Unit, private val aborted: () -> Boolean) {
    private val main = Handler(Looper.getMainLooper())
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    @Volatile private var specCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var p2p: WifiP2pManager? = null
    @Volatile private var channel: WifiP2pManager.Channel? = null
    @Volatile private var rcv: BroadcastReceiver? = null

    private val ownerIp = AtomicReference<String?>(null)
    @Volatile private var infoLatch = CountDownLatch(1)

    private fun listen(tag: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
            log("direct: $tag ok")
        }
        override fun onFailure(reason: Int) {
            log("direct: $tag failed → ${p2pReason(reason)}")
        }
    }

    private val infoListener = WifiP2pManager.ConnectionInfoListener { info ->
        val addr = info?.groupOwnerAddress
        if (info != null) {
            log("direct: connectionInfo groupFormed=${info.groupFormed} isGO=${info.isGroupOwner} owner=${addr?.hostAddress}")
        }
        if (info != null && info.groupFormed && !info.isGroupOwner && addr != null) {
            ownerIp.set(addr.hostAddress)
            infoLatch.countDown()
        }
    }

    /** Join like a normal Wi-Fi client. Android shows one "Connect" prompt. */
    fun joinSpecifier(ssid: String, pass: String, timeoutMs: Long): Network? {
        if (Build.VERSION.SDK_INT < 29) {
            log("join: WifiNetworkSpecifier requires API 29+")
            return null
        }
        val spec = try {
            WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass).build()
        } catch (e: Exception) {
            log("join: bad network spec ${e.javaClass.simpleName} ${e.message}")
            return null
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val netRef = AtomicReference<Network?>(null)
        val latch = CountDownLatch(1)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                log("join: onAvailable for $ssid")
                netRef.set(network)
                latch.countDown()
            }

            override fun onUnavailable() {
                // This is the source of many "application cancelled the action" style failures
                log("join: onUnavailable for $ssid (system or user cancelled / timed out / policy blocked)")
                latch.countDown()
            }

            override fun onLost(network: Network) {
                log("join: onLost for $ssid")
            }
        }
        specCb = cb
        try {
            log("join: requestNetwork for SSID='$ssid' (timeout=${timeoutMs}ms)")
            cm.requestNetwork(req, cb, timeoutMs.toInt())
        } catch (e: Exception) {
            log("join: requestNetwork refused ${e.javaClass.simpleName}: ${e.message}")
            specCb = null
            return null
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs + 2000
        while (!aborted() && SystemClock.elapsedRealtime() < deadline) {
            if (latch.await(300, TimeUnit.MILLISECONDS)) break
        }
        val net = netRef.get()
        if (net == null) {
            try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {}
            specCb = null
            log("join: did not join $ssid (user may have dismissed prompt, or Android cancelled the request)")
        } else {
            log("join: joined $ssid")
        }
        return net
    }

    fun gateway(net: Network): String? {
        val end = SystemClock.elapsedRealtime() + 3000
        while (SystemClock.elapsedRealtime() < end) {
            try {
                val lp = cm.getLinkProperties(net)
                if (lp != null) {
                    for (r in lp.routes) {
                        val g = r.gateway
                        if (g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress
                    }
                }
            } catch (_: Exception) {}
            nap(250)
        }
        return null
    }

    private fun queryInfo() {
        main.post {
            try {
                val ch = channel
                if (ch != null) p2p?.requestConnectionInfo(ch, infoListener)
            } catch (_: Exception) {}
        }
    }

    /**
     * Join a Wi-Fi Direct group through the P2P API (no system prompt when possible).
     * Always does cancelConnect → removeGroup → wait before connect to avoid BUSY / ERROR.
     */
    fun joinDirectApi(c: Creds, timeoutMs: Long): String? {
        ownerIp.set(null)
        infoLatch = CountDownLatch(1)
        val ready = CountDownLatch(1)
        main.post {
            try {
                if (rcv == null) {
                    val r = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            val action = intent?.action
                            log("direct: broadcast $action")
                            queryInfo()
                        }
                    }
                    rcv = r
                    val f = IntentFilter().apply {
                        addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                        addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                        addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        ctx.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        ctx.registerReceiver(r, f)
                    }
                }
                if (p2p == null) {
                    val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
                    p2p = m
                    channel = m?.initialize(ctx, Looper.getMainLooper(), null)
                }
                val m = p2p
                val ch = channel
                if (m != null && ch != null) {
                    // Strong cleanup first
                    m.cancelConnect(ch, listen("pre-cancelConnect"))
                    m.removeGroup(ch, listen("pre-removeGroup"))
                } else {
                    log("direct: P2P manager/channel unavailable")
                }
            } catch (e: Exception) {
                log("direct: setup threw ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                ready.countDown()
            }
        }
        ready.await(3, TimeUnit.SECONDS)
        if (p2p == null || channel == null) {
            log("direct: cannot join – P2P not initialised")
            return null
        }
        // Let the framework settle after removeGroup
        nap(1100)

        val cfg = try {
            if (Build.VERSION.SDK_INT >= 29) {
                // Preferred modern path: match the SoftAP-style group created by createGroup
                val b = WifiP2pConfig.Builder()
                    .setNetworkName(c.ssid)
                    .setPassphrase(c.pass)
                if (c.owner.isNotEmpty()) {
                    try {
                        b.setDeviceAddress(MacAddress.fromString(c.owner))
                    } catch (e: Exception) {
                        log("direct: bad owner MAC '${c.owner}': ${e.message}")
                    }
                }
                b.build()
            } else {
                // Classic path (API < 29)
                WifiP2pConfig().apply {
                    deviceAddress = c.owner
                    wps.setup = WpsInfo.PBC
                    // Prefer the other side to be GO when we are the joiner
                    groupOwnerIntent = 0
                }
            }
        } catch (e: Exception) {
            log("direct: bad config ${e.javaClass.simpleName}: ${e.message}")
            return null
        }

        log("direct: connecting to group '${c.ssid}' owner=${c.owner.ifEmpty { "(none)" }}")

        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var nextConnect = 0L
        var nextQuery = 0L
        var connectAttempts = 0
        while (!aborted() && SystemClock.elapsedRealtime() < deadline) {
            if (infoLatch.await(300, TimeUnit.MILLISECONDS)) break
            val now = SystemClock.elapsedRealtime()
            if (now >= nextConnect) {
                nextConnect = now + 6500
                connectAttempts++
                main.post {
                    try {
                        val m = p2p
                        val ch = channel
                        if (m != null && ch != null) {
                            log("direct: connect() attempt $connectAttempts")
                            m.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() {
                                    log("direct: connect() accepted by framework (waiting for groupFormed)")
                                }
                                override fun onFailure(reason: Int) {
                                    log("direct: connect() failed → ${p2pReason(reason)}")
                                    // On BUSY or ERROR, force another cleanup then retry sooner
                                    if (reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR) {
                                        m.cancelConnect(ch, listen("retry-cancel"))
                                        m.removeGroup(ch, listen("retry-remove"))
                                    }
                                }
                            })
                        }
                    } catch (e: Exception) {
                        log("direct: connect threw ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
            if (now >= nextQuery) {
                nextQuery = now + 1400
                queryInfo()
            }
        }
        val ip = ownerIp.get()
        if (ip != null) {
            log("direct: joined group, owner IP $ip")
        } else {
            log("direct: could not join via P2P API after ${connectAttempts} connect attempts")
        }
        return ip
    }

    fun release() {
        try {
            val cb = specCb
            if (cb != null) cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {}
        specCb = null
        main.post {
            try {
                val r = rcv
                if (r != null) ctx.unregisterReceiver(r)
            } catch (_: Exception) {}
            rcv = null
            try {
                val m = p2p
                val ch = channel
                if (m != null && ch != null) {
                    m.cancelConnect(ch, listen("release-cancelConnect"))
                    m.removeGroup(ch, listen("release-removeGroup"))
                }
            } catch (_: Exception) {}
            p2p = null
            channel = null
        }
    }
}
