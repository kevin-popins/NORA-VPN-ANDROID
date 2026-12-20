package com.privatevpn.app.ui.screens

import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.privatevpn.app.JournalTestApplication
import com.privatevpn.app.MainActivity
import com.privatevpn.app.R
import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.settings.SettingsState
import com.privatevpn.app.ui.NotificationPermissionUiState
import com.privatevpn.app.ui.theme.PrivateVpnTheme
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class JournalSettingsTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun installedVersionAndJournalEntry() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        val version = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        check(!version.isNullOrBlank())
        val open = mutableStateOf(false)
        val saving = mutableStateOf(false)
        rule.runOnUiThread {
            rule.activity.setContent {
                PrivateVpnTheme {
                    if (!open.value) {
                        NoraSettingsScreen(
                            settings = SettingsState(),
                            notificationPermission = NotificationPermissionUiState(),
                            onOpenPrivateSession = {}, onOpenLogs = { open.value = true },
                            onOpenDns = {}, onRequestNotifications = {}, onSaveSocks = {}
                        )
                    } else {
                        LogsScreen(logs = emptyList(), exporting = saving.value, onExport = {}, levelToLabel = { "" })
                    }
                }
            }
        }
        rule.onNodeWithText("Версия $version").assertIsDisplayed()
        rule.onAllNodesWithText("Журнал").assertCountEquals(1)
        rule.onNodeWithText("Журнал").performClick()
        // The global top bar already owns the title.
        check(ctx.getString(R.string.nav_logs) == "Журнал")
        rule.onAllNodesWithText("Журнал").assertCountEquals(0)
        rule.onNodeWithText("Последние 7 дней · до 25 МБ\nПри заполнении старые записи заменяются новыми.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Сохранить ZIP").assertIsEnabled()
        rule.runOnIdle { saving.value = true }
        rule.onNodeWithText("Сохраняем…").assertIsNotEnabled()
    }

    @Test fun runnerIsolatedAndZipCarriesInstalledVersion() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.applicationContext is JournalTestApplication)
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val result = ByteArrayOutputStream()
        runBlocking { FieldLog.export { result } }
        ZipInputStream(result.toByteArray().inputStream()).use { zip ->
            check(zip.nextEntry.name == "manifest.json")
            val manifest = JSONObject(zip.readBytes().toString(Charsets.UTF_8))
            check(manifest.getString("version_name") == info.versionName)
            check(manifest.getInt("retention_hours") == 168)
            check(manifest.getLong("total_limit_bytes") == 25_000_000L)
        }
    }
}
