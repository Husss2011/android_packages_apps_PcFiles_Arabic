package org.lineageos.pcfiles.server

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.lineageos.pcfiles.MainActivity
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.LanNetwork
import org.lineageos.pcfiles.core.LanNetworks
import org.lineageos.pcfiles.core.NetworkKind
import org.lineageos.pcfiles.services

/**
 * Runs the file server while sharing is on (README, "Sharing folders"): it watches the wired and Wi-Fi networks, runs
 * the server on the private ones only (pc-sharesd binds it to their interfaces) and pauses it on public ones, and
 * announces the PC by mDNS (`_smb._tcp`) and to Windows ([Discovery]). The notification says which it is doing.
 * specialUse, like ShareService: it starts from BOOT_COMPLETED and lives as long as sharing is on.
 */
class SharingService : Service() {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val capabilities = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val links = ConcurrentHashMap<Network, LinkProperties>()
    private var callback: ConnectivityManager.NetworkCallback? = null

    // Touched on the worker thread only.
    private var advertised: Pair<List<LanNetwork>, String>? = null
    private var discovery: Discovery? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var state = SharingState.WAITING
    private var servedCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, build(state, servedCount), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (error: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "Cannot share folders in the background", error)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!services.server.isEnabled.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (callback == null) watchNetworks() else apply()
        return START_STICKY
    }

    override fun onDestroy() {
        callback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        callback = null
        services.server.networks.value = emptyList()
        worker.execute {
            stopAdverts()
            services.server.pause()
        }
        worker.shutdown()
        super.onDestroy()
    }

    // Networks: wired and Wi-Fi, never a VPN's (its interface is not the local network).

    private fun watchNetworks() {
        val request = NetworkRequest.Builder()
            .clearCapabilities()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                capabilities[network] = caps
                apply()
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                links[network] = properties
                apply()
            }

            override fun onLost(network: Network) {
                capabilities.remove(network)
                links.remove(network)
                apply()
            }
        }
        callback = watcher
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, watcher, Handler(Looper.getMainLooper()))
        apply()
    }

    private fun readNetworks(): List<Pair<Network, LanNetwork>> = capabilities.mapNotNull { (network, caps) ->
        val properties = links[network] ?: return@mapNotNull null
        val kind = kindOf(caps) ?: return@mapNotNull null
        val address = properties.linkAddresses.firstOrNull { it.address is Inet4Address }
        network to LanNetwork(
            id = network.networkHandle,
            kind = kind,
            iface = properties.interfaceName.orEmpty(),
            ipv4 = address?.address?.hostAddress,
            prefix = address?.prefixLength ?: DEFAULT_PREFIX,
        )
    }

    /** Ethernet, or Wi-Fi with its security: an open one (no password, or Enhanced Open) is public. */
    private fun kindOf(caps: NetworkCapabilities): NetworkKind? =
        KINDS.firstOrNull { (transport, _) -> caps.hasTransport(transport) }?.second?.invoke(caps)

    // The server follows the networks; every change runs on the worker thread, one after another.

    private fun apply() {
        if (worker.isShutdown) return
        val found = readNetworks()
        services.server.networks.value = found.map { it.second }
        worker.execute { applyOnWorker(found) }
    }

    private fun applyOnWorker(found: List<Pair<Network, LanNetwork>>) {
        val lan = LanNetworks.privateOf(found.map { it.second })
        val ifaces = lan.map { it.iface }.distinct()
        val nextState = when {
            ifaces.isEmpty() && found.isNotEmpty() -> SharingState.PAUSED
            ifaces.isEmpty() -> SharingState.WAITING
            else -> serveOn(lan, found.firstOrNull { it.second == lan.first() }?.first)
        }
        if (nextState != SharingState.SHARING) {
            stopAdverts()
            services.server.pause()
        }
        state = nextState
        servedCount = services.server.status.value.shares.size
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(state, servedCount))
    }

    private fun serveOn(lan: List<LanNetwork>, first: Network?): SharingState {
        val failure = services.server.serve(lan.map { it.iface }.distinct())
        if (failure != null) return SharingState.FAILED.takeUnless { services.server.status.value.shares.isEmpty() } ?: SharingState.NOTHING
        startAdverts(lan, first)
        return SharingState.SHARING
    }

    // Announcing the PC.

    private fun startAdverts(lan: List<LanNetwork>, first: Network?) {
        val name = services.server.computerName.value
        if (advertised == lan to name) return
        stopAdverts()
        advertised = lan to name
        if (lan.any { it.kind == NetworkKind.WIFI_SECURED }) {
            multicastLock = getSystemService(WifiManager::class.java).createMulticastLock(MULTICAST_LOCK).apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        discovery = Discovery(name, services.server.endpointId, lan).also { it.start() }
        registerMdns(name, first)
    }

    private fun stopAdverts() {
        advertised = null
        discovery?.stop()
        discovery = null
        registration?.let { listener -> runCatching { getSystemService(NsdManager::class.java).unregisterService(listener) } }
        registration = null
        multicastLock?.let { lock -> runCatching { lock.release() } }
        multicastLock = null
    }

    private fun registerMdns(name: String, onNetwork: Network?) {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SMB_SERVICE
            port = SMB_PORT
            onNetwork?.let { setNetwork(it) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS announcement failed: $errorCode")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = listener
        runCatching { getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { error ->
                Log.w(TAG, "mDNS announcement failed", error)
                registration = null
            }
    }

    // The notification.

    private fun build(state: SharingState, count: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = STATE_TEXTS[state]?.let(::getString) ?: resources.getQuantityString(R.plurals.sharing_on, count, count)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.sharing_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, getString(R.string.notification_channel_sharing), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL = "sharing"
        private const val NOTIFICATION_ID = 3
        private const val TAG = "PcFiles"
        private const val SMB_SERVICE = "_smb._tcp"
        private const val SMB_PORT = 445
        private const val DEFAULT_PREFIX = 24
        private const val MULTICAST_LOCK = "pcfiles-sharing"
        private val OPEN_WIFI = setOf(WifiInfo.SECURITY_TYPE_OPEN, WifiInfo.SECURITY_TYPE_OWE)

        private val KINDS: List<Pair<Int, (NetworkCapabilities) -> NetworkKind>> = listOf(
            NetworkCapabilities.TRANSPORT_ETHERNET to { _ -> NetworkKind.ETHERNET },
            NetworkCapabilities.TRANSPORT_WIFI to { caps ->
                val security = (caps.transportInfo as? WifiInfo)?.currentSecurityType
                if (security in OPEN_WIFI) NetworkKind.WIFI_OPEN else NetworkKind.WIFI_SECURED
            },
        )

        /** The notification's text for each state; SHARING has a plural of its own. */
        private val STATE_TEXTS: Map<SharingState, Int> = mapOf(
            SharingState.WAITING to R.string.sharing_waiting,
            SharingState.PAUSED to R.string.sharing_paused_public,
            SharingState.NOTHING to R.string.sharing_nothing,
            SharingState.FAILED to R.string.sharing_failed,
        )

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, SharingService::class.java))
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Cannot share folders in the background", error)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SharingService::class.java))
        }
    }
}

/** What the server is doing: waiting for a network, paused on a public one, nothing to share, failed, or sharing. */
enum class SharingState { WAITING, PAUSED, NOTHING, FAILED, SHARING }
