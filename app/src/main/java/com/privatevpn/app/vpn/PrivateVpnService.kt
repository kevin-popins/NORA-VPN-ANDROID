package com.privatevpn.app.vpn

import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.ui.location.noraProfileDisplayName

import com.privatevpn.app.profiles.db.PrivateVpnDatabase
import com.privatevpn.app.profiles.model.SubscriptionMetadataCodec
import com.privatevpn.app.profiles.model.SubscriptionPresentation
import com.privatevpn.app.profiles.model.userFacingName
import com.privatevpn.app.profiles.repository.toDomain
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.privatevpn.app.MainActivity
import com.privatevpn.app.R
import com.privatevpn.app.core.error.AppError
import com.privatevpn.app.core.error.AppErrors
import com.privatevpn.app.core.backend.xray.XrayBackendLauncher
import com.privatevpn.app.core.backend.xray.XrayBinaryManager
import com.privatevpn.app.core.dns.DefaultDnsProvider
import com.privatevpn.app.vpn.dataplane.Tun2ProxyDataPlane
import com.privatevpn.app.vpn.tunnel.TunnelDataPlaneOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class PrivateVpnService : VpnService() {

    private data class PrivateSessionPolicy(
        val enabled: Boolean,
        val trustedPackages: Set<String>
    )

    private var tunInterface: ParcelFileDescriptor? = null
    private var backendProcess: Process? = null
    private var backendLogReader: Thread? = null
    private var backendExitWatcher: Thread? = null
    private val runtimeLogTail = ArrayDeque<String>()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val xrayBinaryManager by lazy { XrayBinaryManager(this) }
    private val xrayBackendLauncher by lazy { XrayBackendLauncher() }
    private val dataPlaneManager by lazy { Tun2ProxyDataPlane(applicationContext, ::appendRuntimeLog) }
    private val connectLock = Any()
    private val disconnectRequested = AtomicBoolean()

    @Volatile
    private var handlingFailure = false

    @Volatile
    private var connectInProgress = false
    private val protectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var currentProfileName: String? = null

    @Volatile private var endpointProtectionEnabled = false
    private var protectionObserver: Job? = null
    private val protectionDatabase by lazy { PrivateVpnDatabase.shared(applicationContext) }

    @Volatile
    private var activeRuntimeToken: String? = null

    override fun onCreate() {
        super.onCreate()
        serviceRunning.set(true)
        FieldLog.event("xray_service_created")
    }

    private val destroyed = AtomicBoolean()
    private val revoked = AtomicBoolean()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val owner = intent.getStringExtra(VpnRuntimeStateStore.EXTRA_OWNER)
                if (owner == null || !VpnRuntimeStateStore.isRuntimeOwner(owner) || destroyed.get()) {
                    FieldLog.event("xray_connect_ignored", "reason" to "stale")
                    if (activeRuntimeToken == null) stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (activeRuntimeToken != null) {
                    FieldLog.event("xray_connect_ignored", "reason" to "busy")
                    return START_NOT_STICKY
                }
                activeRuntimeToken = owner
                disconnectRequested.set(false)
                FieldLog.event("xray_connect_requested")
                serviceScope.launch {
                    if (disconnectRequested.get() || !VpnRuntimeStateStore.isRuntimeOwner(owner)) return@launch
                    try {
                        val request = (VpnRuntimeStateStore.consume(owner) as PendingTunnel.Xray).request
                        connectVpn(
                            runtimeToken = owner,
                            requestedDns = request.dnsServers,
                            runtimeConfig = request.runtimeConfig,
                            profileId = request.profileId,
                            profileName = request.profileName,
                            protectEndpoints = request.endpointProtectionEnabled,
                            dataPlane = request.dataPlane,
                            privateSessionPolicy = PrivateSessionPolicy(request.privateSessionEnabled, request.trustedPackages)
                        )
                    } catch (error: Throwable) {
                        if (!disconnectRequested.get()) failWithError(
                            AppErrors.xrayRuntimeStartFailed(error.javaClass.simpleName), owner,
                            stage = "service_setup", error = error
                        )
                    }
                }
            }

            ACTION_DISCONNECT -> {
                val owner = intent.getStringExtra(VpnRuntimeStateStore.EXTRA_OWNER)
                if (owner == null || !VpnRuntimeStateStore.isRuntimeOwner(owner) || owner != activeRuntimeToken) {
                    FieldLog.event("xray_disconnect_ignored", "reason" to "stale")
                    if (activeRuntimeToken == null) stopSelf(startId)
                    return START_NOT_STICKY
                }
                disconnectRequested.set(true)
                FieldLog.event("xray_disconnect_requested")
                serviceScope.launch {
                    if (owner == activeRuntimeToken) disconnectVpn()
                }
            }

            ACTION_UPDATE_NOTIFICATION_PROFILE -> {
                currentProfileName = intent.getStringExtra(EXTRA_PROFILE_NAME)
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                VpnRuntimeStateStore.setLastSelectedProfileName(currentProfileName)
                updateForegroundNotification()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onRevoke() {
        revoked.set(true)
        disconnectRequested.set(true)
        FieldLog.event("xray_permission_revoked")
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        destroyed.set(true)
        disconnectRequested.set(true)
        serviceRunning.set(false)
        FieldLog.event("xray_service_destroyed", "revoked" to revoked.get(), "owned" to (activeRuntimeToken != null))
        protectionObserver?.cancel()
        protectionScope.cancel()
        // A service bind may still need Android's main looper to deliver its
        // connection. Drain on the same IO lane as connect, never on that looper.
        serviceScope.launch {
            val owner = activeRuntimeToken
            try {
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

    private suspend fun connectVpn(
        runtimeToken: String,
        requestedDns: List<String>,
        runtimeConfig: String,
        profileId: String,
        profileName: String?,
        protectEndpoints: Boolean,
        dataPlane: TunnelDataPlaneOptions,
        privateSessionPolicy: PrivateSessionPolicy
    ) {
        // Resolve accepted policy before any diagnostic payload can be captured, including tile starts.
        val protectionDb = protectionDatabase
        val acceptedSource = runCatching {
            val savedProfile = protectionDb.profileDao().findById(profileId)?.toDomain()
            val parent = savedProfile?.parentSubscriptionId
            val source = parent?.let { protectionDb.subscriptionSourceDao().findById(it) }?.toDomain()
            Triple(parent, SubscriptionPresentation.policy(source), savedProfile?.let {
                SubscriptionPresentation.apply(it, listOfNotNull(source)).userFacingName
            })
        }
        acceptedSource.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        currentCoroutineContext().ensureActive()
        if (disconnectRequested.get() || runtimeToken != activeRuntimeToken ||
            !VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)) return
        val acceptedPolicy = acceptedSource.getOrNull()?.second
        endpointProtectionEnabled = if (acceptedSource.isFailure) true else acceptedPolicy?.`protected` ?: protectEndpoints
        if (runtimeConfig.isBlank()) {
            failWithError(
                AppErrors.genericUiStateError(
                    userMessage = "Получен пустой runtime конфиг для запуска VPN.",
                    technicalReason = "runtimeConfig is blank for profile '$profileId'"
                ),
                stage = "empty_config"
            )
            return
        }
        if (
            dataPlane.socksHost.isBlank() ||
            dataPlane.socksPort !in 1..65535 ||
            dataPlane.socksUsername.isBlank() ||
            dataPlane.socksPassword.isBlank()
        ) {
            failWithError(
                AppErrors.genericUiStateError(
                    userMessage = "Получены некорректные параметры data plane SOCKS.",
                    technicalReason = "invalid socks parameters for profile '$profileId'"
                ),
                stage = "invalid_proxy"
            )
            return
        }

        synchronized(connectLock) {
            if (connectInProgress) {
                appendRuntimeLog("Повторный ACTION_CONNECT проигнорирован: подключение уже выполняется")
                return
            }
            if (
                tunInterface != null &&
                backendProcess?.isAlive == true &&
                dataPlaneManager.isRunning() &&
                VpnRuntimeStateStore.status.value == VpnConnectionStatus.CONNECTED
            ) {
                appendRuntimeLog("Повторный ACTION_CONNECT проигнорирован: VPN уже подключён")
                return
            }
            connectInProgress = true
        }


        handlingFailure = false
        clearRuntimeLog()
        observeEndpointProtection(acceptedSource.getOrNull()?.first, profileId, runtimeToken)
        currentProfileName = acceptedSource.getOrNull()?.third ?: profileName
        VpnRuntimeStateStore.setLastSelectedProfileName(currentProfileName)
        VpnRuntimeStateStore.setStatusForOwner(runtimeToken, VpnConnectionStatus.CONNECTING)
        VpnQuickSettingsTileService.requestTileStateRefresh(this)
        ensureNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        val dnsServers = requestedDns.ifEmpty { DefaultDnsProvider.defaultServers }
        val startedAt = System.nanoTime()
        var stage = "binary"
        FieldLog.event(
            "xray_start", "private_session" to privateSessionPolicy.enabled,
            "dns_count" to dnsServers.size, "default_dns" to requestedDns.isEmpty()
        )

        try {
            runCatching {
                val preparedBinary = xrayBinaryManager.prepareBinary()
                appendRuntimeLog(
                    "Xray binary выбран для ABI: ${preparedBinary.abi}. " +
                        "Путь: ${preparedBinary.executable.absolutePath}"
                )
                appendRuntimeLog("Xray runtime source: ${preparedBinary.sourceDescription}")
                appendRuntimeLog("Xray runtime version: ${preparedBinary.versionOutput.replace('\n', ' ')}")
                appendRuntimeLog(
                    "Xray asset location: ${preparedBinary.runtimeDir.absolutePath} " +
                        "geoip=${preparedBinary.geoIpFile?.absolutePath ?: "<missing>"} " +
                        "geosite=${preparedBinary.geoSiteFile?.absolutePath ?: "<missing>"}"
                )

                if (disconnectRequested.get() || !VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)) return
                stage = "config_write"
                val configFile = writeRuntimeConfig(
                    runtimeConfig = runtimeConfig,
                    runtimeDir = preparedBinary.runtimeDir
                )

                try {
                    stage = "engine_launch"
                    startBackendProcess(
                        executable = preparedBinary.executable,
                        configFile = configFile,
                        workingDirectory = preparedBinary.runtimeDir,
                        runtimeToken = runtimeToken
                    )
                } finally {
                    // Xray reads its runtime config once. Do not retain local SOCKS credentials.
                    configFile.delete()
                }

                if (disconnectRequested.get()) return
                stage = "ownership"
                check(VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)) { "VPN start superseded" }
                stage = "guard"
                val packetPolicy = SplitTunnelGuardFactory.create(
                    this@PrivateVpnService, privateSessionPolicy.enabled,
                    privateSessionPolicy.trustedPackages, dnsServers
                )

                stage = "tun"
                val tun = establishTunInterface(
                    requestedDns = dnsServers,
                    privateSessionPolicy = privateSessionPolicy
                )

                stage = "dataplane"
                VpnRuntimeStateStore.setInternalDataPlanePort(dataPlane.socksPort)
                dataPlaneManager.start(
                    socksHost = dataPlane.socksHost,
                    socksPort = dataPlane.socksPort,
                    socksUsername = dataPlane.socksUsername,
                    socksPassword = dataPlane.socksPassword,
                    tunFd = tun.fd,
                    mtu = DEFAULT_MTU,
                    packetPolicy = packetPolicy,
                    onFailure = { error ->
                        serviceScope.launch {
                            if (!disconnectRequested.get()) failWithError(
                                AppErrors.xrayRuntimeStartFailed(
                                    technicalReason = error.message ?: "Защита входящего трафика остановлена"
                                ),
                                runtimeToken, stage = "dataplane_runtime", error = error
                            )
                        }
                    }
                ).getOrThrow()

                if (disconnectRequested.get()) return
                stage = "connected_state"
                if (!VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)) {
                    throw IllegalStateException("VPN runtime operation was superseded before connect completed")
                }
                VpnRuntimeStateStore.startTrafficSamplingForOwner(runtimeToken, applicationInfo.uid)
                VpnRuntimeStateStore.setStatusForOwner(runtimeToken, VpnConnectionStatus.CONNECTED)
                updateForegroundNotification()
                FieldLog.event("xray_connected", "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L)
            }.onFailure { error ->
                if (!disconnectRequested.get()) failWithError(
                    AppErrors.xrayRuntimeStartFailed(error.javaClass.simpleName),
                    runtimeToken, stage = stage, error = error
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
        val startedAt = System.nanoTime()
        runCatching {
            cleanupResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            updateReadyOrNoPermission(runtimeToken)
            activeRuntimeToken = null
            VpnQuickSettingsTileService.requestTileStateRefresh(this)
            FieldLog.event("xray_disconnected", "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L)
        }.onFailure { error ->
            val appError = AppErrors.xrayRuntimeStopFailed(
                technicalReason = error.message ?: "Ошибка при отключении VPN"
            )
            FieldLog.failure("xray_stop_failed", error, "code" to appError.code.code)
            VpnRuntimeStateStore.setError(appError.toUiMessage())
            if (endpointProtectionEnabled) Log.w(TAG, "[${appError.code.code}] Ошибка остановки защищённого профиля")
            else Log.w(TAG, appError.toLogMessage(), error)
        }
    }

    private fun establishTunInterface(
        requestedDns: List<String>,
        privateSessionPolicy: PrivateSessionPolicy
    ): ParcelFileDescriptor {
        tunInterface?.let { return it }

        val builder = Builder()
            .setSession(getString(R.string.vpn_notification_title))
            .setMtu(DEFAULT_MTU)
            .addAddress(TUN_ADDRESS, TUN_PREFIX)
            .addRoute(DEFAULT_ROUTE, DEFAULT_ROUTE_PREFIX)
        applyRoutingPolicy(builder, requestedDns, privateSessionPolicy)

        val tun = builder.establish()
            ?: throw IllegalStateException("Не удалось установить TUN интерфейс")
        tunInterface = tun
        appendRuntimeLog("TUN интерфейс установлен, fd=${tun.fd}")
        return tun
    }

    private fun applyRoutingPolicy(
        builder: Builder,
        requestedDns: List<String>,
        privateSessionPolicy: PrivateSessionPolicy
    ) {
        var rejectedDns = 0
        requestedDns.forEach { dns ->
            runCatching { builder.addDnsServer(dns) }.onFailure { rejectedDns++ }
        }
        if (rejectedDns != 0) FieldLog.event("xray_dns_rejected", "count" to rejectedDns)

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
                }.onFailure { error ->
                    appendRuntimeLog(
                        "Private Session: пакет '$packageNameCandidate' пропущен: ${error.message ?: "ошибка"}"
                    )
                }
            }

            FieldLog.event("xray_private_routes", "requested" to allowedPackages.size, "applied" to appliedPackages.size)
            if (appliedPackages.isEmpty()) {
                throw IllegalStateException(
                    "Приватная сессия включена, но нет валидных доверенных приложений для addAllowedApplication"
                )
            }

            VpnRuntimeStateStore.setAppTrafficMode(AppTrafficMode.PRIVATE_SESSION_APP_EXCLUDED)
            appendRuntimeLog(
                "Private Session активен: VPN доступен только доверенным приложениям (${appliedPackages.size})"
            )
            appendRuntimeLog("Private Session trusted packages: ${appliedPackages.joinToString()}")
            return
        }

        runCatching {
            builder.addDisallowedApplication(packageName)
            VpnRuntimeStateStore.setAppTrafficMode(AppTrafficMode.FULL_TUNNEL_BACKEND_BYPASS)
            appendRuntimeLog(
                "Full tunnel: пакет $packageName исключён из VPN как loop-guard для backend/data plane"
            )
        }.onFailure { error ->
            FieldLog.failure("xray_loop_guard_failed", error)
            val reason = if (error is PackageManager.NameNotFoundException) {
                "пакет не найден"
            } else {
                error.message ?: "неизвестная ошибка"
            }
            appendRuntimeLog("Не удалось применить backend loop-guard: $reason")
        }
    }

    private fun startBackendProcess(
        executable: File,
        configFile: File,
        workingDirectory: File,
        runtimeToken: String
    ) {
        stopBackendProcess()
        val launchResult = xrayBackendLauncher.start(
            executable = executable,
            configFile = configFile,
            workingDirectory = workingDirectory
        )
        val process = launchResult.process
        backendProcess = process
        startBackendLogReader(process)
        startBackendExitWatcher(process, runtimeToken)
        appendRuntimeLog("Xray backend запущен: ${launchResult.command.joinToString(" ")}")
    }

    private fun stopBackendProcess() {
        backendLogReader?.interrupt()
        backendLogReader = null

        backendExitWatcher?.interrupt()
        backendExitWatcher = null

        backendProcess?.let { process ->
            val startedAt = System.nanoTime()
            var forced = false
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(900, TimeUnit.MILLISECONDS)) {
                    forced = true
                    process.destroyForcibly()
                    process.waitFor(600, TimeUnit.MILLISECONDS)
                }
            }
            FieldLog.event(
                "xray_engine_stopped", "forced" to forced,
                "exit_code" to runCatching { process.exitValue() }.getOrNull(),
                "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L
            )
        }
        backendProcess = null
    }

    private fun cleanupResources() {
        synchronized(connectLock) {
            connectInProgress = false
        }
        val runtimeToken = activeRuntimeToken
        val ownsRuntime = VpnRuntimeStateStore.isRuntimeOwner(runtimeToken)
        val traffic = VpnRuntimeStateStore.traffic.value
        if (ownsRuntime && traffic.connectedAtMs != null) {
            VpnSessionHistoryStore.recordCompletedSession(this, traffic, currentProfileName)
        }
        dataPlaneManager.stop()
        stopBackendProcess()
        runCatching {
            tunInterface?.close()
        }.onFailure { FieldLog.failure("xray_tun_close_failed", it) }
        tunInterface = null
        if (runtimeToken != null && ownsRuntime) {
            VpnRuntimeStateStore.stopTrafficSamplingForOwner(runtimeToken)
        }
    }

    private fun writeRuntimeConfig(runtimeConfig: String, runtimeDir: File): File {
        if (!runtimeDir.exists()) {
            runtimeDir.mkdirs()
        }
        return File(runtimeDir, "runtime-config.json").apply {
            writeText(runtimeConfig)
        }
    }

    private fun startBackendLogReader(process: Process) {
        backendLogReader?.interrupt()
        backendLogReader = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    appendRuntimeLog(line)
                }
            }
        }.apply {
            isDaemon = true
            name = "privatevpn-xray-log-reader"
            start()
        }
    }

    private fun startBackendExitWatcher(process: Process, runtimeToken: String) {
        backendExitWatcher?.interrupt()
        backendExitWatcher = Thread {
            runCatching {
                val exitCode = process.waitFor()
                serviceScope.launch {
                    if (process != backendProcess || disconnectRequested.get()) return@launch
                    failWithError(
                        AppErrors.xrayRuntimeStartFailed(
                            technicalReason = "Xray backend неожиданно завершился с кодом $exitCode"
                        ),
                        runtimeToken, stage = "engine_exit", exitCode = exitCode
                    )
                }
            }
        }.apply {
            isDaemon = true
            name = "privatevpn-xray-exit-watcher"
            start()
        }
    }

    private fun observeEndpointProtection(parent: String?, profileId: String, runtimeToken: String) {
        protectionObserver?.cancel()
        val database = protectionDatabase
        protectionObserver = protectionScope.launch {
            // A running tunnel keeps its subscription identity even when refresh replaces child IDs.
            database.subscriptionSourceDao().observeAll().collect { sources ->
                if (activeRuntimeToken != runtimeToken) return@collect
                val source = sources.firstOrNull { it.id == parent }?.toDomain()
                val policy = SubscriptionPresentation.policy(source)
                // Protection is sticky; its public address label is never a profile title.
                policy?.`protected`?.let { endpointProtectionEnabled = it }
                if (endpointProtectionEnabled) clearRuntimeLog()
                if (policy != null) {
                    database.profileDao().findById(profileId)?.toDomain()?.let { profile ->
                        currentProfileName = SubscriptionPresentation.apply(profile, listOfNotNull(source)).userFacingName
                    }
                }
                VpnRuntimeStateStore.setLastSelectedProfileName(currentProfileName)
                updateForegroundNotification()
            }
        }
    }

    private fun appendRuntimeLog(message: String) {
        if (endpointProtectionEnabled) return
        synchronized(runtimeLogTail) {
            if (runtimeLogTail.size >= MAX_LOG_LINES) {
                runtimeLogTail.removeFirst()
            }
            runtimeLogTail.addLast(message.take(MAX_LOG_CHARS))
        }
    }

    private fun clearRuntimeLog() {
        synchronized(runtimeLogTail) {
            runtimeLogTail.clear()
        }
    }

    private fun failWithError(
        appError: AppError,
        runtimeToken: String? = activeRuntimeToken,
        stage: String,
        error: Throwable? = null,
        exitCode: Int? = null
    ) {
        if (runtimeToken != null &&
            (runtimeToken != activeRuntimeToken || !VpnRuntimeStateStore.isRuntimeOwner(runtimeToken))) return
        if (handlingFailure) return
        handlingFailure = true
        if (error != null) {
            FieldLog.failure("xray_failure", error, "code" to appError.code.code, "stage" to stage)
        } else {
            FieldLog.event("xray_failure", "code" to appError.code.code, "stage" to stage, "exit_code" to exitCode)
        }

        Log.w(TAG, "[${appError.code.code}] Xray startup or runtime failure")
        clearRuntimeLog()

        cleanupResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        val errorApplied = runtimeToken?.let {
            VpnRuntimeStateStore.finishRuntimeErrorForOwner(it, appError.toUiMessage())
        } ?: false
        if (runtimeToken == null) {
            VpnRuntimeStateStore.setError(appError.toUiMessage())
        } else if (!errorApplied) {
            Log.i(TAG, "Ignoring stale runtime error from superseded owner")
        }
        if (activeRuntimeToken == runtimeToken) {
            activeRuntimeToken = null
        }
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
        val disconnectIntent = Intent(this, PrivateVpnService::class.java).apply {
            action = ACTION_DISCONNECT
            putExtra(VpnRuntimeStateStore.EXTRA_OWNER, activeRuntimeToken)
            data = android.net.Uri.parse("nora-internal://disconnect/$activeRuntimeToken")
        }
        val disconnectPendingIntent = PendingIntent.getService(
            this,
            101,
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
            appendRuntimeLog("Не удалось обновить foreground notification: ${error.message ?: "ошибка"}")
        }
        VpnQuickSettingsTileService.requestTileStateRefresh(this)
    }

    companion object {
        private const val TAG: String = "PrivateVpnService"
        fun isRunning(): Boolean = serviceRunning.get()

        const val FOREGROUND_NOTIFICATION_ID: Int = 101
        const val ACTION_CONNECT: String = "com.privatevpn.app.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT: String = "com.privatevpn.app.vpn.ACTION_DISCONNECT"
        const val EXTRA_PROFILE_NAME: String = "extra_profile_name"
        const val ACTION_UPDATE_NOTIFICATION_PROFILE: String =
            "com.privatevpn.app.vpn.ACTION_UPDATE_NOTIFICATION_PROFILE"

        private const val NOTIFICATION_ID: Int = FOREGROUND_NOTIFICATION_ID
        private const val CHANNEL_ID: String = "privatevpn_service"
        private const val DEFAULT_MTU: Int = 1500
        private const val TUN_ADDRESS: String = "10.16.0.2"
        private const val TUN_PREFIX: Int = 24
        private const val DEFAULT_ROUTE: String = "0.0.0.0"
        private const val DEFAULT_ROUTE_PREFIX: Int = 0
        private const val MAX_LOG_LINES: Int = 80
        private const val MAX_LOG_CHARS: Int = 3000
        private val serviceRunning = AtomicBoolean(false)
    }
}
