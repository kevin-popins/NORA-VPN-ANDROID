package com.privatevpn.app.core.log

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Private diagnostic journal. Never accept arbitrary logcat messages, user labels or network payloads. */
object FieldLog {
    private val run = UUID.randomUUID().toString().take(8)
    private val attempt = AtomicInteger()
    private val dropped = AtomicLong()
    private val lost = AtomicLong()
    private val writer = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(512),
        { task -> Thread(task, "Nora-Diagnostics").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }
    @Volatile private var journal: FieldJournal? = null
    private lateinit var version: InstalledVersion

    @Synchronized
    internal fun initialize(app: Application, storage: File = app.noBackupFilesDir) {
        if (journal != null) return
        version = InstalledVersion.read(app)
        journal = FieldJournal(
            File(storage, "journal"),
            legacyDir = File(storage, "krot-week")
        )
        event("process_start", "sdk" to Build.VERSION.SDK_INT,
            "release" to ("v" + version.name.replace('.', '_')), "build" to version.code,
            "limit_mb" to FieldJournal.TOTAL_MB, "days" to FieldJournal.RETENTION_DAYS,
            "timezone_min" to java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000,
            "abi" to Build.SUPPORTED_ABIS.firstOrNull(), "model" to Build.MODEL.replace(' ', '_').take(38))
        power(app)
        val original = Thread.getDefaultUncaughtExceptionHandler()
        if (original != null) {
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    failure("uncaught", error, "main_thread" to (thread === app.mainLooper.thread))
                    if (thread.name != "Nora-Diagnostics") runCatching { barrier().get(220, TimeUnit.MILLISECONDS) }
                } finally {
                    original.uncaughtException(thread, error)
                }
            }
        }
        runCatching {
            writer.execute {
                runCatching {
                    if (Build.VERSION.SDK_INT >= 30) {
                        val am = app.getSystemService(ActivityManager::class.java)
                        val exit = am.getHistoricalProcessExitReasons(app.packageName, 0, 12)
                            .firstOrNull { it.processName == app.packageName }
                        if (exit != null) event("previous_process_exit", "reason" to exit.reason, "status" to exit.status,
                            "when_ms" to exit.timestamp, "importance" to exit.importance, "pss_kb" to exit.pss)
                    }
                }
            }
        }
        runCatching { observeNetwork(app) }.onFailure { failure("network_observer_failed", it) }
    }

    private fun observeNetwork(app: Application) {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var last: String? = null
            override fun onAvailable(network: Network) {
                last = null
                event("network_available")
            }
            override fun onLost(network: Network) {
                last = null
                event("network_lost")
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val net = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                    else -> "other"
                }
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val portal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val state = listOf(net, validated, metered, portal, vpn).joinToString()
                if (state == last) return
                last = state
                event("network_change", "transport" to net, "validated" to validated,
                    "metered" to metered, "captive" to portal, "vpn" to vpn)
            }
        })
    }

    fun power(context: Context) {
        runCatching {
            val power = context.getSystemService(PowerManager::class.java) ?: return
            event("power", "saver" to power.isPowerSaveMode, "idle" to power.isDeviceIdleMode,
                "interactive" to power.isInteractive, "unrestricted" to power.isIgnoringBatteryOptimizations(context.packageName))
        }
    }

    fun begin(type: Enum<*>) {
        attempt.incrementAndGet()
        event("vpn_attempt", "backend" to type)
    }

    fun event(name: String, vararg fields: Pair<String, Any?>) = record(name, fields, null)
    fun failure(name: String, error: Throwable, vararg fields: Pair<String, Any?>) = record(name, fields, error)

    private fun record(name: String, fields: Array<out Pair<String, Any?>>, error: Throwable?) {
        val sink = journal ?: return
        val at = System.currentTimeMillis()
        val mono = SystemClock.elapsedRealtime()
        val session = attempt.get()
        try {
            writer.execute {
                val missed = lost.getAndSet(0)
                try {
                    val now = System.currentTimeMillis()
                    sink.append(now, DiagnosticRecord.encode(now, mono, run, session, name, fields, error, missed, (now - at).coerceAtLeast(0L)))
                } catch (_: Exception) {
                    dropped.incrementAndGet()
                    lost.addAndGet(missed + 1)
                }
            }
        } catch (_: Exception) {
            dropped.incrementAndGet()
            lost.incrementAndGet()
        }
    }

    private fun barrier(open: Boolean = false): CompletableFuture<List<FieldJournal.Part>> {
        val result = CompletableFuture<List<FieldJournal.Part>>()
        writer.execute {
            try {
                val parts = checkNotNull(journal).snapshot(System.currentTimeMillis(), open)
                if (!result.complete(parts)) parts.forEach { it.close() }
            } catch (e: Exception) {
                result.completeExceptionally(e)
            }
        }
        return result
    }

    suspend fun sizeBytes(): Long = withContext(Dispatchers.IO) {
        barrier().get(5, TimeUnit.SECONDS).sumOf { it.length }
    }

    suspend fun export(destination: () -> OutputStream) = withContext(Dispatchers.IO) {
        event("export_start")
        try {
            val pending = barrier(open = true)
            val snapshot = try {
                pending.get(10, TimeUnit.SECONDS)
            } catch (e: Exception) {
                if (!pending.cancel(false)) pending.thenAccept { list -> list.forEach { it.close() } }
                throw e
            }
            try {
                destination().use { out ->
                    FieldJournal.archive(out, snapshot, System.currentTimeMillis(), dropped.get(), version.name, version.code)
                }
                event("export_done", "files" to snapshot.size)
            } finally {
                snapshot.forEach { it.close() }
            }
        } catch (error: Exception) {
            failure("export_error", error)
            throw error
        }
    }
}
