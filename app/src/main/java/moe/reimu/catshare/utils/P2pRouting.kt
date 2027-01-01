package moe.reimu.catshare.utils

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.net.Socket
import okhttp3.Dns
import javax.net.SocketFactory

/**
 * Socket factory for the Wi-Fi Direct receiver. When the device keeps its
 * regular Wi-Fi/cellular connection while joined to a P2P group (concurrent
 * radios), Android routes normal app sockets through the default network and
 * never reaches the group owner's 192.168.49.1. Bind to a ConnectivityManager
 * network carrying the P2P transport when one is exposed.
 */
class P2pSocketFactory(private val context: Context) : SocketFactory() {
    private fun delegate(): SocketFactory {
        val net = P2pRouting.findP2pNetwork(context)
        return net?.socketFactory ?: SocketFactory.getDefault()
    }

    override fun createSocket(): Socket = delegate().createSocket()
    override fun createSocket(host: String?, port: Int): Socket =
        delegate().createSocket(host, port)
    override fun createSocket(
        host: String?, port: Int, localHost: InetAddress?, localPort: Int
    ): Socket = delegate().createSocket(host, port, localHost, localPort)
    override fun createSocket(host: InetAddress?, port: Int): Socket =
        delegate().createSocket(host, port)
    override fun createSocket(
        address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int
    ): Socket = delegate().createSocket(address, port, localAddress, localPort)
}

data class P2pRoute(val iface: String, val table: String, val subnet: String)

object P2pRouting {
    private const val TAG = "P2pRouting"

    fun findP2pNetwork(context: Context): android.net.Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return try {
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                val lp = cm.getLinkProperties(net)
                val iface = lp?.interfaceName ?: ""
                val p2pIface = iface.startsWith("p2p") && !iface.startsWith("p2p-dev")
                val p2pCap = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P) == true
                p2pIface || p2pCap
            }?.also { net ->
                Log.i(TAG, "P2P network available: $net iface=${cm.getLinkProperties(net)?.interfaceName}")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot enumerate networks", e)
            null
        }
    }

    /**
     * Scoped IPv6 link-local Inet6Address of the Linux sender (fe80::38 on the
     * active p2p interface). Link-local NDP works from the phone GO even when
     * its IPv4 ARP/DHCP and the RA /64 route to the client fail.
     */
    fun p2pPeerLinkLocal(ifaceName: String): Inet6Address? {
        try {
            val nif = NetworkInterface.getByName(ifaceName) ?: return null
            if (!nif.isUp) return null
            val bytes = ByteArray(16)
            bytes[0] = 0xfe.toByte()
            bytes[1] = 0x80.toByte()
            bytes[15] = 0x38
            val addr = Inet6Address.getByAddress("p2p-peer", bytes, nif)
            Log.i(TAG, "P2P link-local peer fe80::38 on $ifaceName")
            return addr
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot build P2P link-local peer", e)
            return null
        }
    }

    /** Custom DNS used only for the scoped P2P connection. */
    fun p2pDns(ifaceProvider: () -> String?): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (hostname != "p2p-peer") return Dns.SYSTEM.lookup(hostname)
            val iface = ifaceProvider() ?: return emptyList()
            val addr = p2pPeerLinkLocal(iface)
            return if (addr != null) listOf(addr) else emptyList()
        }
    }

    private fun hasP2pNetwork(context: Context): Boolean = findP2pNetwork(context) != null

    private fun findP2pInterface(): String? {
        try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (intf in Collections.list(ifs)) {
                if (!intf.isUp) continue
                val name = intf.name
                val v4 = intf.inetAddresses.asSequence()
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull() ?: continue
                val isP2pName = name.startsWith("p2p") && !name.startsWith("p2p-dev")
                val isP2pSubnet = v4.hostAddress?.startsWith("192.168.49.") == true
                if (isP2pName && isP2pSubnet) return name
                if (isP2pName) fallback = name
            }
            return fallback
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot enumerate interfaces", e)
            return null
        }
    }

    private fun runRoot(command: String): String? {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { out.append(it).append('\n') }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val done = proc.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
                reader.join(500)
                return null
            }
            reader.join(500)
            if (proc.exitValue() != 0) {
                Log.w(TAG, "root command failed: $command -> $out")
                null
            } else {
                out.toString().trim()
            }
        } catch (e: Throwable) {
            Log.i(TAG, "root unavailable: ${e.message}")
            null
        }
    }

    /**
     * Last-resort fallback for devices with concurrent Wi-Fi/P2P where Android
     * keeps the P2P interface off ConnectivityManager: with root, add a route to
     * the group subnet in the current default network's table.
     */
    fun addRootRoute(context: Context, gateway: String): P2pRoute? {
        if (hasP2pNetwork(context)) return null
        val parts = gateway.split(".")
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null
        val subnet = "${octets[0]}.${octets[1]}.${octets[2]}.0/24"
        val iface = findP2pInterface() ?: run {
            Log.i(TAG, "No P2P interface found for root route")
            return null
        }
        if (!Regex("^[A-Za-z0-9_.-]{1,32}$").matches(iface)) return null
        val tableOut = runRoot("ip route get 8.8.8.8 2>/dev/null") ?: return null
        val table = Regex("\\btable\\s+(\\S+)").find(tableOut)?.groupValues?.get(1) ?: "wlan0"
        if (!Regex("^[A-Za-z0-9_.-]{1,32}$").matches(table)) return null
        // Never replace or later delete an existing route owned by someone else.
        val existing = runRoot("ip route show $subnet table $table") ?: return null
        if (existing.isNotBlank()) {
            Log.i(TAG, "Route $subnet already exists in table $table; leaving it untouched")
            return null
        }
        val result = runRoot("ip route add $subnet dev $iface table $table")
        if (result == null) return null
        Log.i(TAG, "Added route $subnet dev $iface table $table")
        return P2pRoute(iface, table, subnet)
    }

    fun removeRootRoute(route: P2pRoute) {
        if (!Regex("^[A-Za-z0-9_.-]{1,32}$").matches(route.iface) ||
            !Regex("^[A-Za-z0-9_.-]{1,32}$").matches(route.table) ||
            !Regex("^[0-9.]+/24$").matches(route.subnet)
        ) return
        runRoot("ip route del ${route.subnet} dev ${route.iface} table ${route.table}")
        Log.i(TAG, "Removed route ${route.subnet} dev ${route.iface} table ${route.table}")
    }

    fun describeNetwork(context: Context): String {
        val net = findP2pNetwork(context)
        return if (net != null) "ConnectivityManager network $net" else "no P2P network"
    }
}
