package ru.scooblydoon.thunbudget

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Complete structured budget settings carried in one configuration write.
 * Nullable period bounds mean "unset"; the two bounds must always be set or cleared together.
 */
internal data class BudgetSettingsMutation(
    val monthlyIncome: Double,
    val savingsGoalPercent: Double,
    val reportingFirstStartDay: Int,
    val reportingFirstEndDay: Int,
    val currentPeriodStart: String?,
    val currentPeriodEnd: String?,
    val selectedReportingPeriod: Int?,
    val autoRedistributionEnabled: Boolean,
    val analyticsAutoAllocationEnabled: Boolean
) {
    fun validate() {
        require(monthlyIncome.isFinite() && monthlyIncome > 0.0) {
            "Базовый месячный доход должен быть положительной суммой."
        }
        require(savingsGoalPercent.isFinite() && savingsGoalPercent in 0.0..100.0) {
            "Цель накоплений должна находиться в диапазоне 0–100%."
        }
        require(reportingFirstStartDay in 1..31 && reportingFirstEndDay in reportingFirstStartDay..31) {
            "Некорректные границы отчётного окна."
        }
        require((currentPeriodStart == null) == (currentPeriodEnd == null)) {
            "Границы текущего отчётного периода должны быть заданы одновременно."
        }
        if (currentPeriodStart != null && currentPeriodEnd != null) {
            val start = java.time.LocalDate.parse(currentPeriodStart)
            val end = java.time.LocalDate.parse(currentPeriodEnd)
            require(!end.isBefore(start)) { "Окончание отчётного периода раньше его начала." }
        }
        require(selectedReportingPeriod == null || selectedReportingPeriod in -1..1) {
            "Некорректный индекс выбранного отчётного периода."
        }
    }
}

internal data class CategoryWriteResult(
    val snapshot: BudgetScreenDataSnapshot,
    val backupWarning: String? = null
)

internal interface CategoryWriteDataSource {
    /** One-time conversion from the old automatic reserve remainder model. */
    suspend fun migrateLegacyAutomaticReserveToVirtualBuffer()

    suspend fun save(
        categories: List<BudgetCategory>,
        renamedNames: Map<String, String>,
        currentPeriodStart: String?,
        currentPeriodEnd: String?,
        manualAllocationSnapshot: List<BudgetCategory>? = null,
        budgetSettings: BudgetSettingsMutation? = null,
        preserveExactShares: Boolean = false,
        expenseCollectionOverride: List<Expense>? = null
    ): CategoryWriteResult
}

/** Active implementation. A category rename updates all affected legacy collections in one commit. */
internal class SharedPreferencesCategoryWriteDataSource(
    private val store: BudgetStore
) : CategoryWriteDataSource {
    override suspend fun migrateLegacyAutomaticReserveToVirtualBuffer() = withContext(Dispatchers.IO) {
        store.migrateLegacyAutomaticReserveToVirtualBuffer()
        Unit
    }

    override suspend fun save(
        categories: List<BudgetCategory>,
        renamedNames: Map<String, String>,
        currentPeriodStart: String?,
        currentPeriodEnd: String?,
        manualAllocationSnapshot: List<BudgetCategory>?,
        budgetSettings: BudgetSettingsMutation?,
        preserveExactShares: Boolean,
        expenseCollectionOverride: List<Expense>?
    ): CategoryWriteResult = withContext(Dispatchers.IO) {
        val warning = store.saveCategoryConfigurationAtomically(
            items = categories,
            renamedNames = renamedNames,
            planStart = currentPeriodStart,
            planEnd = currentPeriodEnd,
            manualAllocationSnapshot = manualAllocationSnapshot,
            budgetSettings = budgetSettings,
            preserveExactShares = preserveExactShares,
            expensesOverride = expenseCollectionOverride
        )
        CategoryWriteResult(
            snapshot = SharedPreferencesBudgetScreenDataSource(store).load(),
            backupWarning = warning
        )
    }
}

/** Future Room implementation. Configuration and every renamed reference share one DB transaction. */
internal class RoomCategoryWriteDataSource(
    private val provider: RoomBudgetRepositoryProvider,
    private val migrationPreferences: SharedPreferences
) : CategoryWriteDataSource {
    override suspend fun migrateLegacyAutomaticReserveToVirtualBuffer() = withContext(Dispatchers.IO) {
        val marker = BudgetAllocationModelMigration.PREFERENCE_KEY
        if (!migrationPreferences.getBoolean(marker, false)) {
            provider.withWriteRepository(recordUndoSnapshot = false) { repository ->
                repository.migrateLegacyAutomaticReserveToVirtualBuffer()
            }
            check(migrationPreferences.edit().putBoolean(marker, true).commit()) {
                "Изменения внесены, но маркер преобразования модели бюджета не сохранён."
            }
        }
        Unit
    }

    override suspend fun save(
        categories: List<BudgetCategory>,
        renamedNames: Map<String, String>,
        currentPeriodStart: String?,
        currentPeriodEnd: String?,
        manualAllocationSnapshot: List<BudgetCategory>?,
        budgetSettings: BudgetSettingsMutation?,
        preserveExactShares: Boolean,
        expenseCollectionOverride: List<Expense>?
    ): CategoryWriteResult = provider.withWriteRepository { repository ->
        val snapshot = repository.saveCategoryConfiguration(
            items = categories,
            renamedNames = renamedNames,
            currentPeriodStart = currentPeriodStart,
            currentPeriodEnd = currentPeriodEnd,
            manualAllocationSnapshot = manualAllocationSnapshot,
            budgetSettings = budgetSettings,
            preserveExactShares = preserveExactShares,
            expensesOverride = expenseCollectionOverride
        )
        CategoryWriteResult(BudgetScreenDataMapper.fromRoom(snapshot))
    }
}
