package com.personalvpn.free.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import android.system.OsConstants
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface as BoxInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface

class StringList(private val items: List<String>) : StringIterator {
    private var i = 0
    override fun len(): Int = items.size
    override fun hasNext(): Boolean = i < items.size
    override fun next(): String = items[i++]
}

/**
 * What the sing-box core asks the platform for. Everything the mobile app
 * does not use (root shells, bridges, Wi-Fi rules) reports "unavailable".
 */
class BoxPlatform(private val ctx: Context) : PlatformInterface {

    /** Set by the VPN service: protects a socket from the tunnel. */
    var protector: ((Int) -> Boolean)? = null

    /** Set by the VPN service: creates the TUN interface. */
    var tunOpener: ((TunOptions) -> Int)? = null

    /**
     * Set by the VPN service: VpnService.setUnderlyingNetworks.  Without it the
     * tunnel keeps pointing at the network that was live when it started, and
     * switching Wi-Fi <-> mobile data silently kills the connection.
     */
    var underlyingSetter: ((android.net.Network?) -> Unit)? = null

    private val connectivity = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private data class Monitor(val callback: ConnectivityManager.NetworkCallback, val thread: HandlerThread, val active: AtomicBoolean)
    private val monitorCallback = ConcurrentHashMap<InterfaceUpdateListener, Monitor>()

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        check(protector?.invoke(fd) == true) { "could not protect VPN socket" }
    }

    override fun openTun(options: TunOptions): Int =
        tunOpener?.invoke(options) ?: throw IllegalStateException("TUN is only available in VPN mode")

    override fun findConnectionOwner(
        ipProtocol: Int, sourceAddress: String, sourcePort: Int,
        destinationAddress: String, destinationPort: Int
    ): ConnectionOwner = ConnectionOwner().also { it.userId = -1 }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        // Android's per-app default network can be this VPN. Like the official
        // sing-box Android client, request a non-VPN physical network instead.
        val tracker = PhysicalNetworkTracker<android.net.Network>()
        val active = AtomicBoolean(true)
        val thread = HandlerThread("physical-network-monitor").apply { start() }
        val handler = Handler(thread.looper)
        fun publish(net: android.net.Network) {
            if (!active.get() || !tracker.isCurrent(net)) return
            val caps = connectivity.getNetworkCapabilities(net) ?: return
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
            val name = connectivity.getLinkProperties(net)?.interfaceName ?: return
            val index = runCatching { NetworkInterface.getByName(name)?.index }.getOrNull() ?: return
            if (!active.get() || !tracker.isCurrent(net)) return
            runCatching { underlyingSetter?.invoke(net) }
            val expensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val constrained = Build.VERSION.SDK_INT >= 28 &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)
            runCatching { listener.updateDefaultInterface(name, index, expensive, constrained) }
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val caps = connectivity.getNetworkCapabilities(network)
                if (active.get() && tracker.available(network, caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)) publish(network)
            }
            override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                if (!active.get()) return
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    if (tracker.lost(network)) {
                        runCatching { underlyingSetter?.invoke(null) }
                        runCatching { listener.updateDefaultInterface("", -1, false, false) }
                    }
                } else if (tracker.isCurrent(network)) publish(network)
            }
            override fun onLinkPropertiesChanged(network: android.net.Network, lp: android.net.LinkProperties) {
                if (active.get() && tracker.isCurrent(network)) publish(network)
            }
            override fun onLost(network: android.net.Network) {
                if (active.get() && tracker.lost(network)) {
                    runCatching { underlyingSetter?.invoke(null) }
                    runCatching { listener.updateDefaultInterface("", -1, false, false) }
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        // Seed only before registering so an old snapshot cannot overwrite a newer callback.
        connectivity.activeNetwork?.let { net ->
            val caps = connectivity.getNetworkCapabilities(net)
            if (caps != null && tracker.available(net, caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) publish(net)
        }
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                connectivity.registerBestMatchingNetworkCallback(request, cb, handler)
            } else if (Build.VERSION.SDK_INT >= 26) {
                connectivity.requestNetwork(request, cb, handler)
            } else {
                connectivity.requestNetwork(request, cb)
            }
            monitorCallback.put(listener, Monitor(cb, thread, active))?.let { old ->
                old.active.set(false)
                runCatching { connectivity.unregisterNetworkCallback(old.callback) }
                old.thread.quitSafely()
            }
        } catch (e: Exception) {
            active.set(false)
            thread.quitSafely()
            throw IllegalStateException("could not monitor physical network", e)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        monitorCallback.remove(listener)?.let {
            it.active.set(false)
            runCatching { connectivity.unregisterNetworkCallback(it.callback) }
            it.thread.quitSafely()
        }
    }

    @Suppress("DEPRECATION")
    override fun getInterfaces(): NetworkInterfaceIterator {
        val javaIfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())
        val list = mutableListOf<BoxInterface>()
        val networks = runCatching { connectivity.allNetworks.toList() }.getOrDefault(emptyList())
        for (network in networks) {
            val lp = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: continue
            val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val name = lp.interfaceName ?: continue
            val ji = javaIfaces.find { it.name == name } ?: continue
            val bi = BoxInterface()
            bi.name = name
            bi.index = ji.index
            runCatching { bi.mtu = ji.mtu }
            bi.dnsServer = StringList(lp.dnsServers.mapNotNull { it.hostAddress })
            bi.gateway = StringList(
                lp.routes.filter { it.destination.prefixLength == 0 }
                    .mapNotNull { it.gateway }
                    .filterNot { it.isAnyLocalAddress }
                    .mapNotNull { it.hostAddress }
            )
            bi.type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            bi.addresses = StringList(ji.interfaceAddresses.map { it.toPrefix() })
            var flags = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (ji.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (ji.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { ji.supportsMulticast() }.getOrDefault(false)) flags = flags or OsConstants.IFF_MULTICAST
            bi.flags = flags
            bi.metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            list += bi
        }
        val it = list.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext(): Boolean = it.hasNext()
            override fun next(): BoxInterface = it.next()
        }
    }

    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {}
    override fun readWIFIState(): WIFIState? = null
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun sendNotification(notification: Notification) {}
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun registerMyInterface(name: String?) {}
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() = throw UnsupportedOperationException("no shell")
    override fun openShellSession(
        user: PlatformUser?, command: String?, environ: StringIterator?,
        term: String?, rows: Int, cols: Int
    ): ShellSession = throw UnsupportedOperationException("no shell")
    override fun lookupUser(username: String?): PlatformUser = throw UnsupportedOperationException("no users")
    override fun lookupSFTPServer(): String = throw UnsupportedOperationException("no sftp")
    override fun readSystemSSHHostKey(): String = throw UnsupportedOperationException("no ssh")
    override fun tailscaleHostname(): String = "PersonalVPN"
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession = throw UnsupportedOperationException("no bridge")
}

private fun InterfaceAddress.toPrefix(): String = if (address is Inet6Address) {
    "${Inet6Address.getByAddress(address.address).hostAddress}/$networkPrefixLength"
} else {
    "${address.hostAddress}/$networkPrefixLength"
}
