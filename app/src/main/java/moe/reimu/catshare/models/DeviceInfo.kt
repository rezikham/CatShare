package moe.reimu.catshare.models

import kotlinx.serialization.Serializable

@Serializable
data class DeviceInfo(
    val state: Int,
    val key: String?,
    val mac: String,
    val catShare: Int? = null,
    /** Receiver's LAN IPv4 address, if it is on a Wi-Fi network reachable by the phone. */
    val lanIp: String? = null,
    /** Receiver explicitly asked to use the direct LAN path (catshare receive --lan). */
    val preferLan: Boolean = false,
    /** This receiver can create the Wi-Fi Direct group itself (reverse-GO extension). */
    val supportsReceiverGo: Boolean = false,
    /** Actual frequency (MHz) of the Wi-Fi Direct group once created. */
    val goFreq: Int? = null,
    /** Receiver supports the authenticated AES-GCM v2 handshake + token/pin. */
    val supportsAuth: Boolean = false
)
