package ru.scooblydoon.thunbudget

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises the repository against an actual SQLite-backed Room database.
 * This is intentionally separate from the final Pixel 8 acceptance test.
 */
@RunWith(AndroidJUnit4::class)
class RoomBudgetRepositoryRoomIntegrationTest {

    @Test
    fun replacesAndReadsAllDomainCollectionsWithoutLosingMoneyOrPeriodState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            repository.saveBudgetSettings(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 5_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-09",
                    currentPeriodEndIso = "2026-11-23",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = true,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )

            repository.replaceExpenses(
                listOf(
                    Expense(101L, "Продукты", "Продукты", 0.1 + 0.2, "2026-11-10"),
                    Expense(102L, "Проезд", "Транспорт", 15.55, "2026-11-11")
                )
            )
            repository.replaceIncomeEntries(
                listOf(
                    IncomeEntry(
                        id = "income-101",
                        title = "Зарплата",
                        amount = 50_000.0,
                        date = "2026-11-10",
                        periodStart = "2026-11-09",
                        periodEnd = "2026-11-23"
                    ),
                    IncomeEntry(
                        id = "income-102",
                        title = "Дополнительный доход",
                        amount = 1_250.75,
                        date = "2026-11-12",
                        periodStart = "2026-11-09",
                        periodEnd = "2026-11-23",
                        isAdditional = true
                    )
                )
            )
            repository.replaceCategories(
                listOf(
                    BudgetCategory("Продукты", 25.0, false),
                    BudgetCategory("Транспорт", 10.0, true),
                    BudgetCategory("Резерв", 65.0, false)
                )
            )
            repository.replaceReportingPeriodCategoryPlans(
                mapOf(
                    ("2026-11-09" to "2026-11-23") to
                        mapOf("Продукты" to 25.0, "Транспорт" to 10.0, "Резерв" to 65.0)
                )
            )
            repository.replaceRecurringPayments(
                listOf(
                    RecurringPayment(
                        id = "rent-101",
                        title = "Аренда",
                        amount = 25_000.0,
                        category = "Жильё",
                        dayOfMonth = 10,
                        active = true,
                        completedMonths = setOf("2026-10", "2026-11")
                    )
                )
            )
            repository.replaceFlexiblePeriods(
                listOf(
                    FlexiblePeriodDefinition(
                        id = "first-half",
                        name = "Первая половина",
                        start = LocalDate.parse("2026-11-01"),
                        end = LocalDate.parse("2026-11-15")
                    ),
                    FlexiblePeriodDefinition(
                        id = "second-half",
                        name = "Вторая половина",
                        start = LocalDate.parse("2026-11-16"),
                        end = LocalDate.parse("2026-11-30")
                    )
                )
            )
            repository.replaceManualCategoryAllocations(emptyList())
            repository.replaceBudgetRedistributionTransfers(
                listOf(
                    AppliedBudgetRedistributionTransfer(
                        periodStart = LocalDate.parse("2026-11-09"),
                        periodEnd = LocalDate.parse("2026-11-23"),
                        fromCategory = "Транспорт",
                        toCategory = "Продукты",
                        amount = 10.30,
                        proposalFingerprint = "a".repeat(64),
                        appliedAt = "2026-11-15T12:00:00Z"
                    )
                )
            )

            val snapshot = repository.readSnapshot()
            val domain = repository.readDomainSnapshot()

            assertEquals(2, snapshot.expenses.size)
            assertEquals(30L, snapshot.expenses.single { it.id == 101L }.amountMinorUnits)
            assertEquals(51_250_75L, snapshot.incomeEntries.sumOf { it.amountMinorUnits })
            assertEquals(2, snapshot.periodCategoryPlans.size)
            assertEquals(2, snapshot.recurringPaymentCompletions.size)
            assertEquals(true, snapshot.budgetSettings?.manualCategoryAllocationSnapshotPresent)
            assertTrue(snapshot.manualCategoryAllocations.isEmpty())
            assertEquals(emptyList<BudgetCategory>(), domain.manualCategoryAllocations)
            assertEquals(2, domain.incomeEntries.size)
            assertEquals(setOf("2026-10", "2026-11"), domain.recurringPayments.single().completedMonths)
            assertEquals(10_30L, snapshot.budgetRedistributionTransfers.single().amountMinorUnits)
            assertEquals(30L, repository.categoryExpenseMinorUnits("Продукты"))
            assertEquals(5_125_075L, repository.periodIncomeMinorUnits("2026-11-09", "2026-11-23"))

            // A missing manual snapshot is different from a deliberately empty one.
            repository.replaceManualCategoryAllocations(null)
            val afterClear = repository.readDomainSnapshot()
            assertNull(afterClear.manualCategoryAllocations)
            assertEquals(false, afterClear.budgetSettings?.manualCategoryAllocationSnapshotPresent)

            // Child confirmation rows are removed before their payment template.
            repository.replaceRecurringPayments(emptyList())
            assertTrue(repository.readSnapshot().recurringPaymentCompletions.isEmpty())
        } finally {
            database.close()
        }
    }

    @Test
    fun replacementRemovesRowsThatWereDeletedInTheLegacyCollection() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            repository.replaceExpenses(
                listOf(
                    Expense(1L, "Первый", "Продукты", 100.0, "2026-11-01"),
                    Expense(2L, "Второй", "Продукты", 200.0, "2026-11-02")
                )
            )
            repository.replaceExpenses(
                listOf(Expense(2L, "Второй", "Продукты", 200.0, "2026-11-02"))
            )

            val expenses = repository.readSnapshot().expenses
            assertEquals(1, expenses.size)
            assertEquals(2L, expenses.single().id)
        } finally {
            database.close()
        }
    }
    @Test
    fun refusesDomainReadsAndWritesUntilTheMigrationMarkerIsCommitted() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            val repository = RoomBudgetRepository(database)
            assertFalse(repository.isMigrationComplete())

            try {
                repository.readDomainSnapshot()
                throw AssertionError("Room domain reads must be blocked before migration.")
            } catch (_: IllegalStateException) {
                // Expected: the production repository must not expose an empty Room database.
            }

            try {
                repository.replaceExpenses(
                    listOf(Expense(9L, "Проверка", "Продукты", 100.0, "2026-11-01"))
                )
                throw AssertionError("Room domain writes must be blocked before migration.")
            } catch (_: IllegalStateException) {
                // Expected: normal writes must wait until the source data import is marked.
            }

            assertTrue(repository.readSnapshot().expenses.isEmpty())
            assertTrue(database.legacyMigrationMarkerDao().getAll().isEmpty())
        } finally {
            database.close()
        }
    }

    private fun migrationMarker() = LegacyMigrationMarkerEntity(
        migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
        sourceFingerprint = "b".repeat(64),
        completedAtEpochMillis = 1234L
    )

}
