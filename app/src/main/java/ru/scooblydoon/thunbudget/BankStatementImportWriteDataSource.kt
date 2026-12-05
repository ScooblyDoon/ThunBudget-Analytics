package ru.scooblydoon.thunbudget

import android.content.Context
import java.time.LocalDate

internal data class BankStatementImportWriteResult(
    val snapshot: BudgetScreenDataSnapshot,
    val importedExpenses: Int,
    val importedIncomeEntries: Int,
    val duplicatesSkipped: Int,
    val reviewRowsSkipped: Int
) {
    val importedCount: Int
        get() = importedExpenses + importedIncomeEntries
}

/**
 * Persists a user-confirmed bank-statement import through the active Room
 * repository. Expenses and income entries are appended in one verified
 * transaction; no existing ledger row or budget category is replaced.
 */
internal class RoomBankStatementImportWriteDataSource(
    context: Context,
    private val provider: RoomBudgetRepositoryProvider
) {
    private val undoWriter = RoomActionUndoWriter(context.applicationContext)

    suspend fun import(
        parsedRows: List<BankStatementParsedRow>,
        firstPeriodStartDay: Int,
        firstPeriodEndDay: Int
    ): BankStatementImportWriteResult = provider.withWriteRepository { repository ->
        require(firstPeriodStartDay in 1..31)
        require(firstPeriodEndDay in firstPeriodStartDay..31)
        require(parsedRows.isNotEmpty()) { "В выписке нет строк для импорта." }

        val before = repository.readDomainSnapshot()
        val existingOperations = buildList {
            before.expenses.forEach { expense ->
                add(
                    BankStatementExistingOperation(
                        dateIso = expense.date,
                        description = expense.title,
                        amountMinorUnits = Money.fromLegacyRubles(expense.amount).minorUnits,
                        direction = BankStatementDirection.EXPENSE
                    )
                )
            }
            before.incomeEntries
                .filterNot { it.isLegacyAggregate || it.isCarryover }
                .forEach { entry ->
                    add(
                        BankStatementExistingOperation(
                            dateIso = entry.date,
                            description = entry.title,
                            amountMinorUnits = Money.fromLegacyRubles(entry.amount).minorUnits,
                            direction = BankStatementDirection.INCOME
                        )
                    )
                }
        }

        // Re-run duplicate classification against the live Room snapshot. The
        // dialog preview is informative only; it is not the final write gate.
        val readyRows = parsedRows.filter { it.status == BankStatementRowStatus.READY }
        val classifiedRows = BankStatementDuplicateDetector.classify(
            readyRows,
            existingOperations
        )
        val candidates = classifiedRows.filter {
            it.status == BankStatementRowStatus.READY &&
                it.duplicateStatus == BankStatementDuplicateStatus.NEW
        }
        val duplicatesSkipped = classifiedRows.count {
            it.duplicateStatus == BankStatementDuplicateStatus.EXISTING ||
                it.duplicateStatus == BankStatementDuplicateStatus.AMBIGUOUS
        }
        val reviewRowsSkipped = parsedRows.count {
            it.status != BankStatementRowStatus.READY
        }

        if (candidates.isEmpty()) {
            return@withWriteRepository BankStatementImportWriteResult(
                snapshot = BudgetScreenDataMapper.fromRoom(before),
                importedExpenses = 0,
                importedIncomeEntries = 0,
                duplicatesSkipped = duplicatesSkipped,
                reviewRowsSkipped = reviewRowsSkipped
            )
        }

        val existingExpenseIds = before.expenses.mapTo(mutableSetOf()) { it.id }
        var nextExpenseId = maxOf(
            System.currentTimeMillis(),
            Math.addExact(before.expenses.maxOfOrNull { it.id } ?: 0L, 1L)
        )
        val newExpenses = mutableListOf<Expense>()
        val newIncomeEntries = mutableListOf<IncomeEntry>()
        val incomeIds = before.incomeEntries.mapTo(mutableSetOf()) { it.id }

        candidates.forEach { row ->
            val date = requireNotNull(row.dateIso) {
                "У подтверждаемой операции отсутствует дата."
            }
            LocalDate.parse(date)
            val amountMinorUnits = requireNotNull(row.amountMinorUnits) {
                "У подтверждаемой операции отсутствует сумма."
            }
            require(amountMinorUnits > 0L) {
                "Сумма банковской операции должна быть положительной."
            }
            val title = row.description.trim()
            require(title.isNotBlank()) {
                "У подтверждаемой операции отсутствует описание."
            }

            when (row.direction) {
                BankStatementDirection.EXPENSE -> {
                    val suggestedCategory = requireNotNull(row.categorySuggestion) {
                        "Для расхода не определена категория."
                    }
                    val actualCategory = before.categories.firstOrNull {
                        it.name.equals(suggestedCategory, ignoreCase = true)
                    }?.name ?: error(
                        "Категория «$suggestedCategory» больше не существует. Обнови предпросмотр."
                    )
                    val id = nextExpenseId
                    check(existingExpenseIds.add(id)) {
                        "Повторился идентификатор расхода. Импорт остановлен."
                    }
                    nextExpenseId = Math.addExact(nextExpenseId, 1L)
                    newExpenses += Expense(
                        id = id,
                        title = title,
                        category = actualCategory,
                        amount = Money(amountMinorUnits).toLegacyRubles(),
                        date = date
                    )
                }

                BankStatementDirection.INCOME -> {
                    val fingerprint = BankStatementDuplicateDetector.fingerprint(
                        dateIso = date,
                        description = title,
                        amountMinorUnits = amountMinorUnits,
                        direction = BankStatementDirection.INCOME
                    )
                    val id = "bank-statement-$fingerprint"
                    check(incomeIds.add(id)) {
                        "Такая запись дохода уже существует. Обнови предпросмотр."
                    }
                    val reportingPeriod = ReportingPeriodCalculator.periodFor(
                        date = LocalDate.parse(date),
                        firstStartDay = firstPeriodStartDay,
                        firstEndDay = firstPeriodEndDay
                    )
                    newIncomeEntries += IncomeEntry(
                        id = id,
                        title = title,
                        amount = Money(amountMinorUnits).toLegacyRubles(),
                        date = date,
                        periodStart = reportingPeriod.start.toString(),
                        periodEnd = reportingPeriod.end.toString(),
                        isAdditional = true
                    )
                }

                BankStatementDirection.REVIEW -> error(
                    "Неоднозначное направление операции нельзя импортировать автоматически."
                )
            }
        }

        // Capture the exact pre-import Room state for the one-shot Undo action.
        // If this durable snapshot cannot be created, the financial transaction
        // is not attempted.
        undoWriter.save(repository.readSnapshot())

        val updated = repository.updateDomainSnapshot { current ->
            check(current == before) {
                "Данные бюджета изменились во время импорта. Обнови предпросмотр и повтори."
            }
            current.copy(
                expenses = (current.expenses + newExpenses)
                    .sortedWith(compareByDescending<Expense> { it.date }.thenByDescending { it.id }),
                incomeEntries = (current.incomeEntries + newIncomeEntries)
                    .sortedWith(compareByDescending<IncomeEntry> { it.date }.thenBy { it.id })
            )
        }

        BankStatementImportWriteResult(
            snapshot = BudgetScreenDataMapper.fromRoom(updated),
            importedExpenses = newExpenses.size,
            importedIncomeEntries = newIncomeEntries.size,
            duplicatesSkipped = duplicatesSkipped,
            reviewRowsSkipped = reviewRowsSkipped
        )
    }
}
