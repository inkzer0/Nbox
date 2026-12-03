package info.nbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.system.OsConstants
import io.nekohasekai.libbox.*
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Android platform glue only. Socket routing, DNS, and traffic processing remain in libbox. */
internal class CorePlatform(private val service: Context, private val vpn: Boolean, private val protectDiagnostic: ((Int) -> Boolean)? = null) : PlatformInterface {
    private val connectivity = service.getSystemService(ConnectivityManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var network: Network? = null
    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    private var knownIndex = -1

    override fun usePlatformAutoDetectInterfaceControl() = vpn || protectDiagnostic != null
    override fun autoDetectInterfaceControl(fd: Int) {
        check(protectDiagnostic?.invoke(fd) ?: (!vpn || (service as? TunnelService)?.protect(fd) == true)) { "Android could not protect the outbound socket" }
    }
    override fun openTun(options: TunOptions): Int {
        check(vpn) { "TUN is disabled in local proxy mode" }
        return (service as? TunnelService)?.establishTun(options) ?: error("No VPN service")
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        check(callback == null)
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(candidate: Network) {
                if (callback === this) publish(candidate, listener)
            }
            override fun onLinkPropertiesChanged(candidate: Network, properties: android.net.LinkProperties) {
                if (callback === this && candidate == network) publish(candidate, listener)
            }
            override fun onCapabilitiesChanged(candidate: Network, capabilities: NetworkCapabilities) {
                if (callback === this && candidate == network) publish(candidate, listener)
            }
            override fun onLost(candidate: Network) {
                if (callback === this && candidate == network) publish(null, listener)
            }
        }
        callback = cb
        try {
            connectivity.requestNetwork(request, cb, mainHandler)
        } catch (e: Exception) {
            callback = null
            throw e
        }
    }

    private fun publish(candidate: Network?, listener: InterfaceUpdateListener) {
        val previousNetwork = network
        network = candidate
        val link = candidate?.let(connectivity::getLinkProperties)
        val iface = link?.interfaceName?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() }
        val metered = candidate?.let(connectivity::getNetworkCapabilities)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        val index = iface?.index ?: -1
        if (vpn && (knownIndex != index || previousNetwork != candidate)) (service as? TunnelService)?.setUnderlyingNetworks(candidate?.let { arrayOf(it) })
        knownIndex = index
        listener.updateDefaultInterface(iface?.name.orEmpty(), index, metered, false)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val previous = callback
        callback = null
        if (previous != null) connectivity.unregisterNetworkCallback(previous)
        network = null
        knownIndex = -1
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val interfaces = connectivity.allNetworks.mapNotNull { candidate ->
            val p = connectivity.getLinkProperties(candidate) ?: return@mapNotNull null
            val c = connectivity.getNetworkCapabilities(candidate) ?: return@mapNotNull null
            val iface = runCatching { NetworkInterface.getByName(p.interfaceName ?: return@mapNotNull null) }
                .getOrNull() ?: return@mapNotNull null
            io.nekohasekai.libbox.NetworkInterface().apply {
                name = iface.name
                index = iface.index
                mtu = runCatching { iface.mtu }.getOrDefault(0)
                flags = runCatching {
                    (if (iface.isUp) OsConstants.IFF_UP or OsConstants.IFF_RUNNING else 0) or
                        (if (iface.isLoopback) OsConstants.IFF_LOOPBACK else 0) or
                        (if (iface.isPointToPoint) OsConstants.IFF_POINTOPOINT else 0) or
                        (if (iface.supportsMulticast()) OsConstants.IFF_MULTICAST else 0)
                }.getOrDefault(0)
                addresses = strings(iface.interfaceAddresses.mapNotNull { a ->
                    a.address.hostAddress?.substringBefore('%')?.let { "$it/${a.networkPrefixLength}" }
                })
                dnsServer = strings(p.dnsServers.mapNotNull { it.hostAddress })
                gateway = strings(p.routes.filter { it.destination.prefixLength == 0 }
                    .mapNotNull { it.gateway?.hostAddress })
                type = when {
                    c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                metered = !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        }.distinctBy { it.index }.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext() = interfaces.hasNext()
            override fun next() = interfaces.next()
        }
    }

    override fun findConnectionOwner(
        ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int
    ): ConnectionOwner {
        val uid = connectivity.getConnectionOwnerUid(ipProtocol, InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort))
        check(uid >= 0) { "Connection owner unavailable" }
        val packages = service.packageManager.getPackagesForUid(uid).orEmpty().toList()
        return ConnectionOwner().apply {
            userId = uid
            userName = packages.firstOrNull().orEmpty()
            setAndroidPackageNames(strings(packages))
        }
    }

    private val resolver = object : LocalDNSTransport {
        override fun raw() = true
        override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
            error("Raw Android DNS transport does not use address lookup callbacks")
        }
        override fun exchange(ctx: ExchangeContext, message: ByteArray) {
            val current = network ?: connectivity.activeNetwork?.takeIf {
                connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
            } ?: error("No physical network")
            val cancellation = CancellationSignal()
            val result = CompletableFuture<Pair<ByteArray, Int>>()
            ctx.onCancel {
                cancellation.cancel()
                result.cancel(false)
            }
            try {
                DnsResolver.getInstance().rawQuery(current, message, DnsResolver.FLAG_EMPTY, Executor { it.run() }, cancellation,
                    object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) { result.complete(answer to rcode) }
                        override fun onError(error: DnsResolver.DnsException) { result.completeExceptionally(error) }
                    })
                val (answer, rcode) = result.get(15, TimeUnit.SECONDS)
                if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
            } finally {
                cancellation.cancel()
            }
        }
    }

    override fun localDNSTransport() = resolver
    override fun underNetworkExtension() = false
    override fun includeAllNetworks() = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() = Unit
    override fun registerMyInterface(name: String) {
        if (vpn) (service as? TunnelService)?.registerCoreTun(name)
    }
    override fun sendNotification(notification: Notification) = Unit
    override fun cancelNotification(identifier: String, typeID: Int) = Unit
    override fun startNeighborMonitor(listener: NeighborUpdateListener) { error("Neighbor monitor unavailable") }
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun usePlatformShell() = false
    override fun checkPlatformShell() { error("Platform shell unavailable") }
    override fun openShellSession(user: PlatformUser?, command: String, environ: StringIterator?, term: String, rows: Int, cols: Int): ShellSession = error("Platform shell unavailable")
    override fun lookupUser(username: String): PlatformUser = error("Platform shell unavailable")
    override fun lookupSFTPServer(): String = error("Platform shell unavailable")
    override fun readSystemSSHHostKey(): String = error("Platform shell unavailable")
    override fun tailscaleHostname() = "nbox-android"
    override fun usePlatformBridge() = false
    override fun createBridge(options: BridgeOptions): BridgeSession = error("Platform bridge unavailable")
}

internal fun strings(values: List<String>) = object : StringIterator {
    private var index = 0
    override fun len() = values.size - index
    override fun hasNext() = index < values.size
    override fun next() = values[index++]
}
