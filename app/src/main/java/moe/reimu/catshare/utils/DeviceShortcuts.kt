package moe.reimu.catshare.utils

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import moe.reimu.catshare.R
import moe.reimu.catshare.ShareActivity
import java.security.MessageDigest

/** Publishes favorite/recent devices as Android Direct Share targets (Sharing Shortcuts). */
object DeviceShortcuts {
    const val SHARE_TARGET_CATEGORY = "moe.reimu.catshare.category.DEVICE_SHARE_TARGET"
    const val EXTRA_DEVICE_KEY = "moe.reimu.catshare.extra.DEVICE_KEY"
    /** Extras used by the optional LSPosed sharesheet module for live nearby devices. */
    const val EXTRA_LIVE = "moe.reimu.catshare.extra.LIVE_TARGET"
    const val EXTRA_LIVE_NAME = "moe.reimu.catshare.extra.DEVICE_NAME"
    const val EXTRA_LIVE_ADDRESS = "moe.reimu.catshare.extra.DEVICE_ADDRESS"
    const val EXTRA_LIVE_BRAND = "moe.reimu.catshare.extra.DEVICE_BRAND"
    private const val MAX_SHORTCUTS = 3
    private const val TAG = "DeviceShortcuts"

    fun shortcutId(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return "dev-" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun refresh(context: Context) {
        val devices = KnownDevices.load(context)
            .sortedWith(compareByDescending<KnownDevice> { it.favorite }.thenByDescending { it.lastUsedAt })
            .take(MAX_SHORTCUTS)
        if (devices.isEmpty()) return
        val shortcuts = devices.map { dev ->
            val intent = Intent(context, ShareActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "*/*"
                putExtra(EXTRA_DEVICE_KEY, dev.key)
            }
            ShortcutInfoCompat.Builder(context, shortcutId(dev.key))
                .setShortLabel(dev.name.take(40))
                .setLongLabel("Send to ${dev.name.take(60)}")
                .setIcon(
                    brandIcon(dev.brand)
                        ?: IconCompat.createWithResource(context, R.drawable.ic_device_shortcut)
                )
                .setIntent(intent)
                .setLongLived(true)
                .setCategories(setOf(SHARE_TARGET_CATEGORY))
                .build()
        }
        try {
            if (ShortcutManagerCompat.isRateLimitingActive(context)) {
                Log.d(TAG, "Shortcut rate limiting active; keeping previous shortcuts")
                return
            }
            ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot update sharing shortcuts", e)
        }
    }

    private fun brandIcon(brand: String?): IconCompat? {
        val bmp = BrandVisuals.bitmap(brand, 192) ?: return null
        return IconCompat.createWithBitmap(bmp)
    }

    /** Resolves the device behind a Direct Share tap (system shortcut id, or launcher intent). */
    fun resolve(context: Context, intent: Intent): KnownDevice? {
        if (intent.getBooleanExtra(EXTRA_LIVE, false)) {
            val name = intent.getStringExtra(EXTRA_LIVE_NAME)?.takeIf { it.isNotBlank() }
            if (name != null) {
                val address = intent.getStringExtra(EXTRA_LIVE_ADDRESS)?.takeIf { it.isNotBlank() }
                return KnownDevice(
                    key = KnownDevices.deviceKey(name, address),
                    name = name,
                    brand = intent.getStringExtra(EXTRA_LIVE_BRAND)?.takeIf { it.isNotBlank() },
                    address = address,
                )
            }
        }
        val id = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)
        val key = intent.getStringExtra(EXTRA_DEVICE_KEY)
        val devices = KnownDevices.load(context)
        return devices.firstOrNull { id != null && shortcutId(it.key) == id }
            ?: devices.firstOrNull { key != null && it.key == key }
    }
}
