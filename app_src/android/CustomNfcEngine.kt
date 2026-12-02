package com.touchshare.touchshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class PeerInfo(val device: BluetoothDevice, val psm: Int, val mac: String?)

/**
 * Custom NFC radio layer.
 *  - BLE advertising: 9-byte service-data packet (UUID 0xFEED)
 *      [0]=version 1, [1..4]=device id, [5]=type (1 phone / 2 tablet),
 *      [6]=capabilities, [7]=tap counter, [8]=reserved
 *  - BLE scanning: reports peers + RSSI to Dart
 *  - Accelerometer tap detection (bumps the tap counter -> re-advertises)
 *  - 19 kHz ultrasound beep on tap + Goertzel listener
 * All decision logic lives in Dart.
 */
@SuppressLint("MissingPermission")
class CustomNfcEngine(
    private val ctx: Context,
    private val sinkEmit: (Map<String, Any?>) -> Unit
) : SensorEventListener {

    companion object {
        val SERVICE_UUID: ParcelUuid = ParcelUuid.fromString("0000FEED-0000-1000-8000-00805F9B34FB")
        const val TONE_HZ = 19000.0
        const val SR = 44100
    }

    private val main = Handler(Looper.getMainLooper())
    private val myId = ByteArray(4).also { SecureRandom().nextBytes(it) }
    private val isTablet = ctx.resources.configuration.smallestScreenWidthDp >= 600

    @Volatile private var running = false
    @Volatile private var stopped = false
    @Volatile private var muteUntil = 0L
    private var ultraEnabled = false
    private var tapSeq = 0
    private var lastTapMs = 0L
    @Volatile private var role = 0
    @Volatile private var connectFlag = false
    @Volatile private var psm = 0
    @Volatile private var p2pMac: ByteArray? = null
    private val peerInfo = ConcurrentHashMap<String, PeerInfo>()
    private val lastPeerEmit = ConcurrentHashMap<String, Long>()

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var advCallback: AdvertiseCallback? = null
    private var advRunnable: Runnable? = null
    private var sensorManager: SensorManager? = null
    private var audioRecord: AudioRecord? = null

    // ---------- helpers ----------
    private fun emit(m: Map<String, Any?>) {
        main.post { if (!stopped) sinkEmit(m) }
    }

    private fun state(key: String, ok: Boolean, msg: String) {
        emit(mapOf("type" to "state", "key" to key, "ok" to ok, "msg" to msg))
    }

    private fun fail(msg: String): Map<String, Any?> = mapOf("ok" to false, "error" to msg)

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02X".format(it) }

    // ---------- lifecycle ----------
    fun start(wantUltra: Boolean, startRole: Int): Map<String, Any?> {
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter ?: return fail("This device has no Bluetooth.")
        if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            return fail("This device has no Bluetooth Low Energy.")
        }
        if (!adapter.isEnabled) return fail("Bluetooth is off. Turn it on, then tap Retry.")

        scanner = adapter.bluetoothLeScanner
        advertiser = adapter.bluetoothLeAdvertiser
        if (scanner == null) return fail("Bluetooth scanner unavailable. Toggle Bluetooth and retry.")

        role = startRole
        stopped = false
        running = true
        startScan()
        if (advertiser == null) {
            state("adv", false, "BLE advertising not supported - this device cannot be seen by the other one")
        } else {
            startAdvertising()
        }
        startSensors()
        if (wantUltra) startUltrasound()

        return mapOf(
            "ok" to true,
            "isTablet" to isTablet,
            "id" to hex(myId),
            "advertising" to (advertiser != null)
        )
    }

    fun stop() {
        running = false
        advRunnable?.let { main.removeCallbacks(it) }
        stopped = true
        try { scanner?.stopScan(scanCb) } catch (_: Exception) {}
        try { advCallback?.let { advertiser?.stopAdvertising(it) } } catch (_: Exception) {}
        try { sensorManager?.unregisterListener(this) } catch (_: Exception) {}
        // audio thread releases the AudioRecord itself once `running` is false
    }

    fun setConnectFlag(on: Boolean) {
        connectFlag = on
        main.post { if (running) restartAdvertising() }
    }

    fun setPsm(v: Int) {
        psm = v
        main.post { if (running) restartAdvertising() }
    }

    fun setP2pMac(mac: String) {
        try {
            val parts = mac.split(":")
            if (parts.size == 6) {
                p2pMac = ByteArray(6) { parts[it].toInt(16).toByte() }
                main.post { if (running) restartAdvertising() }
            }
        } catch (_: Exception) {}
    }

    fun lookup(id: String): PeerInfo? = peerInfo[id]

    fun manualTap() {
        main.post { if (running) onTap(0.0) }
    }

    // ---------- BLE advertising ----------
    private fun payload(): ByteArray {
        val b = ByteArray(17)
        b[0] = 0x01
        for (i in 0 until 4) b[1 + i] = myId[i]
        b[5] = (if (isTablet) 2 else 1).toByte()
        b[6] = (0x03 or (if (ultraEnabled) 0x04 else 0x00)).toByte()
        b[7] = (tapSeq and 0xFF).toByte()
        b[8] = (role or (if (connectFlag) 0x80 else 0)).toByte()
        val p = psm
        b[9] = ((p shr 8) and 0xFF).toByte()
        b[10] = (p and 0xFF).toByte()
        val m = p2pMac
        if (m != null && m.size == 6) {
            for (i in 0 until 6) b[11 + i] = m[i]
        }
        return b
    }

    private fun startAdvertising() {
        val adv = advertiser ?: return
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                state("adv", true, "Advertising")
            }

            override fun onStartFailure(errorCode: Int) {
                state("adv", false, "Advertising failed (code $errorCode)")
            }
        }
        advCallback = cb
        try {
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build()
            val data = AdvertiseData.Builder()
                .addServiceData(SERVICE_UUID, payload())
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build()
            adv.startAdvertising(settings, data, cb)
        } catch (e: Exception) {
            state("adv", false, "Advertising error: ${e.message}")
        }
    }

    private fun restartAdvertising() {
        val adv = advertiser ?: return
        advRunnable?.let { main.removeCallbacks(it) }
        try { advCallback?.let { adv.stopAdvertising(it) } } catch (_: Exception) {}
        advCallback = null
        val r = Runnable { if (running) startAdvertising() }
        advRunnable = r
        main.postDelayed(r, 80)
    }

    // ---------- BLE scanning ----------
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            handleResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { handleResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            state("scan", false, "Scan failed (code $errorCode)")
        }
    }

    private fun handleResult(result: ScanResult?) {
        if (!running || result == null) return
        val sd = result.scanRecord?.getServiceData(SERVICE_UUID) ?: return
        if (sd.size < 9 || sd[0].toInt() != 1) return
        val id = sd.copyOfRange(1, 5)
        if (id.contentEquals(myId)) return
        var pPsm = 0
        var pMac: String? = null
        if (sd.size >= 17) {
            pPsm = ((sd[9].toInt() and 0xFF) shl 8) or (sd[10].toInt() and 0xFF)
            val mb = sd.copyOfRange(11, 17)
            if (mb.any { it.toInt() != 0 }) pMac = mb.joinToString(":") { "%02x".format(it) }
        }
        val idHex = hex(id)
        peerInfo[idHex] = PeerInfo(result.device, pPsm, pMac)
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - (lastPeerEmit[idHex] ?: 0L) < 120) return
        lastPeerEmit[idHex] = nowMs
        emit(
            mapOf(
                "type" to "peer",
                "id" to idHex,
                "rssi" to result.rssi,
                "devType" to (sd[5].toInt() and 0xFF),
                "caps" to (sd[6].toInt() and 0xFF),
                "tapSeq" to (sd[7].toInt() and 0xFF),
                "role" to (sd[8].toInt() and 0xFF)
            )
        )
    }

    private fun startScan() {
        val sc = scanner ?: return
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build()
            sc.startScan(null, settings, scanCb)
            state("scan", true, "Scanning")
        } catch (e: Exception) {
            state("scan", false, "Scan error: ${e.message}")
        }
    }

    // ---------- tap detection ----------
    private fun startSensors() {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val acc = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || acc == null) {
            state("accel", false, "No accelerometer - use ultrasound or Simulate tap")
            return
        }
        sensorManager = sm
        try {
            sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_FASTEST)
            state("accel", true, "Tap sensor ready")
        } catch (e: Exception) {
            state("accel", false, "Accelerometer error: ${e.message}")
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val ev = event ?: return
        if (!running || ev.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val x = ev.values[0]
        val y = ev.values[1]
        val z = ev.values[2]
        val dev = abs(sqrt(x * x + y * y + z * z) - 9.81f)
        val threshold = if (isTablet) 4.5f else 8.0f
        if (dev > threshold) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTapMs > 400) {
                lastTapMs = now
                onTap(dev.toDouble())
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun onTap(magnitude: Double) {
        tapSeq = (tapSeq + 1) and 0xFF
        restartAdvertising()
        emit(mapOf("type" to "tap", "magnitude" to magnitude))
        if (ultraEnabled) {
            main.postDelayed({ playTone() }, (0..450).random().toLong())
        }
    }

    // ---------- ultrasound ----------
    private fun playTone() {
        if (!running) return
        Thread {
            try {
                val n = (SR * 0.3).toInt()
                val ramp = (SR * 0.01).toInt()
                val buf = ShortArray(n)
                for (i in 0 until n) {
                    val env = when {
                        i < ramp -> i.toDouble() / ramp
                        i > n - ramp -> (n - i).toDouble() / ramp
                        else -> 1.0
                    }
                    buf[i] = (sin(2.0 * PI * TONE_HZ * i / SR) * env * 28000).toInt().toShort()
                }
                muteUntil = SystemClock.elapsedRealtime() + 450
                @Suppress("DEPRECATION")
                val track = AudioTrack(
                    AudioManager.STREAM_MUSIC, SR,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    n * 2, AudioTrack.MODE_STATIC
                )
                track.write(buf, 0, n)
                track.play()
                Thread.sleep(400)
                track.stop()
                track.release()
            } catch (e: Exception) {
                state("mic", false, "Ultrasound output error: ${e.message}")
            }
        }.start()
    }

    private fun goertzel(x: DoubleArray, n: Int, freq: Double): Double {
        val k = 2.0 * cos(2.0 * PI * freq / SR)
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until n) {
            val s = x[i] + k * s1 - s2
            s2 = s1
            s1 = s
        }
        return (s1 * s1 + s2 * s2 - k * s1 * s2) / (n.toDouble() * n)
    }

    private fun startUltrasound() {
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val frame = 2048
        if (minBuf <= 0) {
            state("mic", false, "Microphone not available")
            return
        }
        val rec: AudioRecord? = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SR,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, frame * 4)
            )
        } catch (e: Exception) {
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            try { rec?.release() } catch (_: Exception) {}
            state("mic", false, "Microphone not available")
            return
        }
        try {
            rec.startRecording()
        } catch (e: Exception) {
            try { rec.release() } catch (_: Exception) {}
            state("mic", false, "Microphone error: ${e.message}")
            return
        }
        audioRecord = rec
        ultraEnabled = true
        state("mic", true, "Listening for 19 kHz")
        restartAdvertising() // refresh capability bits

        Thread {
            val pcm = ShortArray(frame)
            val x = DoubleArray(frame)
            var hits = 0
            var frames = 0
            var lastEmit = 0L
            try {
                while (running) {
                    val n = rec.read(pcm, 0, frame)
                    if (n < 0) break
                    if (n < 256) continue
                    val now = SystemClock.elapsedRealtime()
                    if (now < muteUntil) {
                        hits = 0
                        continue
                    }
                    for (i in 0 until n) {
                        val w = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))
                        x[i] = (pcm[i] / 32768.0) * w
                    }
                    val p19 = goertzel(x, n, TONE_HZ)
                    val pLo = goertzel(x, n, 17000.0)
                    val pHi = goertzel(x, n, 21000.0)
                    val side = (pLo + pHi) / 2.0
                    val tone = p19 > 1e-6 && p19 > 10.0 * side
                    hits = if (tone) hits + 1 else 0
                    frames++
                    if (frames % 4 == 0) {
                        val level = (sqrt(p19) / 0.01).coerceIn(0.0, 1.0)
                        emit(mapOf("type" to "level", "level" to level))
                    }
                    if (hits >= 2 && now - lastEmit > 600) {
                        lastEmit = now
                        emit(mapOf("type" to "ultra", "detected" to true))
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
            }
        }.start()
    }
}
