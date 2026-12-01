package ru.scooblydoon.thunbudget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CategoryWriteResult(
    val snapshot: BudgetScreenDataSnapshot,
    val backupWarning: String? = null
)

internal interface CategoryWriteDataSource {
    suspend fun save(
        categories: List<BudgetCategory>,
        renamedNames: Map<String, String>,
        currentPeriodStart: String?,
        currentPeriodEnd: String?,
        manualAllocationSnapshot: List<BudgetCategory>? = null
    ): CategoryWriteResult
}

/** Active implementation. A category rename updates all affected legacy collections in one commit. */
internal class SharedPreferencesCategoryWriteDataSource(
    private val store: BudgetStore
) : CategoryWriteDataSource {
    override suspend fun save(
        categories: List<BudgetCategory>,
        renamedNames: Map<String, String>,
        currentPeriodStart: String?,
        currentPeriodEnd: String?,
        manualAllocationSnapshot: List<BudgetCategory>?
    ): CategoryWriteResult = withContext(Dispatchers.IO) {
        val warning = store.saveCategoryConfigurationAtomically(
            items = categories,
            renamedNames = renamedNames,
            planStart = currentPeriodStart,
            planEnd = currentPeriodEnd,
            manualAllocationSnapshot = manualAllocationSnapshot
        )
        CategoryWriteResult(
            snapshot = SharedPreferencesBudgetScreenDataSource(store).load(),
            backupWarning = warning
        )
    }
}

/** Future Room implementation. Configuration and every renamed reference share one DB transaction. */
internal class RoomCategoryWriteDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : CategoryWriteDataSource {
    override suspend fun save(
        categories: List<BudgetCategory>,
        renamedNames: Map<String, String>,
        currentPeriodStart: String?,
        currentPeriodEnd: String?,
        manualAllocationSnapshot: List<BudgetCategory>?
    ): CategoryWriteResult = provider.withReadyRepository { repository ->
        val snapshot = repository.saveCategoryConfiguration(
            items = categories,
            renamedNames = renamedNames,
            currentPeriodStart = currentPeriodStart,
            currentPeriodEnd = currentPeriodEnd,
            manualAllocationSnapshot = manualAllocationSnapshot
        )
        CategoryWriteResult(BudgetScreenDataMapper.fromRoom(snapshot))
    }
}
