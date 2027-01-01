package moe.reimu.catshare.models

enum class TransferDirection { SEND, RECEIVE }

enum class TransferPhase {
    PREPARING,
    CONNECTING,
    WAITING_FOR_ACCEPT,
    TRANSFERRING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

/** In-process snapshot of the current transfer, rendered by TransferActivity. */
data class TransferState(
    val direction: TransferDirection,
    val phase: TransferPhase,
    val deviceName: String,
    val fileName: String? = null,
    val fileNames: List<String> = emptyList(),
    val fileCount: Int = 0,
    val totalBytes: Long = 0L,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val startedAtMs: Long = System.currentTimeMillis(),
    val finishedAtMs: Long = 0L,
    /** Actual network transfer time (excluding archive extraction), milliseconds. */
    val transferDurationMs: Long = 0L,
    /** Archive extraction/save time after the network transfer, milliseconds. */
    val extractDurationMs: Long = 0L,
    val localTaskId: Int? = null,
    val message: String? = null,
    val cancelledByRemote: Boolean = false,
    val partial: Boolean = false,
    val receivedFiles: List<ReceivedFile> = emptyList(),
    val isText: Boolean = false,
)
