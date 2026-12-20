package com.privatevpn.app.core.backend.xray

import com.privatevpn.app.core.log.FieldLog
import java.io.File

class XrayBackendLauncher {

    data class LaunchResult(
        val process: Process,
        val command: List<String>
    )

    fun start(
        executable: File,
        configFile: File,
        workingDirectory: File
    ): LaunchResult {
        require(executable.exists()) { "Xray executable не найден: ${executable.absolutePath}" }
        require(configFile.exists()) { "Xray config не найден: ${configFile.absolutePath}" }

        val commands = listOf(
            listOf(executable.absolutePath, "run", "-c", configFile.absolutePath),
            listOf(executable.absolutePath, "-config", configFile.absolutePath),
            listOf(executable.absolutePath, "-c", configFile.absolutePath)
        )

        var lastError: Throwable? = null
        for ((index, command) in commands.withIndex()) {
            val startedAt = System.nanoTime()
            val attempt = runCatching {
                buildProcessBuilder(
                    command = command,
                    workingDirectory = workingDirectory
                ).start()
            }.onFailure { error ->
                FieldLog.failure("xray_spawn_failed", error, "attempt" to index + 1)
                lastError = error
            }.getOrNull() ?: continue

            Thread.sleep(BACKEND_START_GRACE_MS)
            if (attempt.isAlive) {
                FieldLog.event(
                    "xray_engine_started", "attempt" to index + 1,
                    "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L
                )
                return LaunchResult(
                    process = attempt,
                    command = command
                )
            }

            val output = readProcessOutput(attempt)
            FieldLog.event(
                "xray_early_exit", "attempt" to index + 1, "exit_code" to attempt.exitValue(),
                "reason" to startupCategory(output),
                "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L
            )
            val summarizedOutput = summarizeProcessOutput(output)
            lastError = IllegalStateException(
                "Xray завершился сразу после старта. Команда: ${command.joinToString(" ")}. " +
                    "Вывод: ${summarizedOutput.ifBlank { "пусто" }}"
            )
        }

        throw lastError ?: IllegalStateException("Не удалось запустить Xray процесс")
    }

    private fun buildProcessBuilder(
        command: List<String>,
        workingDirectory: File
    ): ProcessBuilder {
        val builder = ProcessBuilder(command)
            .directory(workingDirectory)
            .redirectErrorStream(true)

        // Xray looks for geosite.dat/geoip.dat in this location.
        builder.environment()["XRAY_LOCATION_ASSET"] = workingDirectory.absolutePath
        return builder
    }

    private fun readProcessOutput(process: Process): String {
        return runCatching {
            process.inputStream.bufferedReader().use { reader ->
                val text = reader.readText().trim()
                if (text.length <= MAX_CAPTURE_CHARS) {
                    text
                } else {
                    text.takeLast(MAX_CAPTURE_CHARS)
                }
            }
        }.getOrDefault("")
    }

    // Only fixed classifications leave this process. Never log matched text.
    private fun startupCategory(output: String): String = when {
        output.isBlank() -> "no_output"
        output.contains("address already in use", ignoreCase = true) -> "port_busy"
        output.contains("permission denied", ignoreCase = true) -> "permission"
        output.contains("cannot assign requested address", ignoreCase = true) -> "bind_address"
        output.contains("failed to listen", ignoreCase = true) -> "listen"
        output.contains("geoip.dat", ignoreCase = true) -> "geoip"
        output.contains("geosite.dat", ignoreCase = true) -> "geosite"
        output.contains("failed to load config", ignoreCase = true) -> "config"
        output.contains("failed to build", ignoreCase = true) -> "build"
        else -> "unknown"
    }

    private fun summarizeProcessOutput(rawOutput: String): String {
        if (rawOutput.isBlank()) return ""

        val lines = rawOutput.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toList()
        if (lines.isEmpty()) return ""

        val tail = lines.takeLast(MAX_SUMMARY_LINES).joinToString(" || ")
        return if (tail.length <= MAX_LOG_CHARS) {
            tail
        } else {
            tail.takeLast(MAX_LOG_CHARS)
        }
    }

    private companion object {
        private const val BACKEND_START_GRACE_MS: Long = 600
        private const val MAX_CAPTURE_CHARS: Int = 12000
        private const val MAX_SUMMARY_LINES: Int = 14
        private const val MAX_LOG_CHARS: Int = 2200
    }
}
