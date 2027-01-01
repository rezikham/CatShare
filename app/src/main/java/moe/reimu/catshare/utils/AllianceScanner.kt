package moe.reimu.catshare.utils

import android.bluetooth.le.ScanResult
import java.nio.ByteBuffer

/** One nearby 互传联盟 receiver parsed from its BLE advertisement. */
data class ScannedDevice(
    val address: String,
    val senderId: String,
    val name: String,
    val brand: String?,
    val supports5Ghz: Boolean,
    val homeFreq: Int?,
)

/** Parses the shared 互传联盟 BLE advertisement (used by CatShare, MiShare, OShare, realme Share). */
fun parseAllianceResult(result: ScanResult): ScannedDevice? {
    val record = result.scanRecord ?: return null
    var supports5Ghz = false
    var deviceName: String? = null
    var brandId: Byte? = null
    var senderId: String? = null
    var homeFreq: Int? = null

    for ((uuid, data) in record.serviceData.entries) {
        when (data.size) {
            6 -> {
                if (uuid.uuid != BleUtils.ADV_SERVICE_UUID) continue
                // UUID contains brand and 5GHz flag
                val buf = ByteBuffer.allocate(16)
                buf.putLong(uuid.uuid.mostSignificantBits)
                buf.putLong(uuid.uuid.leastSignificantBits)
                val arr = buf.array()
                supports5Ghz = arr[2].toInt() == 1
                brandId = arr[3]
                // Bytes 2..4: receiver's home Wi-Fi frequency hint (MHz, LE)
                val freq = (data[2].toInt() and 0xff) or
                    ((data[3].toInt() and 0xff) shl 8)
                if (freq in 2400..7200) homeFreq = freq
            }

            27 -> {
                // Data contains device name and ID
                val nameBuf = mutableListOf<Byte>()
                for (i in 10..25) {
                    if (data[i].toInt() != 0) {
                        nameBuf.add(data[i])
                    } else {
                        break
                    }
                }

                if (data.size < 26) continue
                val senderIdRaw = (data[8].toInt() and 0xff).shl(8) or (data[9].toInt() and 0xff)
                senderId = String.format("%04x", senderIdRaw)

                var name = nameBuf.toByteArray().decodeToString()
                if (name.lastOrNull() == '\t') {
                    name = name.removeSuffix("\t") + "..."
                }
                if (name.isNotEmpty()) deviceName = name
            }
        }
    }

    if (deviceName == null || senderId == null) {
        return null
    }
    return ScannedDevice(
        address = result.device.address ?: "",
        senderId = senderId,
        name = deviceName,
        brand = brandId?.let { DeviceUtils.deviceNameById(it) },
        supports5Ghz = supports5Ghz,
        homeFreq = homeFreq,
    )
}
