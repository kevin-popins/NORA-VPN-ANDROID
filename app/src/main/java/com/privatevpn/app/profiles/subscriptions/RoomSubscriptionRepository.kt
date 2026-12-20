package com.privatevpn.app.profiles.subscriptions

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.room.withTransaction
import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.profiles.db.PrivateVpnDatabase
import com.privatevpn.app.profiles.db.ProfileDao
import com.privatevpn.app.profiles.db.SubscriptionSourceDao
import com.privatevpn.app.profiles.importer.ProfileImportParser
import com.privatevpn.app.profiles.importer.ImportInputNormalizer
import com.privatevpn.app.profiles.model.SubscriptionClientPolicy
import com.privatevpn.app.profiles.model.SubscriptionMetadataCodec
import com.privatevpn.app.profiles.model.SubscriptionSource
import com.privatevpn.app.profiles.model.SubscriptionSourceType
import com.privatevpn.app.profiles.model.SubscriptionSyncDiagnostics
import com.privatevpn.app.profiles.model.SubscriptionSyncStatus
import com.privatevpn.app.profiles.model.ProfileType
import com.privatevpn.app.profiles.model.VpnProfile
import com.privatevpn.app.profiles.model.ImportedProfileDraft
import com.privatevpn.app.profiles.repository.toDomain
import com.privatevpn.app.profiles.repository.toEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject

class RoomSubscriptionRepository(
    private val database: PrivateVpnDatabase,
    private val appContext: Context? = null,
    private val profileDao: ProfileDao = database.profileDao(),
    private val subscriptionSourceDao: SubscriptionSourceDao = database.subscriptionSourceDao(),
    private val parser: SubscriptionParser = SubscriptionParser(ProfileImportParser()),
    private val httpConnectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val compatibilityHwidProvider: (() -> String?)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val technicalEntryMatcher: (String, String?) -> Boolean = { raw, normalized ->
        SubscriptionServiceRecords.isKnownTechnicalEntry(raw, normalized)
    }
) : SubscriptionRepository {

    override val subscriptions: Flow<List<SubscriptionSource>> =
        subscriptionSourceDao.observeAll().map { entities -> entities.map { it.toDomain() } }

    override suspend fun addSubscription(sourceUrl: String, displayName: String?): SubscriptionSource =
        addSubscriptionPrepared(sourceUrl, displayName) { }

    private suspend fun addSubscriptionPrepared(
        sourceUrl: String,
        displayName: String?,
        onPrepared: (SubscriptionSource) -> Unit
    ): SubscriptionSource {
        val normalizedUrl = SubscriptionUrlValidator.validate(
            ImportInputNormalizer.normalize(HappCrypt5Decryptor.decryptIfNeeded(ImportInputNormalizer.normalize(sourceUrl)))
        )
        val providerName = extractProviderName(normalizedUrl)
        val now = clock()
        val source = SubscriptionSource(
            id = UUID.randomUUID().toString(),
            displayName = displayName?.trim()?.takeIf { it.isNotBlank() } ?: normalizedUrl,
            sourceUrl = normalizedUrl,
            sourceType = SubscriptionSourceType.HTTP_TEXT,
            enabled = true,
            autoUpdateEnabled = true,
            updateIntervalMinutes = DEFAULT_UPDATE_INTERVAL_MINUTES,
            lastUpdatedAtMs = null,
            lastSuccessAtMs = null,
            lastError = null,
            isCollapsed = false,
            profileCount = 0,
            etag = null,
            lastModified = null,
            metadata = SubscriptionMetadataCodec.encode(
                displayTitle = displayName?.trim()?.takeIf { it.isNotBlank() },
                providerName = providerName,
                providerSite = null,
                clientMode = SubscriptionClientMode.AUTO.wireValue,
                platformHints = emptyList(),
                diagnostics = null
            ),
            childProfileIds = emptyList(),
            lastSelectedProfileId = null,
            syncStatus = SubscriptionSyncStatus.EMPTY,
            createdAtMs = now,
            updatedAtMs = now
        )
        onPrepared(source)
        subscriptionSourceDao.upsert(source.toEntity())
        FieldLog.event("sub_source_added")
        return source
    }

    /** QR/direct validated import: no success is exposed until fresh content is committed. */
    override suspend fun importValidatedSubscription(sourceUrl: String, displayName: String?): SubscriptionSource {
        val startNs = System.nanoTime()
        FieldLog.event("sub_import_start")
        return try {
            importValidated(sourceUrl, displayName).also {
                FieldLog.event("sub_import_done", "profiles" to it.profileCount, "elapsed_ms" to elapsedMs(startNs))
            }
        } catch (error: Throwable) {
            val result = when (error) {
                is CancellationException -> "cancelled"
                is SubscriptionImportException -> error.reason.name
                else -> "failed"
            }
            FieldLog.event("sub_import_end", "result" to result, "elapsed_ms" to elapsedMs(startNs))
            throw error
        }
    }

    private suspend fun importValidated(sourceUrl: String, displayName: String?): SubscriptionSource {
        val normalizedUrl = try {
            SubscriptionUrlValidator.validate(ImportInputNormalizer.normalize(
                HappCrypt5Decryptor.decryptIfNeeded(ImportInputNormalizer.normalize(sourceUrl))
            ))
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            throw SubscriptionImportException(SubscriptionImportFailure.INVALID_INPUT)
        }
        val sourceKey = subscriptionIdentityKey(normalizedUrl)
        return importLocks.getOrPut(sourceKey) { Mutex() }.withLock {
            var provisionalId: String? = null
            try {
                currentCoroutineContext().ensureActive()
                val existing = subscriptionSourceDao.observeAll().first().map { it.toDomain() }
                    .filter { subscriptionIdentityKey(it.sourceUrl) == sourceKey }
                    .sortedWith(compareByDescending<SubscriptionSource> { it.profileCount > 0 || it.lastSuccessAtMs != null }
                        .thenBy { it.createdAtMs })
                    .firstOrNull()
                FieldLog.event("sub_import_source", "existing" to (existing != null))
                val source = existing ?: addSubscriptionPrepared(normalizedUrl, displayName) { provisionalId = it.id }
                refreshLocks.getOrPut(source.id) { Mutex() }.withLock {
                    val before = subscriptionSourceDao.findById(source.id)
                        ?: throw SubscriptionImportException(SubscriptionImportFailure.STORAGE_ERROR)
                    if (!before.enabled) throw SubscriptionImportException(SubscriptionImportFailure.DISABLED)
                    val result = refreshSubscriptionLocked(source.id, force = true, requireValidatedImport = true)
                    if (!result.acceptance.accepted) throw SubscriptionImportException(SubscriptionImportFailure.VALIDATION_FAILED)
                    subscriptionSourceDao.findById(source.id)?.toDomain()
                        ?: throw SubscriptionImportException(SubscriptionImportFailure.STORAGE_ERROR)
                }
            } catch (error: Throwable) {
                var cleanupFailed = false
                try {
                    provisionalId?.let { id ->
                        withContext(NonCancellable) {
                            refreshLocks.getOrPut(id) { Mutex() }.withLock {
                                database.withTransaction {
                                    val current = subscriptionSourceDao.findById(id)?.toDomain()
                                    val hasChildren = profileDao.findBySubscriptionId(id).isNotEmpty()
                                    if (current != null && !hasChildren && current.lastSuccessAtMs == null) {
                                        subscriptionSourceDao.deleteById(id)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    cleanupFailed = true
                }
                FieldLog.event("sub_import_cleanup", "provisional" to (provisionalId != null), "failed" to cleanupFailed)
                when {
                    error is CancellationException -> throw error
                    cleanupFailed -> throw SubscriptionImportException(SubscriptionImportFailure.STORAGE_ERROR)
                    error is SubscriptionImportException -> throw error
                    else -> throw SubscriptionImportException(SubscriptionImportFailure.STORAGE_ERROR)
                }
            }
        }
    }

    private fun subscriptionIdentityKey(value: String): String = runCatching {
        val uri = java.net.URI(value)
        val scheme = uri.scheme.lowercase(Locale.US)
        val port = if (uri.port == -1 || (scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80)) "" else ":${uri.port}"
        "$scheme://${uri.host.lowercase(Locale.US)}$port${uri.rawPath.orEmpty()}" +
            (uri.rawQuery?.let { "?$it" } ?: "")
    }.getOrDefault(value)

    override suspend fun deleteSubscription(subscriptionId: String) {
        database.withTransaction {
            profileDao.deleteBySubscriptionId(subscriptionId)
            subscriptionSourceDao.deleteById(subscriptionId)
        }
        FieldLog.event("sub_deleted")
    }

    override suspend fun renameSubscription(subscriptionId: String, displayName: String) {
        val current = subscriptionSourceDao.findById(subscriptionId)?.toDomain() ?: return
        val normalizedName = displayName.trim()
        if (normalizedName.isBlank()) return
        subscriptionSourceDao.upsert(
            current.copy(
                displayName = normalizedName,
                updatedAtMs = clock()
            ).toEntity()
        )
    }

    override suspend fun toggleCollapse(subscriptionId: String) {
        val current = subscriptionSourceDao.findById(subscriptionId)?.toDomain() ?: return
        subscriptionSourceDao.upsert(
            current.copy(
                isCollapsed = !current.isCollapsed,
                updatedAtMs = clock()
            ).toEntity()
        )
    }

    override suspend fun setEnabled(subscriptionId: String, enabled: Boolean) {
        val current = subscriptionSourceDao.findById(subscriptionId)?.toDomain() ?: return
        val status = if (!enabled) SubscriptionSyncStatus.DISABLED else current.syncStatus
        subscriptionSourceDao.upsert(
            current.copy(
                enabled = enabled,
                syncStatus = status,
                updatedAtMs = clock()
            ).toEntity()
        )
        FieldLog.event("sub_enabled", "enabled" to enabled)
    }

    override suspend fun setAutoUpdateEnabled(subscriptionId: String, enabled: Boolean) {
        val current = subscriptionSourceDao.findById(subscriptionId)?.toDomain() ?: return
        subscriptionSourceDao.upsert(
            current.copy(
                autoUpdateEnabled = enabled,
                updatedAtMs = clock()
            ).toEntity()
        )
        FieldLog.event("sub_auto_setting", "enabled" to enabled)
    }

    override suspend fun setUpdateIntervalMinutes(subscriptionId: String, minutes: Int) {
        val current = subscriptionSourceDao.findById(subscriptionId)?.toDomain() ?: return
        val normalized = minutes.coerceIn(MIN_UPDATE_INTERVAL_MINUTES, MAX_UPDATE_INTERVAL_MINUTES)
        subscriptionSourceDao.upsert(
            current.copy(
                updateIntervalMinutes = normalized,
                updatedAtMs = clock()
            ).toEntity()
        )
        FieldLog.event("sub_auto_interval", "minutes" to normalized)
    }

    override suspend fun setLastSelectedProfile(subscriptionId: String, profileId: String?) {
        val current = subscriptionSourceDao.findById(subscriptionId)?.toDomain() ?: return
        subscriptionSourceDao.upsert(
            current.copy(
                lastSelectedProfileId = profileId?.trim()?.takeIf { it.isNotBlank() },
                updatedAtMs = clock()
            ).toEntity()
        )
        FieldLog.event("sub_selection_saved", "selected" to !profileId.isNullOrBlank(),
            "unchanged" to (current.lastSelectedProfileId == profileId?.trim()?.takeIf { it.isNotBlank() }))
    }

    override suspend fun refreshSubscription(subscriptionId: String, force: Boolean): SubscriptionRefreshResult =
        refreshLocks.getOrPut(subscriptionId) { Mutex() }.withLock {
            refreshSubscriptionLocked(subscriptionId, force)
        }

    private suspend fun refreshSubscriptionLocked(subscriptionId: String, force: Boolean, requireValidatedImport: Boolean = false): SubscriptionRefreshResult {
        val startNs = System.nanoTime()
        val trigger = when {
            requireValidatedImport -> "import"
            force -> "manual"
            else -> "auto"
        }
        FieldLog.event("sub_refresh_start", "trigger" to trigger)
        return try {
            refreshContent(subscriptionId, force, requireValidatedImport).also {
                FieldLog.event("sub_refresh_end", "trigger" to trigger, "status" to it.status,
                    "accepted" to it.acceptance, "profiles" to it.importedProfilesCount,
                    "invalid" to it.invalidEntriesCount, "elapsed_ms" to elapsedMs(startNs))
            }
        } catch (error: Throwable) {
            if (error is CancellationException) {
                FieldLog.event("sub_refresh_cancelled", "trigger" to trigger, "elapsed_ms" to elapsedMs(startNs))
            } else {
                FieldLog.failure("sub_refresh_aborted", error, "trigger" to trigger, "elapsed_ms" to elapsedMs(startNs))
            }
            throw error
        }
    }

    private suspend fun refreshContent(subscriptionId: String, force: Boolean, requireValidatedImport: Boolean): SubscriptionRefreshResult {
        val source = subscriptionSourceDao.findById(subscriptionId)?.toDomain()
            ?: return SubscriptionRefreshResult(
                subscriptionId = subscriptionId,
                status = SubscriptionSyncStatus.ERROR,
                importedProfilesCount = 0,
                invalidEntriesCount = 0,
                message = "Подписка не найдена"
            ).also { FieldLog.event("sub_refresh_skip", "reason" to "missing") }

        val meta = SubscriptionMetadataCodec.decode(source.metadata)
        var resolvedTitle = meta.displayTitle ?: source.displayName
        var providerName = meta.providerName ?: extractProviderName(source.sourceUrl)
        var providerDomain = meta.resolvedProviderDomain ?: extractProviderName(source.sourceUrl)
        var providerSite = meta.resolvedProviderSiteUrl
        var supportUrl = meta.supportUrl
        var profileWebPageUrl = meta.profileWebPageUrl
        var announcementText = meta.announcementText
        var planId = meta.planId
        var userId = meta.userId
        var note = meta.note
        var badgeText = meta.badgeText
        var trafficUploadBytes = meta.trafficUploadBytes
        var trafficDownloadBytes = meta.trafficDownloadBytes
        var trafficTotalBytes = meta.trafficTotalBytes
        var trafficRemainingBytes = meta.trafficRemainingBytes
        var expireAt = meta.expireAt
        var expireText = meta.expireText
        var logoUrl = meta.logoUrl
        var logoHint = meta.logoHint
        var labelLine = meta.labelLine
        var providerMessage = meta.providerMessage
        var clientPolicy = meta.clientPolicy
        val configuredClientMode = SubscriptionClientMode.fromWireValue(meta.clientMode)
        var persistedClientMode = configuredClientMode
        val platformHints = meta.platformHints.toMutableSet()
        val tags = meta.tags.toMutableSet()
        var diagnostics = meta.diagnostics ?: SubscriptionSyncDiagnostics()

        if (!source.enabled) {
            FieldLog.event("sub_refresh_skip", "reason" to "disabled")
            if (!requireValidatedImport) {
                subscriptionSourceDao.upsert(
                    source.copy(
                        syncStatus = SubscriptionSyncStatus.DISABLED,
                        updatedAtMs = clock()
                    ).toEntity()
                )
            }
            return SubscriptionRefreshResult(
                subscriptionId = subscriptionId,
                status = SubscriptionSyncStatus.DISABLED,
                importedProfilesCount = source.profileCount,
                invalidEntriesCount = 0,
                message = "Подписка отключена"
            )
        }

        if (!force && !isDueForAutoUpdate(source, clock())) {
            FieldLog.event("sub_refresh_skip", "reason" to "not_due")
            return SubscriptionRefreshResult(
                subscriptionId = subscriptionId,
                status = source.syncStatus,
                importedProfilesCount = source.profileCount,
                invalidEntriesCount = 0,
                message = "Ещё не время автообновления"
            )
        }

        val startedAt = clock()
        if (!requireValidatedImport) {
            subscriptionSourceDao.upsert(
                source.copy(
                    syncStatus = SubscriptionSyncStatus.LOADING,
                    lastUpdatedAtMs = startedAt,
                    updatedAtMs = startedAt
                ).toEntity()
            )
        }

        FieldLog.event("sub_refresh_ready", "mode" to configuredClientMode, "previous" to source.profileCount,
            "selection" to (source.lastSelectedProfileId != null), "policy" to (meta.clientPolicy != null))

        return runCatching {
            currentCoroutineContext().ensureActive()
            val previousChildProfiles = profileDao.findBySubscriptionId(subscriptionId).map { it.toDomain() }
            val compatibilityHwid = resolveCompatibilityHwid()
            var selectedAttempt = buildInitialFetchAttempt(
                sourceUrl = source.sourceUrl,
                mode = configuredClientMode,
                compatibilityHwid = compatibilityHwid
            )
            var initialFailure: Throwable? = null
            val noraOrigin = isNoraSubscription(source.sourceUrl)
            var response = runCatching {
                // A cached legacy variant need not contain the new provider capabilities.
                fetchSubscriptionPayload(selectedAttempt, source.etag, source.lastModified, !force && !noraOrigin)
            }.getOrElse { error ->
                if (error is CancellationException || error is SubscriptionAccessDenied) throw error
                initialFailure = error
                SubscriptionHttpResponse(0, "", 0, null, emptyMap(), "", null, null, null, false,
                    selectedAttempt.endpointUrl, emptyList())
            }
            var selectedIncomingPolicy: SubscriptionClientPolicy? = null
            fun incomingPolicy(http: SubscriptionHttpResponse) = SubscriptionClientPolicyReader.read(
                http.metadataHeaderValues, source.sourceUrl, http.finalUrl, http.statusCode, clock()
            )
            val firstPolicy = incomingPolicy(response)
            val firstHeaderMeta = extractProviderMetadata(response.headers)
            var selectedHeaderMeta = firstHeaderMeta
            resolvedTitle = firstHeaderMeta.displayTitle ?: resolvedTitle
            providerName = firstHeaderMeta.providerName ?: providerName
            providerDomain = firstHeaderMeta.providerDomain ?: providerDomain
            providerSite = firstHeaderMeta.providerSite ?: providerSite
            supportUrl = firstHeaderMeta.supportUrl ?: supportUrl
            profileWebPageUrl = firstHeaderMeta.profileWebPageUrl ?: profileWebPageUrl
            announcementText = firstHeaderMeta.announcementText ?: announcementText
            planId = firstHeaderMeta.planId ?: planId
            userId = firstHeaderMeta.userId ?: userId
            note = firstHeaderMeta.note ?: note
            badgeText = firstHeaderMeta.badgeText ?: badgeText
            trafficUploadBytes = firstHeaderMeta.trafficUploadBytes ?: trafficUploadBytes
            trafficDownloadBytes = firstHeaderMeta.trafficDownloadBytes ?: trafficDownloadBytes
            trafficTotalBytes = firstHeaderMeta.trafficTotalBytes ?: trafficTotalBytes
            trafficRemainingBytes = firstHeaderMeta.trafficRemainingBytes ?: trafficRemainingBytes
            expireAt = firstHeaderMeta.expireAt ?: expireAt
            expireText = firstHeaderMeta.expireText ?: expireText
            logoUrl = firstHeaderMeta.logoUrl ?: logoUrl
            logoHint = firstHeaderMeta.logoHint ?: logoHint
            labelLine = firstHeaderMeta.labelLine ?: labelLine
            providerMessage = firstHeaderMeta.providerMessage ?: providerMessage
            tags += firstHeaderMeta.tags
            platformHints += firstHeaderMeta.platformHints

            diagnostics = diagnostics.copy(
                httpStatusCode = response.statusCode,
                contentType = response.contentType,
                responseBodyLength = response.bodyLength,
                requestEndpoint = selectedAttempt.endpointUrl,
                endpointVariant = selectedAttempt.endpointVariant,
                usedClientType = selectedAttempt.clientType,
                hwidActive = firstHeaderMeta.hwidActive,
                hwidNotSupported = firstHeaderMeta.hwidNotSupported,
                retryWithHwid = false,
                headersSummary = response.headersSummary,
                metadataHeadersReceived = firstHeaderMeta.metadataHeadersSummary,
                metadataExtracted = firstHeaderMeta.extractedMetadataSummary,
                metadataIgnored = firstHeaderMeta.ignoredMetadataSummary,
                payloadPreview = response.bodyPreview
            )

            if (response.notModified) {
                require(!requireValidatedImport) { "Validated import requires a fresh body" }
                // A 304 has no validated new body and never adopts metadata or extends its TTL.
                clientPolicy = meta.clientPolicy
                val notModifiedDiagnostics = diagnostics.copy(
                    detectedFormat = diagnostics.detectedFormat ?: "unchanged",
                    discoveredEntries = source.profileCount,
                    parsedProfiles = source.profileCount,
                    savedProfiles = source.profileCount,
                    invalidEntries = 0,
                    markerEntries = diagnostics.markerEntries ?: 0,
                    connectableEntries = source.profileCount,
                    shortError = null
                )
                val refreshed = source.copy(
                    lastUpdatedAtMs = startedAt,
                    lastSuccessAtMs = startedAt,
                    lastError = null,
                    syncStatus = if (source.profileCount == 0) SubscriptionSyncStatus.EMPTY else SubscriptionSyncStatus.SUCCESS,
                    metadata = SubscriptionMetadataCodec.encode(
                        displayTitle = resolvedTitle,
                        providerName = providerName,
                        providerSite = providerSite,
                        clientMode = persistedClientMode.wireValue,
                        platformHints = platformHints.toList(),
                        diagnostics = notModifiedDiagnostics,
                        providerDomain = providerDomain,
                        providerSiteUrl = providerSite,
                        supportUrl = supportUrl,
                        profileWebPageUrl = profileWebPageUrl,
                        announcementText = announcementText,
                        planId = planId,
                        userId = userId,
                        note = note,
                        badgeText = badgeText,
                        trafficUploadBytes = trafficUploadBytes,
                        trafficDownloadBytes = trafficDownloadBytes,
                        trafficTotalBytes = trafficTotalBytes,
                        trafficRemainingBytes = trafficRemainingBytes,
                        expireAt = expireAt,
                        expireText = expireText,
                        serverCount = source.profileCount,
                        logoUrl = logoUrl,
                        logoHint = logoHint,
                        tags = tags.toList(),
                        labelLine = labelLine,
                        providerMessage = providerMessage,
                        clientPolicy = clientPolicy
                    ),
                    updatedAtMs = startedAt
                )
                subscriptionSourceDao.upsert(refreshed.toEntity())
                FieldLog.event("sub_apply", "action" to "unchanged", "profiles" to refreshed.profileCount,
                    "policy" to "retained")
                return@runCatching SubscriptionRefreshResult(
                    subscriptionId = subscriptionId,
                    status = refreshed.syncStatus,
                    importedProfilesCount = refreshed.profileCount,
                    invalidEntriesCount = 0,
                    message = "Изменений нет (HTTP 304)"
                )
            }

            val body = response.body.orEmpty()
            val initialMetadataAcceptable = response.metadataHeaderValues.isEmpty() ||
                SubscriptionClientPolicyReader.canAdopt(meta.clientPolicy, firstPolicy)
            FieldLog.event("sub_policy_check", "present" to response.metadataHeaderValues.isNotEmpty(),
                "valid" to (firstPolicy != null), "accepted" to initialMetadataAcceptable)
            if (!initialMetadataAcceptable) initialFailure = IllegalArgumentException("Invalid or conflicting subscription metadata")
            var parsedData = runCatching {
                parseSubscriptionPayload(source, if (initialMetadataAcceptable) body else "", response.headers, startedAt, previousChildProfiles)
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                FieldLog.failure("sub_parse_error", error, "retry" to false)
                initialFailure = error
                parseSubscriptionPayload(source, "", emptyMap(), startedAt, previousChildProfiles)
            }
            if (response.metadataHeaderValues.isNotEmpty() && response.statusCode == 200 && !isPolicyBodyValidated(parsedData)) {
                FieldLog.event("sub_policy_reject", "reason" to "incomplete_body")
                initialFailure = IllegalArgumentException("Incomplete authoritative subscription body")
                parsedData = parseSubscriptionPayload(source, "", emptyMap(), startedAt, previousChildProfiles)
            }
            require(!parsedData.hasKrot || response.krotNegotiated) { "Unexpected KRot subscription origin" }
            if (isPolicyBodyValidated(parsedData)) selectedIncomingPolicy = firstPolicy
            var selectedBodySignature = bodySignature(body)
            providerSite = parsedData.providerSite ?: providerSite
            platformHints += parsedData.platformHints
            var compatibilityMode = parsedData.compatibilityMode ?: firstHeaderMeta.compatibilityMode
            var retryWithHwid = false

            // A negotiated KRot response is already authoritative. A Happ fallback
            // would drop its KRot entries and could consume another device slot.
            val krotBody = parsedData.hasKrot || body.contains("nora1.", ignoreCase = true)
            val probeDueToHwidHeaders = !noraOrigin && !krotBody && shouldRetryWithCompatibilityHwid(response = response, parsedData = parsedData)
            val probeDueToMissingShortId = !noraOrigin && !krotBody && shouldProbeAlternativeClientMode(
                parsedData = parsedData,
                selectedAttempt = selectedAttempt
            )

            if (probeDueToHwidHeaders || probeDueToMissingShortId) {
                val retryAttempts = buildCompatibilityRetryAttempts(
                    sourceUrl = source.sourceUrl,
                    compatibilityHwid = compatibilityHwid,
                    // A conditional GET that produced a complete 200 already supplied
                    // fresh bytes. Preserve unconditional recovery after a failed,
                    // redirected, partial or unusable response. A 304 returned above.
                    completedAttempt = selectedAttempt.takeIf {
                        response.statusCode == HttpURLConnection.HTTP_OK && response.redirectCount == 0 &&
                            initialFailure == null && body.isNotBlank() &&
                            parsedData.parseResult.invalidEntriesCount == 0 &&
                            (parsedData.markerEntriesCount > 0 && parsedData.visibleProfiles.isEmpty() ||
                                isPolicyBodyValidated(parsedData))
                    }
                )

                FieldLog.event("sub_compat_probe", "candidates" to retryAttempts.size,
                    "device_check" to probeDueToHwidHeaders, "missing_parameter" to probeDueToMissingShortId)

                var bestResponse = response
                var bestParsedData = parsedData
                var bestMode = compatibilityMode
                var bestAttempt = selectedAttempt
                var bestHeaderMeta = firstHeaderMeta

                for (attempt in retryAttempts) {
                    currentCoroutineContext().ensureActive()
                    val retryResponse = runCatching {
                        fetchSubscriptionPayload(
                            attempt = attempt,
                            etag = source.etag,
                            lastModified = source.lastModified,
                            useConditionalCache = false
                        )
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        FieldLog.event("sub_compat_skip", "reason" to "fetch")
                    }.getOrNull() ?: continue

                    val retryPolicy = incomingPolicy(retryResponse)
                    if (retryResponse.metadataHeaderValues.isNotEmpty() && !SubscriptionClientPolicyReader.canAdopt(meta.clientPolicy, retryPolicy)) {
                        FieldLog.event("sub_compat_skip", "reason" to "policy")
                        continue
                    }
                    if (retryResponse.notModified || retryResponse.body.isNullOrBlank()) {
                        FieldLog.event("sub_compat_skip", "reason" to if (retryResponse.notModified) "unchanged" else "empty")
                        continue
                    }

                    val retryHeaderMeta = extractProviderMetadata(retryResponse.headers)
                    val retryParsed = runCatching {
                        parseSubscriptionPayload(
                            subscription = source,
                            body = retryResponse.body.orEmpty(),
                            headers = retryResponse.headers,
                            importedAt = startedAt,
                            existingProfiles = previousChildProfiles
                        )
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        FieldLog.failure("sub_parse_error", error, "retry" to true)
                    }.getOrNull() ?: continue
                    if (retryResponse.metadataHeaderValues.isNotEmpty() && !isPolicyBodyValidated(retryParsed)) continue
                    if (retryParsed.hasKrot && (!retryResponse.krotNegotiated || !isPolicyBodyValidated(retryParsed))) continue
                    val retryBodySignature = bodySignature(retryResponse.body.orEmpty())

                    val retryCompatibilityMode = when {
                        retryParsed.connectableProfiles.isNotEmpty() &&
                            attempt.clientMode == SubscriptionClientMode.HAPP ->
                            COMPAT_MODE_HAPP_ENDPOINT

                        retryParsed.connectableProfiles.isNotEmpty() && attempt.useHwidHeaders ->
                            COMPAT_MODE_HWID_HEADER

                        else -> retryParsed.compatibilityMode ?: retryHeaderMeta.compatibilityMode ?: bestMode
                    }

                    val retryIsBetter = isRetryCandidateBetter(
                        candidate = retryParsed,
                        currentBest = bestParsedData
                    )

                    if (retryIsBetter) {
                        resolvedTitle = retryHeaderMeta.displayTitle ?: resolvedTitle
                        providerName = retryHeaderMeta.providerName ?: providerName
                        providerDomain = retryHeaderMeta.providerDomain ?: providerDomain
                        providerSite = retryHeaderMeta.providerSite ?: providerSite
                        supportUrl = retryHeaderMeta.supportUrl ?: supportUrl
                        profileWebPageUrl = retryHeaderMeta.profileWebPageUrl ?: profileWebPageUrl
                        announcementText = retryHeaderMeta.announcementText ?: announcementText
                        planId = retryHeaderMeta.planId ?: planId
                        userId = retryHeaderMeta.userId ?: userId
                        note = retryHeaderMeta.note ?: note
                        badgeText = retryHeaderMeta.badgeText ?: badgeText
                        trafficUploadBytes = retryHeaderMeta.trafficUploadBytes ?: trafficUploadBytes
                        trafficDownloadBytes = retryHeaderMeta.trafficDownloadBytes ?: trafficDownloadBytes
                        trafficTotalBytes = retryHeaderMeta.trafficTotalBytes ?: trafficTotalBytes
                        trafficRemainingBytes = retryHeaderMeta.trafficRemainingBytes ?: trafficRemainingBytes
                        expireAt = retryHeaderMeta.expireAt ?: expireAt
                        expireText = retryHeaderMeta.expireText ?: expireText
                        logoUrl = retryHeaderMeta.logoUrl ?: logoUrl
                        logoHint = retryHeaderMeta.logoHint ?: logoHint
                        labelLine = retryHeaderMeta.labelLine ?: labelLine
                        providerMessage = retryHeaderMeta.providerMessage ?: providerMessage
                        tags += retryHeaderMeta.tags
                        platformHints += retryHeaderMeta.platformHints

                        providerSite = retryParsed.providerSite ?: providerSite
                        platformHints += retryParsed.platformHints
                        selectedIncomingPolicy = retryPolicy
                        bestResponse = retryResponse
                        bestParsedData = retryParsed
                        bestAttempt = attempt
                        bestMode = retryCompatibilityMode
                        bestHeaderMeta = retryHeaderMeta
                        selectedBodySignature = retryBodySignature
                        FieldLog.event("sub_compat_selected", "mode" to attempt.clientMode,
                            "connectable" to retryParsed.connectableProfiles.size, "krot" to retryParsed.hasKrot)
                        if (retryParsed.hasKrot) break
                    }
                }

                if (bestAttempt != selectedAttempt) {
                    response = bestResponse
                    parsedData = bestParsedData
                    selectedAttempt = bestAttempt
                    compatibilityMode = bestMode
                    selectedHeaderMeta = bestHeaderMeta
                    retryWithHwid = bestAttempt.useHwidHeaders

                    diagnostics = diagnostics.copy(
                        httpStatusCode = response.statusCode,
                        contentType = response.contentType,
                        responseBodyLength = response.bodyLength,
                        requestEndpoint = selectedAttempt.endpointUrl,
                        endpointVariant = selectedAttempt.endpointVariant,
                        usedClientType = selectedAttempt.clientType,
                        hwidActive = bestHeaderMeta.hwidActive,
                        hwidNotSupported = bestHeaderMeta.hwidNotSupported,
                        retryWithHwid = retryWithHwid,
                        headersSummary = response.headersSummary,
                        metadataHeadersReceived = bestHeaderMeta.metadataHeadersSummary,
                        metadataExtracted = bestHeaderMeta.extractedMetadataSummary,
                        metadataIgnored = bestHeaderMeta.ignoredMetadataSummary,
                        payloadPreview = response.bodyPreview
                    )

                    if (configuredClientMode == SubscriptionClientMode.AUTO &&
                        parsedData.connectableProfiles.isNotEmpty()
                    ) {
                        persistedClientMode = selectedAttempt.clientMode
                    }
                }
            }

            FieldLog.event("sub_response_selected", "mode" to selectedAttempt.clientMode, "status" to response.statusCode,
                "connectable" to parsedData.connectableProfiles.size, "technical" to parsedData.technicalProfiles.size,
                "krot" to parsedData.connectableProfiles.count { it.type == ProfileType.KROT })

            currentCoroutineContext().ensureActive()
            if (parsedData.visibleProfiles.isEmpty() &&
                (initialFailure != null || response.body.isNullOrBlank())) {
                throw initialFailure ?: IllegalArgumentException("Empty subscription response")
            }
            require(response.statusCode in 200..299) { "HTTP ${response.statusCode} при обновлении подписки." }
            if (response.metadataHeaderValues.isNotEmpty() || parsedData.hasKrot) {
                require(isPolicyBodyValidated(parsedData)) { "Incomplete authoritative subscription body" }
            }
            fun validateSelectedPolicyFresh() {
                if (response.metadataHeaderValues.isEmpty()) return
                val fresh = incomingPolicy(response)
                require(SubscriptionClientPolicyReader.canAdopt(meta.clientPolicy, fresh)) {
                    FieldLog.event("sub_policy_reject", "reason" to "expired_or_conflict")
                    "Expired or conflicting subscription metadata"
                }
                require(fresh == selectedIncomingPolicy) {
                    FieldLog.event("sub_policy_reject", "reason" to "changed")
                    "Subscription metadata changed during validation"
                }
            }
            validateSelectedPolicyFresh()
            clientPolicy = SubscriptionClientPolicyReader.merge(meta.clientPolicy, selectedIncomingPolicy)
            FieldLog.event("sub_policy_merge", "result" to when {
                clientPolicy == null -> "absent"
                selectedIncomingPolicy == null -> "retained"
                clientPolicy == meta.clientPolicy -> "unchanged"
                else -> "updated"
            }, "protected" to clientPolicy?.endpointProtectionEnabled)
            val contentAcceptance = SubscriptionContentAcceptance.classify(
                validatedDisplayBody = isDisplayBodyValidated(parsedData),
                connectableProfilesCount = parsedData.connectableProfiles.size,
                technicalEntriesCount = parsedData.technicalProfiles.size
            )
            require(!requireValidatedImport || contentAcceptance.accepted) { "Subscription content was not accepted" }
            providerMessage = when {
                parsedData.providerMessage != null -> parsedData.providerMessage
                parsedData.connectableProfiles.isNotEmpty() && (meta.diagnostics?.markerEntries ?: 0) > 0 -> selectedHeaderMeta.providerMessage
                else -> providerMessage
            }
            val connectableProfiles = parsedData.connectableProfiles
            val visibleProfiles = parsedData.visibleProfiles
            val technicalOnly = connectableProfiles.isEmpty() && parsedData.technicalProfiles.isNotEmpty()
            val profilesToPersist = if (technicalOnly) {
                val cachedReal = previousChildProfiles.filter { it.isConnectable }
                parsedData.technicalProfiles.mapIndexed { index, profile -> profile.copy(sourceOrder = index) } +
                    cachedReal.mapIndexed { index, profile -> profile.copy(sourceOrder = parsedData.technicalProfiles.size + index) }
            } else visibleProfiles
            val importedIds = profilesToPersist.map { it.id }

            var persistedCount = source.profileCount
            var insertedProfilesCount = 0
            var updatedProfilesCount = 0
            val filteredOutCount = parsedData.markerEntriesCount
            val duplicateCount = parsedData.duplicateCount
            var syncStatus = resolveSyncStatus(
                discoveredEntries = parsedData.parseResult.discoveredEntriesCount,
                validProfiles = visibleProfiles.size,
                invalidEntries = parsedData.parseResult.invalidEntriesCount
            )

            var syncMessage = when (syncStatus) {
                SubscriptionSyncStatus.SUCCESS -> "Подписка обновлена"
                SubscriptionSyncStatus.PARTIAL -> "Подписка обновлена частично: ${connectableProfiles.size}/${parsedData.parseResult.discoveredEntriesCount}"
                SubscriptionSyncStatus.EMPTY -> "Подписка не содержит серверов"
                SubscriptionSyncStatus.ERROR -> "Не удалось распарсить подписку: 0/${parsedData.parseResult.discoveredEntriesCount}"
                else -> "Подписка обновлена"
            }

            if (visibleProfiles.isEmpty() && parsedData.markerEntriesCount > 0) {
                syncStatus = SubscriptionSyncStatus.EMPTY
                syncMessage = parsedData.providerMessage ?: "Подписка загружена, но содержит только служебные записи"
            }

            val parseDiagnostics = diagnostics.copy(
                detectedFormat = parsedData.parseResult.detectedFormat.name.lowercase(Locale.US),
                compatibilityMode = compatibilityMode,
                selectedResponseSource = selectedAttempt.endpointVariant,
                selectedStatus = response.statusCode,
                selectedConnectableCount = connectableProfiles.size,
                selectedMarkerCount = parsedData.markerEntriesCount,
                selectedBodySignature = selectedBodySignature,
                selectedRawLineCount = parsedData.parseResult.rawLineCount,
                requestEndpoint = selectedAttempt.endpointUrl,
                endpointVariant = selectedAttempt.endpointVariant,
                usedClientType = selectedAttempt.clientType,
                hwidActive = headerValue(response.headers, HWID_ACTIVE_HEADER)
                    ?.equals("true", ignoreCase = true),
                hwidNotSupported = headerValue(response.headers, HWID_NOT_SUPPORTED_HEADER)
                    ?.equals("true", ignoreCase = true),
                retryWithHwid = retryWithHwid,
                discoveredEntries = parsedData.parseResult.discoveredEntriesCount,
                parsedProfiles = parsedData.parseResult.validProfiles.size,
                invalidEntries = parsedData.parseResult.invalidEntriesCount,
                markerEntries = parsedData.markerEntriesCount,
                connectableEntries = connectableProfiles.size,
                insertedProfiles = insertedProfilesCount,
                updatedProfiles = updatedProfilesCount,
                filteredOutProfiles = filteredOutCount,
                duplicateCount = duplicateCount
            )

            FieldLog.event("sub_parse", "format" to parsedData.parseResult.detectedFormat,
                "found" to parsedData.parseResult.discoveredEntriesCount, "valid" to parsedData.parseResult.validProfiles.size,
                "invalid" to parsedData.parseResult.invalidEntriesCount, "markers" to filteredOutCount,
                "duplicates" to duplicateCount, "technical_only" to technicalOnly)
            val applyStartNs = System.nanoTime()
            if (profilesToPersist.isNotEmpty()) {
                var persistedProfilesAfterSave: List<VpnProfile> = emptyList()
                var previousCount = 0
                var selection = "none"
                database.withTransaction {
                    validateSelectedPolicyFresh()
                    val existingProfilesBefore = profileDao.findBySubscriptionId(subscriptionId).map { it.toDomain() }
                    val existingIdsBefore = existingProfilesBefore.map { it.id }.toSet()
                    previousCount = existingIdsBefore.size
                    updatedProfilesCount = profilesToPersist.count { existingIdsBefore.contains(it.id) }
                    insertedProfilesCount = (profilesToPersist.size - updatedProfilesCount).coerceAtLeast(0)

                    profileDao.deleteBySubscriptionId(subscriptionId)
                    profileDao.insertAll(profilesToPersist.map { it.toEntity() })
                    val persistedEntities = profileDao.findBySubscriptionId(subscriptionId)
                    persistedCount = persistedEntities.size
                    persistedProfilesAfterSave = persistedEntities.map { it.toDomain() }

                    val selectedProfile = source.lastSelectedProfileId
                        ?.takeIf { id -> profilesToPersist.any { it.id == id && it.isConnectable } }
                        ?: profilesToPersist.firstOrNull { it.isConnectable }?.id
                    selection = when {
                        selectedProfile == null -> "none"
                        selectedProfile == source.lastSelectedProfileId -> "retained"
                        source.lastSelectedProfileId == null -> "first"
                        else -> "fallback"
                    }

                    validateSelectedPolicyFresh()
                    subscriptionSourceDao.upsert(
                        source.copy(
                            profileCount = persistedCount,
                            childProfileIds = importedIds,
                            lastSelectedProfileId = selectedProfile,
                            lastUpdatedAtMs = startedAt,
                            lastSuccessAtMs = startedAt,
                            lastError = if (syncStatus == SubscriptionSyncStatus.PARTIAL) syncMessage else null,
                            etag = response.etag ?: source.etag,
                            lastModified = response.lastModified ?: source.lastModified,
                            syncStatus = syncStatus,
                            metadata = SubscriptionMetadataCodec.encode(
                                displayTitle = resolvedTitle,
                                providerName = providerName,
                                providerSite = providerSite,
                                clientMode = persistedClientMode.wireValue,
                                platformHints = platformHints.toList(),
                                diagnostics = parseDiagnostics.copy(
                                    insertedProfiles = insertedProfilesCount,
                                    updatedProfiles = updatedProfilesCount,
                                    filteredOutProfiles = filteredOutCount,
                                    duplicateCount = duplicateCount,
                                    savedProfiles = persistedCount,
                                    shortError = if (syncStatus == SubscriptionSyncStatus.PARTIAL) {
                                        parsedData.parseResult.warnings.firstOrNull() ?: syncMessage
                                    } else {
                                        null
                                    }
                                ),
                                providerDomain = providerDomain,
                                providerSiteUrl = providerSite,
                                supportUrl = supportUrl,
                                profileWebPageUrl = profileWebPageUrl,
                                announcementText = announcementText,
                                planId = planId,
                                userId = userId,
                                note = note,
                                badgeText = badgeText,
                                trafficUploadBytes = trafficUploadBytes,
                                trafficDownloadBytes = trafficDownloadBytes,
                                trafficTotalBytes = trafficTotalBytes,
                                trafficRemainingBytes = trafficRemainingBytes,
                                expireAt = expireAt,
                                expireText = expireText,
                                serverCount = persistedCount,
                                logoUrl = logoUrl,
                                logoHint = logoHint,
                                tags = tags.toList(),
                                labelLine = labelLine,
                                providerMessage = providerMessage,
                                clientPolicy = clientPolicy
                            ),
                            updatedAtMs = startedAt
                        ).toEntity()
                    )
                    validateSelectedPolicyFresh()
                }
                FieldLog.event("sub_apply", "action" to "saved", "previous" to previousCount,
                    "profiles" to persistedCount, "added" to insertedProfilesCount, "retained" to updatedProfilesCount,
                    "removed" to (previousCount - updatedProfilesCount).coerceAtLeast(0),
                    "selection" to selection, "mismatch" to (persistedCount != profilesToPersist.size),
                    "krot" to persistedProfilesAfterSave.count { it.type == ProfileType.KROT },
                    "elapsed_ms" to elapsedMs(applyStartNs))
            } else {
                var clearedStaleMarkers = false
                var shouldClearStaleMarkers = false
                if (parsedData.markerEntriesCount > 0) {
                    val existingProfiles = profileDao.findBySubscriptionId(subscriptionId).map { it.toDomain() }
                    if (existingProfiles.isNotEmpty() && existingProfiles.all { !technicalEntryMatcher(it.sourceRaw, it.normalizedJson) && isServiceMarkerProfile(it) }) {
                        shouldClearStaleMarkers = true
                    }
                }

                // No valid subset: keep previous child profiles intact unless they are stale marker-only entries.
                if (syncStatus == SubscriptionSyncStatus.SUCCESS) {
                    syncStatus = SubscriptionSyncStatus.ERROR
                    syncMessage = "Не удалось распарсить подписку: 0/${parsedData.parseResult.discoveredEntriesCount}"
                }
                val failureReason = parsedData.parseResult.warnings.firstOrNull() ?: syncMessage
                database.withTransaction {
                    validateSelectedPolicyFresh()
                    if (shouldClearStaleMarkers) {
                        profileDao.deleteBySubscriptionId(subscriptionId)
                        persistedCount = 0
                        clearedStaleMarkers = true
                    }
                    subscriptionSourceDao.upsert(
                        source.copy(
                            profileCount = if (clearedStaleMarkers) 0 else source.profileCount,
                            childProfileIds = if (clearedStaleMarkers) emptyList() else source.childProfileIds,
                            lastSelectedProfileId = if (clearedStaleMarkers) null else source.lastSelectedProfileId,
                            lastUpdatedAtMs = startedAt,
                            lastSuccessAtMs = source.lastSuccessAtMs,
                            lastError = failureReason,
                            syncStatus = syncStatus,
                            metadata = SubscriptionMetadataCodec.encode(
                                displayTitle = resolvedTitle,
                                providerName = providerName,
                                providerSite = providerSite,
                                clientMode = persistedClientMode.wireValue,
                                platformHints = platformHints.toList(),
                                diagnostics = parseDiagnostics.copy(
                                    insertedProfiles = insertedProfilesCount,
                                    updatedProfiles = updatedProfilesCount,
                                    filteredOutProfiles = filteredOutCount,
                                    duplicateCount = duplicateCount,
                                    savedProfiles = if (clearedStaleMarkers) 0 else source.profileCount,
                                    shortError = failureReason
                                ),
                                providerDomain = providerDomain,
                                providerSiteUrl = providerSite,
                                supportUrl = supportUrl,
                                profileWebPageUrl = profileWebPageUrl,
                                announcementText = announcementText,
                                planId = planId,
                                userId = userId,
                                note = note,
                                badgeText = badgeText,
                                trafficUploadBytes = trafficUploadBytes,
                                trafficDownloadBytes = trafficDownloadBytes,
                                trafficTotalBytes = trafficTotalBytes,
                                trafficRemainingBytes = trafficRemainingBytes,
                                expireAt = expireAt,
                                expireText = expireText,
                                serverCount = if (clearedStaleMarkers) 0 else source.profileCount,
                                logoUrl = logoUrl,
                                logoHint = logoHint,
                                tags = tags.toList(),
                                labelLine = labelLine,
                                providerMessage = providerMessage,
                                clientPolicy = clientPolicy
                            ),
                            updatedAtMs = startedAt
                        ).toEntity()
                    )
                    validateSelectedPolicyFresh()
                }
                FieldLog.event("sub_apply", "action" to if (clearedStaleMarkers) "cleared_markers" else "retained",
                    "profiles" to persistedCount, "elapsed_ms" to elapsedMs(applyStartNs))
            }

            SubscriptionRefreshResult(
                subscriptionId = subscriptionId,
                status = syncStatus,
                importedProfilesCount = persistedCount,
                invalidEntriesCount = parsedData.parseResult.invalidEntriesCount,
                message = syncMessage,
                acceptance = contentAcceptance
            )
        }.getOrElse { error ->
            if (error is CancellationException) {
                if (!requireValidatedImport) withContext(NonCancellable) {
                    val latest = subscriptionSourceDao.findById(subscriptionId)?.toDomain()
                    if (latest?.syncStatus == SubscriptionSyncStatus.LOADING && latest.lastUpdatedAtMs == startedAt) {
                        subscriptionSourceDao.upsert(source.toEntity())
                    }
                }
                throw error
            }
            val errorReason = safeRefreshError(error)
            val failedDiagnostics = if (error is SubscriptionAccessDenied) {
                SubscriptionSyncDiagnostics(httpStatusCode = HttpURLConnection.HTTP_FORBIDDEN,
                    selectedStatus = HttpURLConnection.HTTP_FORBIDDEN, shortError = errorReason)
            } else diagnostics.copy(shortError = errorReason)
            FieldLog.failure("sub_refresh_error", error, "previous" to source.profileCount)
            if (!requireValidatedImport) {
                subscriptionSourceDao.upsert(
                    source.copy(
                        lastUpdatedAtMs = startedAt,
                        lastError = errorReason,
                        syncStatus = SubscriptionSyncStatus.ERROR,
                        metadata = SubscriptionMetadataCodec.encode(
                            displayTitle = resolvedTitle,
                            providerName = providerName,
                            providerSite = providerSite,
                            clientMode = persistedClientMode.wireValue,
                            platformHints = platformHints.toList(),
                            diagnostics = failedDiagnostics,
                            providerDomain = providerDomain,
                            providerSiteUrl = providerSite,
                            supportUrl = supportUrl,
                            profileWebPageUrl = profileWebPageUrl,
                            announcementText = announcementText,
                            planId = planId,
                            userId = userId,
                            note = note,
                            badgeText = badgeText,
                            trafficUploadBytes = trafficUploadBytes,
                            trafficDownloadBytes = trafficDownloadBytes,
                            trafficTotalBytes = trafficTotalBytes,
                            trafficRemainingBytes = trafficRemainingBytes,
                            expireAt = expireAt,
                            expireText = expireText,
                            serverCount = source.profileCount,
                            logoUrl = logoUrl,
                            logoHint = logoHint,
                            tags = tags.toList(),
                            labelLine = labelLine,
                            providerMessage = providerMessage,
                            clientPolicy = meta.clientPolicy
                        ),
                        updatedAtMs = startedAt
                    ).toEntity()
                )
            }
            SubscriptionRefreshResult(
                subscriptionId = subscriptionId,
                status = SubscriptionSyncStatus.ERROR,
                importedProfilesCount = source.profileCount,
                invalidEntriesCount = 0,
                message = if (error is SubscriptionAccessDenied) errorReason
                    else buildErrorMessage(failedDiagnostics, errorReason)
            )
        }
    }

    override suspend fun refreshAllSubscriptions(force: Boolean): List<SubscriptionRefreshResult> {
        val now = clock()
        val all = subscriptionSourceDao.findEnabled().map { it.toDomain() }
        val targets = if (force) {
            all
        } else {
            all.filter { it.autoUpdateEnabled && isDueForAutoUpdate(it, now) }
        }
        FieldLog.event("sub_batch_start", "trigger" to if (force) "manual" else "auto",
            "enabled" to all.size, "due" to targets.size)
        val startNs = System.nanoTime()
        return targets.map { source ->
            refreshSubscription(subscriptionId = source.id, force = force)
        }.also { results ->
            FieldLog.event("sub_batch_end", "total" to results.size,
                "failed" to results.count { it.status == SubscriptionSyncStatus.ERROR },
                "partial" to results.count { it.status == SubscriptionSyncStatus.PARTIAL },
                "elapsed_ms" to elapsedMs(startNs))
        }
    }

    override suspend fun getSubscription(subscriptionId: String): SubscriptionSource? {
        return subscriptionSourceDao.findById(subscriptionId)?.toDomain()
    }

    private fun buildChildProfiles(
        subscription: SubscriptionSource,
        parseResult: SubscriptionParseResult,
        importedAt: Long
    ): BuildProfilesResult {
        val uniqueProfiles = mutableListOf<VpnProfile>()
        val usedIds = mutableSetOf<String>()
        var duplicateCount = 0

        parseResult.validProfiles.forEachIndexed { index, draft ->
            val baseId = buildChildId(subscription.id, draft.sourceRaw)
            var suffix = 0
            var uniqueId = baseId
            while (!usedIds.add(uniqueId)) {
                suffix += 1
                duplicateCount += 1
                uniqueId = "${baseId}_$suffix"
            }

            uniqueProfiles += VpnProfile(
                id = uniqueId,
                displayName = draft.displayName.ifBlank { "Server #${index + 1}" },
                type = draft.type,
                sourceRaw = draft.sourceRaw,
                normalizedJson = draft.normalizedJson,
                dnsServers = draft.dnsServers,
                dnsFallbackApplied = draft.dnsFallbackApplied,
                isPartialImport = draft.isPartialImport,
                importWarnings = draft.importWarnings,
                importedAtMs = importedAt,
                parentSubscriptionId = subscription.id,
                sourceOrder = index
            )
        }

        return BuildProfilesResult(
            profiles = uniqueProfiles,
            duplicateCount = duplicateCount
        )
    }

    private fun parseSubscriptionPayload(
        subscription: SubscriptionSource,
        body: String,
        headers: Map<String, String>,
        importedAt: Long,
        existingProfiles: List<VpnProfile>
    ): ParsedSubscriptionData {
        val parsed = parser.parse(body)
        val routingHeader = headerValue(headers, HAPP_ROUTING_HEADER)?.let(HappRoutingCompat::findFirstRoutingProfile)
        val parseResult = if (routingHeader == null) parsed else parsed.copy(happRoutingProfile = routingHeader)
        if (body.contains("nora1.", ignoreCase = true) || parsed.validProfiles.any { it.type == ProfileType.KROT }) {
            require(parsed.invalidEntriesCount == 0 && parsed.validProfiles.isNotEmpty()) { "Incomplete KRot subscription" }
        }
        val builtProfiles = buildChildProfiles(
            subscription = subscription,
            parseResult = parseResult,
            importedAt = importedAt
        )
        val allProfiles = parseResult.happRoutingProfile
            ?.let { routingProfile ->
                builtProfiles.profiles.map { profile ->
                    applyHappRoutingToProfile(profile = profile, routingProfile = routingProfile)
                }
            }
            ?: builtProfiles.profiles
        val identifiedProfiles = SubscriptionProfileIdentity.reuse(existingProfiles, allProfiles).map { profile ->
            profile.copy(isTechnicalEntry = technicalEntryMatcher(profile.sourceRaw, profile.normalizedJson))
        }
        val markerProfiles = identifiedProfiles.filter { !it.isTechnicalEntry && isServiceMarkerProfile(it) }
        val visibleProfiles = identifiedProfiles.filter { it.isTechnicalEntry || !isServiceMarkerProfile(it) }
        val connectableProfiles = visibleProfiles.filter { it.isConnectable }
        val technicalProfiles = visibleProfiles.filter { it.isTechnicalEntry }
        val markerMetadata = extractMarkerMetadata(markerProfiles)

        return ParsedSubscriptionData(
            parseResult = parseResult,
            allProfiles = identifiedProfiles,
            connectableProfiles = connectableProfiles,
            visibleProfiles = visibleProfiles,
            technicalProfiles = technicalProfiles,
            markerEntriesCount = markerProfiles.size,
            duplicateCount = builtProfiles.duplicateCount,
            compatibilityMode = markerMetadata.compatibilityMode,
            providerSite = markerMetadata.providerSite,
            platformHints = markerMetadata.platformHints,
            providerMessage = markerMetadata.providerMessage
        )
    }

    private fun applyHappRoutingToProfile(
        profile: VpnProfile,
        routingProfile: HappRoutingProfile
    ): VpnProfile {
        val draft = ImportedProfileDraft(
            displayName = profile.displayName,
            type = profile.type,
            sourceRaw = profile.sourceRaw,
            normalizedJson = profile.normalizedJson,
            dnsServers = profile.dnsServers,
            dnsFallbackApplied = profile.dnsFallbackApplied,
            isPartialImport = profile.isPartialImport,
            importWarnings = profile.importWarnings
        )
        val routed = HappRoutingCompat.applyRoutingToDraft(draft, routingProfile)
        return profile.copy(
            normalizedJson = routed.normalizedJson,
            dnsServers = routed.dnsServers,
            dnsFallbackApplied = routed.dnsFallbackApplied,
            isPartialImport = routed.isPartialImport,
            importWarnings = routed.importWarnings
        )
    }

    private fun shouldProbeAlternativeClientMode(
        parsedData: ParsedSubscriptionData,
        selectedAttempt: FetchAttempt
    ): Boolean {
        if (selectedAttempt.clientMode == SubscriptionClientMode.HAPP) return false
        if (parsedData.connectableProfiles.isEmpty()) return false

        val realityWithoutShortId = parsedData.connectableProfiles.count { profile ->
            val payload = profile.normalizedJson ?: profile.sourceRaw
            val state = extractProxyShortIdState(payload)
            state.realityEnabled && state.shortId.isNullOrBlank()
        }
        if (realityWithoutShortId <= 0) return false

        FieldLog.event("sub_compat_incomplete", "count" to realityWithoutShortId)
        return true
    }

    private fun extractProxyShortIdState(payload: String?): ProxyShortIdState {
        val text = payload?.trim().orEmpty()
        if (text.isBlank()) {
            return ProxyShortIdState(payloadKind = "empty")
        }

        if (text.startsWith("{") && text.endsWith("}")) {
            return parseProxyShortIdFromJson(text)
        }

        if (text.startsWith("vless://", ignoreCase = true)) {
            val uri = runCatching { Uri.parse(text) }.getOrNull()
            val security = uri?.queryParameterValue("security")?.trim()?.lowercase(Locale.US)
            val shortId = uri?.queryParameterValue("shortId", "shortid", "sid", "short_id")
            return ProxyShortIdState(
                payloadKind = "vless-uri",
                realityEnabled = security == "reality",
                shortId = shortId
            )
        }

        return ProxyShortIdState(payloadKind = "unsupported")
    }

    private fun parseProxyShortIdFromJson(jsonText: String): ProxyShortIdState {
        val root = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: return ProxyShortIdState(payloadKind = "invalid-json")
        val outbounds = root.optJSONArray("outbounds")
            ?: return ProxyShortIdState(payloadKind = "json-no-outbounds")

        val matchedOutbound = findProxyLikeOutbound(outbounds)
            ?: return ProxyShortIdState(
                payloadKind = "json",
                outboundCount = outbounds.length(),
                proxyTagFound = false
            )

        val tag = matchedOutbound.optString("tag").trim()
        val streamSettings = matchedOutbound.optJSONObject("streamSettings")
        val security = streamSettings?.optString("security")?.trim()?.lowercase(Locale.US).orEmpty()
        val realitySettings = streamSettings?.optJSONObject("realitySettings")
        val shortId = realitySettings?.firstNonBlankString("shortId", "shortid", "sid", "short_id")
            ?: realitySettings?.optJSONArray("shortIds")
                ?.let { shortIds ->
                    (0 until shortIds.length())
                        .asSequence()
                        .map { shortIds.optString(it).trim() }
                        .firstOrNull { it.isNotBlank() }
                }
            ?: realitySettings?.optJSONArray("shortids")
                ?.let { shortIds ->
                    (0 until shortIds.length())
                        .asSequence()
                        .map { shortIds.optString(it).trim() }
                        .firstOrNull { it.isNotBlank() }
                }

        return ProxyShortIdState(
            payloadKind = "json",
            outboundCount = outbounds.length(),
            proxyTagFound = tag.equals("proxy", ignoreCase = true),
            matchedTag = tag.takeIf { it.isNotBlank() },
            realityEnabled = security == "reality",
            shortId = shortId
        )
    }

    private fun findProxyLikeOutbound(outbounds: JSONArray): JSONObject? {
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            if (outbound.optString("tag").equals("proxy", ignoreCase = true)) {
                return outbound
            }
        }
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            val protocol = outbound.optString("protocol").trim()
            if (protocol.equals("vless", ignoreCase = true)) {
                return outbound
            }
        }
        return outbounds.optJSONObject(0)
    }

    private fun Uri.queryParameterValue(vararg names: String): String? {
        names.forEach { name ->
            getQueryParameter(name)?.takeIf { it.isNotBlank() }?.let { return it }
        }

        val nameSet = names.map { it.lowercase(Locale.US) }.toSet()
        return queryParameterNames
            .firstOrNull { candidate -> candidate.lowercase(Locale.US) in nameSet }
            ?.let { candidate -> getQueryParameter(candidate) }
            ?.takeIf { it.isNotBlank() }
    }

    private fun JSONObject.firstNonBlankString(vararg keys: String): String? {
        keys.forEach { key ->
            val value = optString(key).trim()
            if (value.isNotBlank()) return value
        }
        return null
    }

    private fun buildParsedDataQuality(data: ParsedSubscriptionData): ParsedDataQuality {
        val connectable = data.connectableProfiles
        val nonPartialCount = connectable.count { !it.isPartialImport }
        val rawJsonCount = connectable.count { it.sourceRaw.trim().startsWith("{") }
        var realityPresentShortIdCount = 0
        var realityMissingShortIdCount = 0
        connectable.forEach { profile ->
            val payload = profile.normalizedJson ?: profile.sourceRaw
            val state = extractProxyShortIdState(payload)
            if (state.realityEnabled) {
                if (state.shortId.isNullOrBlank()) {
                    realityMissingShortIdCount += 1
                } else {
                    realityPresentShortIdCount += 1
                }
            }
        }
        return ParsedDataQuality(
            connectableCount = connectable.size,
            nonPartialCount = nonPartialCount,
            rawJsonCount = rawJsonCount,
            realityPresentShortIdCount = realityPresentShortIdCount,
            realityMissingShortIdCount = realityMissingShortIdCount,
            markerCount = data.markerEntriesCount,
            technicalCount = data.technicalProfiles.size
        )
    }

    private fun isRetryCandidateBetter(
        candidate: ParsedSubscriptionData,
        currentBest: ParsedSubscriptionData
    ): Boolean {
        val candidateQuality = buildParsedDataQuality(candidate)
        val bestQuality = buildParsedDataQuality(currentBest)

        return when {
            candidateQuality.connectableCount != bestQuality.connectableCount ->
                candidateQuality.connectableCount > bestQuality.connectableCount

            candidateQuality.nonPartialCount != bestQuality.nonPartialCount ->
                candidateQuality.nonPartialCount > bestQuality.nonPartialCount

            candidateQuality.rawJsonCount != bestQuality.rawJsonCount ->
                candidateQuality.rawJsonCount > bestQuality.rawJsonCount

            candidateQuality.realityMissingShortIdCount != bestQuality.realityMissingShortIdCount ->
                candidateQuality.realityMissingShortIdCount < bestQuality.realityMissingShortIdCount

            candidateQuality.realityPresentShortIdCount != bestQuality.realityPresentShortIdCount ->
                candidateQuality.realityPresentShortIdCount > bestQuality.realityPresentShortIdCount

            candidateQuality.technicalCount != bestQuality.technicalCount ->
                candidateQuality.technicalCount > bestQuality.technicalCount

            candidateQuality.markerCount != bestQuality.markerCount ->
                candidateQuality.markerCount < bestQuality.markerCount

            else -> false
        }
    }

    private fun isPolicyBodyValidated(data: ParsedSubscriptionData): Boolean = isDisplayBodyValidated(data)

    private fun isDisplayBodyValidated(data: ParsedSubscriptionData): Boolean =
        data.parseResult.invalidEntriesCount == 0 && data.visibleProfiles.isNotEmpty() &&
            (data.connectableProfiles.isEmpty() || SubscriptionBodyValidator.isComplete(data.connectableProfiles))

    private fun isServiceMarkerProfile(profile: VpnProfile): Boolean =
        SubscriptionServiceRecords.isServiceRecord(profile.sourceRaw, profile.normalizedJson)

    private fun extractMarkerMetadata(markerProfiles: List<VpnProfile>): MarkerMetadata {
        if (markerProfiles.isEmpty()) return MarkerMetadata()

        val hints = linkedSetOf<String>()
        var providerSite: String? = null
        var compatibilityMode: String? = null
        val messages = linkedSetOf<String>()

        markerProfiles.forEach { profile ->
            val decodedName = profile.displayName
            val lowered = decodedName.lowercase(Locale.US)
            decodedName.trim().takeIf { it.isNotBlank() }?.let { messages += it.take(1024) }

            if (lowered.contains("android")) hints += "Android"
            if (lowered.contains("apple") || lowered.contains("ios")) hints += "Apple"
            if (lowered.contains("windows")) hints += "Windows"
            if (lowered.contains("happ")) hints += "Happ"
            if (lowered.contains("flclash")) hints += "FlClashX"
            if (lowered.contains("rabbithole")) hints += "RabbitHole"

            if (lowered.contains("приложение не поддерживается") ||
                lowered.contains("install app") ||
                lowered.contains("установите приложение")
            ) {
                compatibilityMode = COMPAT_MODE_PROVIDER_MARKER
            }

            val detectedUrl = URL_REGEX.find(decodedName)?.value
            if (!detectedUrl.isNullOrBlank()) {
                providerSite = detectedUrl
            }
        }

        return MarkerMetadata(
            compatibilityMode = compatibilityMode,
            providerSite = providerSite,
            platformHints = hints.toList(),
            providerMessage = messages.joinToString("\n").take(2048).takeIf { it.isNotBlank() }
        )
    }

    private fun extractProviderMetadata(headers: Map<String, String>): HeaderMetadata {
        if (headers.isEmpty()) return HeaderMetadata()

        val usedHeaderKeys = mutableSetOf<String>()
        fun pick(vararg names: String): String? {
            names.forEach { name ->
                val matched = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
                    ?: return@forEach
                val normalized = matched.value.trim()
                if (normalized.isBlank()) return@forEach
                usedHeaderKeys += matched.key.lowercase(Locale.US)
                return normalized
            }
            return null
        }

        val metadataHeaders = headers.entries
            .filter { isMetadataHeaderName(it.key) }
            .sortedBy { it.key.lowercase(Locale.US) }

        val titleHeader = pick("Profile-Title", "X-Profile-Title", "Subscription-Name")
        val displayTitle = decodePossiblyBase64Header(titleHeader)

        val serviceName = decodePossiblyBase64Header(
            pick("Flclashx-Servicename", "Service-Name", "Provider-Name")
        )
        val logoUrl = extractUrlCandidate(
            decodePossiblyBase64Header(pick("Flclashx-Servicelogo", "Service-Logo", "Provider-Logo"))
        )
        val supportUrl = extractUrlCandidate(
            decodePossiblyBase64Header(pick("Support-Url", "X-Support-Url"))
        )
        val profileWebPageUrl = extractUrlCandidate(
            decodePossiblyBase64Header(
                pick("Profile-Web-Page-Url", "Profile-Web-Page-URL", "Home-Page-Url", "Provider-Url")
            )
        )
        val providerSite = extractUrlCandidate(
            decodePossiblyBase64Header(pick("Provider-Site", "Service-Url"))
        ) ?: profileWebPageUrl ?: supportUrl ?: extractUrlCandidate(displayTitle)
        val providerDomain = decodePossiblyBase64Header(pick("Provider-Domain"))
            ?: providerSite?.let { site ->
                runCatching { URL(site).host.removePrefix("www.") }.getOrNull()
            }
        val providerName = serviceName ?: providerDomain ?: displayTitle

        val announcementText = decodePossiblyBase64Header(pick("Announce", "Announcement", "Profile-Announcement"))
        val planId = decodePossiblyBase64Header(pick("Plan-Id", "Subscription-Plan", "X-Plan-Id"))
        val userId = decodePossiblyBase64Header(pick("User-Id", "X-User-Id", "Subscription-User-Id"))
        val note = decodePossiblyBase64Header(pick("Profile-Note", "Subscription-Note", "Note"))
        val badgeText = decodePossiblyBase64Header(pick("Badge", "Profile-Badge", "X-Profile-Badge"))
        val providerMessage = decodePossiblyBase64Header(pick("Provider-Message", "Service-Message"))

        val tags = decodePossiblyBase64Header(
            pick("Tag", "Tags", "Profile-Tag", "X-Profile-Tags", "Service-Tags", "Emoji-Tags")
        )
            ?.split(',', ';', '|')
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        val userInfo = parseSubscriptionUserInfo(
            decodePossiblyBase64Header(pick("Subscription-Userinfo", "Subscription-User-Info"))
        )
        val expireAt = userInfo.expireAt
        val expireText = userInfo.expireAt?.let(::formatExpireText)
        val explicitLabelLine = decodePossiblyBase64Header(
            pick(
                "Label-Line",
                "Emoji-Legend",
                "Legend",
                "Provider-Note",
                "Service-Note",
                "Service-Legend",
                "Legend-Line",
                "Emoji-Description",
                "Emoji-Meaning",
                "Provider-Remark",
                "Service-Remark",
                "Tag-Line"
            )
        ) ?: metadataHeaders
            .mapNotNull { header ->
                val key = header.key.lowercase(Locale.US)
                if (key.contains("emoji") ||
                    key.contains("legend") ||
                    key.contains("remark") ||
                    key.contains("tag-line")
                ) {
                    decodePossiblyBase64Header(header.value)
                } else {
                    null
                }
            }
            .firstOrNull { looksLikeLegendLine(it) }
        val labelLine = explicitLabelLine ?: buildList {
            userId?.takeIf { it.isNotBlank() }?.let { add("ID: $it") }
            planId?.takeIf { it.isNotBlank() }?.let { add("#$it") }
        }.takeIf { it.isNotEmpty() }?.joinToString(" • ")

        val hwidActive = pick(HWID_ACTIVE_HEADER)?.equals("true", ignoreCase = true) == true
        val hwidNotSupported = pick(HWID_NOT_SUPPORTED_HEADER)?.equals("true", ignoreCase = true) == true

        val hints = buildSet {
            if (hwidActive) add("HWID")
            if (hwidNotSupported) add("Compatibility Gate")
            if (!logoUrl.isNullOrBlank()) add("Logo")
        }.toList()

        val extractedSummary = buildList {
            displayTitle?.let { add("title=$it") }
            providerDomain?.let { add("provider=$it") }
            providerSite?.let { add("site=$it") }
            supportUrl?.let { add("support=$it") }
            profileWebPageUrl?.let { add("web=$it") }
            userInfo.totalBytes?.let { add("total=$it") }
            userInfo.usedBytes?.let { add("used=$it") }
            userInfo.remainingBytes?.let { add("remaining=$it") }
            expireText?.let { add("expire=$it") }
            if (tags.isNotEmpty()) add("tags=${tags.size}")
            labelLine?.let { add("label=$it") }
        }.joinToString("; ").take(500)

        val metadataHeadersSummary = metadataHeaders.joinToString("; ") { header ->
            "${header.key}=${sanitizeHeaderValueForDiag(header.value)}"
        }.take(700)
        val metadataHeaderKeys = metadataHeaders.map { it.key.lowercase(Locale.US) }.toSet()
        val ignoredHeadersSummary = (metadataHeaderKeys - usedHeaderKeys)
            .sorted()
            .joinToString(", ")
            .take(220)

        val compatibilityMode = when {
            hwidNotSupported -> COMPAT_MODE_PROVIDER_MARKER
            else -> null
        }

        return HeaderMetadata(
            displayTitle = displayTitle,
            providerName = providerName,
            providerDomain = providerDomain,
            providerSite = providerSite,
            supportUrl = supportUrl,
            profileWebPageUrl = profileWebPageUrl,
            announcementText = announcementText,
            planId = planId,
            userId = userId,
            note = note,
            badgeText = badgeText,
            trafficUploadBytes = userInfo.uploadBytes,
            trafficDownloadBytes = userInfo.downloadBytes,
            trafficTotalBytes = userInfo.totalBytes,
            trafficRemainingBytes = userInfo.remainingBytes,
            expireAt = expireAt,
            expireText = expireText,
            logoUrl = logoUrl,
            logoHint = serviceName?.take(2),
            tags = tags,
            labelLine = labelLine,
            providerMessage = providerMessage ?: announcementText,
            platformHints = hints,
            compatibilityMode = compatibilityMode,
            hwidActive = hwidActive,
            hwidNotSupported = hwidNotSupported,
            metadataHeadersSummary = metadataHeadersSummary.ifBlank { null },
            extractedMetadataSummary = extractedSummary.ifBlank { null },
            ignoredMetadataSummary = ignoredHeadersSummary.ifBlank { null }
        )
    }

    private fun parseSubscriptionUserInfo(rawHeader: String?): ParsedUserInfo {
        val raw = rawHeader?.trim()?.takeIf { it.isNotBlank() } ?: return ParsedUserInfo()
        val fields = mutableMapOf<String, Long>()
        USERINFO_FIELD_REGEX.findAll(raw).forEach { match ->
            val key = match.groupValues.getOrNull(1)?.lowercase(Locale.US).orEmpty()
            val value = match.groupValues.getOrNull(2)?.trim()?.toLongOrNull() ?: return@forEach
            fields[key] = value
        }

        val upload = fields["upload"]
        val download = fields["download"]
        val total = fields["total"]
        val expire = fields["expire"]
        val used = if (upload != null || download != null) (upload ?: 0L) + (download ?: 0L) else null
        val remaining = if (total != null && used != null) (total - used).coerceAtLeast(0L) else null
        return ParsedUserInfo(
            uploadBytes = upload,
            downloadBytes = download,
            totalBytes = total,
            expireAt = expire,
            usedBytes = used,
            remainingBytes = remaining
        )
    }

    private fun formatExpireText(expireAtEpochSeconds: Long): String {
        if (expireAtEpochSeconds <= 0L) return ""
        val millis = expireAtEpochSeconds * 1000L
        return runCatching {
            java.text.SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(java.util.Date(millis))
        }.getOrElse { expireAtEpochSeconds.toString() }
    }

    private fun sanitizeHeaderValueForDiag(value: String): String {
        return value
            .replace("\r", " ")
            .replace("\n", " ")
            .trim()
            .take(96)
    }

    private fun looksLikeLegendLine(value: String): Boolean {
        val normalized = value.trim()
        if (normalized.isBlank()) return false
        if (normalized.equals("quota", ignoreCase = true)) return false
        val lowered = normalized.lowercase(Locale.US)
        val hasEmoji = Regex("[\\p{So}\\p{Sk}]").containsMatchIn(normalized)
        val hasSeparator = normalized.contains("•") || normalized.contains("|") || normalized.contains(" - ")
        val hasLegendKeyword = listOf(
            "быстрый",
            "резерв",
            "торрент",
            "gemini",
            "youtube",
            "yt",
            "android",
            "apple",
            "windows"
        ).any { keyword -> lowered.contains(keyword) }
        return (hasEmoji && (hasSeparator || hasLegendKeyword)) || (hasSeparator && hasLegendKeyword)
    }

    private fun extractUrlCandidate(raw: String?): String? {
        val normalized = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (normalized.startsWith("http://", ignoreCase = true) ||
            normalized.startsWith("https://", ignoreCase = true)
        ) {
            return normalized
        }
        return URL_REGEX.find(normalized)?.value
    }

    private fun isMetadataHeaderName(name: String): Boolean {
        val lowered = name.lowercase(Locale.US)
        return lowered in KNOWN_METADATA_HEADERS ||
            lowered.startsWith("profile-") ||
            lowered.startsWith("subscription-") ||
            lowered.startsWith("x-profile-") ||
            lowered.startsWith("provider-") ||
            lowered.startsWith("flclashx-")
    }

    private fun decodePossiblyBase64Header(value: String?): String? {
        val raw = value?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val normalized = when {
            raw.startsWith("base64:", ignoreCase = true) -> raw.substringAfter(':').trim()
            raw.startsWith("base64,", ignoreCase = true) -> raw.substringAfter(',').trim()
            else -> null
        }

        if (normalized == null) {
            return Uri.decode(raw).trim().takeIf { it.isNotBlank() }
        }

        val compact = normalized
            .replace('-', '+')
            .replace('_', '/')
            .replace("\r", "")
            .replace("\n", "")
        val padded = compact.padEnd((compact.length + 3) / 4 * 4, '=')

        return runCatching {
            String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
                .removePrefix(BOM)
                .trim()
                .takeIf { it.isNotBlank() }
        }.getOrNull() ?: Uri.decode(raw).trim().takeIf { it.isNotBlank() }
    }

    private fun headerValue(headers: Map<String, String>, name: String): String? {
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private fun shouldRetryWithCompatibilityHwid(
        response: SubscriptionHttpResponse,
        parsedData: ParsedSubscriptionData
    ): Boolean {
        if (appContext == null) return false
        if (parsedData.connectableProfiles.isNotEmpty()) return false
        if (parsedData.technicalProfiles.isNotEmpty() && parsedData.markerEntriesCount == 0) return false

        val hwidNotSupported = headerValue(response.headers, HWID_NOT_SUPPORTED_HEADER)
            ?.equals("true", ignoreCase = true) == true
        return SubscriptionCompatibilityPolicy.shouldProbe(
            connectableCount = parsedData.connectableProfiles.size,
            markerCount = parsedData.markerEntriesCount,
            hwidNotSupported = hwidNotSupported,
            unusableResponse = parsedData.parseResult.validProfiles.isEmpty()
        )
    }

    private fun resolveCompatibilityHwid(): String? {
        compatibilityHwidProvider?.let { return it() }
        val context = appContext ?: return null
        val prefs = context.getSharedPreferences(COMPAT_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(COMPAT_HWID_KEY, null)?.takeIf { it.isNotBlank() }?.let { return it }

        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()

        val seed = if (androidId.isNotBlank()) {
            "${context.packageName}:$androidId"
        } else {
            "${context.packageName}:${UUID.randomUUID()}"
        }
        val hwid = sha256(seed).take(32)
        prefs.edit().putString(COMPAT_HWID_KEY, hwid).apply()
        return hwid
    }

    private fun resolveDeviceOsHeader(): String {
        val release = normalizeBuildValue(Build.VERSION.RELEASE) ?: "SDK ${Build.VERSION.SDK_INT}"
        return "Android $release"
    }

    private fun resolveDeviceModelHeader(): String {
        val manufacturer = normalizeBuildValue(Build.MANUFACTURER)
            ?: normalizeBuildValue(Build.BRAND)
        val model = normalizeBuildValue(Build.MODEL)
            ?: normalizeBuildValue(Build.PRODUCT)
            ?: normalizeBuildValue(Build.DEVICE)

        val combined = when {
            manufacturer != null && model != null && model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer != null && model != null -> "$manufacturer $model"
            model != null -> model
            manufacturer != null -> manufacturer
            else -> "Android Device"
        }

        return combined.take(80)
    }

    private fun normalizeBuildValue(value: String?): String? {
        val normalized = value?.trim().orEmpty()
        if (normalized.isBlank()) return null
        if (normalized.equals("unknown", ignoreCase = true)) return null
        if (normalized.equals("null", ignoreCase = true)) return null
        if (normalized.equals("generic", ignoreCase = true)) return null
        if (normalized.equals("sdk", ignoreCase = true)) return null
        return normalized
    }

    private fun resolveSyncStatus(
        discoveredEntries: Int,
        validProfiles: Int,
        invalidEntries: Int
    ): SubscriptionSyncStatus {
        return when {
            validProfiles > 0 && invalidEntries > 0 -> SubscriptionSyncStatus.PARTIAL
            validProfiles > 0 -> SubscriptionSyncStatus.SUCCESS
            discoveredEntries == 0 -> SubscriptionSyncStatus.EMPTY
            else -> SubscriptionSyncStatus.ERROR
        }
    }

    private class SubscriptionAccessDenied(val deviceLimit: Boolean) : IllegalStateException()

    private fun safeRefreshError(error: Throwable): String = when (error) {
        is SubscriptionAccessDenied -> if (error.deviceLimit) {
            "Достигнут лимит устройств. Освободите место в подписке и повторите обновление."
        } else {
            "Сервер отклонил обновление подписки (HTTP 403). Проверьте ссылку и доступ устройства."
        }
        is java.net.SocketTimeoutException -> "Сервер подписки не ответил вовремя"
        is java.net.UnknownHostException -> "Не удалось найти сервер подписки"
        is java.io.IOException -> "Не удалось загрузить подписку"
        else -> Regex("HTTP [0-9]{3}").find(error.message.orEmpty())?.value
            ?.let { "$it при обновлении подписки" } ?: "Не удалось обновить подписку"
    }

    private fun buildErrorMessage(diagnostics: SubscriptionSyncDiagnostics, errorReason: String): String {
        return buildString {
            diagnostics.httpStatusCode?.let { append("HTTP ").append(it).append(". ") }
            diagnostics.detectedFormat?.let { append("format=").append(it).append(". ") }
            diagnostics.discoveredEntries?.let { append("entries=").append(it).append(". ") }
            diagnostics.parsedProfiles?.let { append("parsed=").append(it).append(". ") }
            append(errorReason)
        }.trim()
    }

    private fun buildChildId(subscriptionId: String, sourceRaw: String): String {
        val hash = sha1(sourceRaw).take(16)
        return "sub_${subscriptionId.replace("-", "").take(10)}_$hash"
    }

    private fun sha1(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(value.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun bodySignature(value: String): String {
        return "sha1:${sha1(value).take(12)} len=${value.length}"
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun isDueForAutoUpdate(source: SubscriptionSource, now: Long): Boolean {
        val baseline = source.lastSuccessAtMs ?: source.lastUpdatedAtMs ?: 0L
        if (baseline == 0L) return true
        val intervalMs = source.updateIntervalMinutes
            .coerceIn(MIN_UPDATE_INTERVAL_MINUTES, MAX_UPDATE_INTERVAL_MINUTES) * 60_000L
        return now - baseline >= intervalMs
    }

    private fun extractProviderName(url: String): String {
        return runCatching { URL(url).host.removePrefix("www.") }.getOrDefault("subscription")
    }

    private fun isNoraSubscription(value: String): Boolean {
        val url = URL(value)
        return url.protocol.equals("https", true) && url.userInfo == null && (url.port == -1 || url.port == 443) &&
            url.host.lowercase(Locale.ROOT) in NORA_SUBSCRIPTION_HOSTS
    }

    private fun buildInitialFetchAttempt(
        sourceUrl: String,
        mode: SubscriptionClientMode,
        compatibilityHwid: String?
    ): FetchAttempt {
        // Old AUTO imports may have persisted the Happ compatibility mode.
        // Keep the original URL (including suffix and query) and existing HWID.
        if (isNoraSubscription(sourceUrl)) {
            require(!compatibilityHwid.isNullOrBlank()) { "Device identity unavailable" }
            return FetchAttempt(
                endpointUrl = sourceUrl,
                endpointVariant = "base-hwid",
                clientMode = SubscriptionClientMode.MARZBAN_HWID,
                clientType = null,
                userAgent = USER_AGENT,
                useHwidHeaders = true,
                hwid = compatibilityHwid
            )
        }
        return when (mode) {
            SubscriptionClientMode.GENERIC,
            SubscriptionClientMode.AUTO -> FetchAttempt(
                endpointUrl = sourceUrl,
                endpointVariant = "base",
                clientMode = mode,
                clientType = null,
                userAgent = USER_AGENT,
                useHwidHeaders = false,
                hwid = null
            )

            SubscriptionClientMode.MARZBAN_HWID -> FetchAttempt(
                endpointUrl = sourceUrl,
                endpointVariant = "base-hwid",
                clientMode = mode,
                clientType = null,
                userAgent = USER_AGENT,
                useHwidHeaders = !compatibilityHwid.isNullOrBlank(),
                hwid = compatibilityHwid
            )

            SubscriptionClientMode.HAPP -> {
                val happEndpoint = buildClientTypeEndpoint(sourceUrl, HAPP_CLIENT_TYPE) ?: sourceUrl
                FetchAttempt(
                    endpointUrl = happEndpoint,
                    endpointVariant = if (happEndpoint == sourceUrl) "base-happ-hwid" else "client-type-happ",
                    clientMode = mode,
                    clientType = if (happEndpoint == sourceUrl) null else HAPP_CLIENT_TYPE,
                    userAgent = HAPP_USER_AGENT,
                    useHwidHeaders = !compatibilityHwid.isNullOrBlank(),
                    hwid = compatibilityHwid
                )
            }
        }
    }

    private fun buildCompatibilityRetryAttempts(
        sourceUrl: String,
        compatibilityHwid: String?,
        completedAttempt: FetchAttempt?
    ): List<FetchAttempt> {
        if (compatibilityHwid.isNullOrBlank()) return emptyList()

        val attempts = mutableListOf<FetchAttempt>()

        attempts += FetchAttempt(
            endpointUrl = sourceUrl,
            endpointVariant = "retry-base-hwid",
            clientMode = SubscriptionClientMode.MARZBAN_HWID,
            clientType = null,
            userAgent = USER_AGENT,
            useHwidHeaders = true,
            hwid = compatibilityHwid
        )

        attempts += FetchAttempt(
            endpointUrl = sourceUrl,
            endpointVariant = "retry-base-happ-hwid",
            clientMode = SubscriptionClientMode.HAPP,
            clientType = null,
            userAgent = HAPP_USER_AGENT,
            useHwidHeaders = true,
            hwid = compatibilityHwid
        )

        val happEndpoint = buildClientTypeEndpoint(sourceUrl, HAPP_CLIENT_TYPE)
        if (!happEndpoint.isNullOrBlank() && !happEndpoint.equals(sourceUrl, ignoreCase = true)) {
            attempts += FetchAttempt(
                endpointUrl = happEndpoint,
                endpointVariant = "retry-client-type-happ",
                clientMode = SubscriptionClientMode.HAPP,
                clientType = HAPP_CLIENT_TYPE,
                userAgent = HAPP_USER_AGENT,
                useHwidHeaders = true,
                hwid = compatibilityHwid
            )
        }

        // Only the diagnostic label differs between "base-hwid" and
        // "retry-base-hwid". Keep exact URL, client type/mode (capabilities),
        // user agent and HWID header/value as part of request identity.
        val seen = mutableSetOf<FetchAttempt>()
        completedAttempt?.let { seen.add(it.copy(endpointVariant = "")) }
        return attempts.filter { seen.add(it.copy(endpointVariant = "")) }
    }

    private fun buildClientTypeEndpoint(sourceUrl: String, clientType: String): String? {
        val uri = Uri.parse(sourceUrl)
        val segments = uri.pathSegments
        val subIndex = segments.indexOf("sub")
        if (subIndex < 0 || segments.size <= subIndex + 1) return null

        val tokenIndex = subIndex + 1
        val currentClientSegment = segments.getOrNull(tokenIndex + 1)
        if (segments.size > tokenIndex + 2) return null
        if (!currentClientSegment.isNullOrBlank() &&
            !KNOWN_CLIENT_TYPES.any { it.equals(currentClientSegment, ignoreCase = true) }
        ) {
            return null
        }
        val newSegments = buildList {
            addAll(segments.take(tokenIndex + 1))
            add(clientType)
        }

        if (currentClientSegment.equals(clientType, ignoreCase = true)) {
            return sourceUrl
        }

        val rebuiltPath = "/" + newSegments.joinToString("/")
        return uri.buildUpon()
            .path(rebuiltPath)
            .build()
            .toString()
    }

    private suspend fun fetchSubscriptionPayload(
        attempt: FetchAttempt,
        etag: String?,
        lastModified: String?,
        useConditionalCache: Boolean
    ): SubscriptionHttpResponse {
        val startNs = System.nanoTime()
        FieldLog.event("sub_http_start", "mode" to attempt.clientMode, "conditional" to useConditionalCache)
        return try {
            readSubscriptionResponse(attempt, etag, lastModified, useConditionalCache).also {
                FieldLog.event("sub_http_end", "status" to it.statusCode, "bytes" to it.bodyLength,
                    "unchanged" to it.notModified, "krot" to it.krotNegotiated, "elapsed_ms" to elapsedMs(startNs))
            }
        } catch (error: Throwable) {
            if (error is CancellationException) {
                FieldLog.event("sub_http_cancelled", "elapsed_ms" to elapsedMs(startNs))
            } else {
                val category = when (error) {
                    is java.net.SocketTimeoutException -> "timeout"
                    is java.net.UnknownHostException -> "dns"
                    is javax.net.ssl.SSLException -> "tls"
                    is java.net.ConnectException -> "connect"
                    is java.io.IOException -> "io"
                    is IllegalArgumentException -> "validation"
                    else -> "response"
                }
                FieldLog.failure("sub_http_error", error, "category" to category, "elapsed_ms" to elapsedMs(startNs))
            }
            throw error
        }
    }

    private suspend fun readSubscriptionResponse(
        attempt: FetchAttempt,
        etag: String?,
        lastModified: String?,
        useConditionalCache: Boolean
    ): SubscriptionHttpResponse = withContext(Dispatchers.IO) {
        var requestUrl = URL(attempt.endpointUrl)
        val initialUrl = requestUrl
        val deadline = System.nanoTime() + 35_000_000_000L
        var redirects = 0
        var trustedOriginChain = true
        while (true) {
            currentCoroutineContext().ensureActive()
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000).toInt()
            require(remainingMs > 0) { "Subscription request deadline exceeded" }
            val sameOrigin = trustedOriginChain && sameOrigin(initialUrl, requestUrl)
            val krotNegotiated = sameOrigin && requestUrl.protocol.equals("https", true) &&
                attempt.clientMode != SubscriptionClientMode.HAPP
            val connection = httpConnectionFactory(requestUrl).apply {
                requestMethod = "GET"
                connectTimeout = minOf(HTTP_TIMEOUT_MS, remainingMs)
                readTimeout = minOf(HTTP_TIMEOUT_MS, remainingMs)
                instanceFollowRedirects = false
                setRequestProperty("Accept", "*/*")
                setRequestProperty("User-Agent", attempt.userAgent)
                if (sameOrigin) {
                    setRequestProperty(DEVICE_OS_HEADER, resolveDeviceOsHeader())
                    setRequestProperty(X_DEVICE_OS_HEADER, resolveDeviceOsHeader())
                    setRequestProperty(DEVICE_MODEL_HEADER, resolveDeviceModelHeader())
                    setRequestProperty(X_DEVICE_MODEL_HEADER, resolveDeviceModelHeader())
                    SubscriptionClientPolicyReader.requestHeaders.forEach { (name, value) ->
                        setRequestProperty(name, if (!krotNegotiated && name == "X-Nora-Capabilities") "display-v1" else value)
                    }
                    if (attempt.useHwidHeaders && !attempt.hwid.isNullOrBlank()) setRequestProperty(HWID_HEADER, attempt.hwid)
                    if (useConditionalCache && !etag.isNullOrBlank()) setRequestProperty("If-None-Match", etag)
                    if (useConditionalCache && !lastModified.isNullOrBlank()) setRequestProperty("If-Modified-Since", lastModified)
                }
            }
            try {
                val statusCode = connection.responseCode
                currentCoroutineContext().ensureActive()
                FieldLog.event("sub_http_status", "status" to statusCode, "redirects" to redirects,
                    "trusted" to sameOrigin, "krot" to krotNegotiated)
                if (statusCode in setOf(301, 302, 303, 307, 308)) {
                    require(redirects++ < 5) {
                        FieldLog.event("sub_redirect_blocked", "reason" to "limit")
                        "Too many subscription redirects"
                    }
                    val location = connection.getHeaderField("Location") ?: run {
                        FieldLog.event("sub_redirect_blocked", "reason" to "missing_location")
                        error("Subscription redirect missing location")
                    }
                    val next = URL(requestUrl, location)
                    SubscriptionUrlValidator.validate(next.toString())
                    require(!(requestUrl.protocol.equals("https", true) && next.protocol.equals("http", true))) {
                        FieldLog.event("sub_redirect_blocked", "reason" to "downgrade")
                        "Subscription HTTPS downgrade is forbidden"
                    }
                    if (!sameOrigin(initialUrl, next)) {
                        require(!isNoraSubscription(attempt.endpointUrl)) {
                            FieldLog.event("sub_redirect_blocked", "reason" to "origin")
                            "Unexpected NORA subscription redirect"
                        }
                        trustedOriginChain = false
                    }
                    FieldLog.event("sub_redirect_follow", "hop" to redirects, "trusted" to trustedOriginChain)
                    requestUrl = next
                    continue
                }
                val headers = extractHeaders(connection)
                val metadataValues = connection.headerFields.entries.filter {
                    it.key?.equals(SubscriptionClientPolicyReader.HEADER, true) == true
                }.flatMap { it.value.orEmpty() }.map { it.orEmpty() }
                fun response(body: String?, size: Int, notModified: Boolean = false) = SubscriptionHttpResponse(
                    statusCode, body, size, connection.contentType, headers, summarizeHeaders(headers),
                    null, connection.getHeaderField("ETag"), connection.getHeaderField("Last-Modified"), notModified,
                    requestUrl.toString(), if (sameOrigin) metadataValues else emptyList(), krotNegotiated, redirects
                )
                if (statusCode == HttpURLConnection.HTTP_NOT_MODIFIED) return@withContext response(null, 0, true)
                if (statusCode in 200..299) {
                    val bytes = connection.inputStream.use {
                        readResponseBytes(it, connection.getHeaderField("Content-Encoding"), deadline)
                    }
                    currentCoroutineContext().ensureActive()
                    val expectedLength = connection.getHeaderField("Content-Length")?.toLongOrNull()
                    if (connection.getHeaderField("Content-Encoding").isNullOrBlank() && expectedLength != null) {
                        require(expectedLength == bytes.size.toLong()) { "Truncated subscription response" }
                    }
                    return@withContext response(decodeBody(bytes, connection.contentType), bytes.size)
                }
                // A denied official subscription is never a fallback profile.
                // X-Hwid-Limit alone only describes support for device limits.
                if (statusCode == HttpURLConnection.HTTP_FORBIDDEN && sameOrigin && isNoraSubscription(attempt.endpointUrl)) {
                    val deviceLimit = headerValue(headers, HWID_MAX_DEVICES_HEADER).equals("true", true)
                    FieldLog.event("sub_http_denied", "status" to statusCode, "limited" to deviceLimit,
                        "unsupported" to headerValue(headers, HWID_NOT_SUPPORTED_HEADER).equals("true", true))
                    throw SubscriptionAccessDenied(deviceLimit)
                }
                val bytes = connection.errorStream?.use {
                    readResponseBytes(it, connection.getHeaderField("Content-Encoding"), deadline)
                } ?: byteArrayOf()
                val unsupported = headerValue(headers, HWID_NOT_SUPPORTED_HEADER).equals("true", true)
                val limited = headerValue(headers, HWID_ACTIVE_HEADER).equals("true", true) &&
                    headerValue(headers, HWID_LIMIT_HEADER).equals("true", true)
                FieldLog.event("sub_http_denied", "status" to statusCode, "unsupported" to unsupported, "limited" to limited)
                if (unsupported || limited) return@withContext response(decodeBody(bytes, connection.contentType), bytes.size)
                error("HTTP $statusCode при обновлении подписки.")
            } finally {
                connection.disconnect()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable subscription response")
    }

    private fun sameOrigin(first: URL, second: URL): Boolean = first.protocol.equals(second.protocol, true) &&
        first.host.equals(second.host, true) &&
        (if (first.port == -1) first.defaultPort else first.port) == (if (second.port == -1) second.defaultPort else second.port)

    private fun extractHeaders(connection: HttpURLConnection): Map<String, String> {
        val result = linkedMapOf<String, String>()
        connection.headerFields.forEach { (key, values) ->
            if (key.isNullOrBlank()) return@forEach
            val value = values
                ?.asSequence()
                ?.mapNotNull { it?.trim() }
                ?.filter { it.isNotBlank() }
                ?.joinToString(", ")
                ?.takeIf { it.isNotBlank() }
                ?: return@forEach
            result[key] = value
        }
        return result
    }

    private fun summarizeHeaders(headers: Map<String, String>): String {
        if (headers.isEmpty()) return ""
        val interestingKeys = listOf(
            "Content-Encoding",
            "Cache-Control",
            "Server",
            "Date",
            "Content-Length",
            "Profile-Title",
            "Subscription-Userinfo",
            "Announce",
            "Flclashx-Servicename",
            "Flclashx-Servicelogo",
            "Profile-Web-Page-Url",
            "Support-Url",
            HWID_ACTIVE_HEADER,
            HWID_LIMIT_HEADER,
            HWID_NOT_SUPPORTED_HEADER
        )
        return interestingKeys.mapNotNull { key ->
            headerValue(headers, key)?.let { "$key=$it" }
        }.joinToString(separator = "; ").take(420)
    }

    private suspend fun readResponseBytes(stream: InputStream, contentEncoding: String?, deadline: Long): ByteArray {
        val input = if (contentEncoding?.contains("gzip", true) == true) GZIPInputStream(stream) else stream
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            require(System.nanoTime() < deadline) { "Subscription response deadline exceeded" }
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 16 * 1024 * 1024) { "Subscription response is too large" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun decodeBody(bytes: ByteArray, contentType: String?): String {
        val charset = extractCharset(contentType) ?: StandardCharsets.UTF_8
        return runCatching { String(bytes, charset) }
            .recoverCatching { String(bytes, StandardCharsets.UTF_8) }
            .recoverCatching { String(bytes, StandardCharsets.ISO_8859_1) }
            .getOrDefault(String(bytes, StandardCharsets.UTF_8))
            .removePrefix(BOM)
    }

    private fun extractCharset(contentType: String?): Charset? {
        val raw = contentType ?: return null
        val match = CHARSET_REGEX.find(raw) ?: return null
        val name = match.groupValues.getOrNull(1)?.trim().orEmpty().trim('"')
        if (name.isBlank()) return null
        return runCatching { Charset.forName(name) }.getOrNull()
    }

    private fun buildSafePreview(body: String): String {
        val singleLine = body
            .replace("\r", " ")
            .replace("\n", " ")
            .trim()
        if (singleLine.isBlank()) return ""

        val masked = singleLine
            .replace(Regex("(?i)(vless://)([^@\\s]+)(@)"), "\$1***\$3")
            .replace(Regex("(?i)(trojan://)([^@\\s]+)(@)"), "\$1***\$3")
            .replace(Regex("(?i)(vmess://)([^\\s]{12})[^\\s]*"), "\$1\$2***")
            .replace(Regex("(?i)([?&](?:pbk|publicKey|password|sid|shortId)=)([^&#\\s]*)"), "\$1***")

        return masked.take(BODY_PREVIEW_LIMIT)
    }

    private val ParsedSubscriptionData.hasKrot: Boolean
        get() = connectableProfiles.any { it.type == ProfileType.KROT }

    private data class ParsedSubscriptionData(
        val parseResult: SubscriptionParseResult,
        val allProfiles: List<VpnProfile>,
        val connectableProfiles: List<VpnProfile>,
        val visibleProfiles: List<VpnProfile>,
        val technicalProfiles: List<VpnProfile>,
        val markerEntriesCount: Int,
        val duplicateCount: Int,
        val compatibilityMode: String?,
        val providerSite: String?,
        val platformHints: List<String>,
        val providerMessage: String?
    )

    private data class ParsedDataQuality(
        val connectableCount: Int,
        val nonPartialCount: Int,
        val rawJsonCount: Int,
        val realityPresentShortIdCount: Int,
        val realityMissingShortIdCount: Int,
        val markerCount: Int,
        val technicalCount: Int
    ) {
        fun summary(): String {
            return "connectable=$connectableCount nonPartial=$nonPartialCount rawJson=$rawJsonCount " +
                "realityPresentShortId=$realityPresentShortIdCount realityMissingShortId=$realityMissingShortIdCount " +
                "markers=$markerCount"
        }
    }

    private data class ProxyShortIdState(
        val payloadKind: String,
        val outboundCount: Int? = null,
        val proxyTagFound: Boolean = false,
        val matchedTag: String? = null,
        val realityEnabled: Boolean = false,
        val shortId: String? = null
    ) {
        fun shortIdForLog(): String {
            val value = shortId?.trim().orEmpty()
            if (value.isBlank()) return "absent"
            return "present($value)"
        }
    }

    private data class BuildProfilesResult(
        val profiles: List<VpnProfile>,
        val duplicateCount: Int
    )

    private data class MarkerMetadata(
        val compatibilityMode: String? = null,
        val providerSite: String? = null,
        val platformHints: List<String> = emptyList(),
        val providerMessage: String? = null
    )

    private data class ParsedUserInfo(
        val uploadBytes: Long? = null,
        val downloadBytes: Long? = null,
        val totalBytes: Long? = null,
        val expireAt: Long? = null,
        val usedBytes: Long? = null,
        val remainingBytes: Long? = null
    )

    private data class HeaderMetadata(
        val displayTitle: String? = null,
        val providerName: String? = null,
        val providerDomain: String? = null,
        val providerSite: String? = null,
        val supportUrl: String? = null,
        val profileWebPageUrl: String? = null,
        val announcementText: String? = null,
        val planId: String? = null,
        val userId: String? = null,
        val note: String? = null,
        val badgeText: String? = null,
        val trafficUploadBytes: Long? = null,
        val trafficDownloadBytes: Long? = null,
        val trafficTotalBytes: Long? = null,
        val trafficRemainingBytes: Long? = null,
        val expireAt: Long? = null,
        val expireText: String? = null,
        val logoUrl: String? = null,
        val logoHint: String? = null,
        val tags: List<String> = emptyList(),
        val labelLine: String? = null,
        val providerMessage: String? = null,
        val platformHints: List<String> = emptyList(),
        val compatibilityMode: String? = null,
        val hwidActive: Boolean = false,
        val hwidNotSupported: Boolean = false,
        val metadataHeadersSummary: String? = null,
        val extractedMetadataSummary: String? = null,
        val ignoredMetadataSummary: String? = null
    )

    private data class FetchAttempt(
        val endpointUrl: String,
        val endpointVariant: String,
        val clientMode: SubscriptionClientMode,
        val clientType: String?,
        val userAgent: String,
        val useHwidHeaders: Boolean,
        val hwid: String?
    )

    private data class SubscriptionHttpResponse(
        val statusCode: Int,
        val body: String?,
        val bodyLength: Int,
        val contentType: String?,
        val headers: Map<String, String>,
        val headersSummary: String,
        val bodyPreview: String?,
        val etag: String?,
        val lastModified: String?,
        val notModified: Boolean,
        val finalUrl: String,
        val metadataHeaderValues: List<String>,
        val krotNegotiated: Boolean = false,
        val redirectCount: Int = 0
    )

    private companion object {
        private val refreshLocks = ConcurrentHashMap<String, Mutex>()
        private val importLocks = ConcurrentHashMap<String, Mutex>()
        private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L
        private const val BOM = "\uFEFF"
        private const val DEFAULT_UPDATE_INTERVAL_MINUTES: Int = 60
        private const val MIN_UPDATE_INTERVAL_MINUTES: Int = 15
        private const val MAX_UPDATE_INTERVAL_MINUTES: Int = 24 * 60
        private const val HTTP_TIMEOUT_MS: Int = 12_000
        private val NORA_SUBSCRIPTION_HOSTS = setOf("nora.rest")
        private const val USER_AGENT: String = "PrivateVPN-Android/1.0"
        private const val HAPP_USER_AGENT: String = "Happ/1.0"
        private const val HAPP_CLIENT_TYPE: String = "happ"
        private const val BODY_PREVIEW_LIMIT: Int = 180
        private const val SHORTID_TRACE_PROFILE_LIMIT: Int = 8
        private const val SHORTID_TRACE_PAYLOAD_CHUNK: Int = 3200
        private const val COMPAT_MODE_PROVIDER_MARKER: String = "provider-marker"
        private const val COMPAT_MODE_HWID_HEADER: String = "hwid-header"
        private const val COMPAT_MODE_HAPP_ENDPOINT: String = "happ-client-endpoint"
        private const val COMPAT_PREFS_NAME: String = "subscription_compat"
        private const val COMPAT_HWID_KEY: String = "compat_hwid"
        private const val HWID_HEADER: String = "x-hwid"
        private const val DEVICE_OS_HEADER: String = "device-os"
        private const val X_DEVICE_OS_HEADER: String = "x-device-os"
        private const val DEVICE_MODEL_HEADER: String = "device-model"
        private const val X_DEVICE_MODEL_HEADER: String = "x-device-model"
        private const val HWID_ACTIVE_HEADER: String = "X-Hwid-Active"
        private const val HWID_LIMIT_HEADER: String = "X-Hwid-Limit"
        private const val HWID_MAX_DEVICES_HEADER: String = "X-Hwid-Max-Devices-Reached"
        private const val HWID_NOT_SUPPORTED_HEADER: String = "X-Hwid-Not-Supported"
        private const val HAPP_ROUTING_HEADER: String = "routing"
        private const val ZERO_UUID: String = "00000000-0000-0000-0000-000000000000"
        private val KNOWN_CLIENT_TYPES = setOf("happ", "v2rayng", "nekobox", "clash", "sing-box")
        private val MARKER_PORTS = 0..1
        private val MARKER_HOSTS = setOf("0.0.0.0", "127.0.0.1", "localhost")
        private val SERVICE_MARKER_KEYWORDS = listOf(
            "приложение не поддерживается",
            "установите приложение",
            "install app",
            "not supported",
            "happ",
            "flclash",
            "rabbithole",
            "android",
            "apple",
            "windows"
        )
        private val CHARSET_REGEX = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE)
        private val USERINFO_FIELD_REGEX = Regex("(upload|download|total|expire)\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private val URL_REGEX = Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE)
        private val KNOWN_METADATA_HEADERS = setOf(
            "profile-title",
            "x-profile-title",
            "subscription-userinfo",
            "subscription-user-info",
            "support-url",
            "x-support-url",
            "announce",
            "announcement",
            "profile-announcement",
            "profile-web-page-url",
            "profile-web-page-url",
            "home-page-url",
            "provider-url",
            "provider-site",
            "provider-domain",
            "service-name",
            "flclashx-servicename",
            "service-logo",
            "flclashx-servicelogo",
            "plan-id",
            "subscription-plan",
            "x-plan-id",
            "user-id",
            "x-user-id",
            "subscription-user-id",
            "profile-note",
            "subscription-note",
            "note",
            "badge",
            "profile-badge",
            "x-profile-badge",
            "provider-message",
            "service-message",
            "tag",
            "tags",
            "service-tags",
            "emoji-tags",
            "profile-tag",
            "x-profile-tags",
            "label-line",
            "emoji-legend",
            "legend",
            "service-legend",
            "legend-line",
            "emoji-description",
            "emoji-meaning",
            "provider-remark",
            "service-remark",
            "tag-line",
            "provider-note",
            "service-note"
        )
    }
}
