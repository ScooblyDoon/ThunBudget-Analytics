package ru.scooblydoon.thunbudget

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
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
                selected = mode == BankNotificationSourceMode.ALL_APPLICATIONS,
                onClick = {
                    store.setMode(BankNotificationSourceMode.ALL_APPLICATIONS)
                    mode = BankNotificationSourceMode.ALL_APPLICATIONS
                }
            )
            Text("Все приложения", fontWeight = FontWeight.Medium)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(
                selected = mode == BankNotificationSourceMode.SELECTED_APPLICATIONS,
                onClick = {
                    store.setMode(BankNotificationSourceMode.SELECTED_APPLICATIONS)
                    mode = BankNotificationSourceMode.SELECTED_APPLICATIONS
                }
            )
            Text("Только выбранные приложения", fontWeight = FontWeight.Medium)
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

        NotificationCaptureDiagnosticsSection()
    }
}
