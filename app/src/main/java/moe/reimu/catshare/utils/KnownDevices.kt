package moe.reimu.catshare.utils

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.reimu.catshare.models.DiscoveredDevice

/**
 * A device the user has sent to or marked as a favorite. Used to publish
 * Direct Share shortcuts and as a stable record across scans.
 */
@Serializable
data class KnownDevice(
    val key: String,
    val name: String,
    val brand: String? = null,
    val address: String? = null,
    val favorite: Boolean = false,
    val lastUsedAt: Long = 0L,
)

object KnownDevices {
    private const val PREFS = "catShareKnownDevices"
    private const val PREFS_KEY = "devices"
    private const val PLACEHOLDER_MAC = "02:00:00:00:00:00"

    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun load(context: Context): List<KnownDevice> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREFS_KEY, null) ?: return emptyList()
        return try {
            json.decodeFromString<List<KnownDevice>>(raw)
        } catch (e: Throwable) {
            emptyList()
        }
    }

    private fun save(context: Context, devices: List<KnownDevice>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREFS_KEY, json.encodeToString(devices)).apply()
    }

    private fun usableAddress(address: String?): String? =
        address?.takeIf { it.isNotBlank() && it != PLACEHOLDER_MAC }

    fun deviceKey(name: String, address: String?): String {
        val addr = usableAddress(address)
        return if (addr != null) "ble:${addr.uppercase()}" else "name:$name"
    }

    /** Matches a stored device to a live BLE result, tolerating randomized BLE addresses. */
    fun matches(known: KnownDevice, d: DiscoveredDevice): Boolean {
        val addr = d.device.address
        if (!known.address.isNullOrBlank() && known.address.equals(addr, ignoreCase = true)) {
            return true
        }
        return known.name.equals(d.name, ignoreCase = true) &&
            (known.brand == null || known.brand == d.brand)
    }

    /** Records a successful/attempted send so it shows up as a recent Direct Share target. */
    @Synchronized
    fun touch(context: Context, d: DiscoveredDevice): List<KnownDevice> {
        val now = System.currentTimeMillis()
        val key = deviceKey(d.name, d.device.address)
        val addr = usableAddress(d.device.address)
        val current = load(context).toMutableList()
        val idx = current.indexOfFirst { it.key == key || matches(it, d) }
        if (idx >= 0) {
            current[idx] = current[idx].copy(
                key = key,
                name = d.name,
                brand = d.brand,
                address = addr,
                lastUsedAt = now,
            )
        } else {
            current.add(KnownDevice(key, d.name, d.brand, addr, favorite = false, lastUsedAt = now))
        }
        save(context, current)
        return current
    }

    /** Toggles the favorite flag; favorites are always published as shortcuts. */
    @Synchronized
    fun toggleFavorite(context: Context, d: DiscoveredDevice): List<KnownDevice> {
        val key = deviceKey(d.name, d.device.address)
        val addr = usableAddress(d.device.address)
        val current = load(context).toMutableList()
        val idx = current.indexOfFirst { it.key == key || matches(it, d) }
        if (idx >= 0) {
            current[idx] = current[idx].copy(
                key = key,
                name = d.name,
                brand = d.brand,
                address = addr,
                favorite = !current[idx].favorite,
            )
        } else {
            current.add(KnownDevice(key, d.name, d.brand, addr, favorite = true))
        }
        save(context, current)
        return current
    }
}
