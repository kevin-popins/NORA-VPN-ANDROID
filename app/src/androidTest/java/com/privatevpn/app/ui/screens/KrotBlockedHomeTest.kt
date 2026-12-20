package com.privatevpn.app.ui.screens

import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.privatevpn.app.MainActivity
import com.privatevpn.app.profiles.model.ProfileType
import com.privatevpn.app.profiles.model.VpnProfile
import com.privatevpn.app.ui.theme.PrivateVpnTheme
import com.privatevpn.app.vpn.VpnConnectionStatus
import com.privatevpn.app.vpn.VpnTrafficState
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test

class KrotBlockedHomeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun blockedStateDisconnectsAndNormalErrorKeepsRetry() {
        val status = mutableStateOf(VpnConnectionStatus.CONNECTING)
        val blocked = mutableStateOf(false)
        val profile = VpnProfile("synthetic", "NORA", ProfileType.KROT, "", null, emptyList(), false, false, emptyList(), 0)
        var connects = 0
        var disconnects = 0
        rule.runOnUiThread {
            rule.activity.setContent {
                PrivateVpnTheme {
                    HomeScreen(
                        vpnStatus = status.value, traffic = VpnTrafficState(), profilesLoaded = true,
                        connectionErrorMessage = null, activeProfileName = "NORA", protocolLabel = "KRot",
                        serverAddress = null, profiles = listOf(profile), subscriptions = emptyList(),
                        activeProfileId = profile.id, serverPingResults = emptyMap(), pingInProgress = false,
                        refreshingSubscriptionIds = emptySet(), scrollToTopSignal = 0,
                        onRequestVpnPermission = {}, onConnectClick = { connects++ },
                        onDisconnectClick = { disconnects++ }, onPingAllServers = {},
                        onSetActiveProfile = {}, onToggleSubscriptionCollapse = {}, onRefreshSubscription = {},
                        onTransientMessage = {}, onOpenProfiles = {}, trafficBlocked = blocked.value
                    )
                }
            }
        }
        rule.runOnUiThread {
            if (android.os.Build.VERSION.SDK_INT >= 27) {
                rule.activity.setShowWhenLocked(true)
                rule.activity.setTurnScreenOn(true)
            }
        }

        rule.runOnIdle { status.value = VpnConnectionStatus.CONNECTED }
        rule.onNodeWithText("Подключено").assertIsDisplayed()
        rule.runOnIdle { status.value = VpnConnectionStatus.ERROR; blocked.value = true }
        rule.onNodeWithText("Отключить").assertIsDisplayed().performClick()
        rule.onNodeWithText("Трафик закрыт").assertIsDisplayed()
        rule.onNodeWithText("Нет связи").assertIsDisplayed()
        rule.onNodeWithText("Связь потеряна.", substring = true).assertIsDisplayed()
        check(disconnects == 1 && connects == 0)
        rule.runOnIdle { blocked.value = false }
        rule.onNodeWithText("Подключить").assertIsDisplayed().performClick()
        check(disconnects == 1 && connects == 1)
        rule.runOnIdle { status.value = VpnConnectionStatus.READY }
        rule.onNodeWithText("Подключить").assertIsDisplayed()
        Log.i("KrotHome", "blocked click and normal retry passed")
    }
}
