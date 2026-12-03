package ru.scooblydoon.thunbudget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class IncomeWriteResult(
    val snapshot: BudgetScreenDataSnapshot,
    val backupWarning: String? = null
)

internal interface IncomeWriteDataSource {
    suspend fun add(
        title: String,
        amount: Double,
        date: String,
        start: String,
        end: String,
        isAdditional: Boolean = false,
        stableId: String? = null
    ): IncomeWriteResult

    suspend fun update(entry: IncomeEntry): IncomeWriteResult
    suspend fun delete(id: String): IncomeWriteResult
    suspend fun setPeriodTotal(start: String, end: String, amount: Double): IncomeWriteResult
    suspend fun addCarryover(expense: Expense, entry: IncomeEntry): IncomeWriteResult
}

/** Active implementation. Each operation commits its related legacy keys together on IO. */
internal class SharedPreferencesIncomeWriteDataSource(
    private val store: BudgetStore
) : IncomeWriteDataSource {
    private suspend fun result(backupWarning: String?): IncomeWriteResult {
        val snapshot = SharedPreferencesBudgetScreenDataSource(store).load()
        return IncomeWriteResult(snapshot, backupWarning)
    }

    override suspend fun add(
        title: String,
        amount: Double,
        date: String,
        start: String,
        end: String,
        isAdditional: Boolean,
        stableId: String?
    ): IncomeWriteResult = withContext(Dispatchers.IO) {
        result(
            store.addIncomeEntryAtomically(
                title, amount, date, start, end,
                isAdditional = isAdditional,
                entryId = stableId
            )
        )
    }

    override suspend fun update(entry: IncomeEntry): IncomeWriteResult = withContext(Dispatchers.IO) {
        result(store.updateIncomeEntryAtomically(entry))
    }

    override suspend fun delete(id: String): IncomeWriteResult = withContext(Dispatchers.IO) {
        result(store.deleteIncomeEntryAtomically(id))
    }

    override suspend fun setPeriodTotal(
        start: String,
        end: String,
        amount: Double
    ): IncomeWriteResult = withContext(Dispatchers.IO) {
        result(store.setPeriodIncomeTotalAtomically(start, end, amount))
    }

    override suspend fun addCarryover(expense: Expense, entry: IncomeEntry): IncomeWriteResult =
        withContext(Dispatchers.IO) {
            result(store.addCarryoverAtomically(expense, entry))
        }
}

/** Future Room implementation. All operations remain behind the verified migration gate. */
internal class RoomIncomeWriteDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : IncomeWriteDataSource {
    private suspend fun result(
        repository: RoomBudgetRepository,
        backupWarning: String? = null
    ): IncomeWriteResult = IncomeWriteResult(
        BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot()),
        backupWarning
    )

    override suspend fun add(
        title: String,
        amount: Double,
        date: String,
        start: String,
        end: String,
        isAdditional: Boolean,
        stableId: String?
    ): IncomeWriteResult = provider.withWriteRepository { repository ->
        repository.addIncomeEntry(
            IncomeEntry(
                id = stableId?.takeIf(String::isNotBlank) ?: java.util.UUID.randomUUID().toString(),
                title = title,
                amount = amount,
                date = date,
                periodStart = start,
                periodEnd = end,
                isAdditional = isAdditional
            )
        )
        result(repository)
    }

    override suspend fun update(entry: IncomeEntry): IncomeWriteResult =
        provider.withWriteRepository { repository ->
            check(repository.updateIncomeEntry(entry)) { "Запись дохода не найдена." }
            result(repository)
        }

    override suspend fun delete(id: String): IncomeWriteResult =
        provider.withWriteRepository { repository ->
            check(repository.deleteIncomeEntry(id)) { "Запись дохода не найдена." }
            result(repository)
        }

    override suspend fun setPeriodTotal(
        start: String,
        end: String,
        amount: Double
    ): IncomeWriteResult = provider.withWriteRepository { repository ->
        repository.setPeriodIncomeTotal(start, end, amount)
        result(repository)
    }

    override suspend fun addCarryover(expense: Expense, entry: IncomeEntry): IncomeWriteResult =
        provider.withWriteRepository { repository ->
            repository.addCarryover(expense, entry)
            result(repository)
        }
}
