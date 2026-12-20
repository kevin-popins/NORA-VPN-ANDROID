package com.privatevpn.app.ui.screens

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import com.privatevpn.app.MainActivity
import com.privatevpn.app.profiles.model.ProfileType
import com.privatevpn.app.profiles.model.VpnProfile
import com.privatevpn.app.ui.theme.PrivateVpnTheme
import com.privatevpn.app.vpn.VpnConnectionStatus
import com.privatevpn.app.vpn.VpnTrafficState
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Use real Choreographer time; the Compose UI rule cancels infinite transitions. */
class KrotMotionTest {
    @Test fun physicalFrames() {
        val status = mutableStateOf(VpnConnectionStatus.CONNECTING)
        val profile = VpnProfile("synthetic", "NORA", ProfileType.KROT, "", null, emptyList(), false, false, emptyList(), 0)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    PrivateVpnTheme {
                        HomeScreen(
                            vpnStatus = status.value, traffic = VpnTrafficState(), profilesLoaded = true,
                            connectionErrorMessage = null, activeProfileName = "NORA", protocolLabel = "KRot",
                            serverAddress = null, profiles = listOf(profile), subscriptions = emptyList(),
                            activeProfileId = profile.id, serverPingResults = emptyMap(), pingInProgress = false,
                            refreshingSubscriptionIds = emptySet(), scrollToTopSignal = 0,
                            onRequestVpnPermission = {}, onConnectClick = {}, onDisconnectClick = {},
                            onPingAllServers = {}, onSetActiveProfile = {}, onToggleSubscriptionCollapse = {},
                            onRefreshSubscription = {}, onTransientMessage = {}, onOpenProfiles = {},
                            trafficBlocked = status.value == VpnConnectionStatus.ERROR
                        )
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= 27) {
                    activity.setShowWhenLocked(true)
                    activity.setTurnScreenOn(true)
                }
            }
            fun capture(): Bitmap {
                lateinit var image: Bitmap
                val done = CountDownLatch(1)
                var copied = -1
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    PixelCopy.request(activity.window, image, { copied = it; done.countDown() }, Handler(Looper.getMainLooper()))
                }
                check(done.await(4, TimeUnit.SECONDS) && copied == PixelCopy.SUCCESS)
                return image
            }
            Thread.sleep(1000)
            for (state in listOf(VpnConnectionStatus.CONNECTING, VpnConnectionStatus.CONNECTED)) {
                scenario.onActivity { status.value = state }
                Thread.sleep(350)
                var previous: IntArray? = null
                val changes = mutableListOf<Int>()
                val start = android.os.SystemClock.elapsedRealtime()
                repeat(4) { second ->
                    Thread.sleep((start + second * 1000 - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    val image = capture()
                    val height = minOf(image.height, image.width * 4 / 5)
                    val pixels = IntArray(image.width * height)
                    image.getPixels(pixels, 0, image.width, 0, 0, image.width, height)
                    previous?.let { old -> changes += old.indices.count { old[it] != pixels[it] } }
                    previous = pixels
                    image.recycle()
                }
                Log.i("KrotHome", "state=" + state + " pixel changes=" + changes)
                check(changes.all { it > 500 })
            }
            scenario.onActivity { status.value = VpnConnectionStatus.ERROR }
            Thread.sleep(500)
            val image = capture()
            scenario.onActivity { activity ->
                activity.externalCacheDir!!.resolve("nora-home-qa.png").outputStream().use {
                    image.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            image.recycle()
        }
    }
}
