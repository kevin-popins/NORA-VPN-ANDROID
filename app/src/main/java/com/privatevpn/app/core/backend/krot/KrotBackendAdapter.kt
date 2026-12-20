package com.privatevpn.app.core.backend.krot

import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import com.privatevpn.app.core.backend.adapter.BackendAdapter
import com.privatevpn.app.core.backend.adapter.BackendStartResult
import com.privatevpn.app.core.error.AppErrors
import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.core.error.AppException
import com.privatevpn.app.profiles.model.VpnProfile
import com.privatevpn.app.profiles.model.userFacingName
import com.privatevpn.app.settings.SocksSettings
import com.privatevpn.app.vpn.PendingTunnel
import com.privatevpn.app.vpn.VpnConnectionStatus
import com.privatevpn.app.vpn.VpnQuickSettingsTileService
import com.privatevpn.app.vpn.VpnRuntimeStateStore
import com.privatevpn.app.profiles.model.ProfileType
import com.privatevpn.app.vpn.krot.KrotVpnService

class KrotBackendAdapter(
    appContext: Context
) : BackendAdapter {
    private val context = appContext.applicationContext

    override fun start(
        profile: VpnProfile,
        dnsServers: List<String>,
        privateSessionEnabled: Boolean,
        privateSessionTrustedPackages: Set<String>,
        socksSettings: SocksSettings
    ): Result<BackendStartResult> {
        var owner: String? = null
        return runCatching {
            check(profile.isConnectable) { "Запись недоступна для подключения" }
            if (VpnService.prepare(context) != null) {
                VpnRuntimeStateStore.setStatus(VpnConnectionStatus.NO_PERMISSION)
                throw AppException(
                    AppErrors.vpnPermissionRequired(
                        technicalReason = "VpnService.prepare != null in KrotBackendAdapter.start"
                    )
                )
            }

            val payload = profile.normalizedJson ?: profile.sourceRaw
            val spec = KrotConnectionSpec.parseProfilePayload(payload)

            owner = VpnRuntimeStateStore.reserve(ProfileType.KROT) { token ->
                runCatching {
                    context.startService(Intent(context, KrotVpnService::class.java).apply {
                        action = KrotVpnService.ACTION_DISCONNECT
                        putExtra(VpnRuntimeStateStore.EXTRA_OWNER, token)
                    })
                    Unit
                }
            } ?: error("Другое подключение уже запущено")
            VpnRuntimeStateStore.setLastSelectedProfileName(profile.userFacingName)
            val intent = Intent(context, KrotVpnService::class.java).apply {
                action = KrotVpnService.ACTION_CONNECT
                putExtra(VpnRuntimeStateStore.EXTRA_OWNER, owner)
            }
            val request = PendingTunnel.Krot(
                profile.id, profile.userFacingName, spec.normalizedJson, dnsServers.toList(),
                privateSessionEnabled, privateSessionTrustedPackages.toSet()
            )
            VpnRuntimeStateStore.dispatch(owner, request) {
                ContextCompat.startForegroundService(context, intent)
            }
            VpnQuickSettingsTileService.requestTileStateRefresh(context)

            val notes = buildList {
                add("KRot transport: ${spec.transportProfile}")
                add("KRot routing: ${if (spec.routing == null) "full" else "split"}")
                if (socksSettings.enabled) {
                    add("В KRot-режиме пользовательский localhost SOCKS не используется backend-ом")
                }
            }
            BackendStartResult(
                runtimeConfigPreview = "KRot",
                notes = notes
            )
        }.onFailure { error ->
            FieldLog.failure("krot_dispatch_error", error, "reserved" to (owner != null),
                "code" to if (owner != null) "KROT-101" else null)
            owner?.let { token ->
                VpnRuntimeStateStore.finishRuntimeErrorForOwner(token, AppErrors.krotRuntimeStartFailed().toUiMessage())
            }
        }
    }

    override fun stop(): Result<Unit> = VpnRuntimeStateStore.stopActive(ProfileType.KROT)
}
