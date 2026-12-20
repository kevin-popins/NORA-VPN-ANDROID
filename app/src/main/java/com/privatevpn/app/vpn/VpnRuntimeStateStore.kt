package com.privatevpn.app.vpn

import android.net.TrafficStats
import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.core.log.DiagnosticRecord
import com.privatevpn.app.vpn.tunnel.TunnelConnectRequest
import java.util.UUID
import com.privatevpn.app.profiles.model.ProfileType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class VpnTrafficSample(
    val elapsedSeconds: Long,
    val uplinkBytesPerSecond: Long,
    val downlinkBytesPerSecond: Long
)

data class VpnTrafficState(
    val uplinkBytes: Long = 0,
    val downlinkBytes: Long = 0,
    val uplinkBytesPerSecond: Long = 0,
    val downlinkBytesPerSecond: Long = 0,
    val connectedAtMs: Long? = null,
    val samples: List<VpnTrafficSample> = emptyList()
)

internal sealed interface PendingTunnel {
    class Xray(val request: TunnelConnectRequest) : PendingTunnel
    class Krot(
        val profileId: String,
        val profileName: String,
        val profileJson: String,
        val dns: List<String>,
        val selective: Boolean,
        val packages: Set<String>
    ) : PendingTunnel
}

object VpnRuntimeStateStore {
    private val runtimeOwnerLock = Any()
    private var runtimeOwnerToken: String? = null
    private var ownerType: ProfileType? = null
    private var pendingTunnel: PendingTunnel? = null
    private var stopRequested = false
    private var ownerStop: ((String) -> Result<Unit>)? = null
    internal const val EXTRA_OWNER = "nora.vpn.runtime.owner"

    /** Reserve synchronously before dispatching an Intent. Home and the tile
     * cannot both launch different backends while Android creates a service. */
    internal fun reserve(type: ProfileType, stop: (String) -> Result<Unit>): String? =
        synchronized(runtimeOwnerLock) {
            if (runtimeOwnerToken != null || _appTrafficMode.value == AppTrafficMode.KROT_TRAFFIC_BLOCKED) {
                FieldLog.event("vpn_start_denied", "target" to type, "busy" to (runtimeOwnerToken != null))
                return@synchronized null
            }
            val token = UUID.randomUUID().toString()
            claimRuntimeOwner(token)
            ownerType = type
            FieldLog.begin(type)
            stopRequested = false
            ownerStop = stop
            setStatus(VpnConnectionStatus.CONNECTING)
            token
        }

    /** The service and controller share this process. Binder receives only a
     * per-start token, never a large profile or a copy of the user's secrets. */
    internal fun dispatch(owner: String, request: PendingTunnel, launch: () -> Unit) =
        synchronized(runtimeOwnerLock) {
            check(runtimeOwnerToken == owner && !stopRequested && pendingTunnel == null) { "VPN start superseded" }
            pendingTunnel = request
            try {
                launch()
            } catch (error: Throwable) {
                pendingTunnel = null
                throw error
            }
        }

    internal fun consume(owner: String): PendingTunnel? = synchronized(runtimeOwnerLock) {
        if (runtimeOwnerToken != owner) return@synchronized null
        pendingTunnel.also { pendingTunnel = null }
    }

    internal fun activeType(): ProfileType? = synchronized(runtimeOwnerLock) { ownerType }

    internal fun stopActive(expected: ProfileType? = null): Result<Unit> {
        val request = synchronized(runtimeOwnerLock) {
            if (expected != null && expected != ownerType) return Result.success(Unit)
            val token = runtimeOwnerToken ?: return Result.success(Unit)
            val stop = ownerStop ?: return Result.success(Unit)
            FieldLog.event("vpn_stop_requested", "backend" to ownerType, "status" to _status.value)
            stopRequested = true
            token to stop
        }
        // Keep calls to Android services or Go outside the ownership lock.
        return request.second(request.first)
    }


    private val _status = MutableStateFlow(VpnConnectionStatus.NO_PERMISSION)
    val status: StateFlow<VpnConnectionStatus> = _status.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _appTrafficMode = MutableStateFlow(AppTrafficMode.UNKNOWN)
    val appTrafficMode: StateFlow<AppTrafficMode> = _appTrafficMode.asStateFlow()

    private val _internalDataPlanePort = MutableStateFlow<Int?>(null)
    val internalDataPlanePort: StateFlow<Int?> = _internalDataPlanePort.asStateFlow()

    private val _lastSelectedProfileName = MutableStateFlow<String?>(null)
    val lastSelectedProfileName: StateFlow<String?> = _lastSelectedProfileName.asStateFlow()

    private val _traffic = MutableStateFlow(VpnTrafficState())
    val traffic: StateFlow<VpnTrafficState> = _traffic.asStateFlow()
    private val trafficScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var trafficSampler: Job? = null

    fun setStatus(status: VpnConnectionStatus) {
        if (_status.value != status) FieldLog.event("vpn_status", "previous" to _status.value, "status" to status)
        _status.value = status
        if (status != VpnConnectionStatus.ERROR) {
            _lastError.value = null
        }
    }

    fun claimRuntimeOwner(ownerToken: String) {
        require(ownerToken.isNotBlank()) { "Runtime owner token must not be blank" }
        synchronized(runtimeOwnerLock) {
            if (runtimeOwnerToken != ownerToken) {
                stopTrafficSampling()
                setInternalDataPlanePort(null)
                setAppTrafficMode(AppTrafficMode.UNKNOWN)
            }
            runtimeOwnerToken = ownerToken
        }
    }

    fun isRuntimeOwner(ownerToken: String?): Boolean {
        if (ownerToken.isNullOrBlank()) return false
        return synchronized(runtimeOwnerLock) { runtimeOwnerToken == ownerToken }
    }

    fun setStatusForOwner(ownerToken: String, status: VpnConnectionStatus): Boolean {
        return synchronized(runtimeOwnerLock) {
            if (runtimeOwnerToken != ownerToken) return@synchronized false
            setStatus(status)
            true
        }
    }

    fun startTrafficSamplingForOwner(ownerToken: String, uid: Int): Boolean {
        return synchronized(runtimeOwnerLock) {
            if (runtimeOwnerToken != ownerToken) return@synchronized false
            startTrafficSampling(uid)
            true
        }
    }

    fun stopTrafficSamplingForOwner(ownerToken: String): Boolean {
        return synchronized(runtimeOwnerLock) {
            if (runtimeOwnerToken != ownerToken) return@synchronized false
            stopTrafficSampling()
            true
        }
    }

    fun finishRuntimeForOwner(ownerToken: String, status: VpnConnectionStatus): Boolean {
        return synchronized(runtimeOwnerLock) {
            if (runtimeOwnerToken != ownerToken) return@synchronized false
            runtimeOwnerToken = null
            pendingTunnel = null
            ownerType = null
            ownerStop = null
            stopTrafficSampling()
            setInternalDataPlanePort(null)
            setAppTrafficMode(AppTrafficMode.UNKNOWN)
            setStatus(status)
            true
        }
    }

    fun finishRuntimeErrorForOwner(
        ownerToken: String,
        message: String,
        trafficMode: AppTrafficMode = AppTrafficMode.UNKNOWN
    ): Boolean {
        return synchronized(runtimeOwnerLock) {
            if (runtimeOwnerToken != ownerToken) return@synchronized false
            if (trafficMode != AppTrafficMode.KROT_TRAFFIC_BLOCKED) {
                runtimeOwnerToken = null
                pendingTunnel = null
                ownerType = null
                ownerStop = null
            }
            stopTrafficSampling()
            setInternalDataPlanePort(null)
            setAppTrafficMode(trafficMode)
            setError(message)
            true
        }
    }

    internal fun reportIdleError(message: String) = synchronized(runtimeOwnerLock) {
        if (runtimeOwnerToken == null) setError(message)
    }

    fun setError(message: String) {
        FieldLog.event("vpn_error", "previous" to _status.value, "code" to DiagnosticRecord.code(message))
        _status.value = VpnConnectionStatus.ERROR
        _lastError.value = message
    }

    fun clearError() {
        _lastError.value = null
    }

    fun setAppTrafficMode(mode: AppTrafficMode) {
        if (_appTrafficMode.value != mode) FieldLog.event("traffic_mode", "mode" to mode)
        _appTrafficMode.value = mode
    }

    fun setInternalDataPlanePort(port: Int?) {
        _internalDataPlanePort.value = port
    }

    fun setLastSelectedProfileName(profileName: String?) {
        _lastSelectedProfileName.value = profileName?.trim()?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun startTrafficSampling(uid: Int) {
        stopTrafficSampling()
        val startedAt = System.currentTimeMillis()
        _traffic.value = VpnTrafficState(connectedAtMs = startedAt)
        trafficSampler = trafficScope.launch {
            var previousTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
            var previousRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
            var previousAt = System.currentTimeMillis()
            var nextReport = 60L
            while (isActive) {
                delay(1_000)
                val now = System.currentTimeMillis()
                val tx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
                val rx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
                val elapsedMs = (now - previousAt).coerceAtLeast(1L)
                val upDelta = (tx - previousTx).coerceAtLeast(0L)
                val downDelta = (rx - previousRx).coerceAtLeast(0L)
                val prior = _traffic.value
                val seconds = ((now - startedAt) / 1_000L).coerceAtLeast(0L)
                _traffic.value = prior.copy(
                    uplinkBytes = prior.uplinkBytes + upDelta,
                    downlinkBytes = prior.downlinkBytes + downDelta,
                    uplinkBytesPerSecond = upDelta * 1_000L / elapsedMs,
                    downlinkBytesPerSecond = downDelta * 1_000L / elapsedMs,
                    samples = (prior.samples + VpnTrafficSample(
                        elapsedSeconds = seconds,
                        uplinkBytesPerSecond = upDelta * 1_000L / elapsedMs,
                        downlinkBytesPerSecond = downDelta * 1_000L / elapsedMs
                    )).takeLast(MAX_TRAFFIC_SAMPLES)
                )
                if (seconds >= nextReport) {
                    reportTraffic(_traffic.value, seconds, false)
                    nextReport = seconds + 60
                }
                previousTx = tx
                previousRx = rx
                previousAt = now
            }
        }
    }

    private fun reportTraffic(state: VpnTrafficState, seconds: Long, finalSample: Boolean) {
        FieldLog.event("uid_traffic", "final" to finalSample, "seconds" to seconds,
            "up_bytes" to state.uplinkBytes, "down_bytes" to state.downlinkBytes,
            "recent_up_peak_bps" to state.samples.maxOfOrNull { it.uplinkBytesPerSecond },
            "recent_down_peak_bps" to state.samples.maxOfOrNull { it.downlinkBytesPerSecond })
    }

    @Synchronized
    fun stopTrafficSampling() {
        trafficSampler?.cancel()
        val last = _traffic.value
        last.connectedAtMs?.let { reportTraffic(last, ((System.currentTimeMillis() - it) / 1000L).coerceAtLeast(0), true) }
        trafficSampler = null
        _traffic.value = VpnTrafficState()
    }

    private const val MAX_TRAFFIC_SAMPLES = 48
}
