package moe.reimu.catshare.providers

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.Process
import android.os.SystemClock
import android.util.Log
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.ScannedDevice
import moe.reimu.catshare.utils.parseAllianceResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only discovery endpoint for the optional LSPosed sharesheet module:
 * call `scan` to start a short low-latency 互传联盟 BLE scan, then call `devices`
 * to get a JSON array of fresh receivers. Not used on unrooted devices.
 */
class NearbyProvider : ContentProvider() {
    private data class Seen(val device: ScannedDevice, val at: Long)

    private val lock = Any()
    private val devices = LinkedHashMap<String, Seen>()
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var handler: Handler? = null
    private var stopScan: Runnable? = null
    private var lastScanAt = 0L

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (!callerAllowed()) {
            Log.w(TAG, "Rejected nearby discovery call from unauthorized uid ${Binder.getCallingUid()}")
            return Bundle.EMPTY
        }
        return when (method) {
            "scan" -> {
                val now = SystemClock.elapsedRealtime()
                synchronized(lock) {
                    if (now - lastScanAt >= MIN_SCAN_INTERVAL_MS) {
                        lastScanAt = now
                        startScan()
                    }
                }
                Bundle.EMPTY
            }
            "devices" -> Bundle().apply { putString("json", devicesJson()) }
            else -> Bundle.EMPTY
        }
    }

    private fun callerAllowed(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val pm = context?.packageManager ?: return false
        val pkgs = pm.getPackagesForUid(uid) ?: return false
        for (pkg in pkgs) {
            if (pkg == "com.android.intentresolver" || pkg == "com.google.android.intentresolver") {
                val ai = try {
                    pm.getApplicationInfo(pkg, 0)
                } catch (_: Throwable) {
                    null
                } ?: continue
                if ((ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0) return true
            }
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        val ctx = context?.applicationContext ?: return
        val main = Handler(Looper.getMainLooper())
        synchronized(lock) {
            stopScanLocked()
            devices.clear()
            val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
            if (!adapter.isEnabled) return
            val bleScanner = adapter.bluetoothLeScanner ?: return
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val parsed = parseAllianceResult(result) ?: return
                    synchronized(lock) {
                        devices[parsed.address] = Seen(parsed, SystemClock.elapsedRealtime())
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    Log.w(TAG, "Nearby scan failed: $errorCode")
                }
            }
            val filters = listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(BleUtils.ADV_SERVICE_UUID))
                    .build()
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            try {
                bleScanner.startScan(filters, settings, cb)
                scanner = bleScanner
                callback = cb
                handler = main
                val stop = Runnable { stopScanLocked() }
                stopScan = stop
                main.postDelayed(stop, SCAN_DURATION_MS)
            } catch (e: Throwable) {
                Log.w(TAG, "Cannot start nearby scan", e)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanLocked() {
        stopScan?.let { handler?.removeCallbacks(it) }
        stopScan = null
        val cb = callback
        val sc = scanner
        callback = null
        scanner = null
        if (cb != null && sc != null) {
            try {
                sc.stopScan(cb)
            } catch (e: Throwable) {
                Log.w(TAG, "Cannot stop nearby scan", e)
            }
        }
    }

    private fun devicesJson(): String {
        val now = SystemClock.elapsedRealtime()
        val arr = JSONArray()
        synchronized(lock) {
            val cutoff = now - FRESH_MS
            devices.entries.removeIf { it.value.at < cutoff }
            for ((_, seen) in devices) {
                val d = seen.device
                val o = JSONObject()
                    .put("name", d.name)
                    .put("address", d.address)
                    .put("senderId", d.senderId)
                    .put("brand", d.brand ?: JSONObject.NULL)
                    .put("supports5Ghz", d.supports5Ghz)
                if (d.homeFreq != null) o.put("homeFreq", d.homeFreq)
                arr.put(o)
            }
        }
        return arr.toString()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = "application/json"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private const val TAG = "NearbyProvider"
        private const val SCAN_DURATION_MS = 8_000L
        private const val FRESH_MS = 5_000L
        private const val MIN_SCAN_INTERVAL_MS = 500L
    }
}
