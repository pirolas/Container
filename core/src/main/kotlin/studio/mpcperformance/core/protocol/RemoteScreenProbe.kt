package studio.mpcperformance.core.protocol

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

data class ProbeResult(val host: String, val port: Int, val protocolVersion: Int, val flags: Int, val connectMs: Long)

/**
 * LAN discovery by probing: the MPC does not document any discovery service (no mDNS/Bonjour name is
 * published), so the only verifiable signal is the Hello message ("RSCR" magic) that the Remote Screen
 * service sends right after a TCP connection to port 7447. The probe reads Hello and closes the socket
 * without authenticating. Only private (RFC 1918) /24 networks of the phone's own interfaces are scanned.
 */
object RemoteScreenProbe {
    fun probe(host: String, port: Int = ProtocolConstants.DEFAULT_PORT, connectTimeoutMs: Int = 350, readTimeoutMs: Int = 1500): ProbeResult? {
        val t0 = System.nanoTime()
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
                val connectMs = (System.nanoTime() - t0) / 1_000_000
                s.soTimeout = readTimeoutMs
                val input = s.getInputStream()
                val head = ByteArray(5)
                readFully(input, head)
                if (head[0].toInt() != MsgType.HELLO) return null
                val len = (head[1].toInt() and 0xff) or ((head[2].toInt() and 0xff) shl 8)
                if (len < 24 || len > 4096 || head[3].toInt() != 0 || head[4].toInt() != 0) return null
                val body = ByteArray(len)
                readFully(input, body)
                val hello = runCatching { Hello.parse(body, len) }.getOrNull() ?: return null
                ProbeResult(host, port, hello.version, hello.flags, connectMs)
            }
        } catch (e: IOException) {
            null
        }
    }

    private fun readFully(input: java.io.InputStream, b: ByteArray) {
        var got = 0
        while (got < b.size) {
            val r = input.read(b, got, b.size - got)
            if (r < 0) throw IOException("eof")
            got += r
        }
    }

    fun isPrivateIpv4(a: ByteArray): Boolean {
        if (a.size != 4) return false
        val b0 = a[0].toInt() and 0xff; val b1 = a[1].toInt() and 0xff
        return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
    }

    /**
     * Scans every host of the given /24 prefixes (e.g. "192.168.1.") with bounded concurrency.
     * [onFound] is called from worker threads.
     */
    fun scan(prefixes: Collection<String>, port: Int, exclude: Set<String>, onFound: (ProbeResult) -> Unit, cancelled: () -> Boolean): List<ProbeResult> {
        val pool = Executors.newFixedThreadPool(32)
        try {
            val futures = ArrayList<Future<ProbeResult?>>()
            for (p in prefixes) for (i in 1..254) {
                val host = "$p$i"
                if (host in exclude) continue
                futures += pool.submit(Callable { if (cancelled()) null else probe(host, port)?.also(onFound) })
            }
            return futures.mapNotNull { runCatching { it.get(10, TimeUnit.SECONDS) }.getOrNull() }
        } finally {
            pool.shutdownNow()
        }
    }
}
