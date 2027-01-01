package moe.reimu.catshare

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.models.TransferDirection
import moe.reimu.catshare.models.TransferPhase
import moe.reimu.catshare.models.TransferState
import moe.reimu.catshare.services.P2pReceiverService
import moe.reimu.catshare.services.P2pSenderService
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.TransferMonitor

class TransferActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CatShareTheme {
                TransferScreen(onClose = { finish() })
            }
        }
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, TransferActivity::class.java)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransferScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val state by TransferMonitor.state.collectAsState()

    val title = when {
        state == null -> stringResource(R.string.transfer_title)
        state!!.phase == TransferPhase.WAITING_FOR_ACCEPT -> stringResource(R.string.incoming_transfer_title)
        state!!.direction == TransferDirection.SEND -> stringResource(R.string.sending)
        else -> stringResource(R.string.receiving)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.close))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (state == null) {
                EmptyState(onClose)
            } else {
                TransferContent(state!!, context, onClose)
            }
        }
    }
}

@Composable
private fun EmptyState(onClose: () -> Unit) {
    Spacer(Modifier.height(48.dp))
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.size(96.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Rounded.InsertDriveFile,
                contentDescription = null,
                modifier = Modifier.size(44.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Text(
        stringResource(R.string.no_active_transfer),
        style = MaterialTheme.typography.titleLarge,
        textAlign = TextAlign.Center,
    )
    Button(onClick = onClose) { Text(stringResource(R.string.done)) }
}

@Composable
private fun TransferContent(state: TransferState, context: Context, onClose: () -> Unit) {
    when (state.phase) {
        TransferPhase.PREPARING, TransferPhase.CONNECTING, TransferPhase.TRANSFERRING -> {
            ActiveTransfer(state)
        }

        TransferPhase.WAITING_FOR_ACCEPT -> {
            IncomingRequest(state)
        }

        TransferPhase.COMPLETED -> {
            CompletedTransfer(state, context, onClose)
        }

        TransferPhase.FAILED, TransferPhase.CANCELLED -> {
            FailedTransfer(state, context, onClose)
        }
    }
}

@Composable
private fun ActiveTransfer(state: TransferState) {
    val context = LocalContext.current
    val transferring = state.phase == TransferPhase.TRANSFERRING
    val total = state.totalBytes
    val fraction = if (total > 0) {
        (state.transferredBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    } else null

    Spacer(Modifier.height(8.dp))
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(196.dp)) {
        if (transferring && fraction != null) {
            CircularProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxSize(),
                strokeWidth = 14.dp,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                color = MaterialTheme.colorScheme.primary,
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier.fillMaxSize(),
                strokeWidth = 14.dp,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (transferring && fraction != null) {
                Text(
                    text = "${(fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = when (state.phase) {
                    TransferPhase.PREPARING -> stringResource(R.string.preparing)
                    TransferPhase.CONNECTING -> stringResource(R.string.connecting)
                    else -> stringResource(
                        if (state.direction == TransferDirection.SEND) R.string.sending
                        else R.string.receiving
                    )
                },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (transferring && total > 0) {
        val fmt = { value: Long -> Formatter.formatShortFileSize(context, value) }
        val speed = if (state.speedBytesPerSec > 0) {
            "${fmt(state.speedBytesPerSec)}/s"
        } else null
        val eta = if (state.speedBytesPerSec > 0 && total > state.transferredBytes) {
            val seconds = (total - state.transferredBytes) / state.speedBytesPerSec
            formatEta(seconds)
        } else null
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            Metric("${fmt(state.transferredBytes)} / ${fmt(total)}", stringResource(R.string.progress_label))
            if (speed != null) Metric(speed, stringResource(R.string.speed))
            if (eta != null) Metric(eta, stringResource(R.string.eta))
        }
    } else if (transferring) {
        val done = Formatter.formatShortFileSize(context, state.transferredBytes)
        Text(
            text = stringResource(R.string.received_amount, done),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    TransferInfoCard(state)

    val taskId = state.localTaskId
    OutlinedButton(
        onClick = {
            if (taskId != null) {
                if (state.direction == TransferDirection.SEND) {
                    P2pSenderService.cancelTask(context, taskId)
                } else {
                    P2pReceiverService.cancelTask(context, taskId)
                }
            }
        },
        enabled = taskId != null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.cancel_transfer))
    }
}

@Composable
private fun IncomingRequest(state: TransferState) {
    val context = LocalContext.current
    Spacer(Modifier.height(12.dp))
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.size(120.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Rounded.Download,
                contentDescription = null,
                modifier = Modifier.size(56.dp),
            )
        }
    }
    Text(
        text = stringResource(R.string.incoming_files_from, state.deviceName),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
    )
    TransferInfoCard(state)
    val taskId = state.localTaskId
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(
            onClick = { if (taskId != null) P2pReceiverService.respondAccept(context, taskId, false) },
            enabled = taskId != null,
            modifier = Modifier.weight(1f),
        ) { Text(stringResource(R.string.reject)) }
        Button(
            onClick = { if (taskId != null) P2pReceiverService.respondAccept(context, taskId, true) },
            enabled = taskId != null,
            modifier = Modifier.weight(1f),
        ) { Text(stringResource(R.string.accept)) }
    }
}

@Composable
private fun CompletedTransfer(state: TransferState, context: Context, onClose: () -> Unit) {
    Spacer(Modifier.height(12.dp))
    val received = state.direction == TransferDirection.RECEIVE
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.size(120.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Rounded.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(60.dp),
            )
        }
    }
    Text(
        text = stringResource(
            when {
                state.isText -> R.string.text_shared
                state.direction == TransferDirection.SEND -> R.string.send_ok
                state.partial -> R.string.recv_partial
                else -> R.string.recv_ok
            }
        ),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
    )
    if (state.deviceName.isNotBlank()) {
        Text(
            text = stringResource(
                if (state.direction == TransferDirection.SEND) R.string.sent_to
                else R.string.received_from,
                state.deviceName
            ),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    TransferInfoCard(state)
    if (received && !state.isText) {
        CompletedSummaryCard(state)
    }
    if (received && state.receivedFiles.isNotEmpty()) {
        Button(
            onClick = { openReceived(context, state.receivedFiles) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                if (state.receivedFiles.size == 1) Icons.Rounded.InsertDriveFile else Icons.Rounded.FolderOpen,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(
                    if (state.receivedFiles.size == 1) R.string.open_file
                    else R.string.open_downloads
                )
            )
        }
        OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.done))
        }
    } else {
        Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.done))
        }
    }
}

@Composable
private fun CompletedSummaryCard(state: TransferState) {
    val context = LocalContext.current
    val elapsedMs = (state.finishedAtMs - state.startedAtMs).coerceAtLeast(1L)
    // Speed and transfer time exclude archive extraction; show extraction separately.
    val transferMs = state.transferDurationMs.takeIf { it > 0L } ?: elapsedMs
    val extractMs = state.extractDurationMs
    val bytes = maxOf(state.totalBytes, state.transferredBytes)
    val avgSpeed = if (bytes > 0) bytes * 1000L / transferMs else 0L
    val fmt = { value: Long -> Formatter.formatShortFileSize(context, value) }
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Text(
                text = stringResource(R.string.transfer_summary),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                Metric(
                    if (state.fileCount > 0) state.fileCount.toString() else "1",
                    stringResource(R.string.summary_files),
                )
                Metric(fmt(bytes), stringResource(R.string.summary_size))
                Metric(formatDuration(transferMs / 1000.0), stringResource(R.string.summary_time))
                Metric("${fmt(avgSpeed)}/s", stringResource(R.string.summary_speed))
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.summary_saved_to, "Downloads/CatShare"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (extractMs > 0L) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        R.string.summary_extract_time,
                        formatDuration(extractMs / 1000.0),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FailedTransfer(state: TransferState, context: Context, onClose: () -> Unit) {
    Spacer(Modifier.height(12.dp))
    val failed = state.phase == TransferPhase.FAILED
    Surface(
        shape = CircleShape,
        color = if (failed) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (failed) MaterialTheme.colorScheme.onErrorContainer
        else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(120.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                if (failed) Icons.Rounded.ErrorOutline else Icons.Rounded.Cancel,
                contentDescription = null,
                modifier = Modifier.size(58.dp),
            )
        }
    }
    Text(
        text = stringResource(
            if (failed) R.string.send_fail else R.string.transfer_cancelled
        ),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
    )
    val message = state.message
    if (!message.isNullOrBlank()) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
    TransferInfoCard(state)
    if (failed) {
        OutlinedButton(
            onClick = { context.startActivity(Intent(context, LogShareActivity::class.java)) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.share_log)) }
    }
    Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.done))
    }
}

@Composable
private fun TransferInfoCard(state: TransferState) {
    val context = LocalContext.current
    val names = when {
        state.isText -> listOf(context.getString(R.string.shared_text))
        state.fileNames.isNotEmpty() -> state.fileNames
        state.fileName != null -> listOf(state.fileName)
        else -> emptyList()
    }
    val subtitle = when {
        state.isText -> context.getString(R.string.shared_text)
        state.fileCount > 1 -> context.getString(R.string.file_count, state.fileCount)
        state.totalBytes > 0 -> Formatter.formatShortFileSize(context, state.totalBytes)
        else -> null
    }
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (state.direction == TransferDirection.SEND) {
                            Icons.Rounded.Upload
                        } else {
                            Icons.Rounded.Download
                        },
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.deviceName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (names.size > 1) {
                    Spacer(Modifier.height(4.dp))
                    names.take(3).forEach { name ->
                        Text(
                            text = "• $name",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (names.size > 3) {
                        Text(
                            text = "+${names.size - 3}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else if (names.size == 1 && state.fileCount <= 1 && !state.isText) {
                    Text(
                        text = names.first(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun Metric(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatDuration(seconds: Double): String {
    val s = seconds.coerceAtLeast(0.0)
    return if (s >= 60) {
        val mins = (s / 60).toInt()
        val secs = (s % 60).toInt()
        "${mins}m ${secs}s"
    } else {
        "%.1fs".format(s)
    }
}

private fun formatEta(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}

private fun openReceived(context: Context, files: List<ReceivedFile>) {
    val intent = if (files.size == 1) {
        val rf = files.first()
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(rf.uri, rf.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    } else {
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(
                "android.provider.extra.INITIAL_URI",
                "content://downloads/public_downloads".toUri()
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    try {
        context.startActivity(intent)
    } catch (_: Throwable) {
    }
}
