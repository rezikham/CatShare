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
     * Linux sender's fixed IPv6 address `<P2P /64 prefix>::38`, using the
     * prefix Android assigned to the p2p interface. Lets the GO reach the
     * Linux client without IPv4 DHCP/ARP.
     */
    fun p2pPeerIpv6(): String? {
        try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in Collections.list(ifs)) {
                if (!intf.isUp) continue
                val name = intf.name
                if (!name.startsWith("p2p") || name.startsWith("p2p-dev")) continue
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (addr !is Inet6Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                    val b = addr.address
                    if (b.size != 16) continue
                    val first = b[0].toInt() and 0xff
                    if (!((first and 0xfe) == 0xfc || first == 0x20)) continue
                    val out = ByteArray(16)
                    System.arraycopy(b, 0, out, 0, 8)
                    out[15] = 0x38
                    val peer = java.net.InetAddress.getByAddress(out).hostAddress
                    Log.i(TAG, "P2P IPv6 peer $peer (from $name)")
                    return peer
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot derive P2P IPv6 peer", e)
        }
        return null
    }

    /**
     * Scoped IPv6 link-local Inet6Address of the Linux sender (fe80::38 on the
     * p2p interface). Link-local NDP works from the phone GO even when its
     * IPv4 ARP/DHCP and the RA /64 route to the client fail.
     */
    fun p2pPeerLinkLocal(): Inet6Address? {
        try {
            val name = p2pInterfaceName() ?: return null
            val nif = NetworkInterface.getByName(name) ?: return null
            val bytes = ByteArray(16)
            bytes[0] = 0xfe.toByte()
            bytes[1] = 0x80.toByte()
            bytes[15] = 0x38
            val addr = Inet6Address.getByAddress("p2p-peer", bytes, nif)
            Log.i(TAG, "P2P link-local peer ${addr.hostAddress}%$name")
            return addr
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot build P2P link-local peer", e)
            return null
        }
    }

    fun p2pDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addr = p2pPeerLinkLocal()
            return if (addr != null) listOf(addr) else emptyList()
        }
    }

    private fun p2pInterfaceName(): String? {
        try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in Collections.list(ifs)) {
                if (!intf.isUp) continue
                val name = intf.name
                if (name.startsWith("p2p") && !name.startsWith("p2p-dev")) return name
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Cannot enumerate P2P interfaces", e)
        }
        return null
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
                val isP2pName = name.startsWith("p2p")
                val isP2pSubnet = v4.hostAddress?.startsWith("192.168.49.") == true
                if (isP2pName && isP2pSubnet) return name
                if (isP2pName || isP2pSubnet) fallback = name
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
            val out = proc.inputStream.bufferedReader().readText()
            val done = proc.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) {
                proc.destroy()
                return null
            }
            if (proc.exitValue() != 0) {
                Log.w(TAG, "root command failed: $command -> $out")
                null
            } else {
                out.trim()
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
        val subnet = "${parts[0]}.${parts[1]}.${parts[2]}.0/24"
        val iface = findP2pInterface() ?: run {
            Log.i(TAG, "No P2P interface found for root route")
            return null
        }
        val tableOut = runRoot("ip route get 8.8.8.8 2>/dev/null") ?: return null
        val table = Regex("\\btable\\s+(\\S+)").find(tableOut)?.groupValues?.get(1) ?: "wlan0"
        val result = runRoot("ip route replace $subnet dev $iface table $table")
        if (result == null) return null
        Log.i(TAG, "Added route $subnet dev $iface table $table")
        return P2pRoute(iface, table, subnet)
    }

    fun removeRootRoute(route: P2pRoute) {
        runRoot("ip route del ${route.subnet} dev ${route.iface} table ${route.table}")
        Log.i(TAG, "Removed route ${route.subnet} dev ${route.iface} table ${route.table}")
    }

    fun describeNetwork(context: Context): String {
        val net = findP2pNetwork(context)
        return if (net != null) "ConnectivityManager network $net" else "no P2P network"
    }
}
