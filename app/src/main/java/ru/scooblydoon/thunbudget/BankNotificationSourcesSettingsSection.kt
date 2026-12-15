package ru.scooblydoon.thunbudget

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun BankNotificationSourcesSettingsSection() {
    val context = LocalContext.current
    val store = remember(context) { BankNotificationSourceSettingsStore(context) }
    var mode by remember(context) { mutableStateOf(store.mode()) }
    var selectedPackages by remember(context) { mutableStateOf(store.selectedPackages()) }
    var seenSources by remember(context) { mutableStateOf(store.seenSources()) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Источники банковских уведомлений",
                modifier = Modifier.weight(1f),
                fontWeight = FontWeight.SemiBold
            )
            TextButton(onClick = { seenSources = store.seenSources() }) {
                Text("Обновить список")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(
                selected = mode == BankNotificationSourceMode.ALL_BANK_APPLICATIONS,
                onClick = {
                    store.setMode(BankNotificationSourceMode.ALL_BANK_APPLICATIONS)
                    mode = BankNotificationSourceMode.ALL_BANK_APPLICATIONS
                }
            )
            Text("Все банковские приложения", fontWeight = FontWeight.Medium)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(
                selected = mode == BankNotificationSourceMode.SELECTED_APPLICATIONS,
                onClick = {
                    store.setMode(BankNotificationSourceMode.SELECTED_APPLICATIONS)
                    mode = BankNotificationSourceMode.SELECTED_APPLICATIONS
                }
            )
            Text("Только выбранные банковские приложения", fontWeight = FontWeight.Medium)
        }

        // One-tap, on-device report is intentionally separate from the removed
        // diagnostics panel. It copies only after the user explicitly requests it.
        OutlinedButton(
            onClick = {
                val copied = runCatching {
                    val report = NotificationCaptureDiagnosticReport.build(context)
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("ThunBudget diagnostics", report))
                }.isSuccess
                Toast.makeText(
                    context,
                    if (copied) "Технический отчёт скопирован. Вставь его в чат." else "Не удалось скопировать отчёт.",
                    Toast.LENGTH_LONG
                ).show()
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Скопировать тех. отчёт")
        }

        if (mode == BankNotificationSourceMode.SELECTED_APPLICATIONS) {
            seenSources.take(20).forEach { source ->
                val label = notificationSourceDisplayName(context, source.packageName)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = source.packageName in selectedPackages,
                        onCheckedChange = { checked ->
                            store.setSelected(source.packageName, checked)
                            selectedPackages = store.selectedPackages()
                        }
                    )
                    Text(label, modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}
