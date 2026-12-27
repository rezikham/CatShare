package moe.reimu.catshare.utils

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import moe.reimu.catshare.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the last transfer failure and lets the user share it (together with
 * logcat) straight from the failure notification.
 */
object TransferLog {
    private const val TAG = "TransferLog"
    private const val MAX_LOGCAT_BYTES = 4 * 1024 * 1024

    private fun logDir(context: Context): File =
        File(context.cacheDir, "logs").apply { mkdirs() }

    /** Stores the most recent exception so the shared log always contains it. */
    fun recordError(context: Context, throwable: Throwable?) {
        if (throwable == null) return
        try {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            File(logDir(context), "last-error.txt").writeText(
                "$stamp\n\n${throwable.stackTraceToString()}\n"
            )
        } catch (e: Exception) {
            Log.w(TAG, "cannot record the last error", e)
        }
    }

    /** Dumps logcat plus the last error into a file and opens the share sheet. */
    fun shareLogs(context: Context) {
        Thread {
            try {
                val dir = logDir(context)
                val out = File(dir, "logcat.txt")
                out.outputStream().use { os ->
                    val lastError = File(dir, "last-error.txt")
                    if (lastError.exists()) {
                        os.write("===== last error =====\n".toByteArray())
                        lastError.inputStream().use { it.copyTo(os) }
                        os.write("\n\n===== logcat =====\n".toByteArray())
                    }
                    val proc = Runtime.getRuntime().exec("logcat -d -v threadtime")
                    try {
                        proc.inputStream.use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (total < MAX_LOGCAT_BYTES) {
                                val n = input.read(buffer)
                                if (n <= 0) break
                                os.write(buffer, 0, n)
                                total += n
                            }
                        }
                    } finally {
                        proc.destroy()
                    }
                }

                val uri = FileProvider.getUriForFile(
                    context,
                    "${BuildConfig.APPLICATION_ID}.fileProvider",
                    out
                )
                val send = Intent(Intent.ACTION_SEND)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .setType("text/plain")
                    .setFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                val chooser = Intent.createChooser(send, context.getString(moe.reimu.catshare.R.string.share_log_chooser))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            } catch (e: Exception) {
                Log.e(TAG, "cannot share logs", e)
            }
        }.start()
    }
}
