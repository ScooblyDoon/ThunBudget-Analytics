package ru.scooblydoon.thunbudget

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

@Composable
internal fun BankNotificationHistorySection(
    repository: NotificationReviewQueueRepository,
    items: List<NotificationQueueItem>,
    categories: List<String>,
    expanded: Boolean,
    importingIds: Set<String>,
    isRefreshing: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onImport: (NotificationQueueItem) -> Unit,
    onConfirmInternalTransfer: (NotificationQueueItem) -> Unit,
    onChanged: () -> Unit
) {
    var editing by remember { mutableStateOf<NotificationQueueItem?>(null) }
    var deleting by remember { mutableStateOf<NotificationQueueItem?>(null) }
    val context = LocalContext.current
    val userRules = remember(context, items) { MerchantCategoryRuleStore(context).load() }
    val sourceLabelsByPackage = remember(context, items) {
        items.map { it.sourcePackage }.distinct().associateWith { packageName ->
            notificationSourceDisplayName(context, packageName)
        }
    }
    val anyImportInProgress = importingIds.isNotEmpty()
    val actionable = items.filter { it.isActionable }
        .sortedByDescending { it.observedAtMillis }
    val activeSourceLabels = actionable.mapNotNull { sourceLabelsByPackage[it.sourcePackage] }.distinct()

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Банковские уведомления", fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                Text(
                    when {
                        actionable.isEmpty() -> "Нет операций, ожидающих добавления"
                        actionable.size == 1 -> "1 операция ожидает добавления"
                        else -> "${actionable.size} операции ожидают добавления"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = { onExpandedChange(!expanded) }) {
                Text(if (expanded) "Скрыть ▲" else "Показать ▼")
            }
        }

        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (activeSourceLabels.isEmpty()) {
                        "Локальный импорт из банковских приложений"
                    } else {
                        "Источники: ${activeSourceLabels.joinToString(" · ")}"
                    },
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onRefresh, enabled = !isRefreshing) {
                    Text(if (isRefreshing) "Распознаём…" else "Обновить и распознать")
                }
            }

            if (actionable.isEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Text(
                        "Новые операции из уведомлений появятся здесь. История и бюджет изменятся только после нажатия «Добавить в историю».",
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                actionable.forEach { item ->
                    val flow = BankNotificationFlowResolver.resolve(item)
                    val isInternalFlow = flow == TBankNotificationParser.Flow.INTERNAL
                    val isImportableFlow = flow == TBankNotificationParser.Flow.EXPENSE ||
                        flow == TBankNotificationParser.Flow.INCOME
                    val amountValid = (item.effectiveAmountKopecks ?: 0L) > 0L
                    val resolvedCategory = BankNotificationCategoryResolver.resolve(
                        categoryCandidate = item.effectiveCategory,
                        merchant = item.effectiveMerchant,
                        sourcePayload = item.sourcePayload,
                        availableCategories = categories,
                        userRules = userRules
                    )
                    val categoryValid = flow != TBankNotificationParser.Flow.EXPENSE ||
                        !resolvedCategory.isNullOrBlank()
                    val importing = item.id in importingIds

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Text(
                                item.effectiveMerchant?.takeIf(String::isNotBlank)
                                    ?: item.operationType.toNotificationLabel(),
                                modifier = Modifier.fillMaxWidth(),
                                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                            )
                            Text(
                                item.effectiveAmountKopecks?.takeIf { it > 0L }?.let { formatKopecks(it) + " ₽" }
                                    ?: "Сумма не распознана",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                            )
                            Text(
                                if (flow == TBankNotificationParser.Flow.EXPENSE) {
                                    "${flow.toNotificationLabel()} · ${resolvedCategory ?: "Другое"}"
                                } else {
                                    flow.toNotificationLabel()
                                },
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                "Источник: ${sourceLabelsByPackage[item.sourcePackage] ?: item.sourcePackage}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "Дата операции: ${formatIsoDate(item.effectiveDateIso)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "Получено: ${formatObservedTime(item.observedAtMillis)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = { editing = item },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Изменить") }
                                Button(
                                    onClick = {
                                        if (isInternalFlow) onConfirmInternalTransfer(item) else onImport(item)
                                    },
                                    enabled = !anyImportInProgress && !importing &&
                                        (if (isInternalFlow) amountValid else isImportableFlow && amountValid && categoryValid),
                                    modifier = Modifier.weight(1.35f)
                                ) {
                                    Text(
                                        when {
                                            importing && isInternalFlow -> "Подтверждение…"
                                            importing -> "Добавление…"
                                            isInternalFlow -> "Подтвердить перемещение"
                                            else -> "Добавить в историю"
                                        }
                                    )
                                }
                            }
                            if (!amountValid || (!isImportableFlow && !isInternalFlow) || !categoryValid) {
                                Text(
                                    when {
                                        !amountValid -> if (isInternalFlow) "Укажи сумму перемещения." else "Укажи корректную сумму, чтобы добавить операцию."
                                        !isImportableFlow && !isInternalFlow -> "Направление не определено. Выбери расход, доход или перемещение между своими счетами."
                                        else -> "Выбери категорию из списка приложения."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = { deleting = item },
                                    enabled = !anyImportInProgress && !importing
                                ) {
                                    Text("Удалить")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    deleting?.let { item ->
        var deletionError by remember(item.id) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить уведомление?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Уведомление исчезнет из списка и не будет добавлено в историю. Уже сохранённые расходы и доходы не затрагиваются.")
                    deletionError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val removed = repository.dismiss(item.id, System.currentTimeMillis())
                    if (removed) {
                        deleting = null
                        onChanged()
                    } else {
                        deletionError = "Не удалось удалить уведомление. Обнови список и попробуй ещё раз."
                    }
                }) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("Отмена") }
            }
        )
    }

    editing?.let { item ->
        val suggestedCategory = BankNotificationCategoryResolver.resolve(
            categoryCandidate = item.effectiveCategory,
            merchant = item.effectiveMerchant,
            sourcePayload = item.sourcePayload,
            availableCategories = categories,
            userRules = userRules,
            categoryWasEdited = item.editedCategory != null
        )
        NotificationQueueEditDialog(
            item = item,
            categories = categories,
            initialCategory = suggestedCategory,
            onDismiss = { editing = null },
            onSave = { amountKopecks, flow, merchant, category, dateIso, clearAmount ->
                val saved = repository.editPending(
                    id = item.id,
                    amountKopecks = amountKopecks,
                    flow = flow,
                    merchant = merchant.takeIf {
                        item.editedMerchant != null || !it.equals(item.effectiveMerchant.orEmpty(), ignoreCase = true)
                    },
                    category = category.takeIf {
                        item.editedCategory != null || !it.orEmpty().equals(suggestedCategory.orEmpty(), ignoreCase = true)
                    },
                    clearAmount = clearAmount,
                    dateIso = dateIso
                )
                if (saved) {
                    val selectedCategory = category?.trim().orEmpty()
                    val categoryWasManuallyChanged = selectedCategory.isNotBlank() && (
                        item.editedCategory != null ||
                            !selectedCategory.equals(suggestedCategory.orEmpty(), ignoreCase = true)
                        )
                    if (flow == TBankNotificationParser.Flow.EXPENSE.name &&
                        categoryWasManuallyChanged && merchant.isNotBlank()
                    ) {
                        // A manual correction becomes a local merchant rule for future notifications.
                        runCatching {
                            MerchantCategoryRuleStore(context).save(merchant, selectedCategory)
                        }
                    }
                    editing = null
                    onChanged()
                }
            }
        )
    }
}

@Composable
private fun NotificationQueueEditDialog(
    item: NotificationQueueItem,
    categories: List<String>,
    initialCategory: String?,
    onDismiss: () -> Unit,
    onSave: (
        amountKopecks: Long?,
        flow: String,
        merchant: String,
        category: String?,
        dateIso: String,
        clearAmount: Boolean
    ) -> Unit
) {
    var amount by remember(item.id) {
        mutableStateOf(item.effectiveAmountKopecks?.takeIf { it > 0L }?.let(::formatKopecks).orEmpty())
    }
    var merchant by remember(item.id) { mutableStateOf(item.effectiveMerchant.orEmpty()) }
    var category by remember(item.id) { mutableStateOf(initialCategory.orEmpty()) }
    var flow by remember(item.id) { mutableStateOf(BankNotificationFlowResolver.resolve(item).name) }
    var date by remember(item.id) { mutableStateOf(formatIsoDate(item.effectiveDateIso)) }
    var categoryExpanded by remember { mutableStateOf(false) }
    var flowExpanded by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Изменить операцию") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it },
                    label = { Text("Сумма, ₽") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = merchant,
                    onValueChange = { merchant = it },
                    label = { Text("Название / получатель") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = date,
                    onValueChange = { date = it.filter { char -> char.isDigit() || char == '.' }.take(10) },
                    label = { Text("Дата операции") },
                    placeholder = { Text("ДД.ММ.ГГГГ") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (flow == "EXPENSE") {
                    Column {
                        Text("Категория", style = MaterialTheme.typography.labelMedium)
                        OutlinedButton(
                            onClick = { categoryExpanded = true },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(category.ifBlank { "Выбрать категорию" }) }
                        DropdownMenu(
                            expanded = categoryExpanded,
                            onDismissRequest = { categoryExpanded = false }
                        ) {
                            categories.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option) },
                                    onClick = { category = option; categoryExpanded = false }
                                )
                            }
                        }
                    }
                }
                Column {
                    Text("Направление операции", style = MaterialTheme.typography.labelMedium)
                    OutlinedButton(
                        onClick = { flowExpanded = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(flow.toNotificationLabel()) }
                    DropdownMenu(
                        expanded = flowExpanded,
                        onDismissRequest = { flowExpanded = false }
                    ) {
                        listOf("EXPENSE", "INCOME", "INTERNAL").forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.toNotificationLabel()) },
                                onClick = { flow = option; flowExpanded = false }
                            )
                        }
                    }
                }
                validationError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsedAmount = amount.trim().takeIf(String::isNotBlank)
                    ?.replace(" ", "")?.replace("\u00A0", "")?.replace(',', '.')?.toBigDecimalOrNull()
                    ?.let { runCatching { it.movePointRight(2).longValueExact() }.getOrNull() }
                val parsedDate = runCatching {
                    LocalDate.parse(
                        date.trim(),
                        DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale("ru", "RU"))
                            .withResolverStyle(ResolverStyle.STRICT)
                    ).toString()
                }.getOrNull()

                when {
                    amount.isNotBlank() && (parsedAmount == null || parsedAmount <= 0L) ->
                        validationError = "Проверь сумму. Она должна быть больше нуля."
                    parsedDate == null ->
                        validationError = "Проверь дату в формате ДД.ММ.ГГГГ."
                    flow !in setOf("EXPENSE", "INCOME", "INTERNAL") ->
                        validationError = "Выбери расход, доход или перемещение между своими счетами."
                    flow == "EXPENSE" && categories.none { it.equals(category, ignoreCase = true) } ->
                        validationError = "Для расхода выбери категорию из списка приложения."
                    else -> onSave(
                        parsedAmount,
                        flow,
                        merchant,
                        category.takeIf(String::isNotBlank),
                        parsedDate,
                        amount.isBlank()
                    )
                }
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

private fun String.toNotificationLabel(): String = when (this) {
    "PURCHASE" -> "Покупка"
    "TRANSFER_OUT" -> "Исходящий перевод"
    "TRANSFER_IN" -> "Входящий перевод"
    "OWN_ACCOUNT_TRANSFER" -> "Перевод между своими счетами"
    "CASH_WITHDRAWAL" -> "Снятие наличных"
    "CASH_DEPOSIT" -> "Внесение наличных"
    "REFUND" -> "Возврат"
    "REVERSAL" -> "Отмена операции"
    "CASHBACK" -> "Кэшбэк"
    "SUBSCRIPTION" -> "Подписка"
    "BALANCE_NOTICE" -> "Информация об остатке"
    "UNKNOWN" -> "Неизвестная операция"
    "PENDING" -> "Ожидает проверки"
    "CONFIRMED" -> "Проверено ранее"
    "REJECTED" -> "Отклонено"
    "IMPORTED" -> "Добавлено в историю"
    "EXPENSE" -> "Расход"
    "INCOME" -> "Доход"
    "INTERNAL" -> "Перемещение между своими счетами"
    "NONE" -> "Не определено"
    "REVIEW" -> "Не определено"
    else -> this
}

private fun TBankNotificationParser.Flow.toNotificationLabel(): String = name.toNotificationLabel()

private fun formatKopecks(value: Long): String =
    BigDecimal.valueOf(value, 2).stripTrailingZeros().toPlainString()

private fun formatIsoDate(value: String): String = runCatching {
    LocalDate.parse(value).format(DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale("ru", "RU")))
}.getOrDefault("—")

private fun formatObservedTime(value: Long): String = runCatching {
    DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
        .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(value))
}.getOrDefault("—")


/**
 * NotificationQueueItem.sourcePackage is captured by Android's notification
 * listener. Resolve the real source application's label so the shared inbox
 * does not misleadingly present every bank as T-Bank.
 */
internal fun notificationSourceDisplayName(context: Context, packageName: String): String {
    if (packageName == TBankNotificationParser.T_BANK_PACKAGE) return "Т-Банк"

    val installedAppLabel = runCatching {
        val applicationInfo = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(applicationInfo).toString().trim()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    if (installedAppLabel != null) return installedAppLabel

    val normalizedPackage = packageName.lowercase(Locale.ROOT)
    return when {
        "sber" in normalizedPackage || "sbrf" in normalizedPackage -> "СберБанк"
        "vtb" in normalizedPackage -> "ВТБ"
        "alfabank" in normalizedPackage || "alpha" in normalizedPackage -> "Альфа-Банк"
        "gazprombank" in normalizedPackage -> "Газпромбанк"
        else -> packageName
    }
}
