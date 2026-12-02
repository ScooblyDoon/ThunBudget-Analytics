package ru.scooblydoon.thunbudget

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Suspend boundary for replacing the expense ledger. The returned screen snapshot
 * includes income rows reconciled with any linked carryover expenses.
 */
internal interface ExpenseWriteDataSource {
    suspend fun save(items: List<Expense>): BudgetScreenDataSnapshot
}

/** Active legacy adapter; BudgetStore retains its validation and automatic backup behavior. */
internal class SharedPreferencesExpenseWriteDataSource(
    private val store: BudgetStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ExpenseWriteDataSource {
    override suspend fun save(items: List<Expense>): BudgetScreenDataSnapshot =
        withContext(ioDispatcher) {
            store.saveExpenses(items)
            SharedPreferencesBudgetScreenDataSource(store).load()
        }
}

/** Future Room adapter; repository access remains behind the verified migration gate. */
internal class RoomExpenseWriteDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : ExpenseWriteDataSource {
    override suspend fun save(items: List<Expense>): BudgetScreenDataSnapshot =
        provider.withWriteRepository { repository ->
            repository.replaceExpenses(items)
            BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
        }
}
