package ru.scooblydoon.thunbudget

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Safe bank-statement preview for CSV, XLSX and OFX. Only READY rows that are
 * not duplicates can be sent to the Room writer; all ambiguous and invalid rows remain untouched.
 */
@Composable
internal fun BankStatementImportPreviewDialog(
    table: BankStatementCsvTable,
    categories: List<BudgetCategory>,
    existingOperations: List<BankStatementExistingOperation>,
    userRules: List<UserCategoryKeywordRule> = emptyList(),
    onDismiss: () -> Unit,
    onImport: (List<BankStatementParsedRow>) -> Unit
) {
    var mapping by remember(table) {
        mutableStateOf(BankStatementColumnDetector.detect(table.headers))
    }
    var assumeRubWhenMissing by remember(table) { mutableStateOf(false) }

    val parsed = remember(table, mapping, categories, userRules, assumeRubWhenMissing) {
        runCatching {
            BankStatementTransactionParser.parse(
                table = table,
                mapping = mapping,
                availableCategories = categories.map { it.name },
                userRules = userRules,
                assumeRubWhenMissing = assumeRubWhenMissing
            )
        }
    }
    val preview = parsed.getOrNull()?.let { result ->
        val classifiedReadyRows = BankStatementDuplicateDetector.classify(
            result.rows.filter { it.status == BankStatementRowStatus.READY },
            existingOperations
        ).associateBy { it.rowNumber }
        result.copy(
            rows = result.rows.map { row ->
                classifiedReadyRows[row.rowNumber] ?: row
            }
        )
    }
    val rows = preview?.rows.orEmpty()
    val newRows = rows.filter {
        it.status == BankStatementRowStatus.READY &&
            it.duplicateStatus == BankStatementDuplicateStatus.NEW
    }
    val duplicateCount = rows.count {
        it.duplicateStatus == BankStatementDuplicateStatus.EXISTING ||
            it.duplicateStatus == BankStatementDuplicateStatus.AMBIGUOUS
    }
    val reviewCount = rows.count { it.status != BankStatementRowStatus.READY }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Импорт банковской выписки · ${table.formatLabel}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 570.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    when (table.formatLabel) {
                        "CSV" -> "CSV · столбцов: ${table.headers.size} · строк: ${table.rows.size} · разделитель: ${if (table.delimiter == '\t') "табуляция" else table.delimiter}"
                        "XLSX" -> "Excel XLSX · столбцов: ${table.headers.size} · строк: ${table.rows.size}"
                        "OFX" -> "OFX · операций: ${table.rows.size}"
                        else -> "${table.formatLabel} · столбцов: ${table.headers.size} · строк: ${table.rows.size}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("Сопоставление столбцов", fontWeight = FontWeight.SemiBold)
                BankStatementColumnChoice(
                    label = "Дата",
                    selectedIndex = mapping.date,
                    headers = table.headers,
                    required = true,
                    onSelected = { mapping = mapping.copy(date = it) }
                )
                BankStatementColumnChoice(
                    label = "Описание операции",
                    selectedIndex = mapping.description,
                    headers = table.headers,
                    required = true,
                    onSelected = { mapping = mapping.copy(description = it) }
                )
                BankStatementColumnChoice(
                    label = "Общая сумма",
                    selectedIndex = mapping.signedAmount,
                    headers = table.headers,
                    onSelected = { mapping = mapping.copy(signedAmount = it) }
                )
                BankStatementColumnChoice(
                    label = "Списание",
                    selectedIndex = mapping.debitAmount,
                    headers = table.headers,
                    onSelected = { mapping = mapping.copy(debitAmount = it) }
                )
                BankStatementColumnChoice(
                    label = "Зачисление",
                    selectedIndex = mapping.creditAmount,
                    headers = table.headers,
                    onSelected = { mapping = mapping.copy(creditAmount = it) }
                )
                BankStatementColumnChoice(
                    label = "Валюта",
                    selectedIndex = mapping.currency,
                    headers = table.headers,
                    onSelected = { mapping = mapping.copy(currency = it) }
                )
                BankStatementColumnChoice(
                    label = "Категория из выписки",
                    selectedIndex = mapping.category,
                    headers = table.headers,
                    onSelected = { mapping = mapping.copy(category = it) }
                )
                BankStatementColumnChoice(
                    label = "Тип операции",
                    selectedIndex = mapping.transactionType,
                    headers = table.headers,
                    onSelected = { mapping = mapping.copy(transactionType = it) }
                )

                if (mapping.currency == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = assumeRubWhenMissing,
                            onCheckedChange = { assumeRubWhenMissing = it }
                        )
                        Text(
                            "Подтверждаю, что все суммы в файле указаны в рублях",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                if (!mapping.hasRequiredFields) {
                    Text(
                        "Необходимо сопоставить дату, описание и хотя бы один столбец суммы.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                } else if (parsed.isFailure) {
                    Text(
                        parsed.exceptionOrNull()?.message ?: "Не удалось разобрать выписку.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Text("Результат проверки", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Новых: ${newRows.size} · Повторы/неоднозначные: ${duplicateCount} · На проверку: ${reviewCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if ((preview?.ignoredEmptyRows ?: 0) > 0) {
                        Text(
                            "Пустых строк пропущено: ${preview?.ignoredEmptyRows}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    rows.take(30).forEach { row ->
                        BankStatementPreviewRow(row)
                    }
                    if (rows.size > 30) {
                        Text(
                            "Показаны первые 30 из ${rows.size} строк. Проверка и защита от дублей выполнены для всего файла.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        "В бюджет попадут только однозначные новые операции. Повторы, неизвестные категории, сомнительные направления и некорректные строки не будут записаны.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onImport(newRows) },
                enabled = newRows.isNotEmpty()
            ) {
                Text("Импортировать ${newRows.size}")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

@Composable
private fun BankStatementColumnChoice(
    label: String,
    selectedIndex: Int?,
    headers: List<String>,
    required: Boolean = false,
    onSelected: (Int?) -> Unit
) {
    var expanded by remember(label, headers) { mutableStateOf(false) }
    val selectedName = selectedIndex?.let(headers::getOrNull) ?: "Не выбрано"
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            if (required) "$label · обязательно" else label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    selectedName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text("Не выбрано") },
                    onClick = {
                        onSelected(null)
                        expanded = false
                    }
                )
                headers.forEachIndexed { index, header ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (header.isBlank()) "Столбец ${index + 1} (без названия)"
                                else "${index + 1}. $header",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        onClick = {
                            onSelected(index)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun BankStatementPreviewRow(row: BankStatementParsedRow) {
    val statusText = when {
        row.duplicateStatus == BankStatementDuplicateStatus.EXISTING -> "Повтор"
        row.duplicateStatus == BankStatementDuplicateStatus.AMBIGUOUS -> "Возможный повтор"
        row.status == BankStatementRowStatus.READY -> "Готово к импорту"
        row.status == BankStatementRowStatus.INVALID -> "Некорректная строка"
        else -> "Нужна проверка"
    }
    val directionText = when (row.direction) {
        BankStatementDirection.EXPENSE -> "Расход"
        BankStatementDirection.INCOME -> "Доход"
        BankStatementDirection.REVIEW -> "Направление не определено"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(row.description.ifBlank { "Без описания" }, fontWeight = FontWeight.SemiBold)
            Text(
                statusText,
                style = MaterialTheme.typography.labelSmall,
                color = if (
                    row.status == BankStatementRowStatus.READY &&
                    row.duplicateStatus == BankStatementDuplicateStatus.NEW
                ) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "${row.dateIso ?: "Дата не определена"} · $directionText · ${row.amountMinorUnits?.let(::formatStatementMoney) ?: "Сумма не определена"}",
                style = MaterialTheme.typography.bodySmall
            )
            row.secondaryAmountMinorUnits?.let { second ->
                Text(
                    "Второе значение столбца: ${formatStatementMoney(second)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            row.categorySuggestion?.let {
                Text("Категория: $it", style = MaterialTheme.typography.bodySmall)
            }
            if (row.reviewReasons.isNotEmpty()) {
                Text(
                    row.reviewReasons.joinToString { statementReasonLabel(it) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

private fun formatStatementMoney(minorUnits: Long): String =
    Money(minorUnits).toBigDecimalRubles().toPlainString().replace('.', ',') + " ₽"

private fun statementReasonLabel(reason: String): String = when {
    reason == "CURRENCY_ASSUMED_RUB" -> "валюта не указана"
    reason == "CATEGORY_NOT_RECOGNIZED" -> "категория не определена"
    reason == "BOTH_DEBIT_AND_CREDIT_PRESENT" -> "одновременно заполнены списание и зачисление"
    reason == "POSSIBLE_TRANSFER_REQUIRES_DIRECTION_REVIEW" -> "возможен перевод между счетами"
    reason == "DEBIT_COLUMN_HAS_NEGATIVE_SIGN" -> "указан отрицательный знак в столбце списания"
    reason == "CREDIT_COLUMN_HAS_NEGATIVE_SIGN" -> "указан отрицательный знак в столбце зачисления"
    reason == "TRANSACTION_TYPE_DIRECTION_AMBIGUOUS" -> "тип операции содержит противоречивое направление"
    reason == "TRANSACTION_TYPE_CONFLICTS_WITH_AMOUNT_DIRECTION" -> "тип операции противоречит знаку или столбцу суммы"
    else -> reason
}
