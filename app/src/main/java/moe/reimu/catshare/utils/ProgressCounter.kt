package moe.reimu.catshare.utils

class ProgressCounter(private val totalSize: Long, private val callback: (Long, Long) -> Unit) {
    private var lastProgressUpdate = 0L

    fun update(processedSize: Long) {
        val now = System.nanoTime()
        if (lastProgressUpdate == 0L || now - lastProgressUpdate >= 100_000_000L) {
            callback(totalSize, processedSize)
            lastProgressUpdate = now
        }
    }
}