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
        currentPeriodEnd: String?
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
        currentPeriodEnd: String?
    ): CategoryWriteResult = withContext(Dispatchers.IO) {
        val warning = store.saveCategoryConfigurationAtomically(
            items = categories,
            renamedNames = renamedNames,
            planStart = currentPeriodStart,
            planEnd = currentPeriodEnd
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
        currentPeriodEnd: String?
    ): CategoryWriteResult = provider.withReadyRepository { repository ->
        val snapshot = repository.saveCategoryConfiguration(
            items = categories,
            renamedNames = renamedNames,
            currentPeriodStart = currentPeriodStart,
            currentPeriodEnd = currentPeriodEnd
        )
        CategoryWriteResult(BudgetScreenDataMapper.fromRoom(snapshot))
    }
}
