package ru.scooblydoon.thunbudget

/**
 * One-time compatibility conversion from the old allocation model.
 *
 * Before version 1.3.80, "Резервные средства" was a read-only system remainder
 * rather than a user-assigned share. Its stored percentage therefore belongs
 * to the new virtual unallocated pool, not to the manual protected reserve.
 */
internal object BudgetAllocationModelMigration {
    const val PREFERENCE_KEY = "allocation_unallocated_buffer_migration_v1"

    fun migrateCategories(categories: List<BudgetCategory>): List<BudgetCategory> =
        categories.map { category ->
            if (isLegacyReserve(category.name)) category.copy(percent = 0.0) else category
        }

    fun migrateManualAllocationSnapshot(categories: List<BudgetCategory>?): List<BudgetCategory>? =
        categories?.let(::migrateCategories)

    fun migratePeriodPlans(
        plans: Map<Pair<String, String>, Map<String, Double>>
    ): Map<Pair<String, String>, Map<String, Double>> =
        plans.mapValues { (_, shares) ->
            shares.mapValues { (name, percent) ->
                if (isLegacyReserve(name)) 0.0 else percent
            }
        }

    fun migrateTransfers(
        transfers: List<AppliedBudgetRedistributionTransfer>
    ): List<AppliedBudgetRedistributionTransfer> =
        transfers.map { transfer ->
            transfer.copy(
                fromCategory = transfer.fromCategory.takeUnless(::isLegacyReserve)
                    ?: BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
                toCategory = transfer.toCategory.takeUnless(::isLegacyReserve)
                    ?: BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY
            )
        }

    fun requireNoVirtualCategoryCollision(categories: List<BudgetCategory>) {
        require(categories.none {
            it.name.trim().equals(
                BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
                ignoreCase = true
            )
        }) {
            "Название «Нераспределённые средства» зарезервировано для системного буфера. Переименуй одноимённую пользовательскую категорию перед обновлением."
        }
    }

    private fun isLegacyReserve(name: String): Boolean =
        name.trim().equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
}
