package app.stilodiag.data

import app.stilodiag.tr
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import androidx.annotation.RequiresApi
import app.stilodiag.obd.Link
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * The adapter's WiFi, held for as long as it is needed. Only our own sockets are bound to it;
 * the rest of the phone keeps using its default network, normally mobile data.
 */
class AdapterNetwork private constructor(
    private val cm: ConnectivityManager,
    /** True when the app itself asked Android for this WiFi, see [ask]. */
    val viaApp: Boolean,
) {
    lateinit var network: Network
        private set

    @Volatile var lost = false
        private set
    @Volatile var onLost: () -> Unit = {}

    private val found = CompletableDeferred<Network?>()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            found.complete(network)
        }

        override fun onUnavailable() {
            found.complete(null)
        }

        override fun onLost(network: Network) {
            if (found.isCompleted && this@AdapterNetwork::network.isInitialized && network == this@AdapterNetwork.network) {
                lost = true
                onLost()
            }
        }
    }

    private suspend fun start(request: NetworkRequest, timeoutMs: Int): AdapterNetwork? {
        cm.requestNetwork(request, callback, timeoutMs)
        val n = try {
            found.await()
        } catch (e: Throwable) {
            release()
            throw e
        }
        if (n == null) {
            release()
            return null
        }
        network = n
        return this
    }

    fun release() {
        lost = true
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    /** True when this WiFi has working internet, so it is probably not the adapter's. */
    val hasInternet: Boolean
        get() = cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    /** IPv4 addresses of the phone on this WiFi, with prefix length. */
    fun subnets(): List<Pair<String, Int>> = cm.getLinkProperties(network)?.linkAddresses.orEmpty()
        .filter { it.address is Inet4Address }.map { it.address.hostAddress!! to it.prefixLength }

    /** The gateway and DHCP server: on the adapter's own WiFi that is usually the adapter. */
    fun routers(): List<String> {
        val lp = cm.getLinkProperties(network) ?: return emptyList()
        val gateways = lp.routes.mapNotNull { it.gateway }.filter { it is Inet4Address && !it.isAnyLocalAddress }
        val dhcp = if (Build.VERSION.SDK_INT >= 30) listOfNotNull(lp.dhcpServerAddress) else emptyList()
        return (gateways + dhcp).mapNotNull { it.hostAddress }.distinct()
    }

    fun dial(host: String, port: Int, timeoutMs: Int): Link =
        TcpLink({ network.socketFactory.createSocket() }, host, port).apply { open(timeoutMs) }

    companion object {
        private fun wifi() = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

        private fun create(context: Context, viaApp: Boolean) =
            AdapterNetwork(context.getSystemService(ConnectivityManager::class.java), viaApp)

        /** The WiFi the phone is already on, if any. */
        suspend fun joined(context: Context): AdapterNetwork? = create(context, false).start(wifi().build(), 2000)

        /**
         * Android shows a list of matching networks and joins the one the user picks, as a local network
         * without internet: mobile data stays the default for everything else.
         */
        @RequiresApi(29)
        suspend fun ask(context: Context, ssid: String, password: String): AdapterNetwork? {
            val spec = WifiNetworkSpecifier.Builder()
            if (ssid.isEmpty()) spec.setSsidPattern(PatternMatcher(".*OBD.*", PatternMatcher.PATTERN_SIMPLE_GLOB))
            else {
                spec.setSsid(ssid)
                if (password.isNotEmpty()) spec.setWpa2Passphrase(password)
            }
            return create(context, true).start(wifi().setNetworkSpecifier(spec.build()).build(), 90_000)
        }
    }
}

private class TcpLink(private val create: () -> Socket, private val host: String, private val port: Int) : Link {
    private var socket: Socket? = null
    private var closed = false
    private val buffer = ByteArray(1024)

    fun open(timeoutMs: Int) {
        val s = create()
        // Known before it is connected, so that close() also stops a connection being made.
        val late = synchronized(this) { closed.also { if (!it) socket = s } }
        try {
            if (late) throw IOException(tr("Veza sa adapterom je prekinuta."))
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), timeoutMs)
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }

    private fun current() = synchronized(this) { socket } ?: throw IOException(tr("Veza sa adapterom je prekinuta."))

    override val reopens get() = synchronized(this) { !closed }

    override fun reopen(): Boolean {
        // The old one first: these adapters take one connection at a time, and may need a moment to notice.
        runCatching { current().close() }
        repeat(4) {
            try {
                open(1500)
                return true
            } catch (e: IOException) {
                if (!reopens) throw e
                Thread.sleep(400)
            }
        }
        return false
    }

    override fun read(timeoutMs: Int): ByteArray? {
        val s = current()
        s.soTimeout = timeoutMs.coerceAtLeast(1)
        val n = try {
            s.getInputStream().read(buffer)
        } catch (_: SocketTimeoutException) {
            return null
        }
        if (n < 0) throw IOException(tr("Adapter je prekinuo vezu."))
        return buffer.copyOf(n)
    }

    override fun write(bytes: ByteArray) {
        current().getOutputStream().run {
            write(bytes)
            flush()
        }
    }

    override fun close() {
        val s = synchronized(this) {
            closed = true
            socket
        }
        runCatching { s?.close() }
    }
}
