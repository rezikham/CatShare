package moe.reimu.catshare

import android.annotation.SuppressLint
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/** Trusts a self-signed server certificate only if its SHA-256 matches the BLE handshake. */
@SuppressLint("CustomX509TrustManager")
class PinnedTrustManager(private val expectedSha256: String?) : X509TrustManager {

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val expected = expectedSha256?.lowercase()?.takeIf { it.length == 64 }
            ?: throw CertificateException("Missing pinned server certificate fingerprint")
        val leaf = chain.firstOrNull() ?: throw CertificateException("No server certificate")
        val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        val got = digest.joinToString("") { "%02x".format(it) }
        if (got != expected) {
            throw CertificateException("Server certificate fingerprint mismatch")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
