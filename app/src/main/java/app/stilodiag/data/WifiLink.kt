package app.stilodiag.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import app.stilodiag.obd.Link
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * TCP link bound to WiFi. The adapter's network has no internet, so without this
 * binding Android may send the traffic over mobile data instead.
 */
class WifiLink private constructor(
    private val socket: Socket,
    private val release: () -> Unit,
) : Link {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val buffer = ByteArray(1024)

    override fun read(timeoutMs: Int): ByteArray? {
        socket.soTimeout = timeoutMs.coerceAtLeast(1)
        val n = try {
            input.read(buffer)
        } catch (_: SocketTimeoutException) {
            return null
        }
        if (n < 0) throw IOException("Adapter je prekinuo vezu.")
        return buffer.copyOf(n)
    }

    override fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    override fun close() {
        runCatching { socket.close() }
        release()
    }

    companion object {
        private fun describe(c: NetworkCapabilities) =
            "internet: ${if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "da" else "ne"}, " +
                "VPN: ${if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) "ne" else "da"}"

        suspend fun open(context: Context, host: String, port: Int, log: (String) -> Unit): WifiLink {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val found = CompletableDeferred<Network?>()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    found.complete(network)
                }

                override fun onUnavailable() {
                    found.complete(null)
                }
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            log("Tražim WiFi mrežu")
            cm.requestNetwork(request, callback, 6000)
            val release: () -> Unit = { runCatching { cm.unregisterNetworkCallback(callback) } }
            var socket: Socket? = null
            try {
                val network = found.await() ?: throw IOException("Telefon nije povezan na WiFi adaptera.")
                log("WiFi mreža: $network, ${cm.getNetworkCapabilities(network)?.let(::describe) ?: "bez podataka"}")
                socket = network.socketFactory.createSocket()
                socket.tcpNoDelay = true
                try {
                    socket.connect(InetSocketAddress(host, port), 6000)
                } catch (e: IOException) {
                    throw IOException(
                        "Adapter $host:$port nije dostupan. Proveri da si na njegovom WiFi-ju, " +
                            "da je kontakt uključen i da je Car Scanner ugašen.", e
                    )
                }
                log("TCP veza sa $host:$port je otvorena")
                return WifiLink(socket, release)
            } catch (e: Throwable) {
                runCatching { socket?.close() }
                release()
                throw e
            }
        }
    }
}
