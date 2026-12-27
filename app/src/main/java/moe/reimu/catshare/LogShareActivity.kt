package moe.reimu.catshare

import android.app.Activity
import android.os.Bundle
import moe.reimu.catshare.utils.TransferLog

/**
 * Invisible trampoline used by the "Share log" notification action: it dumps
 * logcat and opens the system share sheet, then closes itself.
 */
class LogShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TransferLog.shareLogs(this)
        finish()
    }
}
