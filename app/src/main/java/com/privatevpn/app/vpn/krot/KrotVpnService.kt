package com.privatevpn.app.vpn.krot

import com.privatevpn.app.ui.location.noraProfileDisplayName

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import com.privatevpn.app.core.backend.krot.KrotRouting
import com.privatevpn.app.vpn.dataplane.SplitTunnelPacketPolicy
import java.net.InetAddress
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.privatevpn.app.MainActivity
import com.privatevpn.app.R
import com.privatevpn.app.core.backend.krot.KrotConnectionSpec
import com.privatevpn.app.core.dns.DefaultDnsProvider
import com.privatevpn.app.core.error.AppError
import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.core.error.AppErrors
import com.privatevpn.app.vpn.AppTrafficMode
import com.privatevpn.app.vpn.PendingTunnel
import com.privatevpn.app.vpn.dataplane.Tun2ProxyDataPlane
import com.privatevpn.app.vpn.VpnConnectionStatus
import com.privatevpn.app.vpn.VpnQuickSettingsTileService
import com.privatevpn.app.vpn.VpnRuntimeStateStore
import com.privatevpn.app.vpn.SplitTunnelGuardFactory
import com.privatevpn.app.vpn.VpnSessionHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class KrotVpnService : VpnService() {

    private data class PrivateSessionPolicy(
        val enabled: Boolean,
        val trustedPackages: Set<String>
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val connectLock = Any()
    @Volatile private var heldTun: ParcelFileDescriptor? = null
    private val disconnectRequested = AtomicBoolean(false)
    private val networkAvailable = AtomicBoolean(true)
    private val linkGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var phase = KrotPhase.DISPATCH
    @Volatile private var startedMs = 0L

    private fun recordStop(reason: String) {
        if (activeRuntimeToken == null) return
        FieldLog.event("krot_stop", "reason" to reason, "phase" to phase,
            "cancelled" to (phase != KrotPhase.ACTIVE && !handlingFailure),
            "held" to (heldTun != null), "duration_ms" to (krotNowMs() - startedMs))
    }

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var session: KrotTunnelSession? = null

    @Volatile
    private var handlingFailure = false

    @Volatile
    private var connectInProgress = false

    @Volatile
    private var currentProfileName: String? = null

    @Volatile
    private var activeRuntimeToken: String? = null

    override fun onCreate() {
        super.onCreate()
        registerNetworkMonitor()
    }

    private val destroyed = AtomicBoolean()
    private val revoked = AtomicBoolean()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val owner = intent.getStringExtra(VpnRuntimeStateStore.EXTRA_OWNER)
                if (owner == null || !VpnRuntimeStateStore.isRuntimeOwner(owner) || destroyed.get()) {
                    if (activeRuntimeToken == null) stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (activeRuntimeToken != null) return START_NOT_STICKY
                activeRuntimeToken = owner
                phase = KrotPhase.DISPATCH
                startedMs = krotNowMs()
                FieldLog.event("krot_start", "network" to networkAvailable.get())
                disconnectRequested.set(false)
                serviceScope.launch {
                    if (disconnectRequested.get() || !VpnRuntimeStateStore.isRuntimeOwner(owner)) return@launch
                    try {
                        val request = (VpnRuntimeStateStore.consume(owner) as PendingTunnel.Krot)
                        connectVpn(
                            runtimeToken = owner,
                            profileJson = request.profileJson,
                            profileName = request.profileName,
                            requestedDns = request.dns,
                            privateSessionPolicy = PrivateSessionPolicy(request.selective, request.packages)
                        )
                    } catch (error: Throwable) {
                        if (!disconnectRequested.get()) failWithError(
                            AppErrors.krotRuntimeStartFailed(error.javaClass.simpleName), owner, error
                        )
                    }
                }
            }

            ACTION_DISCONNECT -> {
                val owner = intent.getStringExtra(VpnRuntimeStateStore.EXTRA_OWNER)
                if (owner == null || !VpnRuntimeStateStore.isRuntimeOwner(owner) || owner != activeRuntimeToken) {
                    if (activeRuntimeToken == null) stopSelf(startId)
                    return START_NOT_STICKY
                }
                disconnectRequested.set(true)
                session?.cancelPending()
                serviceScope.launch {
                    if (owner == activeRuntimeToken) disconnectVpn()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        revoked.set(true)
        disconnectRequested.set(true)
        session?.cancelPending()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        destroyed.set(true)
        disconnectRequested.set(true)
        session?.cancelPending()
        unregisterNetworkMonitor()
        // A service bind may still need Android's main looper to deliver its
        // connection. Drain on the same IO lane as connect, never on that looper.
        serviceScope.launch {
            val owner = activeRuntimeToken
            try {
                recordStop(if (revoked.get()) "revoked" else "destroyed")
                cleanupResources()
            } finally {
                if (owner != null && revoked.get()) {
                    VpnRuntimeStateStore.finishRuntimeForOwner(owner, VpnConnectionStatus.NO_PERMISSION)
                } else updateReadyOrNoPermission(owner)
                activeRuntimeToken = null
                serviceScope.cancel()
            }
        }
        super.onDestroy()
    }

    private fun connectVpn(
        runtimeToken: String,
        profileJson: String,
        profileName: String?,
        requestedDns: List<String>,
        privateSessionPolicy: PrivateSessionPolicy
    ) {
        phase = KrotPhase.PROFILE
        if (profileJson.isBlank()) {
            failWithError(
                AppErrors.krotRuntimeStartFailed(
                    technicalReason = "KRot profile JSON is blank"
                )
            )
            return
        }

        synchronized(connectLock) {
            if (connectInProgress) {
                appendRuntimeLog("Повторный KRot ACTION_CONNECT проигнорирован: подключение уже выполняется")
                return
            }
            if (session != null) {
                appendRuntimeLog("Повторный KRot ACTION_CONNECT проигнорирован: VPN уже подключён")
                return
            }
            connectInProgress = true
        }


        handlingFailure = false
        currentProfileName = profileName
        VpnRuntimeStateStore.setLastSelectedProfileName(currentProfileName)
        VpnRuntimeStateStore.setStatusForOwner(runtimeToken, VpnConnectionStatus.CONNECTING)
        VpnQuickSettingsTileService.requestTileStateRefresh(this)
        ensureNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        try {
            runCatching {
                val spec = KrotConnectionSpec.parseProfilePayload(profileJson)
                val dnsServers = requestedDns.ifEmpty { spec.dnsServers }.ifEmpty { DefaultDnsProvider.defaultServers }
                    .filter { runCatching { KrotRouting.parseV4(it) }.isSuccess }
                require(dnsServers.isNotEmpty()) { "KRot requires an IPv4 resolver" }
                val manager = checkNotNull(getSystemService(ConnectivityManager::class.java))
                phase = KrotPhase.POLICY
                val probeGuard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    SplitTunnelPacketPolicy(
                        ownerLookup = { protocol, local, remote -> manager.getConnectionOwnerUid(protocol, local, remote) },
                        uidAllowed = { it == applicationInfo.uid },
                        configuredDns = dnsServers.map(InetAddress::getByName).toSet()
                    )
                } else null
                val router = spec.routing?.let {
                    KrotPacketRouter(it, dnsServers)
                }
                val finalDns = router?.virtualDns ?: dnsServers
                val packetPolicy = SplitTunnelGuardFactory.create(
                    this@KrotVpnService, privateSessionPolicy.enabled,
                    privateSessionPolicy.trustedPackages, finalDns
                )
                val openedSession = KrotTunnelSession(
                    direct = Tun2ProxyDataPlane(applicationContext, ::appendRuntimeLog),
                    spec = spec,
                    establishTunInterface = { probe ->
                        check(!disconnectRequested.get() && VpnRuntimeStateStore.isRuntimeOwner(runtimeToken))
                        establishTunInterface(spec, if (probe) dnsServers else finalDns, privateSessionPolicy, probe).also {
                            heldTun?.close()
                            heldTun = null
                        }
                    },
                    probePolicy = probeGuard,
                    router = router,
                    mtu = DEFAULT_MTU,
                    phase = { phase = it },
                    verify = { cancelled ->
                        val exit = spec.server.host.takeIf {
                            runCatching { KrotRouting.parseV4(it) }.isSuccess
                        }.orEmpty()
                        KrotAcceptance.verify(manager, spec.tunnel.clientIp, exit, { phase = it }) {
                            cancelled() || disconnectRequested.get()
                        }
                    },
                    protectSocket = { socket -> protect(socket) },
                    // Re-read the current physical networks on recovery, even
                    // when the OS missed a transition during deep sleep.
                    isNetworkAvailable = { physicalInternetAvailable() },
                    linkGeneration = { linkGeneration.get() },
                    recovering = { reconnecting ->
                        serviceScope.launch {
                            if (!disconnectRequested.get() && !handlingFailure && !destroyed.get() &&
                                activeRuntimeToken == runtimeToken && session != null && phase == KrotPhase.ACTIVE) {
                                val status = if (reconnecting) VpnConnectionStatus.CONNECTING else VpnConnectionStatus.CONNECTED
                                if (VpnRuntimeStateStore.setStatusForOwner(runtimeToken, status)) {
                                    updateForegroundNotification()
                                }
                            }
                        }
                    },
                    log = ::appendRuntimeLog,
                    packetPolicy = packetPolicy,
                    onFailure = { error ->
                        serviceScope.launch {
                            if (!disconnectRequested.get()) failWithError(
                                AppErrors.krotRuntimeStartFailed(error.javaClass.simpleName),
                                runtimeToken,
                                error
                            )
                        }
                    }
                )
                session = openedSession
                if (disconnectRequested.get() || destroyed.get() || revoked.get() ||
                    !VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)) {
                    openedSession.cancelPending()
                    return
                }
                openedSession.start()

                if (disconnectRequested.get()) return
                if (!VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)) {
                    throw IllegalStateException("KRot runtime operation was superseded before connect completed")
                }
                VpnRuntimeStateStore.startTrafficSamplingForOwner(runtimeToken, applicationInfo.uid)
                VpnRuntimeStateStore.setStatusForOwner(runtimeToken, VpnConnectionStatus.CONNECTED)
                phase = KrotPhase.ACTIVE
                FieldLog.event("krot_ready", "duration_ms" to (krotNowMs() - startedMs),
                    "routing" to if (router != null) "split" else "full",
                    "selective" to privateSessionPolicy.enabled)
                updateForegroundNotification()
            }.onFailure { error ->
                if (!disconnectRequested.get()) failWithError(
                    AppErrors.krotRuntimeStartFailed(error.javaClass.simpleName),
                    runtimeToken,
                    error
                )
            }
        } finally {
            synchronized(connectLock) {
                connectInProgress = false
            }
        }
    }

    private fun disconnectVpn() {
        val runtimeToken = activeRuntimeToken
        runCatching {
            recordStop("requested")
            cleanupResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            if (activeRuntimeToken == runtimeToken) activeRuntimeToken = null
            updateReadyOrNoPermission(runtimeToken)
            VpnQuickSettingsTileService.requestTileStateRefresh(this)
        }.onFailure { error ->
            val appError = AppErrors.krotRuntimeStopFailed(
                technicalReason = "KRot stop failed"
            )
            VpnRuntimeStateStore.setError(appError.toUiMessage())
            FieldLog.failure("krot_error", error, "code" to "KROT-102", "phase" to phase)
            Log.w(TAG, "KRot stop failed")
        }
    }

    private fun establishTunInterface(
        spec: KrotConnectionSpec,
        requestedDns: List<String>,
        privateSessionPolicy: PrivateSessionPolicy,
        probe: Boolean
    ): ParcelFileDescriptor {
        val builder = Builder()
            .setSession(getString(R.string.vpn_notification_title, "KRot"))
            .setMtu(DEFAULT_MTU)
            .addAddress(spec.tunnel.clientIp, TUN_ADDRESS_PREFIX)
            .addRoute(DEFAULT_ROUTE, DEFAULT_ROUTE_PREFIX)

        requestedDns.forEach { builder.addDnsServer(it) }
        // Excluding our UID before the acceptance check would test the physical
        // network. Once verified, replace the TUN while keeping the same session.
        if (probe) {
            builder.addAllowedApplication(packageName)
        } else {
            applyRoutingPolicy(builder, privateSessionPolicy)
        }
        return builder.establish() ?: error("KRot TUN unavailable")
    }

    private fun applyRoutingPolicy(
        builder: Builder,
        privateSessionPolicy: PrivateSessionPolicy
    ) {

        if (privateSessionPolicy.enabled) {
            val allowedPackages = privateSessionPolicy.trustedPackages
                .map { it.trim() }
                .filter { it.isNotBlank() && it != packageName }
                .distinct()

            val appliedPackages = mutableListOf<String>()
            allowedPackages.forEach { packageNameCandidate ->
                runCatching {
                    builder.addAllowedApplication(packageNameCandidate)
                    appliedPackages += packageNameCandidate
                }
            }

            if (appliedPackages.isEmpty()) {
                throw IllegalStateException(
                    "KRot Private Session включён, но нет валидных доверенных приложений"
                )
            }

            VpnRuntimeStateStore.setAppTrafficMode(AppTrafficMode.PRIVATE_SESSION_APP_EXCLUDED)
            FieldLog.event("krot_selective", "allowed" to appliedPackages.size,
                "skipped" to (allowedPackages.size - appliedPackages.size))
            return
        }

        builder.addDisallowedApplication(packageName)
        VpnRuntimeStateStore.setAppTrafficMode(AppTrafficMode.FULL_TUNNEL_BACKEND_BYPASS)
    }

    private fun cleanupResources(holdRoutes: Boolean = false) {
        synchronized(connectLock) {
            connectInProgress = false
        }
        val runtimeToken = activeRuntimeToken
        val ownsRuntime = VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)
        val traffic = VpnRuntimeStateStore.traffic.value
        if (ownsRuntime && traffic.connectedAtMs != null) {
            VpnSessionHistoryStore.recordCompletedSession(this, traffic, currentProfileName)
        }
        if (!holdRoutes) {
            heldTun?.close()
            heldTun = null
        }
        session?.stop(holdRoutes)?.let { heldTun = it }
        session = null
        if (runtimeToken != null && ownsRuntime) {
            VpnRuntimeStateStore.stopTrafficSamplingForOwner(runtimeToken)
        }
    }

    private fun registerNetworkMonitor() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                linkGeneration.incrementAndGet()
                refreshNetworkAvailability("network available")
            }

            override fun onLost(network: Network) {
                refreshNetworkAvailability("network lost", network)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                refreshNetworkAvailability("network capabilities changed")
            }
        }
        runCatching {
            // The default network may remain the VPN while Wi-Fi and mobile disappear.
            manager.registerNetworkCallback(
                android.net.NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(), callback
            )
            networkCallback = callback
            refreshNetworkAvailability("network monitor registered")
        }.onFailure { error ->
            FieldLog.failure("krot_network_monitor", error)
            Log.w(TAG, "KRot network monitor registration failed")
        }
    }

    private fun unregisterNetworkMonitor() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
        }
    }

    private fun physicalInternetAvailable(lost: Network? = null): Boolean {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return false
        return manager.allNetworks.any { network ->
            if (network == lost) return@any false
            val capabilities = manager.getNetworkCapabilities(network) ?: return@any false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    private fun refreshNetworkAvailability(reason: String, lost: Network? = null) {
        val usable = physicalInternetAvailable(lost)
        if (networkAvailable.getAndSet(usable) != usable) {
            if (usable) linkGeneration.incrementAndGet()
            session?.networkChanged(usable)
            if (activeRuntimeToken != null) FieldLog.event("krot_network", "available" to usable, "phase" to phase)
            appendRuntimeLog("KRot network availability=$usable ($reason)")
        }
    }

    private fun failWithError(
        appError: AppError,
        runtimeToken: String? = activeRuntimeToken,
        cause: Throwable? = null
    ) {
        if (runtimeToken != null &&
            (runtimeToken != activeRuntimeToken || !VpnRuntimeStateStore.isRuntimeOwner(runtimeToken))) return
        if (handlingFailure) return
        handlingFailure = true

        Log.w(TAG, "KRot error " + appError.code.code)
        cleanupResources(holdRoutes = true)
        val fields = arrayOf<Pair<String, Any?>>(
            "code" to "KROT-101", "phase" to phase, "held" to (heldTun != null),
            "network" to networkAvailable.get(), "duration_ms" to (krotNowMs() - startedMs)
        )
        if (cause == null) FieldLog.event("krot_error", *fields)
        else FieldLog.failure("krot_error", cause, *fields)
        val enrichedError = if (heldTun != null) {
            appError.copy(userMessage = "Соединение прервано. Трафик заблокирован до отключения VPN.")
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            appError
        }
        if (heldTun == null && activeRuntimeToken == runtimeToken) activeRuntimeToken = null
        val errorApplied = runtimeToken?.let {
            VpnRuntimeStateStore.finishRuntimeErrorForOwner(
                it, enrichedError.toUiMessage(),
                if (heldTun != null) AppTrafficMode.KROT_TRAFFIC_BLOCKED else AppTrafficMode.UNKNOWN
            )
        } ?: false
        if (runtimeToken == null) {
            VpnRuntimeStateStore.setError(enrichedError.toUiMessage())
        } else if (!errorApplied) {
            Log.i(TAG, "Ignoring stale KRot runtime error from superseded owner")
        }
        if (heldTun != null) updateForegroundNotification()
        VpnQuickSettingsTileService.requestTileStateRefresh(this)
    }

    private fun updateReadyOrNoPermission(runtimeToken: String? = activeRuntimeToken) {
        val status = if (VpnService.prepare(this) == null) {
            VpnConnectionStatus.READY
        } else {
            VpnConnectionStatus.NO_PERMISSION
        }
        if (runtimeToken != null) {
            VpnRuntimeStateStore.finishRuntimeForOwner(runtimeToken, status)
        }
        VpnQuickSettingsTileService.requestTileStateRefresh(this)
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = Intent(this, KrotVpnService::class.java).apply {
            action = ACTION_DISCONNECT
            putExtra(VpnRuntimeStateStore.EXTRA_OWNER, activeRuntimeToken)
            data = android.net.Uri.parse("nora-internal://disconnect/$activeRuntimeToken")
        }
        val disconnectPendingIntent = PendingIntent.getService(
            this,
            102,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val profileLabel = currentProfileName
            ?: VpnRuntimeStateStore.lastSelectedProfileName.value
            ?: getString(R.string.vpn_notification_profile_unknown)
        val statusLabel = when (VpnRuntimeStateStore.status.value) {
            VpnConnectionStatus.NO_PERMISSION -> getString(R.string.home_status_no_permission)
            VpnConnectionStatus.READY -> getString(R.string.home_status_ready)
            VpnConnectionStatus.CONNECTING -> getString(R.string.home_status_connecting)
            VpnConnectionStatus.CONNECTED -> getString(R.string.home_status_connected)
            VpnConnectionStatus.ERROR -> getString(R.string.home_status_error)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_nora)
            .setContentTitle(getString(R.string.vpn_notification_title, statusLabel))
            .setContentText(getString(R.string.vpn_notification_text, noraProfileDisplayName(profileLabel)))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.vpn_notification_action_disconnect),
                disconnectPendingIntent
            )
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.vpn_notification_channel_description)
        }

        manager.createNotificationChannel(channel)
    }

    private fun updateForegroundNotification() {
        ensureNotificationChannel()
        val manager = getSystemService(NotificationManager::class.java)
        runCatching {
            manager.notify(NOTIFICATION_ID, buildNotification())
        }.onFailure { error ->
            FieldLog.failure("krot_notification_error", error)
        }
        VpnQuickSettingsTileService.requestTileStateRefresh(this)
    }

    private fun appendRuntimeLog(message: String) {
        // Never send provider endpoints, packet addresses or TLS errors to logcat.
        if (message.startsWith("KRot data-plane counters:") ||
            message.startsWith("KRot DNS and HTTPS verified") ||
            message.startsWith("KRot session resumed after transport loss") ||
            message == "KRot session established"
        ) Log.i(TAG, message)
    }

    companion object {
        private const val TAG: String = "KrotVpnService"
        const val ACTION_CONNECT: String = "com.privatevpn.app.vpn.krot.ACTION_CONNECT"
        const val ACTION_DISCONNECT: String = "com.privatevpn.app.vpn.krot.ACTION_DISCONNECT"

        private const val NOTIFICATION_ID: Int = 102
        private const val CHANNEL_ID: String = "privatevpn_service"
        private const val DEFAULT_MTU: Int = 1400
        private const val TUN_ADDRESS_PREFIX: Int = 32
        private const val DEFAULT_ROUTE: String = "0.0.0.0"
        private const val DEFAULT_ROUTE_PREFIX: Int = 0
    }
}
