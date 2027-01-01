package moe.reimu.catshare.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.models.TaskInfo
import moe.reimu.catshare.models.TransferDirection
import moe.reimu.catshare.models.TransferPhase
import moe.reimu.catshare.models.TransferState

/**
 * Process-wide transfer state shared by the foreground services and the
 * TransferActivity UI. Keeps the UI independent of notification content.
 */
object TransferMonitor {
    private val _state = MutableStateFlow<TransferState?>(null)
    val state: StateFlow<TransferState?> = _state.asStateFlow()

    private var lastSampleNs = 0L
    private var lastSampleBytes = 0L

    @Synchronized
    fun startSend(task: TaskInfo) {
        val files = task.files
        val first = files.firstOrNull()
        lastSampleNs = 0L
        lastSampleBytes = 0L
        _state.value = TransferState(
            direction = TransferDirection.SEND,
            phase = TransferPhase.PREPARING,
            deviceName = task.device.name,
            fileName = if (files.size == 1) first?.name else null,
            fileNames = files.map { it.name },
            fileCount = files.size,
            totalBytes = files.sumOf { it.size },
            localTaskId = task.id,
            isText = files.size == 1 && first?.textContent != null,
        )
    }

    @Synchronized
    fun startReceive(deviceName: String, localTaskId: Int) {
        lastSampleNs = 0L
        lastSampleBytes = 0L
        _state.value = TransferState(
            direction = TransferDirection.RECEIVE,
            phase = TransferPhase.PREPARING,
            deviceName = deviceName,
            localTaskId = localTaskId,
        )
    }

    @Synchronized
    fun setPhase(phase: TransferPhase, message: String? = null) {
        val cur = _state.value ?: return
        _state.value = cur.copy(phase = phase, message = message)
    }

    @Synchronized
    fun setRequestInfo(
        senderName: String,
        fileName: String,
        fileCount: Int,
        totalSize: Long,
        isText: Boolean,
    ) {
        val cur = _state.value ?: return
        _state.value = cur.copy(
            deviceName = senderName.ifBlank { cur.deviceName },
            fileName = if (fileCount == 1) fileName else null,
            fileNames = if (isText) listOf("Shared text") else listOf(fileName),
            fileCount = fileCount,
            totalBytes = totalSize,
            isText = isText,
        )
    }

    @Synchronized
    fun updateProgress(transferred: Long, total: Long? = null) {
        val cur = _state.value ?: return
        val now = System.nanoTime()
        if (lastSampleNs == 0L) {
            lastSampleNs = now
            lastSampleBytes = transferred
        }
        val dt = (now - lastSampleNs) / 1_000_000_000.0
        var speed = cur.speedBytesPerSec
        if (dt >= 0.15) {
            val instant = ((transferred - lastSampleBytes) / dt).coerceAtLeast(0.0)
            speed = if (cur.speedBytesPerSec <= 0) {
                instant.toLong()
            } else {
                (cur.speedBytesPerSec * 0.6 + instant * 0.4).toLong()
            }
            lastSampleNs = now
            lastSampleBytes = transferred
        }
        _state.value = cur.copy(
            phase = TransferPhase.TRANSFERRING,
            transferredBytes = transferred,
            totalBytes = total ?: cur.totalBytes,
            speedBytesPerSec = speed,
        )
    }

    @Synchronized
    fun complete(
        receivedFiles: List<ReceivedFile> = emptyList(),
        partial: Boolean = false,
        message: String? = null,
        transferDurationMs: Long = 0L,
        extractDurationMs: Long = 0L,
    ) {
        val cur = _state.value ?: return
        _state.value = cur.copy(
            phase = TransferPhase.COMPLETED,
            finishedAtMs = System.currentTimeMillis(),
            transferDurationMs = transferDurationMs,
            extractDurationMs = extractDurationMs,
            transferredBytes = if (cur.totalBytes > 0) cur.totalBytes else cur.transferredBytes,
            speedBytesPerSec = 0,
            receivedFiles = receivedFiles,
            partial = partial,
            message = message,
            fileNames = if (receivedFiles.isNotEmpty()) receivedFiles.map { it.name } else cur.fileNames,
        )
    }

    @Synchronized
    fun fail(message: String) {
        val cur = _state.value ?: return
        _state.value = cur.copy(
            phase = TransferPhase.FAILED,
            finishedAtMs = System.currentTimeMillis(),
            speedBytesPerSec = 0,
            message = message,
        )
    }

    @Synchronized
    fun cancel(local: Boolean, message: String) {
        val cur = _state.value ?: return
        _state.value = cur.copy(
            phase = TransferPhase.CANCELLED,
            finishedAtMs = System.currentTimeMillis(),
            speedBytesPerSec = 0,
            cancelledByRemote = !local,
            message = message,
        )
    }
}
