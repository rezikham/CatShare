package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Binder
import android.text.format.Formatter
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BleSecurity
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.exceptions.CancelledByUserException
import moe.reimu.catshare.MyApplication
import moe.reimu.catshare.R
import moe.reimu.catshare.exceptions.ExceptionWithMessage
import moe.reimu.catshare.models.DeviceInfo
import moe.reimu.catshare.models.P2pInfo
import moe.reimu.catshare.LogShareActivity
import moe.reimu.catshare.TransferActivity
import moe.reimu.catshare.models.TaskInfo
import moe.reimu.catshare.models.TransferPhase
import moe.reimu.catshare.models.WebSocketMessage
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.DeviceUtils
import moe.reimu.catshare.utils.TransferLog
import moe.reimu.catshare.utils.TransferMonitor
import moe.reimu.catshare.utils.JsonWithUnknownKeys
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ShizukuUtils
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.awaitWithTimeout
import moe.reimu.catshare.utils.createGroupSuspend
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import moe.reimu.catshare.utils.removeGroupSuspend
import moe.reimu.catshare.utils.requestGroupInfo
import moe.reimu.catshare.utils.withTimeoutReason
import no.nordicsemi.android.kotlin.ble.client.main.callback.ClientBleGatt
import no.nordicsemi.android.kotlin.ble.core.RealServerDevice
import no.nordicsemi.android.kotlin.ble.core.data.util.DataByteArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.Duration
import java.util.concurrent.TimeoutException
import java.util.zip.ZipEntry
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Deflater
import java.util.zip.ZipOutputStream
import kotlin.random.Random

private val ALREADY_COMPRESSED_EXTENSIONS = setOf(
    "zip", "apk", "7z", "rar", "gz", "tgz", "xz", "bz2", "zst",
    "jpg", "jpeg", "png", "webp", "gif", "heic", "avif",
    "mp4", "mkv", "mov", "webm", "avi", "mp3", "m4a", "aac", "flac", "ogg", "opus",
    "docx", "xlsx", "pptx"
)

private fun isAlreadyCompressed(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in ALREADY_COMPRESSED_EXTENSIONS

internal fun Throwable.userMessage(context: Context, fallback: String): String = when (this) {
    is ExceptionWithMessage -> getMessage(context)
    is CancelledByUserException -> context.getString(
        if (isRemote) R.string.cancelled_by_user_remote else R.string.cancelled_by_user_local
    )
    else -> fallback
}

/** Home-Wi-Fi IPv4 address of the phone, used only for an optional direct-LAN path. */
private fun localLanIpv4(): String? {
    return try {
        for (iface in NetworkInterface.getNetworkInterfaces()) {
            if (!iface.isUp || iface.isLoopback || !iface.name.startsWith("wlan")) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    return addr.hostAddress
                }
            }
        }
        null
    } catch (_: Throwable) {
        null
    }
}

private fun parseIpv4(s: String): IntArray? {
    val parts = s.trim().split('.')
    if (parts.size != 4) return null
    val out = IntArray(4)
    for (i in 0..3) {
        val v = parts[i].toIntOrNull() ?: return null
        if (v !in 0..255) return null
        out[i] = v
    }
    return out
}

/** True when both IPv4 addresses are distinct hosts in the same /24. */
private fun sameSubnet24(a: String, b: String): Boolean {
    val pa = parseIpv4(a) ?: return false
    val pb = parseIpv4(b) ?: return false
    return pa[0] == pb[0] && pa[1] == pb[1] && pa[2] == pb[2] &&
        pa[3] != pb[3] && pa[0] != 127
}

/** Frequencies that already failed as GO operating channels in this app process. */
private val failedGroupFreqs = ConcurrentHashMap.newKeySet<Int>()

class P2pSenderService : BaseP2pService() {
    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): P2pSenderService = this@P2pSenderService
    }

    override fun onBind(intent: Intent) = binder

    private var groupInfoFuture = CompletableDeferred<WifiP2pGroup>()

    private val currentTaskLock = Object()
    private var currentJob: Job? = null
    private var curreentTaskId: Int? = null
    private var internalReceiverRegistered = false

    private lateinit var notificationManager: NotificationManagerCompat

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_CANCEL_SENDING -> {
                    cancel(intent.getIntExtra("taskId", -1))
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        notificationManager = NotificationManagerCompat.from(this)

        registerInternalBroadcastReceiver(internalReceiver, IntentFilter().apply {
            addAction(ACTION_CANCEL_SENDING)
        })
        internalReceiverRegistered = true
    }

    @Suppress("DEPRECATION")
    override fun onP2pBroadcast(intent: Intent) {
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val connInfo = intent.getParcelableExtra<WifiP2pInfo>(
                    WifiP2pManager.EXTRA_WIFI_P2P_INFO
                )!!
                val group = intent.getParcelableExtra<WifiP2pGroup>(
                    WifiP2pManager.EXTRA_WIFI_P2P_GROUP
                )

                if (group != null) {
                    groupInfoFuture.complete(group)
                }

                Log.d(P2pSenderService.TAG, "P2P info: $connInfo, P2P group: $group")
            }

            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                val peers =
                    intent.getParcelableExtra<WifiP2pDeviceList>(WifiP2pManager.EXTRA_P2P_DEVICE_LIST)!!
                Log.d(P2pSenderService.TAG, "P2P peers: $peers")
            }

            WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                val device =
                    intent.getParcelableExtra<WifiP2pDevice>(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)!!
                Log.d(P2pSenderService.TAG, "Local P2P device: $device")
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun runTask(task: TaskInfo) = coroutineScope {
        val taskIdStr = task.id.toString()
        var totalSize = 0L
        var fileCount = 0
        var mimeType: String? = null

        for (fi in task.files) {
            totalSize += fi.size
            fileCount += 1

            if (mimeType == null) {
                mimeType = fi.mimeType
            } else if (mimeType != fi.mimeType) {
                mimeType = "*/*"
            }
        }

        val settings = AppSettings(this@P2pSenderService)

        val taskObj =
            JSONObject()
                .put("taskId", taskIdStr)
                .put("id", taskIdStr)
                .put("senderId", BleUtils.getSenderId())
                .put("senderName", settings.deviceName)
                .put("fileName", task.files.first().name)
                .put("mimeType", mimeType)
                .put("fileCount", fileCount)
                .put("totalSize", totalSize)

        val sharedTextContent = if (task.files.size == 1 && task.files[0].textContent != null) {
            val tc = task.files[0].textContent
            taskObj.put("catShareText", tc)
            tc
        } else {
            null
        }

        val authToken = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        var senderCertFp = ""
        val websocketConnectFuture = CompletableDeferred<Unit>()
        val handshakeCompleteFuture = CompletableDeferred<Unit>()
        val transferStartFuture = CompletableDeferred<Unit>()
        val statusFuture = CompletableDeferred<Pair<Int, String>>()
        val transferCompleteFuture = CompletableDeferred<Unit>()
        val wsCloseFuture = CompletableDeferred<Unit>()
        var ownedGroup: WifiP2pGroup? = null

        val httpServer = embeddedServer(Netty, configure = {
            val keyStore = buildKeyStore {
                certificate("sampleAlias") {
                    password = "foobar"
                    domains = listOf("127.0.0.1", "0.0.0.0", "localhost")
                }
            }
            val certBytes = keyStore.getCertificate("sampleAlias").encoded
            senderCertFp = java.security.MessageDigest.getInstance("SHA-256")
                .digest(certBytes).joinToString("") { "%02x".format(it) }

            sslConnector(keyStore = keyStore,
                keyAlias = "sampleAlias",
                keyStorePassword = { "123456".toCharArray() },
                privateKeyPassword = { "foobar".toCharArray() }) {
                port = 0
            }

            enableHttp2 = false
        }) {
            install(WebSockets)

            routing {
                webSocket("/websocket") {
                    if (call.request.queryParameters["auth"] != authToken) {
                        Log.w(TAG, "Rejected WS request with bad auth token")
                        call.respondText(
                            "Forbidden",
                            ContentType.Text.Plain,
                            HttpStatusCode.Forbidden
                        )
                        return@webSocket
                    }
                    Log.i(TAG, "Got WS request from ${call.request.local.remoteAddress}")
                    websocketConnectFuture.complete(Unit)

                    val versionNegotiationFuture = CompletableDeferred<Unit>()

                    launch {
                        try {
                            while (true) {
                                val rawMessage = incoming.receive() as? Frame.Text
                                    ?: throw IllegalArgumentException("Invalid frame type")
                                val message = WebSocketMessage.fromText(rawMessage.readText())
                                    ?: throw IllegalArgumentException("Failed to parse message")
                                Log.d(P2pSenderService.TAG, "Incoming message type=${message.type} name=${message.name}")

                                when (message.type) {
                                    "action" -> {
                                        if (message.name.contentEquals("status")) {
                                            val payload = message.payload ?: continue
                                            statusFuture.complete(
                                                Pair(
                                                    payload.optInt("type"),
                                                    payload.optString("reason")
                                                )
                                            )
                                        }

                                        val ackMsg = WebSocketMessage(
                                            "ack", message.id, message.name, null
                                        )
                                        send(Frame.Text(ackMsg.toText()))
                                    }

                                    "ack" -> {
                                        val isVn = message.name.contentEquals(
                                            ACTION_VERSION_NEGOTIATION, true
                                        )
                                        if (isVn) {
                                            versionNegotiationFuture.complete(Unit)
                                        }
                                    }
                                }
                            }
                        } catch (e: Throwable) {
                            Log.e(TAG, "WebSocket failed", e)
                            throw e
                        } finally {
                            outgoing.close()
                        }
                    }

                    send(
                        Frame.Text(
                            WebSocketMessage(
                                "action",
                                0,
                                "versionNegotiation",
                                JSONObject()
                                    .put("version", 1)
                                    .put("versions", listOf(1))
                            ).toText()
                        )
                    )
                    versionNegotiationFuture.await()
                    send(
                        Frame.Text(
                            WebSocketMessage(
                                "action", 1, "sendRequest", taskObj
                            ).toText()
                        )
                    )
                    handshakeCompleteFuture.complete(Unit)

                    wsCloseFuture.await()
                }

                get("/download") {
                    Log.i(TAG, "Got download request from ${call.request.local.remoteAddress}")
                    if (call.request.queryParameters["auth"] != authToken) {
                        call.respondText(
                            "Forbidden",
                            ContentType.Text.Plain,
                            HttpStatusCode.Forbidden
                        )
                        return@get
                    }
                    if (call.request.queryParameters["taskId"] != taskIdStr) {
                        call.respondText(
                            "Task ID not found",
                            ContentType.Text.Plain,
                            HttpStatusCode.NotFound
                        )
                        return@get
                    }
                    TransferMonitor.setPhase(TransferPhase.TRANSFERRING)
                    transferStartFuture.complete(Unit)

                    var processedSize = 0L
                    var lastProgressUpdate = 0L
                    var lastNotificationUpdate = System.nanoTime()
                    updateNotification(
                        createProgressNotification(task.id, task.device.name, totalSize, 0L)
                    )

                    call.respondOutputStream(ContentType.Application.Zip, HttpStatusCode.OK) {
                      try {
                        val cr = contentResolver
                        // ZipOutputStream emits many tiny deflate chunks; writing them
                        // straight to Ktor's output stream made the phone send small
                        // HTTP chunks/TLS records and capped transfers at ~4 MiB/s.
                        // A 1 MiB buffer coalesces them into few large writes.
                        BufferedOutputStream(this, 1024 * 1024).use { bos ->
                            ZipOutputStream(bos).use zipLoop@ { zo ->
                                if (sharedTextContent != null) {
                                    zo.putNextEntry(ZipEntry("0/sharedText.txt"))
                                    zo.write(sharedTextContent.toByteArray(Charsets.UTF_8))
                                    zo.closeEntry()
                                    return@zipLoop
                                }

                                val buffer = ByteArray(1024 * 1024 * 4)
                                var readNs = 0L
                                var writeNs = 0L
                                val sendStarted = System.currentTimeMillis()
                                for ((i, rf) in task.files.withIndex()) {
                                    cr.openInputStream(rf.uri)!!.use { ist ->
                                        if (isAlreadyCompressed(rf.name)) {
                                            zo.setLevel(Deflater.NO_COMPRESSION)
                                        } else {
                                            zo.setLevel(Deflater.DEFAULT_COMPRESSION)
                                        }
                                        zo.putNextEntry(ZipEntry("$i/${rf.name}"))

                                        while (true) {
                                            val tr = System.nanoTime()
                                            val readLen = ist.read(buffer)
                                            readNs += System.nanoTime() - tr
                                            if (readLen == -1) {
                                                break
                                            }
                                            val tw = System.nanoTime()
                                            zo.write(buffer, 0, readLen)
                                            writeNs += System.nanoTime() - tw
                                            processedSize += readLen.toLong()

                                            // Update the in-app progress screen smoothly.
                                            val now = System.nanoTime()
                                            if (now - lastProgressUpdate >= 100_000_000L) {
                                                TransferMonitor.updateProgress(
                                                    processedSize,
                                                    totalSize
                                                )
                                                lastProgressUpdate = now
                                                if (now - lastNotificationUpdate >= 1_000_000_000L) {
                                                    updateNotification(
                                                        createProgressNotification(
                                                            task.id,
                                                            task.device.name,
                                                            totalSize,
                                                            processedSize
                                                        )
                                                    )
                                                    lastNotificationUpdate = now
                                                }
                                            }
                                        }

                                        zo.closeEntry()
                                    }
                                }
                                val totalMs = System.currentTimeMillis() - sendStarted
                                Log.i(
                                    TAG,
                                    "SEND_TIMING bytes=$processedSize total_ms=$totalMs " +
                                        "read_ms=${readNs / 1_000_000} write_ms=${writeNs / 1_000_000} " +
                                        "mib_s=${processedSize / 1048576.0 / (totalMs.coerceAtLeast(1) / 1000.0)}"
                                )
                            }
                        }
                        transferCompleteFuture.complete(Unit)
                      } catch (e: Throwable) {
                        transferCompleteFuture.completeExceptionally(e)
                        throw e
                      }
                    }
                }
            }
        }

        try {
            httpServer.start()
            val serverPort = httpServer.engine.resolvedConnectors().first().port
            Log.d(TAG, "HTTP server listening on $serverPort")

            val ssid = "DIRECT-${DeviceUtils.getRandomChars(8)}"
            val psk = DeviceUtils.getRandomChars(8)
            val p2pMac = ShizukuUtils.getP2pDeviceAddress(
                this@P2pSenderService, p2pManager, p2pChannel
            ) ?: "02:00:00:00:00:00"
            Log.d(TAG, "Advertised local MAC address: $p2pMac")

            withTimeoutReason(
                Duration.ofSeconds(15),
                "BLE operations",
                R.string.error_bt_failed
            ) {
                var gBleClient: ClientBleGatt? = null
                try {
                    val bleClient = ClientBleGatt.connect(
                        this@P2pSenderService,
                        RealServerDevice(task.device.device),
                        this@withTimeoutReason,
                    )
                    gBleClient = bleClient

                    bleClient.requestMtu(512)
                    val services = bleClient.discoverServices()
                    val p2pService = services.findService(BleUtils.SERVICE_UUID)
                        ?: throw IllegalStateException("BLE service not found")
                    val deviceInfoChar =
                        p2pService.findCharacteristic(BleUtils.CHAR_STATUS_UUID)
                            ?: throw IllegalStateException("BLE device info char not found")
                    val p2pInfoChar = p2pService.findCharacteristic(BleUtils.CHAR_P2P_UUID)
                        ?: throw IllegalStateException("BLE P2P info char not found")
                    val rdInfo: DeviceInfo =
                        JsonWithUnknownKeys.decodeFromString(deviceInfoChar.read().value.decodeToString())
                    Log.i(TAG, "Remote device: $rdInfo")
                    if (!rdInfo.supportsAuth || rdInfo.key == null) {
                        throw IllegalStateException(
                            "Receiver does not support authenticated CatShare transfers; update it first"
                        )
                    }

                    // If the phone and the receiver share the home Wi-Fi subnet, skip
                    // Wi-Fi Direct entirely and transfer over the home network. This
                    // avoids both the P2P group (which can drop the phone's STA link)
                    // and the laptop's radio channel time-slicing.
                    val localIp = localLanIpv4()
                    // On Wi-Fi Direct-capable networks (T-Coffee) the AP-relayed LAN path
                    // measured slower than direct 5 GHz P2P because the AP forwards every
                    // packet twice; use LAN automatically only for 2.4 GHz-only receivers,
                    // or when the receiver explicitly requests it (catshare receive --lan).
                    val useLan = (rdInfo.preferLan || !task.device.supports5Ghz) &&
                        localIp != null && rdInfo.lanIp != null &&
                        sameSubnet24(localIp, rdInfo.lanIp)
                    Log.i(TAG, "local LAN IPv4=$localIp, receiver LAN IPv4=${rdInfo.lanIp}, useLan=$useLan")

                    var groupFreq: Int? = null
                    if (!useLan) {
                        val groupInfo = p2pManager.requestGroupInfo(p2pChannel)
                        if (groupInfo != null) {
                            throw IllegalStateException(
                                "Another Wi-Fi Direct group is already active: ${groupInfo.networkName}"
                            )
                        }

                        // Prefer the receiver's home channel so the laptop's single radio
                        // does not have to time-slice between two channels while the
                        // transfer runs. If the phone refuses that channel (e.g. DFS),
                        // fall back to the preferred band.
                        val band = if (task.device.supports5Ghz) {
                            WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                        } else {
                            WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                        }
                        fun newConfigBuilder() = WifiP2pConfig.Builder()
                            .setNetworkName(ssid)
                            .setPassphrase(psk)
                            .enablePersistentMode(false)
                        val attempts = mutableListOf<Pair<WifiP2pConfig, Int?>>()
                        task.device.homeFreq?.let { freq ->
                            // A frequency that already failed (e.g. DFS home channel) is
                            // skipped for the rest of this process lifetime to save setup time.
                            if (!failedGroupFreqs.contains(freq)) {
                                attempts += newConfigBuilder()
                                    .setGroupOperatingFrequency(freq).build() to freq
                            }
                        }
                        attempts += newConfigBuilder().setGroupOperatingBand(band).build() to null

                        var createdGroup: WifiP2pGroup? = null
                        var lastError: Throwable? = null
                        for ((config, requestedFreq) in attempts) {
                            try {
                                groupInfoFuture = CompletableDeferred()
                                p2pManager.createGroupSuspend(p2pChannel, config)
                                createdGroup = groupInfoFuture.awaitWithTimeout(
                                    Duration.ofSeconds(5),
                                    "Waiting for P2P group info",
                                    R.string.error_p2p_failed
                                )
                                Log.i(TAG, "Created P2P group on frequency ${createdGroup.frequency}")
                                break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                lastError = e
                                if (requestedFreq != null) failedGroupFreqs.add(requestedFreq)
                                Log.w(TAG, "P2P group creation with requested freq=$requestedFreq failed", e)
                                try {
                                    p2pManager.removeGroupSuspend(p2pChannel)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                        val activeGroup = createdGroup
                            ?: throw (lastError ?: IllegalStateException("Failed to create P2P group"))
                        ownedGroup = activeGroup
                        groupFreq = activeGroup.frequency.takeIf { it > 0 }
                    }

                    val cipher = BleSecurity.deriveSessionKey(rdInfo.key)
                    // Keep the whole GATT write within one ATT MTU: one encrypted
                    // bundle instead of five separately encrypted fields.
                    val bundle = "$ssid\n$psk\n$p2pMac\n$authToken\n$senderCertFp"
                    val newP2pInfo = P2pInfo(
                        id = BleUtils.getSenderId(),
                        key = BleSecurity.getEncodedPublicKey(),
                        port = serverPort,
                        catShare = BuildConfig.VERSION_CODE,
                        freq = groupFreq,
                        lanIp = if (useLan) localIp else null,
                        v = 2,
                        enc = cipher.encrypt(bundle),
                    )

                    p2pInfoChar.write(
                        DataByteArray(
                            Json.encodeToString(newP2pInfo).toByteArray()
                        )
                    )
                } finally {
                    gBleClient?.close()
                }
            }

            val transferJob = async {
                    websocketConnectFuture.awaitWithTimeout(
                        Duration.ofSeconds(30),
                        "Waiting for WS connect",
                        R.string.error_send_timeout_ws
                    )
                    handshakeCompleteFuture.awaitWithTimeout(
                        Duration.ofSeconds(5),
                        "Waiting for handshake",
                        R.string.error_send_timeout_handshake
                    )
                    transferStartFuture.awaitWithTimeout(
                        Duration.ofSeconds(30),
                        "Waiting for start transfer",
                        R.string.error_send_timeout_handshake
                    )
                    transferCompleteFuture.await()
                    // The zip writer can finish before the last buffered bytes
                    // actually reach the receiver, especially for multi-GB files;
                    // give the receiver's status confirmation enough time.
                    withTimeoutOrNull(30000L) {
                        statusFuture.await()
                    }
                }
                val status = select {
                    statusFuture.onAwait { it }
                    transferJob.onAwait { it }
                }

                if (status != null) {
                    if (status.first == 3 && status.second == "user refuse") {
                        throw CancelledByUserException(true)
                    }
                    if (status.first == 1) {
                        delay(1000)
                        transferJob.cancel()
                        return@coroutineScope
                    }
                    throw RuntimeException("Transfer terminated with $status")
                } else {
                    throw TimeoutException("Status timed out")
                }
        } finally {
            wsCloseFuture.complete(Unit)
            val groupToRemove = ownedGroup
            ownedGroup = null
            if (groupToRemove != null) {
                try {
                    p2pManager.removeGroupSuspend(p2pChannel)
                } catch (e: Throwable) {
                    Log.w(TAG, "Could not remove owned P2P group", e)
                }
            }
            httpServer.stop(1000, 1000)
        }
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent == null) {
            return START_NOT_STICKY
        }

        @Suppress("DEPRECATION") val task = intent.getParcelableExtra<TaskInfo>("task")
            ?: return START_NOT_STICKY
        if (!MyApplication.getInstance().setBusy()) {
            Log.i(TAG, "Application is busy, skipping")
            NotificationUtils.showBusyToast(this)
            return START_NOT_STICKY
        }
        TransferMonitor.startSend(task)
        val job = CoroutineScope(Dispatchers.IO + serviceJob).launch {
            acquireRadioLocks()
            try {
                startForeground(
                    NotificationUtils.SENDER_FG_ID,
                    createPendingNotification(task.id, task.device.name),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                TransferMonitor.setPhase(TransferPhase.CONNECTING)
                runTask(task)
                TransferMonitor.complete()
                notificationManager.notify(
                    Random.nextInt(),
                    createCompletedNotification(task.device.name)
                )
            } catch (e: CancelledByUserException) {
                Log.i(TAG, "Cancelled by user")
                TransferLog.recordError(this@P2pSenderService, e)
                TransferMonitor.cancel(
                    local = !e.isRemote,
                    message = getString(
                        if (e.isRemote) R.string.cancelled_by_user_remote
                        else R.string.cancelled_by_user_local
                    )
                )
                notificationManager.notify(
                    Random.nextInt(),
                    createFailedNotification(task.device.name, e)
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to process task", e)
                TransferLog.recordError(this@P2pSenderService, e)
                TransferMonitor.fail(e.userMessage(this@P2pSenderService, getString(R.string.send_fail)))
                notificationManager.notify(
                    Random.nextInt(),
                    createFailedNotification(task.device.name, e)
                )
            } finally {
                releaseRadioLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                MyApplication.getInstance().clearBusy()
                synchronized(currentTaskLock) {
                    curreentTaskId = null
                    currentJob = null
                }
                stopSelfResult(startId)
            }
        }

        synchronized(currentTaskLock) {
            curreentTaskId = task.id
            currentJob = job
        }

        return START_NOT_STICKY
    }

    private val serviceJob = SupervisorJob()

    override fun onDestroy() {
        if (internalReceiverRegistered) {
            try {
                unregisterReceiver(internalReceiver)
            } catch (_: Throwable) {
            }
            internalReceiverRegistered = false
        }
        serviceJob.cancel()
        super.onDestroy()
    }

    fun cancel(taskId: Int) {
        synchronized(currentTaskLock) {
            if (curreentTaskId == taskId) {
                currentJob?.cancel(CancelledByUserException(false))
            }
        }
    }

    private fun createNotificationBuilder(
        @DrawableRes icon: Int,
        channelId: String = NotificationUtils.SENDER_CHAN_ID
    ): NotificationCompat.Builder {
        return NotificationCompat.Builder(this, channelId)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSmallIcon(icon)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    TransferActivity.intent(this),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
    }

    private fun createCancelSendingAction(taskId: Int) = NotificationCompat.Action.Builder(
        R.drawable.ic_close,
        getString(android.R.string.cancel),
        PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_CANCEL_SENDING).putExtra("taskId", taskId),
            PendingIntent.FLAG_IMMUTABLE
        )
    ).build()

    private fun createPendingNotification(taskId: Int, targetName: String) =
        createNotificationBuilder(R.drawable.ic_upload_file)
            .setSubText(targetName)
            .setContentTitle(getString(R.string.sending))
            .setContentText(getString(R.string.noti_transfer_progress_hint))
            .addAction(createCancelSendingAction(taskId))
            .setOngoing(true).build()

    private fun createProgressNotification(
        taskId: Int,
        targetName: String,
        totalSize: Long,
        processedSize: Long
    ): Notification {
        val n = createNotificationBuilder(R.drawable.ic_upload_file)
            .setContentTitle(getString(R.string.sending))
            .setSubText(targetName)
            .addAction(createCancelSendingAction(taskId))
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOngoing(true)

        val f1 = Formatter.formatShortFileSize(this, processedSize)
        if (totalSize > 0) {
            val progress = (100.0 * processedSize / totalSize).toInt().coerceIn(0, 100)
            n.setProgress(100, progress, false)
            val f2 = Formatter.formatShortFileSize(this, totalSize)
            n.setContentText("$f1 / $f2 | $progress%")
        } else {
            n.setProgress(0, 0, true)
            n.setContentText(f1)
        }

        return n.build()
    }

    private fun createFailedNotification(targetName: String, exception: Throwable?): Notification {
        TransferLog.recordError(this, exception)
        if (AppSettings(this).verbose && exception != null) {
            return createNotificationBuilder(R.drawable.ic_warning)
                .setContentTitle(getString(R.string.send_fail))
                .setSubText(targetName)
                .setContentText(getString(R.string.expand_for_details))
                .setStyle(NotificationCompat.BigTextStyle().bigText(exception.stackTraceToString()))
                .addAction(createShareLogAction())
                .setAutoCancel(true)
                .build()
        }
        return createNotificationBuilder(R.drawable.ic_warning)
            .setContentTitle(getString(R.string.send_fail))
            .setSubText(targetName)
            .setContentText(
                if (exception != null && exception is ExceptionWithMessage) {
                    exception.getMessage(this)
                } else if (exception != null && exception is CancelledByUserException) {
                    if (exception.isRemote) {
                        getString(R.string.cancelled_by_user_remote)
                    } else {
                        getString(R.string.cancelled_by_user_local)
                    }
                } else {
                    getString(R.string.noti_send_interrupted)
                }
            )
            .addAction(createShareLogAction())
            .setAutoCancel(true)
            .build()
    }

    private fun createShareLogAction() = NotificationCompat.Action.Builder(
        R.drawable.ic_share,
        getString(R.string.share_log),
        PendingIntent.getActivity(
            this,
            13,
            Intent(this, LogShareActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    ).build()

    private fun createCompletedNotification(targetName: String) =
        createNotificationBuilder(R.drawable.ic_done)
            .setContentTitle(getString(R.string.send_ok))
            .setSubText(targetName)
            .setAutoCancel(true)
            .build()

    @SuppressLint("MissingPermission")
    private fun updateNotification(n: Notification) {
        notificationManager.notify(NotificationUtils.SENDER_FG_ID, n)
    }

    companion object {
        private const val ACTION_VERSION_NEGOTIATION = "versionNegotiation"

        private const val ACTION_CANCEL_SENDING = "${BuildConfig.APPLICATION_ID}.CANCEL_SENDING"

        fun getIntent(context: Context, task: TaskInfo): Intent {
            return Intent(context, P2pSenderService::class.java).apply {
                putExtra("task", task)
            }
        }

        fun startTaskChecked(context: Context, task: TaskInfo): Boolean {
            if (MyApplication.getInstance().getBusy()) {
                NotificationUtils.showBusyToast(context)
                return false
            }
            context.startService(getIntent(context, task))
            return true
        }

        fun cancelTask(context: Context, taskId: Int) {
            context.sendBroadcast(
                Intent(ACTION_CANCEL_SENDING)
                    .setPackage(context.packageName)
                    .putExtra("taskId", taskId)
            )
        }
    }
}