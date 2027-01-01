package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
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
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.PinnedTrustManager
import moe.reimu.catshare.MyApplication
import moe.reimu.catshare.R
import moe.reimu.catshare.exceptions.CancelledByUserException
import moe.reimu.catshare.exceptions.ExceptionWithMessage
import moe.reimu.catshare.LogShareActivity
import moe.reimu.catshare.TransferActivity
import moe.reimu.catshare.models.P2pInfo
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.models.TransferPhase
import moe.reimu.catshare.models.WebSocketMessage
import moe.reimu.catshare.utils.P2pRouting
import moe.reimu.catshare.utils.P2pSocketFactory
import moe.reimu.catshare.utils.TransferLog
import moe.reimu.catshare.utils.TransferMonitor
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ProgressCounter
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.awaitWithTimeout
import moe.reimu.catshare.utils.checkP2pPermissions
import moe.reimu.catshare.utils.connectSuspend
import moe.reimu.catshare.utils.createGroupSuspend
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import moe.reimu.catshare.utils.removeGroupSuspend
import moe.reimu.catshare.utils.requestGroupInfo
import moe.reimu.catshare.utils.sendStatusIgnoreException
import okhttp3.ConnectionPool
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.ZipFile
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.math.min
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import moe.reimu.catshare.utils.ZipPathValidatorCallback

class P2pReceiverService : BaseP2pService() {
    private lateinit var notificationManager: NotificationManagerCompat

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_CANCEL_RECEIVING -> {
                    cancel(intent.getIntExtra("taskId", -1))
                }
            }
        }
    }
    private var internalReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()

        Log.d(TAG, "onCreate")

        if (!checkP2pPermissions()) {
            stopSelf()
            return
        }

        notificationManager = NotificationManagerCompat.from(this)

        registerInternalBroadcastReceiver(internalReceiver, IntentFilter().apply {
            addAction(ACTION_CANCEL_RECEIVING)
        })
        internalReceiverRegistered = true
    }

    private var p2pFuture = CompletableDeferred<Pair<WifiP2pInfo, WifiP2pGroup>>()
    private var groupInfoFuture = CompletableDeferred<WifiP2pGroup>()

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
                Log.d(P2pReceiverService.TAG, "P2P info: $connInfo, P2P group: $group")

                if (connInfo.groupFormed && connInfo.isGroupOwner && group != null) {
                    groupInfoFuture.complete(group)
                }
                if (connInfo.groupFormed && !connInfo.isGroupOwner && group != null) {
                    p2pFuture.complete(Pair(connInfo, group))
                }
            }
        }
    }


    private val currentTaskLock = Object()
    private var currentJob: Job? = null
    private var currentTaskId: Int? = null
    private val serviceJob = SupervisorJob()

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent == null) {
            return START_NOT_STICKY
        }

        @Suppress("DEPRECATION") val info = intent.getParcelableExtra<P2pInfo>("p2p_info")
            ?: return START_NOT_STICKY
        if (info.v != 2 || info.auth.isNullOrBlank() || info.certFp?.length != 64) {
            Log.w(TAG, "Rejected receiver intent without secure v2 credentials")
            return START_NOT_STICKY
        }
        if (!MyApplication.getInstance().setBusy()) {
            Log.i(TAG, "Application is busy, skipping")
            NotificationUtils.showBusyToast(this)
            return START_NOT_STICKY
        }
        val localTaskId = Random.nextInt()
        TransferMonitor.startReceive(getString(R.string.nearby_device), localTaskId)
        try {
            startActivity(TransferActivity.intent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot open transfer screen from background", e)
        }
        val job = CoroutineScope(Dispatchers.IO + serviceJob).launch {
            acquireRadioLocks()
            try {
                startForeground(
                    NotificationUtils.RECEIVER_FG_ID,
                    createPrepareNotification(getString(R.string.noti_transfer_progress_hint)),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                TransferMonitor.setPhase(TransferPhase.CONNECTING)
                runReceive(info, localTaskId)
            } catch (e: CancelledByUserException) {
                Log.i(TAG, "Cancelled by user")
                TransferLog.recordError(this@P2pReceiverService, e)
                TransferMonitor.cancel(
                    local = !e.isRemote,
                    message = getString(
                        if (e.isRemote) R.string.cancelled_by_user_remote
                        else R.string.cancelled_by_user_local
                    )
                )
                notificationManager.notify(
                    Random.nextInt(),
                    createFailedNotification(e)
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to process task", e)
                TransferLog.recordError(this@P2pReceiverService, e)
                TransferMonitor.fail(
                    e.userMessage(this@P2pReceiverService, getString(R.string.recv_fail))
                )
                notificationManager.notify(
                    Random.nextInt(),
                    createFailedNotification(e)
                )
            } finally {
                releaseRadioLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                MyApplication.getInstance().clearBusy()
                synchronized(currentTaskLock) {
                    if (currentJob === coroutineContext[Job]) {
                        currentJob = null
                        currentTaskId = null
                    }
                }
                stopSelfResult(startId)
            }
        }

        synchronized(currentTaskLock) {
            currentTaskId = localTaskId
            currentJob = job
        }


        return START_NOT_STICKY
    }

    private fun createContentValues(file: File): ContentValues {
        val extension = file.extension.lowercase()
        val mimeType = if (extension.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        } else null

        return ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mimeType ?: "application/octet-stream")
            put(
                MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/CatShare"
            )
        }
    }

    private fun createNotificationBuilder(
        @DrawableRes icon: Int,
        channelId: String = NotificationUtils.RECEIVER_CHAN_ID
    ): NotificationCompat.Builder {
        return NotificationCompat.Builder(this, channelId)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSmallIcon(icon).setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    TransferActivity.intent(this),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
    }

    private fun createPrepareNotification(description: String) =
        createNotificationBuilder(R.drawable.ic_downloading).setOngoing(true)
            .setContentTitle(getString(R.string.receiving)).setContentText(description)
            .build()

    private fun createAskingNotification(
        taskId: Int,
        senderName: String,
        fileName: String,
        fileCount: Int,
        totalSize: Long,
        thumbnail: Bitmap?,
        textContent: String?
    ): Notification {
        val fmtSize = Formatter.formatShortFileSize(this, totalSize)
        val contentText = if (textContent == null) {
            resources.getQuantityString(
                R.plurals.noti_request_desc, fileCount, fileCount, fmtSize
            )
        } else {
            resources.getString(R.string.noti_request_desc_text)
        }

        val dismissIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_DISMISSED).apply { putExtra("taskId", taskId) },
            PendingIntent.FLAG_IMMUTABLE
        )

        val acceptIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_ACCEPTED).apply { putExtra("taskId", taskId) },
            PendingIntent.FLAG_IMMUTABLE
        )

        val n = createNotificationBuilder(R.drawable.ic_downloading).setContentTitle(senderName)
            .setContentText(contentText)
            .addAction(R.drawable.ic_done, getString(R.string.accept), acceptIntent)
            .addAction(R.drawable.ic_close, getString(R.string.reject), dismissIntent)
            .setDeleteIntent(dismissIntent)

        if (thumbnail != null) {
            n.setStyle(NotificationCompat.BigPictureStyle().bigPicture(thumbnail))
        }
        if (textContent != null) {
            n.setStyle(NotificationCompat.BigTextStyle().bigText(textContent))
        }

        return n.build()
    }

    private fun createProgressNotification(
        taskId: Int, senderName: String, totalSize: Long, processedSize: Long?
    ): Notification {
        val cancelIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_CANCEL_RECEIVING).apply { putExtra("taskId", taskId) },
            PendingIntent.FLAG_IMMUTABLE
        )

        val n =
            createNotificationBuilder(R.drawable.ic_downloading)
                .setContentTitle(getString(R.string.receiving))
                .setSubText(senderName)
                .addAction(R.drawable.ic_close, getString(android.R.string.cancel), cancelIntent)
                .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false)
        var text = getString(R.string.preparing)

        if (processedSize != null) {
            val f1 = Formatter.formatShortFileSize(this, processedSize)
            if (totalSize > 0) {
                val progress = (100.0 * processedSize / totalSize).toInt().coerceIn(0, 100)
                n.setProgress(100, progress, false)
                val f2 = Formatter.formatShortFileSize(this, totalSize)
                text = "$f1 / $f2 | $progress%"
            } else {
                n.setProgress(0, 0, true)
                text = f1
            }
        } else {
            n.setProgress(0, 0, true)
        }
        n.setContentText(text)

        return n.build()
    }

    private fun createCompletedNotification(
        senderName: String,
        receivedFiles: List<ReceivedFile>,
        isPartial: Boolean,
        summaryLine: String? = null,
    ): Notification {
        val details = buildString {
            append(receivedFiles.take(5).joinToString("\n") { it.name })
            if (summaryLine != null) {
                append("\n\n")
                append(summaryLine)
            }
        }
        val style = NotificationCompat.BigTextStyle().bigText(details)
        val builder =
            createNotificationBuilder(R.drawable.ic_done).setContentTitle(getString(R.string.recv_ok))
                .setSubText(senderName).setAutoCancel(true).setContentText(
                    if (isPartial) {
                        resources.getQuantityString(
                            R.plurals.noti_complete_partial, receivedFiles.size, receivedFiles.size
                        )
                    } else {
                        resources.getQuantityString(
                            R.plurals.noti_complete, receivedFiles.size, receivedFiles.size
                        )
                    }
                ).setStyle(style)

        return builder.build()
    }

    private fun createFailedNotification(exception: Throwable?): Notification {
        TransferLog.recordError(this, exception)
        if (AppSettings(this).verbose && exception != null) {
            return createNotificationBuilder(R.drawable.ic_warning)
                .setContentTitle(getString(R.string.recv_fail))
                .setContentText(getString(R.string.expand_for_details))
                .setStyle(NotificationCompat.BigTextStyle().bigText(exception.stackTraceToString()))
                .addAction(createShareLogAction())
                .setAutoCancel(true).build()
        }
        return createNotificationBuilder(R.drawable.ic_warning)
            .setContentTitle(getString(R.string.recv_fail))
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
            .setAutoCancel(true).build()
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

    @SuppressLint("MissingPermission")
    private fun updateNotification(n: Notification) {
        notificationManager.notify(NotificationUtils.RECEIVER_FG_ID, n)
    }

    @SuppressLint("MissingPermission")
    private suspend fun runReceive(p2pInfo: P2pInfo, localTaskId: Int) = coroutineScope {
        var p2pIface: String? = null
        val client = HttpClient(OkHttp) {
            install(WebSockets)
            engine {
                config {
                    val sslContext = SSLContext.getInstance("TLSv1.2")
                    val tm = PinnedTrustManager(p2pInfo.certFp)
                    sslContext.init(null, arrayOf(tm), SecureRandom())

                    connectTimeout(5, TimeUnit.SECONDS)
                    connectionPool(
                        ConnectionPool(5, 10, TimeUnit.SECONDS)
                    )
                    // Route through the Wi-Fi Direct network even when the phone keeps
                    // its regular Wi-Fi/cellular connection as the default network.
                    // As receiver GO we connect to the Linux client's scoped IPv6
                    // link-local address (fe80::38 on the active p2p interface).
                    if (!p2pInfo.receiverGo) {
                        socketFactory(P2pSocketFactory(this@P2pReceiverService))
                    } else {
                        dns(P2pRouting.p2pDns { p2pIface })
                    }
                    sslSocketFactory(sslContext.socketFactory, tm)
                    hostnameVerifier { _, _ -> true }
                }
            }
        }

        // Direct LAN fast path: when the sender advertises a reachable IPv4 on
        // the same /24 as the phone's home Wi-Fi, skip Wi-Fi Direct entirely.
        val senderLanIp = p2pInfo.lanIp?.takeIf { parseIpv4(it) != null }
        val localLanIp = localLanIpv4()
        // For receiver-created GO requests, also allow a reachable sender on a
        // different subnet: a direct LAN connection avoids dropping the phone's
        // Wi-Fi to start Wi-Fi Direct.
        val sameLanSubnet = localLanIp != null && senderLanIp != null &&
            sameSubnet24(localLanIp, senderLanIp)
        val lanCandidate = senderLanIp != null && localLanIp != null &&
            (sameLanSubnet || p2pInfo.receiverGo)
        val authQuery = p2pInfo.auth?.let { "auth=$it" }

        client.use { client ->
            var rootRoute: moe.reimu.catshare.utils.P2pRoute? = null
            var useLan = false
            var receiverCreatedGroup = false
            try {
                // Use the real authenticated WebSocket as the LAN reachability
                // test so the successful connection is reused for the transfer.
                var lanWsSession: DefaultClientWebSocketSession? = null
                if (lanCandidate) {
                    val lanUrl = "wss://${senderLanIp}:${p2pInfo.port}/websocket" +
                        (authQuery?.let { "?$it" } ?: "")
                    try {
                        lanWsSession = withTimeoutOrNull(400) {
                            client.webSocketSession(lanUrl)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "LAN WebSocket probe failed", e)
                    }
                    useLan = lanWsSession != null
                }
                Log.i(
                    TAG,
                    "local LAN IPv4=$localLanIp, sender LAN IPv4=$senderLanIp, useLan=$useLan"
                )
                val p2pConfig = if (!useLan) {
                    if (p2pInfo.ssid.isBlank() || p2pInfo.psk.isEmpty()) {
                        throw ExceptionWithMessage(
                            "P2pInfo has an empty SSID or passphrase",
                            IllegalArgumentException("passphrase must be non-empty"),
                            R.string.error_p2p_failed
                        )
                    }
                    if (p2pInfo.receiverGo) null else WifiP2pConfig.Builder()
                        .setNetworkName(p2pInfo.ssid)
                        .setPassphrase(p2pInfo.psk)
                        .build()
                } else null

                val hostAddress: String = if (useLan) {
                    Log.i(TAG, "Using direct LAN path to $senderLanIp:${p2pInfo.port}")
                    senderLanIp!!
                } else if (p2pInfo.receiverGo) {
                    Log.i(TAG, "Creating receiver GO group on ${p2pInfo.freq ?: 5745} MHz")
                    val existing = p2pManager.requestGroupInfo(p2pChannel)
                    if (existing != null) {
                        throw IllegalStateException(
                            "Another Wi-Fi Direct group is already active: ${existing.networkName}"
                        )
                    }
                    fun newBuilder() = WifiP2pConfig.Builder()
                        .setNetworkName(p2pInfo.ssid)
                        .setPassphrase(p2pInfo.psk)
                        .enablePersistentMode(false)
                    // Construct each attempt inside its own try so an invalid
                    // requested frequency cannot block the fallback. Some phones
                    // reject a specific channel but accept known 5 GHz channels;
                    // try explicit frequencies before the generic 5 GHz band.
                    val requested = p2pInfo.freq ?: 5745
                    val candidateFreqs = listOf(requested, 5745, 5180).distinct()
                    val attempts: List<() -> WifiP2pConfig> =
                        candidateFreqs.map { freq ->
                            { newBuilder().setGroupOperatingFrequency(freq).build() }
                        } + listOf(
                            { newBuilder().setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ).build() }
                        )
                    var createdGroup: WifiP2pGroup? = null
                    var lastError: Throwable? = null
                    for (makeConfig in attempts) {
                        try {
                            val config = makeConfig()
                            groupInfoFuture = CompletableDeferred()
                            p2pManager.createGroupSuspend(p2pChannel, config)
                            createdGroup = groupInfoFuture.awaitWithTimeout(
                                Duration.ofSeconds(5),
                                "Waiting for P2P group info",
                                R.string.error_p2p_failed
                            )
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            lastError = e
                            Log.w(TAG, "Receiver createGroup failed", e)
                            // Only remove a group if one actually exists; calling
                            // removeGroup on a failed creation can cost up to 5s.
                            try {
                                if (p2pManager.requestGroupInfo(p2pChannel) != null) {
                                    p2pManager.removeGroupSuspend(p2pChannel)
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    val active = createdGroup
                        ?: throw (lastError ?: IllegalStateException("Failed to create P2P group"))
                    if (!active.isGroupOwner || active.networkName != p2pInfo.ssid) {
                        throw ExceptionWithMessage(
                            "Unexpected P2P group",
                            IllegalStateException("group ${active.networkName} owner=${active.isGroupOwner}"),
                            R.string.error_p2p_failed
                        )
                    }
                    receiverCreatedGroup = true
                    p2pIface = active.getInterface()
                    Log.i(TAG, "Receiver GO created on frequency ${active.frequency}, iface=$p2pIface")
                    GattServerService.setGoFreq(active.frequency)
                    // Wait for the Linux sender to associate as a client. It
                    // configures fe80::38 and connects over scoped link-local IPv6.
                    var clientFound = false
                    val deadline = System.currentTimeMillis() + 30000
                    while (System.currentTimeMillis() < deadline) {
                        val g = p2pManager.requestGroupInfo(p2pChannel)
                        if (g != null && g.isGroupOwner && g.networkName == p2pInfo.ssid &&
                            g.clientList.isNotEmpty()
                        ) {
                            p2pIface = g.getInterface() ?: p2pIface
                            // WifiP2pGroup lists the client while it may still be
                            // associating; connection retries below handle readiness.
                            clientFound = true
                            Log.i(TAG, "Receiver GO client joined: ${g.clientList}, iface=$p2pIface")
                            break
                        }
                        delay(200)
                    }
                    if (!clientFound) {
                        throw ExceptionWithMessage(
                            "Timed out waiting for the P2P client",
                            IllegalStateException("no client joined ${p2pInfo.ssid}"),
                            R.string.error_p2p_failed
                        )
                    }
                    "p2p-peer"
                } else {
                    p2pFuture = CompletableDeferred()
                    val groupInfo = p2pManager.requestGroupInfo(p2pChannel)
                    if (groupInfo != null) {
                        throw IllegalStateException(
                            "Another Wi-Fi Direct group is already active: ${groupInfo.networkName}"
                        )
                    }
                    p2pManager.connectSuspend(p2pChannel, p2pConfig!!)
                    val (wifiP2pInfo, _) = p2pFuture.awaitWithTimeout(
                        Duration.ofSeconds(10), "Waiting for P2P connect", R.string.error_p2p_failed
                    )

                    // When the phone keeps another network as default, app sockets are
                    // routed away from 192.168.49.1. Prefer a P2P Network from
                    // ConnectivityManager; on devices that do not expose one, add a
                    // root route as a fallback.
                    val gatewayAddress = wifiP2pInfo.groupOwnerAddress?.hostAddress
                    if (gatewayAddress != null && P2pRouting.findP2pNetwork(this@P2pReceiverService) == null) {
                        rootRoute = P2pRouting.addRootRoute(this@P2pReceiverService, gatewayAddress)
                        Log.i(TAG, "P2P routing: ${P2pRouting.describeNetwork(this@P2pReceiverService)}, rootRoute=$rootRoute")
                    }
                    gatewayAddress ?: throw IllegalStateException("No P2P group owner address")
                }

                val hostPort = if (hostAddress.contains(':')) {
                    "[${hostAddress}]:${p2pInfo.port}"
                } else {
                    "${hostAddress}:${p2pInfo.port}"
                }

                val sendRequestFuture = CompletableDeferred<JSONObject>()
                val statusFuture = CompletableDeferred<Pair<Int, String>>()
                // Set once everything has been received. The sender closes the connection as soon
                // as it has acknowledged our final status, which is then no longer an error.
                val received = AtomicBoolean(false)

                val wsUrl = "wss://${hostPort}/websocket" + (authQuery?.let { "?$it" } ?: "")
                val wsSession = lanWsSession ?: if (p2pInfo.receiverGo && !useLan) {
                    // The Linux client may still be configuring fe80::38 right
                    // after appearing in the group. Try immediately with short
                    // deadlines and increasing backoff instead of a fixed sleep.
                    val attemptTimeouts = longArrayOf(1200, 1500, 2000, 3000, 5000, 8000)
                    val retryDelays = longArrayOf(100, 200, 400, 800, 1000, 0)
                    var session: DefaultClientWebSocketSession? = null
                    var lastError: Throwable? = null
                    for (i in attemptTimeouts.indices) {
                        try {
                            session = withTimeoutOrNull(attemptTimeouts[i]) {
                                client.webSocketSession(wsUrl)
                            }
                            if (session != null) break
                            lastError = TimeoutException("WebSocket connect timed out")
                            Log.w(TAG, "P2P WebSocket connect attempt ${i + 1} timed out")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            lastError = e
                            Log.w(TAG, "P2P WebSocket connect attempt ${i + 1} failed", e)
                        }
                        val retryDelay = retryDelays[i]
                        if (retryDelay > 0) delay(retryDelay)
                    }
                    session ?: throw (lastError ?: IllegalStateException("WebSocket connect failed"))
                } else {
                    client.webSocketSession(wsUrl)
                }

                val downloadJob = async {
                    val sendRequestPayload = sendRequestFuture.awaitWithTimeout(
                        Duration.ofSeconds(5), "Waiting for send request",
                        R.string.err_recv_req_timeout
                    )

                    val taskId = sendRequestPayload.optString(
                        "taskId", sendRequestPayload.optString("id")
                    )
                    val senderName = sendRequestPayload.getString("senderName")
                    val fileName = sendRequestPayload.getString("fileName")
                    val totalSize = sendRequestPayload.getLong("totalSize")
                    val fileCount = sendRequestPayload.getInt("fileCount")
                    val textContent = if (sendRequestPayload.has("catShareText")) {
                        sendRequestPayload.getString("catShareText")
                    } else {
                        null
                    }

                    TransferMonitor.setRequestInfo(
                        senderName = senderName,
                        fileName = fileName,
                        fileCount = fileCount,
                        totalSize = totalSize,
                        isText = textContent != null
                    )

                    // Never download or decode a sender-supplied thumbnail
                    // before the user has accepted the transfer.
                    val bigPicture: Bitmap? = null

                    if (!AppSettings(this@P2pReceiverService).autoAccept) {
                        // Register the response listener before posting the asking
                        // notification so a fast accept/reject cannot be lost.
                        val response = async { waitForAction(localTaskId) }
                        TransferMonitor.setPhase(TransferPhase.WAITING_FOR_ACCEPT)
                        updateNotification(
                            createAskingNotification(
                                localTaskId,
                                senderName,
                                fileName,
                                fileCount,
                                totalSize,
                                bigPicture,
                                textContent
                            )
                        )

                        val userResponse = withTimeoutOrNull(10000L) {
                            response.await()
                        }
                        if (userResponse == null) response.cancel()

                        if (userResponse != true) {
                            wsSession.sendStatusIgnoreException(
                                99,
                                taskId,
                                3,
                                "user refuse"
                            )
                            throw CancelledByUserException(false)
                        }
                    }

                    TransferMonitor.setPhase(TransferPhase.TRANSFERRING)

                    if (textContent != null) {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("Shared Text", textContent))

                        showTextCopiedToast()
                        TransferMonitor.complete()

                        received.set(true)
                        wsSession.sendStatusIgnoreException(99, taskId, 1, "ok")
                        delay(1000)
                        return@async
                    }

                    updateNotification(
                        createProgressNotification(
                            localTaskId, senderName, totalSize, null
                        )
                    )

                    val downloadUrl = "https://${hostPort}/download?taskId=${taskId}" +
                        (authQuery?.let { "&$it" } ?: "")
                    var lastNotificationUpdate = System.nanoTime()

                    var downloadMs = 0L
                    var extractMs = 0L
                    val files = client.prepareGet(downloadUrl).execute { downloadRes ->
                        val progress = ProgressCounter(totalSize) { total, processed ->
                            TransferMonitor.updateProgress(processed, total)
                            val now = System.nanoTime()
                            if (now - lastNotificationUpdate >= 1_000_000_000L) {
                                updateNotification(
                                    createProgressNotification(
                                        localTaskId, senderName, total, processed
                                    )
                                )
                                lastNotificationUpdate = now
                            }
                        }
                        val channel = downloadRes.bodyAsChannel()
                        val downloadTotal = downloadRes.headers["Content-Length"]
                            ?.toLongOrNull()?.takeIf { it > 0 } ?: totalSize
                        val half = totalSize / 2
                        // Keep the temp archive in internal files (not cache): the
                        // system may evict cache files while a long transfer runs.
                        val tempDir = File(filesDir, "incoming").apply { mkdirs() }
                        val tempArchive = File(
                            tempDir, "incoming-${Random.nextLong()}-${System.nanoTime()}.zip"
                        )
                        try {
                            // Read the body directly in the coroutine instead of
                            // toInputStream(), which runs a runBlocking bridge per chunk.
                            var downloaded = 0L
                            val copyStart = System.currentTimeMillis()
                            val copyBuf = ByteArray(4 * 1024 * 1024)
                            // Buffer file writes: streamed (unknown-length) responses
                            // can deliver small reads, and an unbuffered write per
                            // read costs a syscall each time.
                            java.io.BufferedOutputStream(
                                FileOutputStream(tempArchive),
                                4 * 1024 * 1024
                            ).use { out ->
                                while (true) {
                                    val n = channel.readAvailable(copyBuf, 0, copyBuf.size)
                                    if (n == -1) break
                                    if (n <= 0) continue
                                    out.write(copyBuf, 0, n)
                                    downloaded += n
                                    val mapped = (downloaded.toDouble() / downloadTotal * half)
                                        .toLong().coerceIn(0, half)
                                    progress.update(mapped)
                                }
                            }
                            val copyMs = System.currentTimeMillis() - copyStart
                            downloadMs = copyMs
                            if (!tempArchive.exists() || tempArchive.length() != downloaded) {
                                Log.e(
                                    TAG,
                                    "TEMP_ARCHIVE_MISSING path=$tempArchive exists=${tempArchive.exists()} " +
                                        "length=${tempArchive.length()} expected=$downloaded"
                                )
                            }
                            val extractStart = System.currentTimeMillis()
                            var lastProgressNs = 0L
                            val received = saveArchiveFile(tempArchive) { done ->
                                val nowNs = System.nanoTime()
                                if (totalSize > 0 && nowNs - lastProgressNs >= 100_000_000L) {
                                    lastProgressNs = nowNs
                                    val mapped = half + (done.toDouble() / totalSize *
                                        (totalSize - half)).toLong()
                                    progress.update(mapped.coerceIn(0, totalSize))
                                }
                            }
                            val thisExtractMs = System.currentTimeMillis() - extractStart
                            extractMs = thisExtractMs
                            Log.i(TAG, "DOWNLOAD_TIMING bytes=$downloaded copy_ms=$copyMs " +
                                "speed_mib_s=${downloaded / 1048576.0 / (copyMs.coerceAtLeast(1) / 1000.0)}")
                            Log.i(TAG, "EXTRACT_TIMING extract_ms=$thisExtractMs")
                            try {
                                File(filesDir, "last_timing.txt").writeText(
                                    "bytes=$downloaded copy_ms=$copyMs extract_ms=$thisExtractMs\n"
                                )
                            } catch (_: Throwable) {
                            }
                            progress.update(totalSize)
                            received
                        } finally {
                            tempArchive.delete()
                        }
                    }

                    if (files.isNotEmpty() && files.size == fileCount) {
                        TransferMonitor.complete(
                            receivedFiles = files,
                            partial = false,
                            transferDurationMs = downloadMs,
                            extractDurationMs = extractMs,
                        )
                        val st = TransferMonitor.state.value
                        val bytesDone = maxOf(st?.totalBytes ?: 0L, st?.transferredBytes ?: 0L)
                        val transferMs = downloadMs.coerceAtLeast(1L)
                        val summaryLine = if (st != null && bytesDone > 0) {
                            val secs = transferMs / 1000.0
                            val avgSpeed = (bytesDone * 1000.0 / transferMs).toLong()
                            val transferLine = getString(
                                R.string.summary_line,
                                Formatter.formatShortFileSize(this@P2pReceiverService, bytesDone),
                                formatDurationShort(secs),
                                Formatter.formatShortFileSize(this@P2pReceiverService, avgSpeed)
                            )
                            if (extractMs > 0) {
                                transferLine + "\n" + getString(
                                    R.string.summary_extract_line,
                                    formatDurationShort(extractMs / 1000.0)
                                )
                            } else transferLine
                        } else null
                        notificationManager.notify(
                            Random.nextInt(), createCompletedNotification(
                                senderName, files, files.size != fileCount, summaryLine
                            )
                        )
                        received.set(true)
                        wsSession.sendStatusIgnoreException(99, taskId, 1, "ok")
                        delay(1000)
                    } else if (files.isNotEmpty()) {
                        throw IllegalStateException(
                            "Incomplete transfer: saved ${files.size} of $fileCount files"
                        )
                    } else {
                        throw IllegalStateException("Failed to receive any file")
                    }
                }

                while (true) {
                    val run = select {
                        wsSession.incoming.onReceiveCatching { result ->
                            val frame = result.getOrNull()
                            if (frame == null) {
                                if (received.get()) {
                                    return@onReceiveCatching false
                                }
                                throw result.exceptionOrNull()
                                    ?: ClosedReceiveChannelException("WebSocket closed")
                            }

                            val text = (frame as? Frame.Text)?.readText()
                                ?: throw IllegalArgumentException("Got non-text frame")
                            val message = WebSocketMessage.fromText(text)
                                ?: throw IllegalArgumentException("Failed to parse message")

                            Log.d(TAG, "WS message type=${message.type} name=${message.name}")

                            if (message.type != "action") {
                                return@onReceiveCatching true// We only care about `action`
                            }

                            val payload = message.payload ?: return@onReceiveCatching true

                            val r = when (message.name.lowercase()) {
                                "versionnegotiation" -> {
                                    val inVersion = payload.optInt("version", 1)
                                    val currentVersion = min(inVersion, 1)

                                    JSONObject()
                                        .put("version", currentVersion)
                                        .put("threadLimit", 5)
                                }

                                "sendrequest" -> {
                                    sendRequestFuture.complete(payload)
                                    null
                                }

                                "status" -> {
                                    statusFuture.complete(
                                        Pair(
                                            payload.optInt("type"), payload.optString("reason")
                                        )
                                    )
                                    null
                                }

                                else -> {
                                    null
                                }
                            }

                            val ack = WebSocketMessage("ack", message.id, message.name, r)
                            wsSession.send(Frame.Text(ack.toText()))
                            true
                        }
                        downloadJob.onAwait {
                            // Completed successfully
                            false
                        }
                        statusFuture.onAwait { status ->
                            if (received.get()) {
                                return@onAwait false
                            }
                            if (status.first == 3 && status.second == "user refuse") {
                                throw CancelledByUserException(true)
                            }
                            throw RuntimeException("Transfer terminated with $status")
                        }
                    }

                    if (!run) {
                        break
                    }
                }
            } finally {
                GattServerService.setGoFreq(null)
                if (!useLan) {
                    if (receiverCreatedGroup) {
                        p2pManager.removeGroup(p2pChannel, null)
                    } else {
                        p2pManager.cancelConnect(p2pChannel, null)
                        if (!p2pInfo.receiverGo) p2pManager.removeGroup(p2pChannel, null)
                    }
                }
                rootRoute?.let { P2pRouting.removeRootRoute(it) }
            }
        }
    }

    private fun saveArchiveFile(
        zipFile: File,
        onBytes: (Long) -> Unit = {}
    ): List<ReceivedFile> {
        val receivedFiles = mutableListOf<ReceivedFile>()
        var processedSize = 0L
        var readNs = 0L
        var writeNs = 0L

        ZipFile(zipFile).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue

                Log.d(P2pReceiverService.TAG, "Entry ${entry.name} method=${entry.method}")

                val entryFile = File(entry.name)
                val values = createContentValues(entryFile)

                try {
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    )
                        ?: throw RuntimeException("Failed to write ${entryFile.name} to media store")

                    try {
                        val os = contentResolver.openOutputStream(uri)
                            ?: throw RuntimeException("Failed to open ${entryFile.name}")
                        val buffer = ByteArray(1024 * 1024 * 4)

                        zf.getInputStream(entry).use { input ->
                            BufferedOutputStream(os, 4 * 1024 * 1024).use { out ->
                                while (true) {
                                    val r0 = System.nanoTime()
                                    val readLen = input.read(buffer)
                                    readNs += System.nanoTime() - r0
                                    if (readLen == -1) break
                                    val w0 = System.nanoTime()
                                    out.write(buffer, 0, readLen)
                                    writeNs += System.nanoTime() - w0
                                    processedSize += readLen.toLong()
                                    onBytes(processedSize)
                                }
                            }
                        }

                    receivedFiles.add(
                        ReceivedFile(
                            entryFile.name,
                            uri,
                            values.getAsString(MediaStore.Downloads.MIME_TYPE)
                        )
                    )
                } catch (e: Throwable) {
                    // Remove failed files
                    contentResolver.delete(uri, null, null)
                    throw e
                }
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to receive ${entryFile.name}", e)
                    throw e
                }
            }
        }

        Log.d(TAG, "Received ${receivedFiles.size} files")
        try {
            File(filesDir, "last_timing_io.txt").writeText(
                "processed=$processedSize read_ms=${readNs / 1_000_000} write_ms=${writeNs / 1_000_000}\n"
            )
        } catch (_: Throwable) {
        }

        return receivedFiles
    }

    private suspend fun waitForAction(taskId: Int) = suspendCancellableCoroutine {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra("taskId", -1) != taskId) {
                    return
                }
                val answer = when (intent.action) {
                    ACTION_ACCEPTED -> true
                    ACTION_DISMISSED -> false
                    else -> return
                }
                try {
                    unregisterReceiver(this)
                } catch (_: Throwable) {
                }
                if (it.isActive) {
                    it.resume(answer) { cause, _, _ -> }
                }
            }
        }

        registerInternalBroadcastReceiver(receiver, IntentFilter().apply {
            addAction(ACTION_ACCEPTED)
            addAction(ACTION_DISMISSED)
        })

        it.invokeOnCancellation {
            try {
                unregisterReceiver(receiver)
            } catch (_: Throwable) {
            }
        }
    }

    fun cancel(taskId: Int) {
        synchronized(currentTaskLock) {
            if (currentTaskId == taskId) {
                currentJob?.cancel(CancelledByUserException(false))
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        Log.d(TAG, "onDestroy")

        if (internalReceiverRegistered) {
            try {
                unregisterReceiver(internalReceiver)
            } catch (_: Throwable) {
            }
            internalReceiverRegistered = false
        }
        serviceJob.cancel()
    }

    private fun showTextCopiedToast() {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                this@P2pReceiverService,
                R.string.msg_copied_to_clipboard,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    companion object {
        fun getIntent(context: Context, p2pInfo: P2pInfo): Intent {
            return Intent(context, P2pReceiverService::class.java).apply {
                putExtra("p2p_info", p2pInfo)
            }
        }

        private val ACTION_DISMISSED = "${BuildConfig.APPLICATION_ID}.NOTIFICATION_DISMISSED"
        private val ACTION_ACCEPTED = "${BuildConfig.APPLICATION_ID}.NOTIFICATION_ACCEPTED"
        private val ACTION_CANCEL_RECEIVING = "${BuildConfig.APPLICATION_ID}.CANCEL_RECEIVING"

        fun cancelTask(context: Context, taskId: Int) {
            context.sendBroadcast(
                Intent(ACTION_CANCEL_RECEIVING)
                    .setPackage(context.packageName)
                    .putExtra("taskId", taskId)
            )
        }

        fun respondAccept(context: Context, taskId: Int, accept: Boolean) {
            val action = if (accept) ACTION_ACCEPTED else ACTION_DISMISSED
            context.sendBroadcast(
                Intent(action)
                    .setPackage(context.packageName)
                    .putExtra("taskId", taskId)
            )
        }
    }
}

/** Home-Wi-Fi IPv4 address of the phone, used for the direct-LAN receive path. */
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

private fun sameSubnet24(a: String, b: String): Boolean {
    val pa = parseIpv4(a) ?: return false
    val pb = parseIpv4(b) ?: return false
    return pa[0] == pb[0] && pa[1] == pb[1] && pa[2] == pb[2] &&
        pa[3] != pb[3] && pa[0] != 127
}

private fun formatDurationShort(seconds: Double): String {
    val s = seconds.coerceAtLeast(0.0)
    return if (s >= 60) {
        "${(s / 60).toInt()}m ${(s % 60).toInt()}s"
    } else {
        "%.1fs".format(s)
    }
}
