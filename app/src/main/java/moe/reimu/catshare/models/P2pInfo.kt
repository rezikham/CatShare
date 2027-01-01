package moe.reimu.catshare.models

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

@Serializable
@Parcelize
data class P2pInfo(
    val id: String?,
    val ssid: String = "",
    val psk: String = "",
    val mac: String = "",
    val port: Int,
    val key: String? = null,
    val catShare: Int? = null,
    /** Operating frequency (MHz) of the Wi-Fi Direct group, so the receiver can scan only that channel. */
    val freq: Int? = null,
    /** Phone's home-Wi-Fi IPv4 address, for a direct LAN path that avoids Wi-Fi Direct. */
    val lanIp: String? = null,
    /** Sender asks this receiver to create the Wi-Fi Direct group (GO) on 5 GHz. */
    val receiverGo: Boolean = false,
    /** One-time token required on the sender's WebSocket and download endpoints. */
    val auth: String? = null,
    /** SHA-256 hex fingerprint of the sender's TLS certificate. */
    val certFp: String? = null,
    /** Secure handshake version (2 = AES-GCM with encrypted token/pin). */
    val v: Int? = null,
    /** Compact encrypted v2 credential bundle: ssid, psk, mac, auth, certFp. */
    val enc: String? = null,
) : Parcelable