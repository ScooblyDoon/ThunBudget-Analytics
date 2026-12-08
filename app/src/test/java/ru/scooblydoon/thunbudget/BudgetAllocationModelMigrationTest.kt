package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetAllocationModelMigrationTest {

    @Test
    fun legacySystemReserveIsReleasedIntoVirtualPoolInEverySavedPlan() {
        val categories = listOf(
            BudgetCategory("Продукты", 25.0),
            BudgetCategory(BudgetAllocationCalculator.RESERVE_CATEGORY, 45.0),
            BudgetCategory("Транспорт", 30.0)
        )
        val manual = BudgetAllocationModelMigration.migrateManualAllocationSnapshot(categories)
        val history = BudgetAllocationModelMigration.migratePeriodPlans(
            mapOf(
                ("2026-11-09" to "2026-11-24") to mapOf(
                    "Продукты" to 25.0,
                    BudgetAllocationCalculator.RESERVE_CATEGORY to 45.0,
                    "Транспорт" to 30.0
                )
            )
        )
        val migrated = BudgetAllocationModelMigration.migrateCategories(categories)

        assertEquals(0.0, migrated.single {
            it.name == BudgetAllocationCalculator.RESERVE_CATEGORY
        }.percent, 0.0001)
        assertEquals(0.0, manual!!.single {
            it.name == BudgetAllocationCalculator.RESERVE_CATEGORY
        }.percent, 0.0001)
        val historyShares = history.values.single()
        assertEquals(0.0, historyShares[BudgetAllocationCalculator.RESERVE_CATEGORY]!!, 0.0001)
        assertEquals(45.0, BudgetAllocationCalculator.reservePercent(
            migrated.map { it.percent }
        ), 0.0001)
    }

    @Test
    fun legacyRedistributionLedgerMovesReserveEntriesToVirtualBufferWithoutChangingAmounts() {
        val original = AppliedBudgetRedistributionTransfer(
            periodStart = LocalDate.parse("2026-11-09"),
            periodEnd = LocalDate.parse("2026-11-24"),
            fromCategory = BudgetAllocationCalculator.RESERVE_CATEGORY,
            toCategory = "Продукты",
            amount = 1250.50,
            proposalFingerprint = "a".repeat(64),
            appliedAt = "2026-11-12T10:15:30Z"
        )

        val migrated = BudgetAllocationModelMigration.migrateTransfers(listOf(original)).single()

        assertEquals(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, migrated.fromCategory)
        assertEquals(original.toCategory, migrated.toCategory)
        assertEquals(original.amount, migrated.amount, 0.0001)
        assertEquals(original.proposalFingerprint, migrated.proposalFingerprint)
        assertEquals(original.appliedAt, migrated.appliedAt)
    }

    @Test
    fun migrationIsIdempotentAndDoesNotTouchManuallyNamedOtherCategories() {
        val original = listOf(
            BudgetCategory("Непредвиденные расходы", 12.0),
            BudgetCategory(BudgetAllocationCalculator.RESERVE_CATEGORY, 8.0)
        )

        val once = BudgetAllocationModelMigration.migrateCategories(original)
        val twice = BudgetAllocationModelMigration.migrateCategories(once)

        assertEquals(once, twice)
        assertEquals(12.0, once.first().percent, 0.0001)
        assertEquals(0.0, once.last().percent, 0.0001)
        assertNull(BudgetAllocationModelMigration.migrateManualAllocationSnapshot(null))
    }

    @Test
    fun virtualPoolNameCannotBeUsedAsARealBudgetCategory() {
        val error = runCatching {
            BudgetAllocationModelMigration.requireNoVirtualCategoryCollision(
                listOf(BudgetCategory(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 5.0))
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
    }
    @Test
    fun legacyOtherCategoryProtectionIsClearedOnceInCategoriesAndManualSnapshot() {
        val categories = listOf(
            BudgetCategory("Продукты", 40.0),
            BudgetCategory("Другое", 10.0, protectedFromRedistribution = true)
        )
        val manual = listOf(
            BudgetCategory("Продукты", 40.0),
            BudgetCategory("Другое", 10.0, protectedFromRedistribution = true)
        )

        val migrated = BudgetAllocationModelMigration.migrateLegacyCatchAllCategoryProtection(
            categories,
            manual
        )

        assertEquals(false, migrated.categories.single { it.name == "Другое" }.protectedFromRedistribution)
        assertEquals(false, migrated.manualCategoryAllocations!!.single {
            it.name == "Другое"
        }.protectedFromRedistribution)
        assertTrue(migrated.renamedNames.isEmpty())
        assertTrue(migrated.changed)
    }

    @Test
    fun legacyCatchAllIsRenamedWithoutProtectionAndPreservesCategorySettings() {
        val categories = listOf(
            BudgetCategory("Прочее", 12.5, protectedFromRedistribution = true, priorityCategory = true),
            BudgetCategory("Продукты", 87.5)
        )

        val migrated = BudgetAllocationModelMigration.migrateLegacyCatchAllCategoryProtection(
            categories,
            categories
        )

        val other = migrated.categories.single { it.name == "Другое" }
        assertEquals(12.5, other.percent, 0.0001)
        assertEquals(false, other.protectedFromRedistribution)
        assertEquals(true, other.priorityCategory)
        assertEquals(mapOf("Прочее" to "Другое"), migrated.renamedNames)
        assertEquals("Другое", migrated.manualCategoryAllocations!!.first().name)
    }

    @Test
    fun deletedOrRenamedOtherCategoryIsNotRecreatedByCompatibilityMigration() {
        val categories = listOf(
            BudgetCategory("Мои расходы", 60.0),
            BudgetCategory("Продукты", 40.0)
        )

        val migrated = BudgetAllocationModelMigration.migrateLegacyCatchAllCategoryProtection(
            categories,
            null
        )

        assertEquals(categories, migrated.categories)
        assertNull(migrated.manualCategoryAllocations)
        assertTrue(migrated.renamedNames.isEmpty())
        assertEquals(false, migrated.changed)
    }

    @Test
    fun userCanExplicitlyProtectOtherCategoryAgainAfterOneTimeMigration() {
        val migrated = BudgetAllocationModelMigration.migrateLegacyCatchAllCategoryProtection(
            listOf(BudgetCategory("Другое", 10.0, protectedFromRedistribution = true)),
            null
        )
        val userChoice = migrated.categories.map {
            it.copy(protectedFromRedistribution = true)
        }

        assertEquals(true, userChoice.single().protectedFromRedistribution)
    }

    @Test
    fun catchAllMigrationLeavesCategoriesWithOtherNamesUntouched() {
        val categories = listOf(
            BudgetCategory("Накопления", 20.0, protectedFromRedistribution = true),
            BudgetCategory("Личные расходы", 30.0, protectedFromRedistribution = false),
            BudgetCategory("Транспорт", 50.0, protectedFromRedistribution = null)
        )

        val migrated = BudgetAllocationModelMigration.migrateLegacyCatchAllCategoryProtection(
            categories,
            categories
        )

        assertEquals(categories, migrated.categories)
        assertEquals(categories, migrated.manualCategoryAllocations)
        assertTrue(migrated.renamedNames.isEmpty())
        assertEquals(false, migrated.changed)
    }

}
