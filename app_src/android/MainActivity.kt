package com.touchshare.touchshare

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private var sink: EventChannel.EventSink? = null
    private var engine: CustomNfcEngine? = null
    private var transfer: TransferManager? = null
    private val ui = Handler(Looper.getMainLooper())
    private var pendingPerm: MethodChannel.Result? = null
    private var pendingPick: MethodChannel.Result? = null
    private var picked: List<FileItem> = emptyList()
    private val permCode = 4711
    private val pickCode = 4712

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger

        EventChannel(messenger, "touchshare/events").setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    sink = events
                }

                override fun onCancel(arguments: Any?) {
                    sink = null
                }
            }
        )

        MethodChannel(messenger, "touchshare/control").setMethodCallHandler { call, result ->
            when (call.method) {
                "requestPermissions" -> requestPerms(result)
                "start" -> {
                    val wantUltra = call.argument<Boolean>("ultrasound") ?: true
                    val role = call.argument<Int>("role") ?: 0
                    engine?.stop()
                    val e = CustomNfcEngine(this) { m -> sink?.success(m) }
                    engine = e
                    val micOk = granted(Manifest.permission.RECORD_AUDIO)
                    val res = e.start(wantUltra && micOk, role)
                    transfer?.cancel()
                    transfer = null
                    if (role == 1) {
                        val t = TransferManager(this, { engine }) { m -> ui.post { sink?.success(m) } }
                        transfer = t
                        val psm = t.prepareSender()
                        if (psm > 0) {
                            e.setPsm(psm)
                        } else {
                            sink?.success(
                                mapOf(
                                    "type" to "state", "key" to "bt", "ok" to false,
                                    "msg" to "Bluetooth link not available"
                                )
                            )
                        }
                    }
                    if (wantUltra && !micOk) {
                        sink?.success(
                            mapOf(
                                "type" to "state", "key" to "mic", "ok" to false,
                                "msg" to "Microphone permission denied - ultrasound off"
                            )
                        )
                    }
                    if (Build.VERSION.SDK_INT < 33 && !locationOn()) {
                        sink?.success(
                            mapOf(
                                "type" to "state", "key" to "loc", "ok" to false,
                                "msg" to "Location is OFF – Android 10-12 needs Location ON for Bluetooth LE and Wi-Fi Direct (even if you never use GPS)"
                            )
                        )
                    }
                    result.success(res)
                }
                "stopTouch" -> {
                    engine?.stop()
                    engine = null
                    result.success(true)
                }
                "manualTap" -> {
                    engine?.manualTap()
                    result.success(true)
                }
                "setConnect" -> {
                    engine?.setConnectFlag(call.argument<Boolean>("on") ?: false)
                    result.success(true)
                }
                "pickFiles" -> {
                    if (pendingPick != null) {
                        result.error("BUSY", "File picker already open", null)
                    } else {
                        pendingPick = result
                        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        @Suppress("DEPRECATION")
                        startActivityForResult(i, pickCode)
                    }
                }
                "beginSend" -> {
                    val t = transfer
                    if (picked.isEmpty() || t == null) {
                        result.error("NOFILES", "No files selected", null)
                    } else {
                        t.startSend(picked, Build.MODEL ?: "Android")
                        result.success(true)
                    }
                }
                "beginReceive" -> {
                    val peerId = call.argument<String>("peerId")
                    if (peerId == null) {
                        result.error("NOPEER", "No device", null)
                    } else {
                        transfer?.cancel()
                        val t = TransferManager(this, { engine }) { m -> ui.post { sink?.success(m) } }
                        transfer = t
                        t.startReceive(peerId)
                        result.success(true)
                    }
                }
                "openSettings" -> {
                    try {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                        )
                    } catch (_: Exception) {}
                    result.success(true)
                }
                "respondOffer" -> {
                    transfer?.respond(call.argument<Boolean>("accept") ?: false)
                    result.success(true)
                }
                "cancelTransfer" -> {
                    transfer?.cancel()
                    transfer = null
                    result.success(true)
                }
                "keepScreenOn" -> {
                    val on = call.argument<Boolean>("on") ?: false
                    runOnUiThread {
                        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    result.success(true)
                }
                "openUri" -> {
                    val uri = call.argument<String>("uri")
                    val mime = call.argument<String>("mime") ?: "*/*"
                    if (uri == null) {
                        result.success(false)
                    } else {
                        try {
                            val i = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(Uri.parse(uri), mime)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(i)
                            result.success(true)
                        } catch (e: ActivityNotFoundException) {
                            result.success(false)
                        }
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    // ---------- permissions ----------
    private fun granted(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requiredPerms(): List<String> {
        val l = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            l.add(Manifest.permission.BLUETOOTH_SCAN)
            l.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            l.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+ uses NEARBY_WIFI_DEVICES for Wi-Fi Direct / LocalOnlyHotspot discovery
            l.add("android.permission.NEARBY_WIFI_DEVICES")
        } else {
            // Android 10–12 require location for Wi-Fi Direct peer discovery and some hotspot ops
            l.add(Manifest.permission.ACCESS_FINE_LOCATION)
            l.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        return l
    }

    private fun requestPerms(result: MethodChannel.Result) {
        val missing = (requiredPerms() + Manifest.permission.RECORD_AUDIO).filter { !granted(it) }
        if (missing.isEmpty()) {
            result.success(true)
            return
        }
        if (pendingPerm != null) {
            result.success(false)
            return
        }
        pendingPerm = result
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), permCode)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permCode) {
            val r = pendingPerm
            pendingPerm = null
            r?.success(requiredPerms().all { granted(it) })
        }
    }

    // ---------- file picking ----------
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != pickCode) return
        val r = pendingPick ?: return
        pendingPick = null
        if (resultCode != RESULT_OK || data == null) {
            r.success(emptyList<Map<String, Any?>>())
            return
        }
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else {
            data.data?.let { uris.add(it) }
        }
        val items = uris.mapNotNull { describe(it) }
        picked = items
        r.success(items.map { mapOf("name" to it.name, "size" to it.size, "mime" to it.mime) })
    }

    private fun describe(uri: Uri): FileItem? {
        var name = "file"
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) {}
        if (size < 0) {
            try {
                contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
            } catch (_: Exception) {}
        }
        if (size < 0) return null
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        return FileItem(uri, name, size, mime)
    }

    private fun locationOn(): Boolean {
        return try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (Build.VERSION.SDK_INT >= 28) {
                lm.isLocationEnabled
            } else {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        } catch (e: Exception) {
            true
        }
    }

    override fun onDestroy() {
        engine?.stop()
        engine = null
        transfer?.cancel()
        transfer = null
        super.onDestroy()
    }
}
