package com.privatevpn.app.ui.screens

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.core.log.FieldJournal
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.privatevpn.app.core.log.EventLogEntry
import com.privatevpn.app.core.log.LogLevel
import com.privatevpn.app.core.util.TimeFormatter
import com.privatevpn.app.ui.components.AppSection
import com.privatevpn.app.ui.components.SectionTone
import com.privatevpn.app.ui.theme.AppSpacing

@Composable
fun LogsScreen(
    logs: List<EventLogEntry>,
    exporting: Boolean,
    onExport: (Uri) -> Unit,
    levelToLabel: @Composable (LogLevel) -> String
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(AppSpacing.md),
        verticalArrangement = Arrangement.spacedBy(AppSpacing.sm)
    ) {
        item(key = "week") { JournalExport(exporting, onExport) }
        if (logs.isEmpty()) {
            item {
                AppSection(tone = SectionTone.Primary) {
                    Text(
                        text = "В текущем сеансе пока нет сообщений.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            return@LazyColumn
        }

        items(logs, key = { it.id }) { entry ->
            LogRow(
                title = "${TimeFormatter.format(entry.timestampMs)} • ${levelToLabel(entry.level)}",
                message = entry.message
            )
        }
    }
}

@Composable
private fun JournalExport(exporting: Boolean, onExport: (Uri) -> Unit) {
    val context = LocalContext.current
    var size by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) onExport(uri)
    }
    LaunchedEffect(exporting) {
        size = runCatching { Formatter.formatFileSize(context, FieldLog.sizeBytes()) }.getOrNull()
    }
    AppSection {
        Text(
            text = "Последние ${FieldJournal.RETENTION_DAYS} дней · до ${FieldJournal.TOTAL_MB} МБ\nПри заполнении старые записи заменяются новыми." + (size?.let { "\nСейчас на устройстве $it" } ?: ""),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "Подключения, ошибки и счётчики трафика. Без ключей, ссылок и истории сайтов.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(
            enabled = !exporting, modifier = Modifier.fillMaxWidth(),
            onClick = {
                val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT))
                error = runCatching { save.launch("NORA-$stamp.zip") }.isFailure
            }
        ) {
            Icon(Icons.Default.FileDownload, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (exporting) "Сохраняем…" else "Сохранить ZIP")
        }
        if (error) Text("Не удалось открыть выбор папки", color = MaterialTheme.colorScheme.error)
    }
    Text("Текущий сеанс", style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(top = AppSpacing.md, bottom = AppSpacing.xxs))
}

@Composable
private fun LogRow(
    title: String,
    message: String
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 1.dp
    ) {
        Column(
            modifier = Modifier.padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}
