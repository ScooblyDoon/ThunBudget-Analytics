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
    const val CATCH_ALL_PROTECTION_MIGRATION_KEY = "catch_all_category_protection_migration_v1"

    data class CatchAllCategoryMigrationResult(
        val categories: List<BudgetCategory>,
        val manualCategoryAllocations: List<BudgetCategory>?,
        val renamedNames: Map<String, String>
    ) {
        val changed: Boolean
            get() = categoriesChanged || manualAllocationsChanged

        private val categoriesChanged: Boolean = categories != originalCategories
        private val manualAllocationsChanged: Boolean =
            manualCategoryAllocations != originalManualCategoryAllocations

        internal companion object {
            fun create(
                originalCategories: List<BudgetCategory>,
                categories: List<BudgetCategory>,
                originalManualCategoryAllocations: List<BudgetCategory>?,
                manualCategoryAllocations: List<BudgetCategory>?,
                renamedNames: Map<String, String>
            ) = CatchAllCategoryMigrationResult(
                categories = categories,
                manualCategoryAllocations = manualCategoryAllocations,
                renamedNames = renamedNames
            ).also {
                it.originalCategories = originalCategories
                it.originalManualCategoryAllocations = originalManualCategoryAllocations
            }
        }

        private var originalCategories: List<BudgetCategory> = emptyList()
        private var originalManualCategoryAllocations: List<BudgetCategory>? = null
    }

    /**
     * One-time repair of the old hard-coded "Другое" protection.
     *
     * The old bootstrap also recreated a deleted "Другое" category at every
     * process start. This migration renames "Прочее" only when it is still
     * present and no "Другое" category exists. It never creates a new category.
     */
    fun migrateLegacyCatchAllCategoryProtection(
        categories: List<BudgetCategory>,
        manualCategoryAllocations: List<BudgetCategory>?
    ): CatchAllCategoryMigrationResult {
        val hasOther = categories.any { it.name.trim().equals("Другое", ignoreCase = true) }
        val legacyCatchAll = if (hasOther) null else categories.firstOrNull {
            it.name.trim().equals("Прочее", ignoreCase = true)
        }
        val renamedNames = legacyCatchAll?.let { mapOf(it.name to "Другое") } ?: emptyMap()

        fun migrateRows(rows: List<BudgetCategory>): List<BudgetCategory> =
            rows.map { category ->
                val rename = legacyCatchAll != null &&
                    category.name.trim().equals(legacyCatchAll.name, ignoreCase = true)
                val targetName = if (rename) "Другое" else category.name
                val isCatchAll = targetName.trim().equals("Другое", ignoreCase = true)
                if (rename || (isCatchAll && category.protectedFromRedistribution == true)) {
                    category.copy(
                        name = targetName,
                        protectedFromRedistribution = if (isCatchAll) false else category.protectedFromRedistribution
                    )
                } else category
            }

        val migratedCategories = migrateRows(categories)
        val migratedManual = manualCategoryAllocations?.let(::migrateRows)
        return CatchAllCategoryMigrationResult.create(
            originalCategories = categories,
            categories = migratedCategories,
            originalManualCategoryAllocations = manualCategoryAllocations,
            manualCategoryAllocations = migratedManual,
            renamedNames = renamedNames
        )
    }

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
