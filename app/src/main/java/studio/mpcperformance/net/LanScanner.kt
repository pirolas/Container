package studio.mpcperformance.net

import studio.mpcperformance.core.protocol.ProbeResult
import studio.mpcperformance.core.protocol.RemoteScreenProbe
import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalNet(val iface: String, val address: String, val prefix: String) {
    val kind: String get() = when {
        iface.startsWith("wlan") -> "Wi-Fi"
        iface.startsWith("ap") || iface.startsWith("swlan") || iface.startsWith("softap") -> "Hotspot del telefono"
        iface.startsWith("rndis") || iface.startsWith("usb") || iface.startsWith("ncm") -> "USB"
        iface.startsWith("eth") -> "Ethernet/USB"
        else -> iface
    }
}

/**
 * Finds MPCs by probing port 7447 on every private IPv4 /24 the phone is attached to: Wi-Fi client,
 * the phone's own hotspot (where the MPC is the client) and USB/Ethernet interfaces.
 */
object LanScanner {
    fun localNetworks(): List<LocalNet> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                ni.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .filter { RemoteScreenProbe.isPrivateIpv4(it.address) }
                    .map { a ->
                        val b = a.address
                        LocalNet(ni.name, a.hostAddress ?: "", "${b[0].toInt() and 0xff}.${b[1].toInt() and 0xff}.${b[2].toInt() and 0xff}.")
                    }
            }
    }.getOrDefault(emptyList())

    fun scan(port: Int, onFound: (ProbeResult) -> Unit, cancelled: () -> Boolean): List<ProbeResult> {
        val nets = localNetworks()
        if (nets.isEmpty()) return emptyList()
        return RemoteScreenProbe.scan(nets.map { it.prefix }.distinct(), port, nets.map { it.address }.toSet(), onFound, cancelled)
    }
}
