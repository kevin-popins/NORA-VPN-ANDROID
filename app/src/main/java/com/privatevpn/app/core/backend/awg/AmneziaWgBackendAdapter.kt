package com.privatevpn.app.core.backend.awg

import com.privatevpn.app.core.log.FieldLog
import android.content.Context
import android.net.VpnService
import android.util.Log
import com.privatevpn.app.core.backend.adapter.BackendAdapter
import com.privatevpn.app.core.backend.adapter.BackendStartResult
import com.privatevpn.app.core.error.AppErrors
import com.privatevpn.app.profiles.model.VpnProfile
import com.privatevpn.app.settings.SocksSettings
import com.privatevpn.app.vpn.AppTrafficMode
import com.privatevpn.app.vpn.VpnConnectionStatus
import com.privatevpn.app.vpn.VpnQuickSettingsTileService
import com.privatevpn.app.vpn.VpnRuntimeStateStore
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.NoopTunnelActionHandler
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import com.privatevpn.app.profiles.model.ProfileType

class AmneziaWgBackendAdapter(
    appContext: Context,
    private val runtimeConfigBuilder: AmneziaWgRuntimeConfigBuilder
) : BackendAdapter {

    private val context = appContext.applicationContext
    private val backend by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        GoBackend(context, NoopTunnelActionHandler())
    }
    private val stateLock = Any()
    private var currentConfig: Config? = null
    private var currentTunnel: Tunnel? = null
    private var currentRuntimeToken: String? = null
    private var startInProgress = false

    @Synchronized
    override fun start(
        profile: VpnProfile,
        dnsServers: List<String>,
        privateSessionEnabled: Boolean,
        privateSessionTrustedPackages: Set<String>,
        socksSettings: SocksSettings
    ): Result<BackendStartResult> {
        var reserved: String? = null
        val startedAt = System.nanoTime()
        var stage = "reserve"
        FieldLog.event(
            "awg_start", "private_session" to privateSessionEnabled, "dns_count" to dnsServers.size
        )
        return runCatching {
            check(profile.isConnectable) { "Запись недоступна для подключения" }
            synchronized(stateLock) {
                if (startInProgress) {
                    throw IllegalStateException("Запуск AWG backend уже выполняется")
                }
                startInProgress = true
            }

            try {
                val runtimeToken = VpnRuntimeStateStore.reserve(ProfileType.AMNEZIA_WG_20, ::stopOwned)
                    ?: error("Другое подключение уже запущено")
                reserved = runtimeToken
                val tunnel = createTunnel(runtimeToken)
                synchronized(stateLock) {
                    currentTunnel = tunnel
                    currentRuntimeToken = runtimeToken
                }
                VpnRuntimeStateStore.setStatusForOwner(runtimeToken, VpnConnectionStatus.CONNECTING)
                stage = "config"
                val runtime = runtimeConfigBuilder.build(
                    AmneziaWgRuntimeBuildInput(
                        sourceConfig = profile.sourceRaw,
                        resolvedDnsServers = dnsServers,
                        privateSessionEnabled = privateSessionEnabled,
                        trustedPackages = privateSessionTrustedPackages
                    )
                )
                stage = "engine_up"
                val appliedState = backend.setState(tunnel, Tunnel.State.UP, runtime.config)
                if (appliedState != Tunnel.State.UP) {
                    throw IllegalStateException("AWG backend вернул состояние ${appliedState.name} вместо UP")
                }

                stage = "connected_state"
                synchronized(stateLock) {
                    currentConfig = runtime.config
                }

                VpnRuntimeStateStore.setInternalDataPlanePort(null)
                VpnRuntimeStateStore.setLastSelectedProfileName(profile.displayName)
                VpnRuntimeStateStore.setAppTrafficMode(
                    if (privateSessionEnabled) {
                        AppTrafficMode.PRIVATE_SESSION_APP_EXCLUDED
                    } else {
                        AppTrafficMode.UNKNOWN
                    }
                )
                markConnected(runtimeToken)
                VpnQuickSettingsTileService.requestTileStateRefresh(context)

                val runtimeVersion = runCatching { backend.version }.getOrNull()
                val notes = mutableListOf<String>()
                if (!runtimeVersion.isNullOrBlank()) {
                    notes += "AmneziaWG runtime version: $runtimeVersion"
                }
                notes += runtime.notes
                if (socksSettings.enabled) {
                    notes += "В AWG-режиме пользовательский localhost SOCKS не используется backend-ом автоматически"
                }

                FieldLog.event(
                    "awg_started", "version_available" to !runtimeVersion.isNullOrBlank(),
                    "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L
                )
                BackendStartResult(
                    runtimeConfigPreview = runtime.runtimeConfigPreview,
                    notes = notes
                )
            } finally {
                synchronized(stateLock) {
                    startInProgress = false
                }
            }
        }.onFailure { error ->
            if (reserved == null) {
                FieldLog.failure("awg_start_rejected", error, "stage" to stage)
                return@onFailure
            }
            FieldLog.failure("awg_start_failed", error, "stage" to stage, "code" to "AWG-101")
            val appError = AppErrors.awgRuntimeStartFailed(
                technicalReason = error.message ?: "Не удалось запустить AmneziaWG backend"
            )
            val owner = checkNotNull(reserved)
            VpnRuntimeStateStore.finishRuntimeErrorForOwner(owner, appError.toUiMessage())
            synchronized(stateLock) {
                currentConfig = null
                currentTunnel = null
                currentRuntimeToken = null
            }
            Log.w(TAG, appError.toLogMessage(), error)
        }
    }

    override fun stop(): Result<Unit> = VpnRuntimeStateStore.stopActive(ProfileType.AMNEZIA_WG_20)

    @Synchronized
    private fun stopOwned(expectedToken: String): Result<Unit> {
        val startedAt = System.nanoTime()
        return runCatching {
            val (tunnel, config, runtimeToken) = synchronized(stateLock) {
                if (currentRuntimeToken != expectedToken) return@runCatching Unit
                Triple(currentTunnel, currentConfig, currentRuntimeToken)
            }
            FieldLog.event("awg_stop", "has_tunnel" to (tunnel != null), "has_config" to (config != null))
            if (tunnel != null && config != null) {
                backend.setState(tunnel, Tunnel.State.DOWN, config)
            } else if (tunnel != null) {
                runCatching {
                    backend.setState(tunnel, Tunnel.State.DOWN, null)
                }.onFailure { FieldLog.failure("awg_partial_stop_failed", it) }
            }

            synchronized(stateLock) {
                currentConfig = null
                currentTunnel = null
                currentRuntimeToken = null
                startInProgress = false
            }
            if (runtimeToken != null) {
                markDisconnected(runtimeToken)
            }
            VpnQuickSettingsTileService.requestTileStateRefresh(context)
            FieldLog.event("awg_stop_completed", "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L)
        }.onFailure { error ->
            val appError = AppErrors.awgRuntimeStopFailed(
                technicalReason = error.message ?: "Не удалось остановить AmneziaWG backend"
            )
            FieldLog.failure("awg_stop_failed", error, "code" to appError.code.code)
            if (VpnRuntimeStateStore.isRuntimeOwner(expectedToken)) VpnRuntimeStateStore.setError(appError.toUiMessage())
            Log.w(TAG, appError.toLogMessage(), error)
            VpnQuickSettingsTileService.requestTileStateRefresh(context)
        }
    }

    private fun createTunnel(runtimeToken: String): Tunnel = object : Tunnel {
        override fun getName(): String = "privatevpn-awg"

        override fun onStateChange(state: Tunnel.State) {
            FieldLog.event("awg_engine_state", "state" to state, "owned" to VpnRuntimeStateStore.isRuntimeOwner(runtimeToken))
            when (state) {
                Tunnel.State.UP -> markConnected(runtimeToken)
                Tunnel.State.DOWN -> markDisconnected(runtimeToken)
            }
        }

        override fun isIpv4ResolutionPreferred(): Boolean = true

        override fun isMetered(): Boolean = false
    }

    private fun markConnected(runtimeToken: String) {
        if (VpnRuntimeStateStore.traffic.value.connectedAtMs == null) {
            VpnRuntimeStateStore.startTrafficSamplingForOwner(runtimeToken, context.applicationInfo.uid)
        }
        VpnRuntimeStateStore.setStatusForOwner(runtimeToken, VpnConnectionStatus.CONNECTED)
    }

    private fun markDisconnected(runtimeToken: String) {
        val status = if (VpnService.prepare(context) == null) {
            VpnConnectionStatus.READY
        } else {
            VpnConnectionStatus.NO_PERMISSION
        }
        VpnRuntimeStateStore.finishRuntimeForOwner(runtimeToken, status)
    }

    private companion object {
        const val TAG = "PrivateVPN-AWG"
    }
}
