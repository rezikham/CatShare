package moe.reimu.catshare.services


import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BleSecurity
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.R
import moe.reimu.catshare.models.DeviceInfo
import moe.reimu.catshare.models.P2pInfo
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.JsonWithUnknownKeys
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ServiceState
import moe.reimu.catshare.utils.ShizukuUtils
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.checkBluetoothPermissions
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

class GattServerService : Service() {
    private lateinit var btManager: BluetoothManager
    private var btAdvertiser: BluetoothLeAdvertiser? = null

    private var advertisingSet: AdvertisingSet? = null

    private val localDeviceInfoLock = Object()
    private var localDeviceInfo = DeviceInfo(
        0, BleSecurity.getEncodedPublicKey(), "02:00:00:00:00:00", BuildConfig.VERSION_CODE,
        supportsReceiverGo = true,
        supportsAuth = true
    )
    private var localDeviceStatusBytes = Json.encodeToString(localDeviceInfo).toByteArray()

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ServiceState.ACTION_QUERY_RECEIVER_STATE -> {
                    context.sendBroadcast(ServiceState.getUpdateIntent(true))
                }

                ServiceState.ACTION_STOP_SERVICE -> {
                    Log.i(GattServerService.TAG, "Received ACTION_STOP_SERVICE")
                    stopSelf()
                }
            }
        }
    }
    private var internalReceiverRegistered = false

    private val advSetCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(
            advertisingSet: AdvertisingSet?, txPower: Int, status: Int
        ) {
            if (status == ADVERTISE_SUCCESS) {
                this@GattServerService.advertisingSet = advertisingSet
            } else {
                Log.e(TAG, "Advertising failed: $status")
            }
        }
    }

    private var gattServer: BluetoothGattServer? = null
    private var advertiseWhenReady = false

    @SuppressLint("MissingPermission")
    private val gattServerCallback = object : BluetoothGattServerCallback() {
        private val preparedWrites = ConcurrentHashMap<BluetoothDevice, MutableMap<Int, ByteArray>>()

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (service.uuid != BleUtils.SERVICE_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Failed to add GATT service: status=$status")
                stopSelf()
                return
            }
            if (advertiseWhenReady) {
                advertiseWhenReady = false
                startAdvertising()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                preparedWrites.remove(device)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val chunks = preparedWrites.remove(device)
            if (!execute) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                return
            }
            var assembled: ByteArray? = null
            if (chunks != null && chunks.isNotEmpty()) {
                var total = 0
                var offset = 0
                var contiguous = true
                for (chunkOffset in chunks.keys.sorted()) {
                    if (chunkOffset != offset) { contiguous = false; break }
                    val chunk = chunks[chunkOffset]!!
                    offset += chunk.size
                    total += chunk.size
                }
                if (contiguous && total in 1..MAX_HANDSHAKE_BYTES) {
                    val out = ByteArray(total)
                    var pos = 0
                    for (chunkOffset in chunks.keys.sorted()) {
                        val chunk = chunks[chunkOffset]!!
                        System.arraycopy(chunk, 0, out, pos, chunk.size)
                        pos += chunk.size
                    }
                    assembled = out
                }
            }
            if (assembled == null) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                handleP2pData(assembled)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid != BleUtils.CHAR_STATUS_UUID) {
                gattServer?.sendResponse(device, requestId, 257, 0, null)
                return
            }

            val data = synchronized(localDeviceInfoLock) {
                if (offset < localDeviceStatusBytes.size) {
                    localDeviceStatusBytes.copyOfRange(offset, localDeviceStatusBytes.size)
                } else {
                    null
                }
            }

            gattServer?.sendResponse(device, requestId, 0, 0, data)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (characteristic.uuid != BleUtils.CHAR_P2P_UUID) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, 257, 0, null)
                }
                return
            }

            if (preparedWrite) {
                if (offset < 0 || value.isEmpty() || offset + value.size > MAX_HANDSHAKE_BYTES) {
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
                    }
                    return
                }
                val chunks = preparedWrites.getOrPut(device) { mutableMapOf() }
                chunks[offset] = value.copyOf()
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                return
            }
            if (value.isEmpty() || value.size > MAX_HANDSHAKE_BYTES) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
                }
                return
            }

            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            handleP2pData(value)
        }
    }

    private fun handleP2pData(data: ByteArray) {
        try {
            val incoming: P2pInfo = JsonWithUnknownKeys.decodeFromString(data.decodeToString())
            if (incoming.v != 2) {
                Log.w(TAG, "Rejecting legacy unauthenticated P2P handshake (update sender)")
                return
            }
            val ecKey = incoming.key
                ?: throw IllegalArgumentException("P2P handshake missing public key")
            val cipher = BleSecurity.deriveSessionKey(ecKey)
            val bundle = cipher.decrypt(
                incoming.enc ?: throw IllegalArgumentException("missing encrypted bundle")
            )
            val parts = bundle.split("\n")
            if (parts.size != 5) throw IllegalArgumentException("malformed handshake bundle")
            val (ssid, psk, mac, auth, certFp) = parts
            if (ssid.isEmpty() || psk.isEmpty() || auth.length < 32 || certFp.length != 64) {
                throw IllegalArgumentException("invalid auth credentials")
            }
            val p2pInfo = P2pInfo(
                id = BleUtils.getSenderId(),
                ssid = ssid,
                psk = psk,
                mac = mac,
                port = incoming.port,
                key = null,
                catShare = BuildConfig.VERSION_CODE,
                freq = incoming.freq,
                lanIp = incoming.lanIp,
                receiverGo = incoming.receiverGo,
                auth = auth,
                certFp = certFp,
                v = 2,
            )
            startService(P2pReceiverService.getIntent(this@GattServerService, p2pInfo))
        } catch (e: Throwable) {
            Log.w(TAG, "Ignoring malformed P2P handshake", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        BleSecurity.rotateKeyPair()
        synchronized(localDeviceInfoLock) {
            localDeviceInfo = localDeviceInfo.copy(
                key = BleSecurity.getEncodedPublicKey(),
                supportsAuth = true,
            )
            localDeviceStatusBytes = Json.encodeToString(localDeviceInfo).toByteArray()
        }

        if (!checkBluetoothPermissions()) {
            stopSelf()
            return
        }

        try {
            btManager = getSystemService(BluetoothManager::class.java)
            val btAdapter = btManager.adapter
            if (btAdapter == null || !btAdapter.isEnabled) {
                throw IllegalStateException("Bluetooth not enabled")
            }
            btAdvertiser = btAdapter.bluetoothLeAdvertiser
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize BT", e)
            NotificationUtils.showBluetoothToast(this)
            stopSelf()
            return
        }

        try {
            startForeground(
                NotificationUtils.GATT_SERVER_FG_ID,
                createNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException) {
                Log.e(TAG, "Service startup not allowed", e)
            } else {
                Log.e(TAG, "Service startup failed", e)
            }
            stopSelf()
            return
        }

        ShizukuUtils.getMacAddress(this, "p2p0") {
            if (it != null) {
                updateMacAddress(it)
            }
        }

        startAdv()

        registerInternalBroadcastReceiver(internalReceiver, IntentFilter().apply {
            addAction(ServiceState.ACTION_QUERY_RECEIVER_STATE)
            addAction(ServiceState.ACTION_STOP_SERVICE)
        })
        internalReceiverRegistered = true
        sendBroadcast(ServiceState.getUpdateIntent(true))
    }

    private fun createNotification(): Notification {
        val pi = PendingIntent.getBroadcast(
            this,
            0,
            ServiceState.getStopIntent(),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NotificationUtils.RECEIVER_FG_CHAN_ID)
            .setSmallIcon(R.drawable.ic_bluetooth_searching)
            .setContentTitle(getString(R.string.noti_receiver_title))
            .setContentText(getString(R.string.discoverable_desc))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(R.drawable.ic_close, getString(R.string.stop), pi)
            .build()
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    fun startAdv() {
        // Register the GATT service first and advertise only after onServiceAdded,
        // so a fast peer can never connect before the service exists.
        if (gattServer != null) {
            startAdvertising()
            return
        }
        try {
            val server = btManager.openGattServer(this, gattServerCallback)
            gattServer = server
            advertiseWhenReady = true
            if (!server.addService(buildGattService())) {
                Log.e(TAG, "addService rejected")
                advertiseWhenReady = false
                stopSelf()
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Got SecurityException when setting up GATT", e)
            stopSelf()
        }
    }

    private fun startAdvertising() {
        val advertiser = btAdvertiser ?: return

        // The service-data UUID encodes 5 GHz capability (high byte) and the
        // manufacturer brand id (low byte), e.g. 0000011e for Xiaomi. Official
        // 互传联盟 apps decode it to show the sender's brand instead of "unknown".
        val manufacturerId = AppSettings(this@GattServerService).manufacturerId and 0xff
        val serviceDataUuid = String.format(
            "0000%02x%02x-0000-1000-8000-00805f9b34fb",
            1,
            manufacturerId,
        )
        val advData = AdvertiseData.Builder().apply {
            addServiceUuid(ParcelUuid(BleUtils.ADV_SERVICE_UUID))
            addServiceData(
                ParcelUuid.fromString(serviceDataUuid),
                Arrays.copyOfRange(BleUtils.RANDOM_DATA, 0, 6)
            )
        }.build()
        val scanRespData = AdvertiseData.Builder().apply {
            val data = ByteArray(27)
            System.arraycopy(ByteArray(8), 0, data, 0, 8)
            System.arraycopy(BleUtils.RANDOM_DATA, 0, data, 8, 2)

            val name = AppSettings(this@GattServerService).deviceName
            var nameBytes = name.toByteArray(Charsets.UTF_8)
            if (nameBytes.size > 15) {
                var str = String(nameBytes.copyOf(15), Charsets.UTF_8)
                var length = str.length - 1

                // Scan backwards for char boundary
                while (length >= 0 && !name.startsWith(str)) {
                    str = str.substring(0, length)
                    length -= 1
                }

                nameBytes = (str + "\t").toByteArray(Charsets.UTF_8)
            }
            System.arraycopy(nameBytes, 0, data, 10, min(nameBytes.size, 16))

            data[26] = 1

            addServiceData(ParcelUuid.fromString("0000ffff-0000-1000-8000-00805f9b34fb"), data)
        }.build()

        val params = AdvertisingSetParameters.Builder().apply {
            setLegacyMode(true)
            setConnectable(true)
            setScannable(true)
            setInterval(160)
            setTxPowerLevel(1)
        }.build()

        try {
            advertiser.startAdvertisingSet(
                params, advData, scanRespData, null, null, 0, 0, advSetCallback
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "Got SecurityException when trying to advertise", e)
            stopSelf()
        }
    }

    private fun buildGattService(): BluetoothGattService {
        val svc = BluetoothGattService(
            BleUtils.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        svc.addCharacteristic(
            BluetoothGattCharacteristic(BleUtils.CHAR_STATUS_UUID, 10, 17)
        )
        svc.addCharacteristic(
            BluetoothGattCharacteristic(BleUtils.CHAR_P2P_UUID, 10, 17)
        )
        return svc
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        if (internalReceiverRegistered) {
            unregisterReceiver(internalReceiver)
        }
        sendBroadcast(ServiceState.getUpdateIntent(false))

        try {
            advertisingSet?.run {
                btAdvertiser?.stopAdvertisingSet(advSetCallback)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop advertising", e)
        }
        advertisingSet = null


        try {
            gattServer?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop GATT server", e)
        }
        gattServer = null
    }

    private fun setGoFreqInternal(freq: Int?) {
        synchronized(localDeviceInfoLock) {
            localDeviceInfo = localDeviceInfo.copy(goFreq = freq)
            localDeviceStatusBytes = Json.encodeToString(localDeviceInfo).toByteArray()
        }
    }

    private fun updateMacAddress(mac: String) {
        Log.i(TAG, "Updating local MAC address to $mac")
        synchronized(localDeviceInfoLock) {
            localDeviceInfo = localDeviceInfo.copy(
                mac = mac,
                catShare = BuildConfig.VERSION_CODE,
            )
            localDeviceStatusBytes = Json.encodeToString(localDeviceInfo).toByteArray()
        }
    }

    companion object {
        private const val MAX_HANDSHAKE_BYTES = 64 * 1024
        @Volatile
        private var instance: GattServerService? = null

        /** Publish the actual Wi-Fi Direct frequency so the Linux sender can join it. */
        fun setGoFreq(freq: Int?) {
            instance?.setGoFreqInternal(freq)
        }

        fun getIntent(context: Context): Intent {
            return Intent(context, GattServerService::class.java)
        }

        fun start(context: Context) {
            context.startService(getIntent(context))
        }

        fun stop(context: Context) {
            context.stopService(getIntent(context))
        }
    }
}