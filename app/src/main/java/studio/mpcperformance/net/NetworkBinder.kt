package studio.mpcperformance.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket

/**
 * When the phone has both Wi-Fi (without Internet, e.g. a studio router) and mobile data, Android routes
 * unbound sockets through mobile data and the MPC becomes unreachable. Binding the socket to the network
 * whose subnet contains the MPC address avoids that. Hotspot clients need no binding (local route).
 */
object NetworkBinder {
    fun networkFor(ctx: Context, host: String): Network? {
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() as? Inet4Address ?: return null
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) {
                val a = la.address as? Inet4Address ?: continue
                if (sameSubnet(a.address, addr.address, la.prefixLength)) return n
            }
        }
        return null
    }

    fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        var bits = prefix
        for (i in 0 until 4) {
            val m = when { bits >= 8 -> 0xff; bits <= 0 -> 0; else -> (0xff shl (8 - bits)) and 0xff }
            if ((a[i].toInt() and m) != (b[i].toInt() and m)) return false
            bits -= 8
        }
        return true
    }

    fun socketFactory(ctx: Context, host: String): (() -> Socket)? {
        val n = networkFor(ctx, host) ?: return null
        return { n.socketFactory.createSocket() }
    }
}
