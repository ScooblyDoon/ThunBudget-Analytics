package ru.scooblydoon.thunbudget

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun NotificationCaptureDiagnosticsSection() {
    val context = LocalContext.current
    val repository = remember(context) {
        NotificationCaptureAuditRepositoryProvider.get(context)
    }
    var events by remember(repository) { mutableStateOf(repository.loadRecent()) }
    var unrecognized by remember(repository) { mutableStateOf(repository.loadPendingUnrecognized()) }
    var showJournal by remember { mutableStateOf(false) }
    var showUnrecognized by remember { mutableStateOf(false) }

    fun refresh() {
        events = repository.loadRecent()
        unrecognized = repository.loadPendingUnrecognized()
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "Диагностика захвата",
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleSmall
        )
        val recognized = events.count { it.outcome == NotificationCaptureOutcome.RECOGNIZED }
        val duplicates = events.count { it.outcome == NotificationCaptureOutcome.DUPLICATE }
        val errors = events.count { it.outcome == NotificationCaptureOutcome.ERROR }
        Text(
            "Последние события: распознано " + recognized +
                " · дубли " + duplicates +
                " · ошибки " + errors +
                " · не распознано " + unrecognized.size,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                refresh()
                showJournal = true
            }) {
                Text("Журнал")
            }
            OutlinedButton(onClick = {
                refresh()
                showUnrecognized = true
            }) {
                Text("На проверку (" + unrecognized.size + ")")
            }
            TextButton(onClick = { refresh() }) {
                Text("Обновить")
            }
        }
    }

    if (showJournal) {
        AlertDialog(
            onDismissRequest = { showJournal = false },
            title = { Text("Журнал захвата уведомлений") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (events.isEmpty()) {
                        Text(
                            "Событий пока нет. После получения финансовых уведомлений здесь появится результат обработки.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    events.forEach { event ->
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    captureOutcomeLabel(event.outcome),
                                    color = captureOutcomeColor(event.outcome),
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    formatCaptureTime(event.observedAtMillis) + " · " +
                                        (event.sourceLabel ?: event.sourcePackage),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val operation = listOfNotNull(
                                    event.operationType,
                                    event.flow,
                                    event.amountKopecks?.let { formatCaptureKopecks(it) + " ₽" },
                                    event.merchant
                                ).joinToString(" · ")
                                if (operation.isNotBlank()) {
                                    Text(operation, style = MaterialTheme.typography.bodySmall)
                                }
                                if (event.details.isNullOrBlank().not()) {
                                    Text(event.details.orEmpty(), style = MaterialTheme.typography.bodySmall)
                                }
                                if (event.messagePreview.isNotBlank()) {
                                    Text(
                                        event.messagePreview,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showJournal = false }) { Text("Закрыть") }
            },
            dismissButton = {
                TextButton(onClick = {
                    repository.clearJournal()
                    refresh()
                }) { Text("Очистить журнал") }
            }
        )
    }

    if (showUnrecognized) {
        AlertDialog(
            onDismissRequest = { showUnrecognized = false },
            title = { Text("Нераспознанные финансовые сообщения") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (unrecognized.isEmpty()) {
                        Text(
                            "Очередь пуста. Сообщения, похожие на финансовые операции, но не распознанные парсером, будут сохраняться здесь.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    unrecognized.forEach { item ->
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Text(
                                    item.sourceLabel ?: item.sourcePackage,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    formatCaptureTime(item.observedAtMillis),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(item.payloadPreview, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    item.reason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(onClick = {
                                    repository.dismissUnrecognized(item.id)
                                    refresh()
                                }) {
                                    Text("Убрать из очереди")
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showUnrecognized = false }) { Text("Закрыть") }
            }
        )
    }
}

@Composable
private fun captureOutcomeColor(outcome: NotificationCaptureOutcome) =
    when (outcome) {
        NotificationCaptureOutcome.RECOGNIZED -> MaterialTheme.colorScheme.primary
        NotificationCaptureOutcome.DUPLICATE -> MaterialTheme.colorScheme.secondary
        NotificationCaptureOutcome.UNRECOGNIZED -> MaterialTheme.colorScheme.tertiary
        NotificationCaptureOutcome.IGNORED -> MaterialTheme.colorScheme.onSurfaceVariant
        NotificationCaptureOutcome.ERROR -> MaterialTheme.colorScheme.error
    }

private fun captureOutcomeLabel(outcome: NotificationCaptureOutcome): String =
    when (outcome) {
        NotificationCaptureOutcome.RECOGNIZED -> "Распознано"
        NotificationCaptureOutcome.DUPLICATE -> "Повторное уведомление — дубль"
        NotificationCaptureOutcome.UNRECOGNIZED -> "Не распознано — сохранено на проверку"
        NotificationCaptureOutcome.IGNORED -> "Информационное / исключённое уведомление"
        NotificationCaptureOutcome.ERROR -> "Ошибка обработки"
    }

private fun formatCaptureKopecks(value: Long): String =
    BigDecimal.valueOf(value, 2).stripTrailingZeros().toPlainString()

private fun formatCaptureTime(value: Long): String = runCatching {
    DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(value))
}.getOrDefault("—")
