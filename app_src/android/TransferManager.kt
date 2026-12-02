package com.touchshare.touchshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.ContentValues
import android.content.Context
import android.net.Network
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.min

data class FileItem(val uri: Uri, val name: String, val size: Long, val mime: String)

private class Meta(val name: String, val size: Long, val mime: String)

/** An error whose message is safe to show to the user as-is. */
private class UserMsg(msg: String) : IOException(msg)

/** A byte pipe to the other device: TCP over Wi-Fi, or an L2CAP channel over Bluetooth LE. */
private class Link(
    val inp: InputStream,
    val out: OutputStream,
    val kind: String,
    private val closer: () -> Unit
) {
    fun close() {
        try { closer() } catch (_: Exception) {}
    }
}

private class ChunkedOut(private val o: OutputStream, private val chunk: Int) : OutputStream() {
    override fun write(b: Int) {
        o.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var p = off
        var r = len
        while (r > 0) {
            val n = min(r, chunk)
            o.write(b, p, n)
            p += n
            r -= n
        }
    }

    override fun flush() {
        o.flush()
    }

    override fun close() {
        o.close()
    }
}

/** One buffered, framed channel over a Link. The SAME Chan must be used for everything read/written on that link. */
private class Chan(val link: Link) {
    val inp = DataInputStream(BufferedInputStream(link.inp, 65536))
    val out = DataOutputStream(BufferedOutputStream(link.out, 65536))
    val kind: String get() = link.kind
}

private sealed class Ev {
    class Tcp(val chan: Chan) : Ev()
    class Result(val seq: Int, val ok: Boolean, val reason: String) : Ev()
    object BtReady : Ev()
    object BtClosed : Ev()
}

/**
 * Transfer flow (modelled on how Xender-style apps work, with Bluetooth replacing the QR code):
 *
 *  1. Bluetooth LE L2CAP control link   receiver -> sender (found through the touch)
 *  2. Sender sends the offer; receiver accepts
 *  3. Sender builds a Wi-Fi network and sends its REAL name/password over the Bluetooth link:
 *        main mode:      Android local-only hotspot      (receiver joins; one "Connect" prompt)
 *        first fallback: Wi-Fi Direct group
 *  4. Receiver joins, opens TCP to the sender's local server (authenticated by a one-time token)
 *  5. Files stream over TCP. If both Wi-Fi methods fail, files go over the Bluetooth link instead.
 *  Every file ends with CRC32 + an ack from the receiver (carrying the reason if it failed).
 */
@SuppressLint("MissingPermission")
class TransferManager(
    private val ctx: Context,
    private val engineOf: () -> CustomNfcEngine?,
    private val emit: (Map<String, Any?>) -> Unit
) {
    companion object {
        const val MAGIC = 0x54534832
        const val STALL_MS = 60000L
    }

    private val offerQueue = LinkedBlockingQueue<Boolean>()
    private val btQueue = LinkedBlockingQueue<BluetoothSocket>()

    @Volatile private var cancelled = false
    @Volatile private var finished = false
    @Volatile private var stalled = false
    @Volatile private var lastIo = 0L
    @Volatile private var l2capServer: BluetoothServerSocket? = null
    @Volatile private var tcpServer: ServerSocket? = null
    @Volatile private var btLink: Link? = null
    @Volatile private var dataLink: Link? = null
    @Volatile private var hotspot: HotspotHost? = null
    @Volatile private var direct: DirectHost? = null
    @Volatile private var joiner: WifiJoiner? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var worker: Thread? = null
    private var startTime = 0L
    private var lastProgress = 0L
    private var via = ""

    // ---------- helpers ----------
    private fun log(s: String) {
        emit(mapOf("type" to "log", "line" to s))
    }

    private fun stage(code: String, msg: String) {
        log("stage: $code")
        emit(mapOf("type" to "stage", "code" to code, "msg" to msg))
    }

    private fun nap(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun finishOk(m: Map<String, Any?>) {
        if (finished) return
        finished = true
        emit(m)
    }

    private fun finishError(msg: String) {
        if (finished) return
        finished = true
        emit(mapOf("type" to "error", "msg" to msg))
    }

    private fun failWith(e: Exception) {
        if (cancelled) return
        log("error: ${e.javaClass.simpleName}: ${e.message}")
        val msg = when {
            e is UserMsg -> e.message ?: "Something went wrong."
            stalled -> "The connection stalled. Keep the phones close together and try again."
            else -> "The connection was interrupted. Keep the phones close together and try again."
        }
        finishError(msg)
    }

    private fun checkCancel() {
        if (cancelled) throw UserMsg("Cancelled")
    }

    private fun wifiOn(): Boolean {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return wm?.isWifiEnabled == true
    }

    private fun begin() {
        cancelled = false
        finished = false
        stalled = false
        offerQueue.clear()
        startTime = now()
        lastProgress = 0L
        lastIo = now()
        via = ""
    }

    private fun progress(done: Long, total: Long, file: String, idx: Int, count: Int, force: Boolean = false) {
        val t = now()
        lastIo = t
        if (!force && t - lastProgress < 150) return
        lastProgress = t
        val secs = max(1L, t - startTime).toDouble() / 1000.0
        emit(
            mapOf(
                "type" to "progress", "done" to done, "total" to total, "file" to file,
                "idx" to idx, "count" to count, "speed" to (done / secs), "via" to via
            )
        )
    }

    private fun sanitize(n: String): String {
        val c = n.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trimStart('.')
        if (c.isEmpty()) return "file"
        if (c.length <= 120) return c
        // too long: shorten the base name but keep the extension so the file still opens
        val dot = c.lastIndexOf('.')
        val ext = if (dot > 0 && c.length - dot <= 12) c.substring(dot) else ""
        return c.substring(0, 120 - ext.length) + ext
    }

    private fun startWatchdog(link: Link) {
        lastIo = now()
        Thread {
            try {
                while (!finished && !cancelled) {
                    Thread.sleep(2000)
                    if (now() - lastIo > STALL_MS) {
                        log("watchdog: no data for ${STALL_MS / 1000}s, closing link")
                        stalled = true
                        link.close()
                        break
                    }
                }
            } catch (_: InterruptedException) {
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    // ---------- public control ----------
    fun respond(accept: Boolean) {
        offerQueue.offer(accept)
    }

    fun cancel() {
        cancelled = true
        offerQueue.offer(false)
        cleanup()
    }

    private fun closeTcpServer() {
        try { tcpServer?.close() } catch (_: Exception) {}
    }

    private fun cleanup() {
        try { btLink?.close() } catch (_: Exception) {}
        try { dataLink?.close() } catch (_: Exception) {}
        try { l2capServer?.close() } catch (_: Exception) {}
        closeTcpServer()
        try { hotspot?.stop() } catch (_: Exception) {}
        try { direct?.stop() } catch (_: Exception) {}
        try { joiner?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
    }

    private fun acquireWifiLock() {
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "TouchShare")
            l.setReferenceCounted(false)
            l.acquire()
            wifiLock = l
        } catch (e: Exception) {
            log("wifi lock unavailable: ${e.javaClass.simpleName}")
        }
    }

    // ---------- Bluetooth link ----------
    private fun makeBtLink(bs: BluetoothSocket): Link {
        val mtu = try { bs.maxTransmitPacketSize } catch (e: Exception) { 512 }
        val chunk = max(64, min(mtu, 1024))
        log("bluetooth link up, chunk=$chunk")
        return Link(bs.inputStream, ChunkedOut(bs.outputStream, chunk), "Bluetooth") { bs.close() }
    }

    /** Sender: start listening for the receiver's Bluetooth connection. Returns the PSM to advertise, or -1. */
    fun prepareSender(): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return try {
            val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val ss = mgr.adapter.listenUsingInsecureL2capChannel()
            l2capServer = ss
            Thread {
                try {
                    val bs = ss.accept()
                    btQueue.offer(bs)
                } catch (e: Exception) {
                    log("bluetooth listener ended: ${e.message}")
                }
            }.also {
                it.isDaemon = true
                it.start()
            }
            log("bluetooth listener ready, psm=${ss.psm}")
            ss.psm
        } catch (e: Exception) {
            log("bluetooth listener failed: ${e.javaClass.simpleName} ${e.message}")
            -1
        }
    }

    private fun connectBt(peerId: String): Link {
        if (Build.VERSION.SDK_INT < 29) throw UserMsg("This needs Android 10 or newer.")
        val deadline = now() + 30000
        while (!cancelled && now() < deadline) {
            val inf = engineOf()?.lookup(peerId)
            if (inf == null || inf.psm <= 0) {
                nap(400)
                continue
            }
            try {
                val bs = inf.device.createInsecureL2capChannel(inf.psm)
                try {
                    bs.connect()
                } catch (e: IOException) {
                    try { bs.close() } catch (_: Exception) {}
                    throw e
                }
                return makeBtLink(bs)
            } catch (e: IOException) {
                log("bluetooth connect failed: ${e.message}")
                nap(700)
            }
        }
        checkCancel()
        throw UserMsg("Couldn't reach the other phone. Make sure Bluetooth is on, then touch the phones together again.")
    }

    // =====================================================================
    // SENDER
    // =====================================================================
    fun startSend(files: List<FileItem>, deviceName: String) {
        begin()
        worker = Thread {
            try {
                senderMain(files, deviceName)
            } catch (e: Exception) {
                failWith(e)
            } finally {
                nap(400)
                cleanup()
            }
        }.also { it.start() }
    }

    private fun senderMain(files: List<FileItem>, deviceName: String) {
        stage("connecting", "Connecting to the other phone...")
        val bs = btQueue.poll(60, TimeUnit.SECONDS)
            ?: throw UserMsg("The other phone didn't connect. Touch the two phones together again.")
        checkCancel()
        val bt = Chan(makeBtLink(bs))
        btLink = bt.link
        engineOf()?.stop() // free the radio: no more scanning/advertising during the transfer

        val token = ByteArray(8)
        SecureRandom().nextBytes(token)
        bt.out.writeInt(MAGIC)
        bt.out.write(token)
        bt.out.writeUTF(deviceName)
        bt.out.writeInt(files.size)
        for (f in files) {
            bt.out.writeUTF(f.name)
            bt.out.writeLong(f.size)
            bt.out.writeUTF(f.mime)
        }
        bt.out.flush()
        stage("waiting", "Waiting for the other phone to accept...")
        if (bt.inp.readByte().toInt() != 1) {
            finishOk(mapOf("type" to "declined"))
            return
        }
        val peerWifi = bt.inp.readByte().toInt() == 1
        log("accepted; receiver wifi=$peerWifi")
        checkCancel()

        val chan: Chan = if (peerWifi) upgradeToWifi(bt, token) else switchToBluetooth(bt, null)
        runSender(chan, files)
    }

    private fun startReaderThread(bt: Chan, events: LinkedBlockingQueue<Ev>) {
        Thread {
            try {
                while (true) {
                    val t = bt.inp.readByte().toInt()
                    if (t == 1) {
                        val seq = bt.inp.readInt()
                        val ok = bt.inp.readByte().toInt() == 1
                        val reason = bt.inp.readUTF()
                        events.offer(Ev.Result(seq, ok, reason))
                    } else if (t == 2) {
                        events.offer(Ev.BtReady)
                        return@Thread
                    } else {
                        events.offer(Ev.BtClosed)
                        return@Thread
                    }
                }
            } catch (e: Exception) {
                events.offer(Ev.BtClosed)
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun startAcceptThread(srv: ServerSocket, token: ByteArray, events: LinkedBlockingQueue<Ev>) {
        Thread {
            try {
                while (!srv.isClosed) {
                    val s = srv.accept()
                    try {
                        s.soTimeout = 8000
                        val ins = s.getInputStream()
                        val tok = ByteArray(8)
                        var got = 0
                        while (got < 8) {
                            val n = ins.read(tok, got, 8 - got)
                            if (n < 0) throw IOException("closed before token")
                            got += n
                        }
                        if (!tok.contentEquals(token)) throw IOException("wrong token")
                        s.soTimeout = 120000
                        s.tcpNoDelay = true
                        log("wifi client connected")
                        events.offer(Ev.Tcp(Chan(Link(ins, s.getOutputStream(), "Wi-Fi") { s.close() })))
                    } catch (e: Exception) {
                        log("wifi client rejected: ${e.message}")
                        try { s.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun upgradeToWifi(bt: Chan, token: ByteArray): Chan {
        val events = LinkedBlockingQueue<Ev>()
        val srv = ServerSocket(0)
        tcpServer = srv
        val port = srv.localPort
        startAcceptThread(srv, token, events)
        startReaderThread(bt, events)

        var chosen: Chan? = null
        var seq = 0
        loop@ for (method in listOf("hotspot", "direct")) {
            checkCancel()
            stage("wifi", "Setting up a fast connection...")
            val creds: Creds? = try {
                if (method == "hotspot") {
                    log("upgradeToWifi: starting LocalOnlyHotspot")
                    val h = HotspotHost(ctx, this::log)
                    hotspot = h
                    h.start(12000)
                } else {
                    log("upgradeToWifi: starting Wi-Fi Direct group (createGroup)")
                    val d = DirectHost(ctx, this::log)
                    direct = d
                    d.start(18000)
                }
            } catch (e: Exception) {
                log("$method: start error ${e.javaClass.simpleName} ${e.message}")
                null
            }
            if (creds == null) {
                log("$method: not available")
                if (method == "hotspot") hotspot?.stop() else direct?.stop()
                continue@loop
            }
            nap(1000)
            val full = creds.copy(ips = localIpv4s())
            seq++
            val o = bt.out
            o.writeByte(1)
            o.writeInt(seq)
            o.writeUTF(method)
            o.writeUTF(full.ssid)
            o.writeUTF(full.pass)
            o.writeUTF(full.owner)
            o.writeInt(full.ips.size)
            for (ip in full.ips) o.writeUTF(ip)
            o.writeInt(port)
            o.flush()
            log("$method: offered network '${full.ssid}', addresses ${full.ips}, port $port")
            stage("wifi", "Waiting for the other phone to join...")
            val end = now() + (if (method == "hotspot") 45000L else 60000L)
            wait@ while (true) {
                checkCancel()
                if (now() > end) {
                    log("$method: timed out")
                    break@wait
                }
                val ev = events.poll(500, TimeUnit.MILLISECONDS) ?: continue@wait
                if (ev is Ev.Tcp) {
                    chosen = ev.chan
                    break@loop
                } else if (ev is Ev.Result) {
                    if (ev.seq == seq && !ev.ok) {
                        log("$method: other phone could not join (${ev.reason})")
                        break@wait
                    }
                } else if (ev is Ev.BtClosed) {
                    throw UserMsg("The other phone disconnected.")
                }
            }
            if (method == "hotspot") hotspot?.stop() else direct?.stop()
        }

        val tcp = chosen
        if (tcp != null) {
            btLink?.close()
            closeTcpServer()
            return tcp
        }
        return switchToBluetooth(bt, events)
    }

    private fun switchToBluetooth(bt: Chan, events: LinkedBlockingQueue<Ev>?): Chan {
        stage("bluetooth", "Using Bluetooth (slower)...")
        log("falling back to bluetooth data")
        bt.out.writeByte(2)
        bt.out.flush()
        if (events != null) {
            val end = now() + 15000
            while (true) {
                checkCancel()
                val ev = events.poll(500, TimeUnit.MILLISECONDS)
                if (ev is Ev.BtReady) break
                if (ev is Ev.BtClosed) throw UserMsg("The other phone disconnected.")
                if (now() > end) throw UserMsg("The Bluetooth connection was lost.")
            }
        } else {
            // no reader thread was started (receiver has no Wi-Fi): receiver answers with 2 directly
            val t = bt.inp.readByte().toInt()
            if (t != 2) throw UserMsg("Unexpected reply from the other phone.")
        }
        closeTcpServer()
        return bt
    }

    private fun runSender(chan: Chan, files: List<FileItem>) {
        via = chan.kind
        dataLink = chan.link
        if (chan.kind == "Wi-Fi") acquireWifiLock()
        stage("transfer", "Sending...")
        startWatchdog(chan.link)
        val out = chan.out
        val inp = chan.inp
        val total = files.sumOf { it.size }
        var sent = 0L
        startTime = now()
        val buf = ByteArray(64 * 1024)
        for ((i, f) in files.withIndex()) {
            val crc = CRC32()
            val ins = ctx.contentResolver.openInputStream(f.uri)
                ?: throw UserMsg("Couldn't open \"${f.name}\". It may have been moved or deleted.")
            ins.use {
                var remaining = f.size
                while (remaining > 0) {
                    checkCancel()
                    val n = it.read(buf, 0, min(buf.size.toLong(), remaining).toInt())
                    if (n < 0) throw UserMsg("Couldn't read \"${f.name}\".")
                    out.write(buf, 0, n)
                    crc.update(buf, 0, n)
                    remaining -= n
                    sent += n
                    progress(sent, total, f.name, i + 1, files.size)
                }
            }
            out.writeLong(crc.value)
            out.flush()
            val b = inp.readByte().toInt()
            if (b != 1) {
                val msg = try { inp.readUTF() } catch (e: Exception) { "code $b" }
                throw UserMsg("The other phone couldn't save \"${f.name}\": $msg")
            }
            lastIo = now()
        }
        progress(sent, total, "", files.size, files.size, true)
        finishOk(mapOf("type" to "done", "role" to "send", "count" to files.size, "bytes" to total, "via" to via))
    }

    // =====================================================================
    // RECEIVER
    // =====================================================================
    fun startReceive(peerId: String) {
        begin()
        worker = Thread {
            try {
                receiverMain(peerId)
            } catch (e: Exception) {
                failWith(e)
            } finally {
                nap(400)
                cleanup()
            }
        }.also { it.start() }
    }

    private fun receiverMain(peerId: String) {
        stage("connecting", "Connecting to the other phone...")
        val bt = Chan(connectBt(peerId))
        btLink = bt.link
        engineOf()?.stop()
        val inp = bt.inp
        val out = bt.out

        if (inp.readInt() != MAGIC) throw UserMsg("The other phone has a different version of the app. Update both phones.")
        val token = ByteArray(8)
        inp.readFully(token)
        val from = inp.readUTF()
        val count = inp.readInt()
        if (count < 1 || count > 1000) throw UserMsg("The other phone sent an invalid request.")
        val metas = ArrayList<Meta>()
        var total = 0L
        for (i in 0 until count) {
            val n = sanitize(inp.readUTF())
            val sz = inp.readLong()
            val mt = inp.readUTF().ifEmpty { "application/octet-stream" }
            if (sz < 0) throw UserMsg("The other phone sent an invalid request.")
            metas.add(Meta(n, sz, mt))
            total += sz
        }
        emit(
            mapOf(
                "type" to "offer", "from" to from, "total" to total,
                "files" to metas.map { mapOf("name" to it.name, "size" to it.size, "mime" to it.mime) }
            )
        )
        val accepted = offerQueue.poll(120, TimeUnit.SECONDS) ?: false
        checkCancel()
        out.writeByte(if (accepted) 1 else 0)
        out.writeByte(if (wifiOn()) 1 else 0)
        out.flush()
        if (!accepted) {
            finishOk(mapOf("type" to "declined"))
            return
        }
        stage("wifi", "Setting up a fast connection...")

        var chosen: Chan? = null
        while (chosen == null) {
            checkCancel()
            val t = inp.readByte().toInt()
            if (t == 1) {
                val seq = inp.readInt()
                val method = inp.readUTF()
                val ssid = inp.readUTF()
                val pass = inp.readUTF()
                val owner = inp.readUTF()
                val n = inp.readInt()
                if (n < 0 || n > 32) throw UserMsg("Unexpected message from the other phone.")
                val ips = ArrayList<String>()
                for (i in 0 until n) ips.add(inp.readUTF())
                val port = inp.readInt()
                log("offered $method network '$ssid'")
                val link: Link? = try {
                    attemptWifi(Creds(method, ssid, pass, owner, ips), port, token)
                } catch (e: Exception) {
                    if (cancelled) throw e
                    log("join attempt error: ${e.javaClass.simpleName} ${e.message}")
                    null
                }
                try {
                    out.writeByte(1)
                    out.writeInt(seq)
                    out.writeByte(if (link != null) 1 else 0)
                    out.writeUTF(if (link != null) "" else "could not join")
                    out.flush()
                } catch (e: Exception) {
                    if (link == null) throw e
                }
                if (link != null) {
                    chosen = Chan(link)
                    btLink?.close()
                }
            } else if (t == 2) {
                stage("bluetooth", "Using Bluetooth (slower)...")
                out.writeByte(2)
                out.flush()
                chosen = bt
            } else {
                throw UserMsg("Unexpected message from the other phone.")
            }
        }
        val chan: Chan = chosen ?: throw UserMsg("Connection failed.")
        runReceiver(chan, metas, total)
    }

    private fun attemptWifi(c: Creds, port: Int, token: ByteArray): Link? {
        if (!wifiOn()) {
            log("wifi is off on this phone")
            return null
        }
        try { joiner?.release() } catch (_: Exception) {}
        val j = WifiJoiner(ctx, this::log) { cancelled }
        joiner = j
        if (c.method == "direct") {
            stage("wifi", "Joining the fast connection...")
            log("attemptWifi: trying P2P API join for direct group '${c.ssid}'")
            val ip = j.joinDirectApi(c, 14000)
            if (ip != null) {
                val l = connectTcp(null, listOf(ip) + c.ips, port, token, 8000)
                if (l != null) return l
                log("attemptWifi: P2P joined but TCP to $ip failed, falling through to specifier")
            } else {
                log("attemptWifi: P2P API join failed, falling through to WifiNetworkSpecifier")
            }
        }
        checkCancel()
        stage("prompt", "If your phone asks to join a Wi-Fi network, tap Connect.")
        log("attemptWifi: requestNetwork for method=${c.method} SSID='${c.ssid}'")
        val net = j.joinSpecifier(c.ssid, c.pass, 28000)
        if (net == null) {
            j.release()
            return null
        }
        val hosts = ArrayList<String>()
        val gw = j.gateway(net)
        if (gw != null) hosts.add(gw)
        hosts.addAll(c.ips)
        if (c.method == "direct") hosts.add("192.168.49.1")
        val link = connectTcp(net, hosts.distinct(), port, token, 10000)
        if (link == null) j.release()
        return link
    }

    private fun connectTcp(net: Network?, hosts: List<String>, port: Int, token: ByteArray, timeoutMs: Long): Link? {
        val deadline = now() + timeoutMs
        while (!cancelled && now() < deadline) {
            for (h in hosts) {
                val s: Socket = if (net != null) net.socketFactory.createSocket() else Socket()
                try {
                    s.connect(InetSocketAddress(h, port), 2500)
                    s.tcpNoDelay = true
                    val o = s.getOutputStream()
                    o.write(token)
                    o.flush()
                    s.soTimeout = 120000
                    log("connected to $h:$port")
                    return Link(s.getInputStream(), o, "Wi-Fi") { s.close() }
                } catch (e: IOException) {
                    try { s.close() } catch (_: Exception) {}
                }
            }
            nap(500)
        }
        log("could not reach ${hosts} port $port")
        return null
    }

    private fun createItem(name: String, mime: String): Uri {
        val (collection, rel) = when {
            mime.startsWith("image/") -> Pair(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/TouchShare")
            mime.startsWith("video/") -> Pair(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/TouchShare")
            mime.startsWith("audio/") -> Pair(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "Music/TouchShare")
            else -> Pair(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Download/TouchShare")
        }
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(collection, v)
            ?: throw UserMsg("Couldn't create \"$name\" on this phone. Is the storage full?")
    }

    private fun runReceiver(chan: Chan, metas: List<Meta>, total: Long) {
        via = chan.kind
        dataLink = chan.link
        if (chan.kind == "Wi-Fi") acquireWifiLock()
        stage("transfer", "Receiving...")
        startWatchdog(chan.link)
        val inp = chan.inp
        val out = chan.out
        startTime = now()
        val resolver = ctx.contentResolver
        val saved = ArrayList<Map<String, Any?>>()
        val buf = ByteArray(64 * 1024)
        var received = 0L
        try {
            for ((i, m) in metas.withIndex()) {
                val uri = createItem(m.name, m.mime)
                var ok = false
                try {
                    val crc = CRC32()
                    val os = resolver.openOutputStream(uri) ?: throw UserMsg("Couldn't write \"${m.name}\".")
                    os.use {
                        var remaining = m.size
                        while (remaining > 0) {
                            checkCancel()
                            val n = inp.read(buf, 0, min(buf.size.toLong(), remaining).toInt())
                            if (n < 0) throw IOException("link closed during ${m.name}")
                            it.write(buf, 0, n)
                            crc.update(buf, 0, n)
                            remaining -= n
                            received += n
                            progress(received, total, m.name, i + 1, metas.size)
                        }
                    }
                    val theirs = inp.readLong()
                    if (theirs != crc.value) throw UserMsg("\"${m.name}\" arrived damaged. Please try again.")
                    val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, v, null, null)
                    ok = true
                } finally {
                    if (!ok) {
                        try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                    }
                }
                saved.add(mapOf("name" to m.name, "size" to m.size, "mime" to m.mime, "uri" to uri.toString()))
                out.writeByte(1)
                out.flush()
            }
        } catch (e: Exception) {
            try {
                out.writeByte(0)
                out.writeUTF((e.message ?: "error").take(200))
                out.flush()
            } catch (_: Exception) {}
            throw e
        }
        progress(received, total, "", metas.size, metas.size, true)
        finishOk(mapOf("type" to "done", "role" to "receive", "files" to saved, "via" to via))
    }
}
