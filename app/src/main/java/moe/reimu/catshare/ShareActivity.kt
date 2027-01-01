package moe.reimu.catshare

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import moe.reimu.catshare.models.DiscoveredDevice
import moe.reimu.catshare.models.FileInfo
import moe.reimu.catshare.models.TaskInfo
import moe.reimu.catshare.services.P2pSenderService
import moe.reimu.catshare.ui.DefaultCard
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.BrandVisuals
import moe.reimu.catshare.utils.DeviceShortcuts
import moe.reimu.catshare.utils.KnownDevice
import moe.reimu.catshare.utils.KnownDevices
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ShizukuUtils
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.parseAllianceResult
import kotlinx.coroutines.delay
import kotlin.random.Random

class ShareActivity : ComponentActivity() {
    private lateinit var bluetoothManager: BluetoothManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bluetoothManager = getSystemService(BluetoothManager::class.java)
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            NotificationUtils.showBluetoothToast(this)
            finish()
            return
        }

        val wifiManager = getSystemService(WifiManager::class.java)
        if (!wifiManager.isWifiEnabled) {
            NotificationUtils.showWifiToast(this)
            finish()
            return
        }

        val fileInfos = try {
            when (intent.action) {
                Intent.ACTION_SEND -> {
                    @Suppress("DEPRECATION")
                    val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                        ?: intent.clipData?.let { clip ->
                            if (clip.itemCount > 0) clip.getItemAt(0).uri else null
                        }
                    if (uri != null) {
                        listOfNotNull(extractFileInfoSafe(uri))
                    } else {
                        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                        if (text != null) {
                            listOf(
                                FileInfo(
                                    Uri.EMPTY,
                                    "shared.txt",
                                    "text/plain",
                                    text.toByteArray().size.toLong(),
                                    text
                                )
                            )
                        } else {
                            emptyList()
                        }
                    }
                }
                else -> {
                    @Suppress("DEPRECATION")
                    val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                        ?.takeIf { it.isNotEmpty() }
                        ?: intent.clipData?.let { clip ->
                            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                        }
                        ?: emptyList()
                    uris.distinct().mapNotNull { extractFileInfoSafe(it) }
                }
            }
        } catch (e: Throwable) {
            Log.e("ShareActivity", "Failed to extract file info", e)
            Toast.makeText(this, R.string.no_file_shared, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (fileInfos.isEmpty()) {
            Toast.makeText(this, R.string.no_file_shared, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        Log.i(TAG, "Shared ${fileInfos.size} files")
        // Live-target extras from the sharesheet hook must never auto-send
        // without a tap. Normal Direct Share shortcut taps may auto-advance
        // only to a unique matching device.
        val liveTarget = intent.getBooleanExtra(DeviceShortcuts.EXTRA_LIVE, false)
        val shortcutTarget = if (liveTarget) null else DeviceShortcuts.resolve(this, intent)

        ShizukuUtils.bindService()

        enableEdgeToEdge()
        setContent {
            CatShareTheme {
                ShareActivityContent(fileInfos, shortcutTarget)
            }
        }
    }

    private fun extractFileInfoSafe(uri: Uri): FileInfo? = try {
        extractFileInfo(uri)
    } catch (e: Throwable) {
        Log.w(TAG, "Skipping $uri: cannot read its metadata", e)
        null
    }

    /**
     * Reads name, size and MIME type without assuming the content provider answers
     * every column: unknown extensions like `.hdbest` often have a null MIME type,
     * and some providers omit size or name entirely. Anything missing falls back to
     * URI/extension-derived values so any file can still be sent.
     */
    private fun extractFileInfo(uri: Uri): FileInfo {
        val cr = contentResolver
        // Only content:// URIs are accepted: this activity is exported, so opening
        // arbitrary file:// paths would let other apps make us read our own files.
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            throw IllegalArgumentException("unsupported URI: $uri")
        }

        var cursorName: String? = null
        var cursorSize: Long? = null
        try {
            val proj = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            cr.query(uri, proj, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        cursorName = cursor.getString(nameIdx)
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        cursorSize = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Metadata query failed for $uri", e)
        }

        val name = sanitizeFileName(cursorName)
            ?: sanitizeFileName(
                uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            )
            ?: "file"

        var size = cursorSize?.takeIf { it >= 0 }
        if (size == null) {
            size = try {
                cr.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) afd.length else null
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Cannot read the size of $uri", e)
                null
            }
        }

        return FileInfo(
            uri,
            name,
            resolveMimeType(uri, name),
            size?.coerceAtLeast(0L) ?: 0L,
            null
        )
    }

    private fun sanitizeFileName(raw: String?): String? {
        val cleaned = raw
            ?.replace('/', '_')
            ?.replace('\\', '_')
            ?.replace("\u0000", "")
            ?.trim()
        return cleaned?.takeIf { it.isNotEmpty() && it != "." && it != ".." }
    }

    private fun resolveMimeType(uri: Uri, name: String): String {
        fun clean(value: String?): String? =
            value?.trim()?.takeIf { it.isNotEmpty() && !it.endsWith("/*") }

        val fromResolver = try {
            contentResolver.getType(uri)
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot resolve MIME type for $uri", e)
            null
        }
        clean(fromResolver)?.let { return it }
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return "application/octet-stream"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareActivityContent(files: List<FileInfo>, shortcutTarget: KnownDevice? = null) {
    val context = LocalContext.current
    val discoveredDevices = deviceScanner()
    var knownDevices by remember { mutableStateOf(KnownDevices.load(context)) }
    var autoStarted by remember { mutableStateOf(false) }
    val activity = context as? Activity

    LifecycleResumeEffect(context) {
        knownDevices = KnownDevices.load(context)
        DeviceShortcuts.refresh(context)
        onPauseOrDispose { }
    }

    // Direct Share chip: as soon as the remembered device answers a BLE scan,
    // start sending without making the user tap through the picker again.
    val shortcutMatches = shortcutTarget?.let { target ->
        discoveredDevices.filter { KnownDevices.matches(target, it) }
    } ?: emptyList()
    val shortcutMatch = shortcutMatches.singleOrNull()
    LaunchedEffect(shortcutMatch, shortcutTarget) {
        if (shortcutTarget != null && shortcutMatch != null && !autoStarted) {
            autoStarted = true
            knownDevices = KnownDevices.touch(context, shortcutMatch)
            DeviceShortcuts.refresh(context)
            val task = TaskInfo(id = Random.nextInt(), device = shortcutMatch, files = files)
            if (P2pSenderService.startTaskChecked(context, task)) {
                context.startActivity(TransferActivity.intent(context))
                activity?.finish()
            }
        }
    }

    val sortedDevices = discoveredDevices.sortedWith(
        compareByDescending<DiscoveredDevice> { d ->
            knownDevices.any { it.favorite && KnownDevices.matches(it, d) }
        }
    )
    val listState = rememberLazyListState()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.choose_recipient)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(
                start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp
            ),
        ) {
            if (shortcutTarget != null && shortcutMatches.isEmpty()) {
                item {
                    ScanningCard(
                        text = stringResource(R.string.looking_for_device, shortcutTarget.name)
                    )
                }
            } else if (discoveredDevices.isEmpty()) {
                item {
                    ScanningCard(text = stringResource(R.string.scanning_desc))
                }
            }
            items(sortedDevices, key = { it.device.address?.takeIf { addr -> addr.isNotBlank() } ?: it.id }) { device ->
                val isFavorite = knownDevices.any { it.favorite && KnownDevices.matches(it, device) }
                DefaultCard(onClick = {
                    knownDevices = KnownDevices.touch(context, device)
                    DeviceShortcuts.refresh(context)
                    val task = TaskInfo(
                        id = Random.nextInt(),
                        device = device,
                        files = files
                    )
                    if (P2pSenderService.startTaskChecked(context, task)) {
                        context.startActivity(TransferActivity.intent(context))
                        activity?.finish()
                    }
                }) {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BrandVisuals.BrandBadge(brand = device.brand) {
                            Icon(
                                imageVector = Icons.Rounded.Devices,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Spacer(Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (BuildConfig.DEBUG) {
                                    "${device.name} (${device.id}, ${device.device.address})"
                                } else {
                                    device.name
                                },
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = device.brand ?: stringResource(R.string.unknown),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = {
                            knownDevices = KnownDevices.toggleFavorite(context, device)
                            DeviceShortcuts.refresh(context)
                        }) {
                            Icon(
                                imageVector = if (isFavorite) Icons.Rounded.Star else Icons.Outlined.StarBorder,
                                contentDescription = null,
                                tint = if (isFavorite) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanningCard(text: String) {
    DefaultCard {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 3.dp,
            )
            Spacer(Modifier.width(16.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun deviceScanner(): List<DiscoveredDevice> {
    val context = LocalContext.current
    var discoveredDevices by remember { mutableStateOf(emptyList<DiscoveredDevice>()) }
    val lastSeen = remember { mutableMapOf<String, Long>() }
    val devicesLock = remember { Any() }

    // Drop devices that stopped advertising so stale entries do not linger.
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            val cutoff = SystemClock.elapsedRealtime() - 6000
            synchronized(devicesLock) {
                val stale = lastSeen.filterValues { it < cutoff }.keys.toSet()
                if (stale.isNotEmpty()) {
                    stale.forEach { lastSeen.remove(it) }
                    discoveredDevices = discoveredDevices.filter { dev ->
                        dev.device.address !in stale
                    }
                }
            }
        }
    }

    LifecycleResumeEffect(context) {
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager.adapter

        val callback = object : ScanCallback() {
            override fun onScanFailed(errorCode: Int) {
                println()
            }

            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val parsed = parseAllianceResult(result) ?: return
                val newDevice = DiscoveredDevice(
                    result.device,
                    parsed.senderId,
                    parsed.name,
                    parsed.brand,
                    parsed.supports5Ghz,
                    parsed.homeFreq
                )
                var replaced = false
                synchronized(devicesLock) {
                    lastSeen[result.device.address] = SystemClock.elapsedRealtime()
                    val newList = discoveredDevices.map {
                        if (it.id == parsed.senderId) {
                            replaced = true
                            newDevice
                        } else {
                            it
                        }
                    }.toMutableList()
                    if (!replaced) {
                        newList.add(newDevice)
                    }
                    discoveredDevices = newList
                }
            }
        }

        var startedScanner: BluetoothLeScanner? = null

        if (adapter != null) {
            val scanner = adapter.bluetoothLeScanner
            val filters = listOf(
                ScanFilter.Builder().setServiceUuid(ParcelUuid(BleUtils.ADV_SERVICE_UUID)).build()
            )
            val settings =
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

            try {
                scanner.startScan(filters, settings, callback)
                startedScanner = scanner
                Log.d(TAG, "Started scanning")
            } catch (e: SecurityException) {
                Log.e(TAG, "Failed to start scan", e)
            }
        }

        onPauseOrDispose {
            try {
                startedScanner?.stopScan(callback)
                Log.d(TAG, "Stopped scanning")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop scan", e)
            }
            synchronized(devicesLock) {
                lastSeen.clear()
                discoveredDevices = emptyList()
            }
        }
    }

    return discoveredDevices
}
