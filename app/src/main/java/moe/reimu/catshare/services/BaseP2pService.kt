package moe.reimu.catshare.services

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import moe.reimu.catshare.utils.getReceiverFlags


abstract class BaseP2pService : Service() {
    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.d("BaseP2pService", "Action: ${intent.action}")
            onP2pBroadcast(intent)
        }
    }
    private var p2pReceiverRegistered = false

    private val intentFilter = IntentFilter().apply {
        addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
    }

    protected lateinit var p2pManager: WifiP2pManager
    protected lateinit var p2pChannel: WifiP2pManager.Channel

    private var transferWakeLock: PowerManager.WakeLock? = null
    private var transferWifiLock: WifiManager.WifiLock? = null

    /**
     * Keep the CPU and Wi-Fi radio active during P2P setup and transfer. With
     * the screen off Android otherwise suspends Wi-Fi Direct so the GO beacon
     * disappears or the phone cannot answer the client's link-local connect.
     */
    @Suppress("DEPRECATION")
    protected fun acquireRadioLocks() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            val wake = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "catshare:p2p-transfer"
            )
            wake?.acquire(2 * 60 * 60 * 1000L)
            transferWakeLock = wake
        } catch (e: Throwable) {
            Log.w("BaseP2pService", "Could not acquire wake lock", e)
        }
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val wifi = wm?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, "catshare:p2p-transfer"
            )
            wifi?.setReferenceCounted(false)
            wifi?.acquire()
            transferWifiLock = wifi
        } catch (e: Throwable) {
            Log.w("BaseP2pService", "Could not acquire Wi-Fi lock", e)
        }
    }

    protected fun releaseRadioLocks() {
        try {
            transferWifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        transferWifiLock = null
        try {
            transferWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        transferWakeLock = null
    }

    protected abstract fun onP2pBroadcast(intent: Intent)

    override fun onCreate() {
        super.onCreate()

        registerReceiver(p2pReceiver, intentFilter, getReceiverFlags())
        p2pReceiverRegistered = true

        p2pManager = getSystemService(WifiP2pManager::class.java)
        p2pChannel = p2pManager.initialize(this, mainLooper, null)
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseRadioLocks()
        if (p2pReceiverRegistered) {
            unregisterReceiver(p2pReceiver)
        }
    }
}