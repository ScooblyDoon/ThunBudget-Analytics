package ru.scooblydoon.thunbudget

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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
            assertEquals(domain, repository.toDomainSnapshot(snapshot))

            assertEquals(2, snapshot.expenses.size)
            assertEquals(30L, snapshot.expenses.single { it.id == 101L }.amountMinorUnits)
            assertEquals(51_250_75L, snapshot.incomeEntries.sumOf { it.amountMinorUnits })
            assertEquals(3, snapshot.periodCategoryPlans.size)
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
    fun flexiblePeriodReplacementVerifiesReadbackAndKeepsLastGoodSequenceOnInvalidInput() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            val validPeriods = listOf(
                FlexiblePeriodDefinition(
                    id = "part-one",
                    name = "Первая часть",
                    start = LocalDate.parse("2026-11-01"),
                    end = LocalDate.parse("2026-11-15")
                ),
                FlexiblePeriodDefinition(
                    id = "part-two",
                    name = "Вторая часть",
                    start = LocalDate.parse("2026-11-16"),
                    end = LocalDate.parse("2026-11-30")
                )
            )

            repository.replaceFlexiblePeriods(validPeriods)
            assertEquals(
                FlexiblePeriodRules.validateSequence(validPeriods),
                repository.readDomainSnapshot().flexiblePeriods
            )

            val invalidSequence = listOf(
                validPeriods.first(),
                FlexiblePeriodDefinition(
                    id = "part-two",
                    name = "Вторая часть",
                    start = LocalDate.parse("2026-11-17"),
                    end = LocalDate.parse("2026-11-30")
                )
            )
            assertTrue(runCatching {
                repository.replaceFlexiblePeriods(invalidSequence)
            }.isFailure)
            assertEquals(
                FlexiblePeriodRules.validateSequence(validPeriods),
                repository.readDomainSnapshot().flexiblePeriods
            )

            repository.replaceFlexiblePeriods(emptyList())
            assertTrue(repository.readDomainSnapshot().flexiblePeriods.isEmpty())
        } finally {
            database.close()
        }
    }


    @Test
    fun carryoverExpenseAndIncomeAreInsertedTogetherAndRejectConflictingLinks() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            val expense = Expense(
                id = 3051L,
                title = "Перенос остатка",
                category = "Перенос средств",
                amount = 12_345.67,
                date = "2026-11-23"
            )
            val income = IncomeEntry(
                id = "carryover-3051",
                title = "Перенос из предыдущего периода",
                amount = 12_345.67,
                date = "2026-11-24",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08",
                isCarryover = true,
                linkedExpenseId = 3051L
            )

            repository.addCarryover(expense, income)
            val snapshot = repository.readDomainSnapshot()
            assertEquals(listOf(expense), snapshot.expenses.filter { it.id == expense.id })
            assertEquals(listOf(income), snapshot.incomeEntries.filter { it.id == income.id })

            val conflictingIncome = income.copy(id = "carryover-3052")
            assertTrue(runCatching {
                repository.addCarryover(expense.copy(id = 3052L), conflictingIncome)
            }.isFailure)
            val afterConflict = repository.readDomainSnapshot()
            assertEquals(listOf(expense), afterConflict.expenses.filter { it.id == expense.id })
            assertEquals(listOf(income), afterConflict.incomeEntries.filter { it.id == income.id })
        } finally {
            database.close()
        }
    }


    @Test
    fun categoryConfigurationUpdatesSettingsBaselineAndImportedExpensesAtomically() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-09",
                    currentPeriodEndIso = "2026-11-23",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            val repository = RoomBudgetRepository(database)
            val categories = listOf(
                BudgetCategory("Продукты", 60.0),
                BudgetCategory("Транспорт", 40.0)
            )
            val manualBaseline = listOf(
                BudgetCategory("Продукты", 45.0),
                BudgetCategory("Транспорт", 55.0)
            )
            val importedExpense = Expense(
                id = 7601L,
                title = "Импорт из Excel",
                category = "Транспорт",
                amount = 125.50,
                date = "2026-11-18"
            )

            val updated = repository.saveCategoryConfiguration(
                items = categories,
                currentPeriodStart = "2026-11-10",
                currentPeriodEnd = "2026-11-24",
                manualAllocationSnapshot = manualBaseline,
                expensesOverride = listOf(importedExpense),
                budgetSettings = BudgetSettingsMutation(
                    monthlyIncome = 120_000.0,
                    savingsGoalPercent = 15.0,
                    reportingFirstStartDay = 10,
                    reportingFirstEndDay = 24,
                    currentPeriodStart = "2026-11-10",
                    currentPeriodEnd = "2026-11-24",
                    selectedReportingPeriod = -1,
                    autoRedistributionEnabled = true,
                    analyticsAutoAllocationEnabled = true
                )
            )

            assertEquals(
                categories,
                updated.categories.filterNot {
                    it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
                }
            )
            assertEquals(
                0.0,
                updated.categories.single {
                    it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
                }.percent,
                0.0001
            )
            assertEquals(manualBaseline, updated.manualCategoryAllocations)
            assertEquals(listOf(importedExpense), updated.expenses)
            assertEquals(12_000_000L, updated.budgetSettings?.baseIncomeMinorUnits ?: 0L)
            assertEquals(15.0, updated.budgetSettings?.savingsGoalPercent ?: -1.0, 0.0001)
            assertEquals(10, updated.budgetSettings?.reportingFirstStartDay)
            assertEquals(24, updated.budgetSettings?.reportingFirstEndDay)
            assertEquals("2026-11-10", updated.budgetSettings?.currentPeriodStartIso)
            assertEquals("2026-11-24", updated.budgetSettings?.currentPeriodEndIso)
            assertEquals(-1, updated.budgetSettings?.selectedReportingPeriod ?: 0)
            assertEquals(true, updated.budgetSettings?.autoRedistributionEnabled)
            assertEquals(true, updated.budgetSettings?.analyticsAutoAllocationEnabled)
            assertEquals(true, updated.budgetSettings?.manualCategoryAllocationSnapshotPresent)

            val exactCategories = listOf(
                BudgetCategory("Продукты", 33.0),
                BudgetCategory("Транспорт", 44.0)
            )
            val restored = repository.saveCategoryConfiguration(
                items = exactCategories,
                currentPeriodStart = "2026-11-10",
                currentPeriodEnd = "2026-11-24",
                preserveExactShares = true
            )
            assertEquals(exactCategories, restored.categories)
            assertEquals(
                exactCategories.associate { it.name to it.percent },
                restored.reportingPeriodCategoryPlans["2026-11-10" to "2026-11-24"]
            )

            // Disabling history-based period allocation restores the manual
            // baseline but must not overwrite the already saved period plan.
            val restoredBase = repository.saveCategoryConfiguration(
                items = manualBaseline,
                currentPeriodStart = null,
                currentPeriodEnd = null,
                preserveExactShares = true,
                budgetSettings = BudgetSettingsMutation(
                    monthlyIncome = 120_000.0,
                    savingsGoalPercent = 15.0,
                    reportingFirstStartDay = 10,
                    reportingFirstEndDay = 24,
                    currentPeriodStart = "2026-11-10",
                    currentPeriodEnd = "2026-11-24",
                    selectedReportingPeriod = -1,
                    autoRedistributionEnabled = true,
                    analyticsAutoAllocationEnabled = false
                )
            )
            assertEquals(manualBaseline, restoredBase.categories)
            assertEquals(false, restoredBase.budgetSettings?.analyticsAutoAllocationEnabled)
            assertEquals(
                exactCategories.associate { it.name to it.percent },
                restoredBase.reportingPeriodCategoryPlans["2026-11-10" to "2026-11-24"]
            )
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

    @Test
    fun updatesRelatedDomainCollectionsAtomicallyAndKeepsMigrationMarker() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            val marker = migrationMarker()
            database.legacyMigrationMarkerDao().upsert(marker)
            val repository = RoomBudgetRepository(database)
            repository.saveBudgetSettings(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 5_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = true,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )

            val updated = repository.updateDomainSnapshot { current ->
                current.copy(
                    expenses = listOf(
                        Expense(77L, "Покупка", "Продукты", 123.45, "2026-12-01")
                    ),
                    incomeEntries = listOf(
                        IncomeEntry(
                            id = "income-77",
                            title = "Дополнительный доход",
                            amount = 2_500.75,
                            date = "2026-12-01",
                            periodStart = "2026-11-24",
                            periodEnd = "2026-12-08",
                            isAdditional = true
                        )
                    ),
                    categories = listOf(BudgetCategory("Продукты", 100.0)),
                    reportingPeriodCategoryPlans = mapOf(
                        ("2026-11-24" to "2026-12-08") to mapOf("Продукты" to 100.0)
                    ),
                    manualCategoryAllocations = listOf(BudgetCategory("Продукты", 100.0)),
                    budgetSettings = requireNotNull(current.budgetSettings).copy(
                        baseIncomeMinorUnits = 6_000_000L,
                        selectedReportingPeriod = 0
                    )
                )
            }

            val persisted = repository.readSnapshot()
            assertEquals(1, persisted.expenses.size)
            assertEquals(12_345L, persisted.expenses.single().amountMinorUnits)
            assertEquals(250_075L, persisted.incomeEntries.single().amountMinorUnits)
            assertEquals(1, persisted.periodCategoryPlans.size)
            assertEquals(1, persisted.manualCategoryAllocations.size)
            assertEquals(6_000_000L, persisted.budgetSettings?.baseIncomeMinorUnits)
            assertEquals(0, persisted.budgetSettings?.selectedReportingPeriod)
            assertEquals(true, persisted.budgetSettings?.manualCategoryAllocationSnapshotPresent)
            assertEquals(marker, persisted.migrationMarkers.single())
            assertEquals(1, updated.expenses.size)
            assertEquals(1, updated.incomeEntries.size)

            // Normal feature writes cannot replace or remove the migration gate.
            try {
                repository.updateDomainSnapshot { it.copy(migrationMarkers = emptyList()) }
                throw AssertionError("A domain update must not change the migration marker.")
            } catch (_: IllegalArgumentException) {
                // Expected: marker changes are reserved for migration and restore coordinators.
            }
            assertEquals(persisted, repository.readSnapshot())
        } finally {
            database.close()
        }
    }

    @Test
    fun categoryRenameReconcilesCurrentReferencesAndKeepsOlderPeriodPlans() = runBlocking {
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
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = true,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            repository.replaceCategories(
                listOf(
                    BudgetCategory("Продукты", 40.0),
                    BudgetCategory("Транспорт", 60.0)
                )
            )
            repository.replaceExpenses(
                listOf(
                    Expense(811L, "Покупка продуктов", "Продукты", 1_250.75, "2026-11-25"),
                    Expense(812L, "Проезд", "Транспорт", 50.0, "2026-11-26")
                )
            )
            repository.replaceRecurringPayments(
                listOf(
                    RecurringPayment(
                        id = "category-rename-payment",
                        title = "Подписка",
                        amount = 500.0,
                        category = "Продукты",
                        dayOfMonth = 15,
                        active = true,
                        completedMonths = setOf("2026-11")
                    )
                )
            )
            repository.replaceReportingPeriodCategoryPlans(
                mapOf(
                    ("2026-10-24" to "2026-11-08") to
                        mapOf("Продукты" to 40.0, "Транспорт" to 60.0),
                    ("2026-11-24" to "2026-12-08") to
                        mapOf("Продукты" to 40.0, "Транспорт" to 60.0)
                )
            )
            repository.replaceManualCategoryAllocations(
                listOf(
                    BudgetCategory("Продукты", 40.0),
                    BudgetCategory("Транспорт", 60.0)
                )
            )
            repository.replaceBudgetRedistributionTransfers(
                listOf(
                    AppliedBudgetRedistributionTransfer(
                        periodStart = LocalDate.parse("2026-11-09"),
                        periodEnd = LocalDate.parse("2026-11-23"),
                        fromCategory = "Транспорт",
                        toCategory = "Продукты",
                        amount = 10.30,
                        proposalFingerprint = "c".repeat(64),
                        appliedAt = "2026-11-20T12:00:00Z"
                    )
                )
            )

            val before = repository.readSnapshot()
            val updated = repository.updateCategoriesAndReconcileRenames(
                items = listOf(
                    BudgetCategory("Продукты и быт", 40.0),
                    BudgetCategory("Транспорт", 60.0)
                ),
                renamedNames = mapOf("Продукты" to "Продукты и быт"),
                currentPeriodStart = "2026-11-24",
                currentPeriodEnd = "2026-12-08"
            )
            val after = repository.readSnapshot()
            val domain = repository.readDomainSnapshot()

            assertEquals(
                listOf("Продукты и быт", "Транспорт"),
                domain.categories.filterNot {
                    it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
                }.map { it.name }
            )
            assertEquals(
                0.0,
                domain.categories.single {
                    it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
                }.percent,
                0.0001
            )
            assertEquals("Продукты и быт", domain.expenses.single { it.id == 811L }.category)
            assertEquals("Транспорт", domain.expenses.single { it.id == 812L }.category)
            assertEquals(125_075L, after.expenses.single { it.id == 811L }.amountMinorUnits)
            assertEquals("Продукты и быт", domain.recurringPayments.single().category)
            assertEquals(setOf("2026-11"), domain.recurringPayments.single().completedMonths)
            assertEquals("Продукты и быт", domain.manualCategoryAllocations?.single {
                it.name == "Продукты и быт"
            }?.name)
            assertEquals("Продукты и быт", domain.budgetRedistributionTransfers.single().toCategory)

            val historicalPlan = domain.reportingPeriodCategoryPlans[
                "2026-10-24" to "2026-11-08"
            ]
            assertEquals(40.0, historicalPlan?.get("Продукты") ?: 0.0, 0.0001)
            assertFalse(historicalPlan?.containsKey("Продукты и быт") == true)
            val activePlan = domain.reportingPeriodCategoryPlans[
                "2026-11-24" to "2026-12-08"
            ]
            assertEquals(40.0, activePlan?.get("Продукты и быт") ?: 0.0, 0.0001)
            assertFalse(activePlan?.containsKey("Продукты") == true)
            assertEquals(before.migrationMarkers, after.migrationMarkers)
            assertEquals(10_30L, after.budgetRedistributionTransfers.single().amountMinorUnits)
            assertEquals(after.migrationMarkers, updated.migrationMarkers)
        } finally {
            database.close()
        }
    }

    @Test
    fun savingCategoryConfigurationAddsAndRemovesActiveCategoriesWithoutRewritingHistory() = runBlocking {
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
                    baseIncomeMinorUnits = 3_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = true
                )
            )
            repository.replaceCategories(
                listOf(
                    BudgetCategory("Продукты", 40.0),
                    BudgetCategory("Транспорт", 60.0)
                )
            )
            repository.replaceExpenses(
                listOf(
                    Expense(821L, "Старый расход", "Продукты", 100.0, "2026-11-25")
                )
            )
            repository.replaceRecurringPayments(
                listOf(
                    RecurringPayment(
                        id = "retained-template",
                        title = "Подписка",
                        amount = 300.0,
                        category = "Продукты",
                        dayOfMonth = 15,
                        active = true,
                        completedMonths = setOf("2026-11")
                    )
                )
            )
            val manualBaseline = listOf(
                BudgetCategory("Продукты", 40.0),
                BudgetCategory("Транспорт", 60.0)
            )
            repository.replaceManualCategoryAllocations(manualBaseline)
            repository.replaceReportingPeriodCategoryPlans(
                mapOf(
                    ("2026-10-24" to "2026-11-08") to
                        mapOf("Продукты" to 40.0, "Транспорт" to 60.0),
                    ("2026-11-24" to "2026-12-08") to
                        mapOf("Продукты" to 40.0, "Транспорт" to 60.0)
                )
            )

            val updated = repository.saveCategoryConfiguration(
                items = listOf(
                    BudgetCategory("Транспорт", 50.0),
                    BudgetCategory("Развлечения", 30.0)
                ),
                currentPeriodStart = "2026-11-24",
                currentPeriodEnd = "2026-12-08"
            )
            val after = repository.readDomainSnapshot()

            assertEquals(
                mapOf(
                    "Транспорт" to 50.0,
                    "Развлечения" to 30.0,
                    BudgetAllocationCalculator.RESERVE_CATEGORY to 0.0
                ),
                after.categories.associate { it.name to it.percent }
            )
            assertEquals("Продукты", after.expenses.single().category)
            assertEquals("Продукты", after.recurringPayments.single().category)
            assertEquals(setOf("2026-11"), after.recurringPayments.single().completedMonths)
            assertEquals(manualBaseline, after.manualCategoryAllocations)
            assertEquals(40.0, after.reportingPeriodCategoryPlans[
                "2026-10-24" to "2026-11-08"
            ]?.get("Продукты") ?: 0.0, 0.0001)
            val activePlan = after.reportingPeriodCategoryPlans["2026-11-24" to "2026-12-08"]
            assertEquals(50.0, activePlan?.get("Транспорт") ?: 0.0, 0.0001)
            assertEquals(30.0, activePlan?.get("Развлечения") ?: 0.0, 0.0001)
            assertEquals(0.0, activePlan?.get(BudgetAllocationCalculator.RESERVE_CATEGORY) ?: 0.0, 0.0001)
            assertEquals(updated.migrationMarkers, after.migrationMarkers)
        } finally {
            database.close()
        }
    }

    @Test
    fun overviewPeriodShareEditUpdatesOnlySelectedPlanAndPreservesManualBaseline() = runBlocking {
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
                    baseIncomeMinorUnits = 9_770_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = true,
                    analyticsAutoAllocationEnabled = true,
                    manualCategoryAllocationSnapshotPresent = true
                )
            )
            val manualBaseline = listOf(
                BudgetCategory("Транспорт", 8.0),
                BudgetCategory("Жильё и ЖКХ", 5.1),
                BudgetCategory("Резервные средства", 86.9)
            )
            repository.replaceCategories(manualBaseline)
            repository.replaceManualCategoryAllocations(manualBaseline)
            repository.replaceReportingPeriodCategoryPlans(
                mapOf(
                    ("2026-10-24" to "2026-11-08") to mapOf(
                        "Транспорт" to 12.0,
                        "Жильё и ЖКХ" to 4.0,
                        "Резервные средства" to 84.0
                    ),
                    ("2026-11-24" to "2026-12-08") to mapOf(
                        "Транспорт" to 8.0,
                        "Жильё и ЖКХ" to 5.1,
                        "Резервные средства" to 86.9
                    ),
                    ("2026-12-24" to "2027-01-08") to mapOf(
                        "Транспорт" to 9.0,
                        "Жильё и ЖКХ" to 0.0,
                        "Резервные средства" to 91.0
                    )
                )
            )

            // The Overview editor saves the selected period plan and passes the
            // untouched manual snapshot so the base percentages are not rewritten.
            repository.saveCategoryConfiguration(
                items = listOf(
                    BudgetCategory("Транспорт", 7.0),
                    BudgetCategory("Жильё и ЖКХ", 6.1),
                    BudgetCategory("Резервные средства", 86.9)
                ),
                currentPeriodStart = "2026-11-24",
                currentPeriodEnd = "2026-12-08",
                manualAllocationSnapshot = manualBaseline,
                preserveExactShares = true
            )

            val after = repository.readDomainSnapshot()
            assertEquals(manualBaseline, after.manualCategoryAllocations)
            assertEquals(
                mapOf(
                    "Транспорт" to 7.0,
                    "Жильё и ЖКХ" to 6.1,
                    "Резервные средства" to 86.9
                ),
                after.categories.associate { it.name to it.percent }
            )
            val selectedPlan = after.reportingPeriodCategoryPlans[
                "2026-11-24" to "2026-12-08"
            ]
            assertEquals(7.0, selectedPlan?.get("Транспорт") ?: -1.0, 0.0001)
            assertEquals(6.1, selectedPlan?.get("Жильё и ЖКХ") ?: -1.0, 0.0001)
            assertEquals(86.9, selectedPlan?.get("Резервные средства") ?: -1.0, 0.0001)
            assertEquals(
                mapOf(
                    "Транспорт" to 12.0,
                    "Жильё и ЖКХ" to 4.0,
                    "Резервные средства" to 84.0
                ),
                after.reportingPeriodCategoryPlans["2026-10-24" to "2026-11-08"]
            )
            assertEquals(
                mapOf(
                    "Транспорт" to 9.0,
                    "Жильё и ЖКХ" to 0.0,
                    "Резервные средства" to 91.0
                ),
                after.reportingPeriodCategoryPlans["2026-12-24" to "2027-01-08"]
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun categoryRenameIntoAnExistingCategoryRollsBackWithoutPartialChanges() = runBlocking {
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
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 0.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            repository.replaceCategories(
                listOf(
                    BudgetCategory("Категория A", 40.0),
                    BudgetCategory("Категория B", 60.0)
                )
            )
            repository.replaceExpenses(
                listOf(Expense(813L, "Проверка", "Категория A", 100.0, "2026-12-01"))
            )
            val before = repository.readSnapshot()

            try {
                repository.updateCategoriesAndReconcileRenames(
                    items = listOf(BudgetCategory("Категория B", 100.0)),
                    renamedNames = mapOf("Категория A" to "Категория B"),
                    currentPeriodStart = "2026-11-24",
                    currentPeriodEnd = "2026-12-08"
                )
                throw AssertionError("Renaming into an existing category must be rejected.")
            } catch (_: IllegalArgumentException) {
                // Expected: a rename is not an implicit category merge.
            }

            assertEquals(before, repository.readSnapshot())
        } finally {
            database.close()
        }
    }

    @Test
    fun carryoverIncomeInsertUpdateAndDeleteStayLinkedToTheirExpense() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            repository.replaceExpenses(
                listOf(Expense(401L, "Перенос остатка", "Перенос средств", 100.0, "2026-12-01"))
            )

            val carryover = IncomeEntry(
                id = "carryover-401",
                title = "Перенос остатка",
                amount = 100.0,
                date = "2026-12-01",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08",
                isCarryover = true,
                linkedExpenseId = 401L
            )
            repository.addIncomeEntry(carryover)
            assertEquals(10_000L, database.expenseDao().getById(401L)?.amountMinorUnits)
            assertEquals(10_000L, database.incomeEntryDao().getById(carryover.id)?.amountMinorUnits)

            val updated = carryover.copy(amount = 1_250.75)
            assertTrue(repository.updateIncomeEntry(updated))
            assertEquals(125_075L, database.expenseDao().getById(401L)?.amountMinorUnits)
            assertEquals(125_075L, database.incomeEntryDao().getById(carryover.id)?.amountMinorUnits)

            val beforeInvalidUpdate = repository.readSnapshot()
            try {
                repository.updateIncomeEntry(updated.copy(linkedExpenseId = 999L))
                throw AssertionError("A carryover update must reject a missing linked expense.")
            } catch (_: IllegalStateException) {
                // Expected: the write must roll back without changing either row.
            }
            assertEquals(beforeInvalidUpdate, repository.readSnapshot())

            assertTrue(repository.deleteIncomeEntry(carryover.id))
            assertEquals(null, database.expenseDao().getById(401L))
            assertEquals(null, database.incomeEntryDao().getById(carryover.id))
            assertFalse(repository.deleteIncomeEntry(carryover.id))
        } finally {
            database.close()
        }
    }

    @Test
    fun unlinkingCarryoverIncomeRemovesItsOldExpenseInTheSameTransaction() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            val expense = Expense(
                id = 601L,
                title = "Перенос остатка",
                category = "Перенос средств",
                amount = 75.0,
                date = "2026-12-01"
            )
            repository.replaceExpenses(listOf(expense))
            val linkedIncome = IncomeEntry(
                id = "carryover-unlink-601",
                title = "Перенос остатка",
                amount = 75.0,
                date = "2026-12-01",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08",
                isCarryover = true,
                linkedExpenseId = expense.id
            )
            repository.addIncomeEntry(linkedIncome)

            val unlinked = linkedIncome.copy(linkedExpenseId = null)
            assertTrue(repository.updateIncomeEntry(unlinked))
            assertNull(database.expenseDao().getById(expense.id))
            assertEquals(unlinked.id, database.incomeEntryDao().getById(unlinked.id)?.id)
            assertEquals(null, database.incomeEntryDao().getById(unlinked.id)?.linkedExpenseId)
        } finally {
            database.close()
        }
    }

    @Test
    fun replacingExpensesAndIncomePreservesOrRemovesCarryoverLinksAsOneUnit() = runBlocking {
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
                    Expense(501L, "Перенос A", "Перенос средств", 100.0, "2026-12-01"),
                    Expense(502L, "Обычный расход", "Продукты", 200.0, "2026-12-02")
                )
            )
            val carryover = IncomeEntry(
                id = "carryover-501",
                title = "Перенос средств",
                amount = 100.0,
                date = "2026-12-01",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08",
                isCarryover = true,
                linkedExpenseId = 501L
            )
            val additional = IncomeEntry(
                id = "additional-501",
                title = "Премия",
                amount = 500.0,
                date = "2026-12-02",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08",
                isAdditional = true
            )
            val primary = IncomeEntry(
                id = "primary-501",
                title = "Доход за период",
                amount = 50_000.0,
                date = "2026-12-08",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08"
            )
            repository.replaceIncomeEntries(listOf(primary, additional, carryover))

            // Changing the expense amount updates its linked carryover income.
            repository.replaceExpenses(
                listOf(
                    Expense(501L, "Перенос A", "Перенос средств", 150.25, "2026-12-01"),
                    Expense(502L, "Обычный расход", "Продукты", 200.0, "2026-12-02")
                )
            )
            assertEquals(15_025L, database.incomeEntryDao().getById(carryover.id)?.amountMinorUnits)

            // Setting base income preserves one-off receipts and carryovers.
            val periodEntries = repository.setPeriodIncomeTotal(
                start = "2026-11-24",
                end = "2026-12-08",
                amount = 60_000.0
            )
            assertEquals(60_000.0, periodEntries.single { it.id == "manual-2026-11-24-2026-12-08" }.amount, 0.001)
            assertTrue(periodEntries.any { it.id == additional.id })
            assertTrue(periodEntries.any { it.id == carryover.id })
            assertEquals(15_025L, database.expenseDao().getById(501L)?.amountMinorUnits)

            // Removing the carryover entry deletes only its generated expense.
            repository.replaceIncomeEntries(periodEntries.filterNot { it.id == carryover.id })
            assertEquals(null, database.expenseDao().getById(501L))
            assertEquals(1, database.expenseDao().getAll().count { it.id == 502L })
            assertEquals(null, database.incomeEntryDao().getById(carryover.id))
            assertTrue(database.incomeEntryDao().getById(additional.id) != null)
        } finally {
            database.close()
        }
    }

    @Test
    fun confirmingRecurringPaymentWritesExpenseAndCompletionAtomicallyAndIsIdempotent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            val payment = RecurringPayment(
                id = "internet-1081",
                title = "Домашний интернет",
                amount = 890.50,
                category = "Связь",
                dayOfMonth = 10
            )
            repository.replaceRecurringPayments(listOf(payment))

            val month = java.time.YearMonth.of(2026, 11)
            val confirmed = repository.confirmRecurringPayment(
                paymentId = payment.id,
                month = month,
                expenseId = 1081L,
                today = LocalDate.parse("2026-11-12")
            )
            assertEquals(
                Expense(1081L, payment.title, payment.category, 890.50, "2026-11-10"),
                confirmed?.expense
            )
            assertEquals(
                Expense(1081L, payment.title, payment.category, 890.50, "2026-11-10"),
                confirmed?.recordedExpense
            )
            assertTrue(confirmed?.payment?.completedMonths?.contains("2026-11") == true)
            assertEquals(89_050L, database.expenseDao().getById(1081L)?.amountMinorUnits)
            assertEquals(
                RecurringPaymentCompletionEntity(payment.id, "2026-11"),
                database.recurringPaymentCompletionDao().get(payment.id, "2026-11")
            )

            // A retry or a double tap cannot create a second expense.
            val repeated = repository.confirmRecurringPayment(
                paymentId = payment.id,
                month = month,
                expenseId = 1082L,
                today = LocalDate.parse("2026-11-12")
            )
            assertNull(repeated)
            assertEquals(1, database.expenseDao().getAll().size)
            assertEquals(1, database.recurringPaymentCompletionDao().getAll().size)

            // A future due date and an inactive template cannot be confirmed.
            val future = RecurringPayment(
                id = "future-1081",
                title = "Аренда",
                amount = 20_000.0,
                category = "Жильё",
                dayOfMonth = 25
            )
            val inactive = RecurringPayment(
                id = "inactive-1081",
                title = "Подписка",
                amount = 300.0,
                category = "Связь",
                dayOfMonth = 1,
                active = false
            )
            repository.replaceRecurringPayments(listOf(payment, future, inactive))
            assertNull(
                repository.confirmRecurringPayment(
                    future.id,
                    month,
                    1083L,
                    LocalDate.parse("2026-11-12")
                )
            )
            assertNull(
                repository.confirmRecurringPayment(
                    inactive.id,
                    month,
                    1084L,
                    LocalDate.parse("2026-11-12")
                )
            )
            assertEquals(1, database.expenseDao().getAll().size)
        } finally {
            database.close()
        }
    }

    @Test
    fun earlyRecurringPaymentReusesManualExpenseOrRecordsTodayWithoutDuplicates() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            val month = java.time.YearMonth.of(2026, 12)
            val today = LocalDate.parse("2026-12-07")
            val manualPayment = RecurringPayment(
                id = "manual-mobile-internet",
                title = "Мобильный интернет",
                amount = 1_000.0,
                category = "Жильё и ЖКХ",
                dayOfMonth = 8
            )
            val newPayment = RecurringPayment(
                id = "early-rent",
                title = "Аренда",
                amount = 12_000.0,
                category = "Жильё и ЖКХ",
                dayOfMonth = 25
            )
            val existingExpense = Expense(
                3081L,
                "Мобильный интернет",
                "Жильё и ЖКХ",
                1_000.0,
                "2026-12-07"
            )
            repository.replaceRecurringPayments(listOf(manualPayment, newPayment))
            repository.replaceExpenses(listOf(existingExpense))

            val matched = repository.confirmRecurringPayment(
                paymentId = manualPayment.id,
                month = month,
                expenseId = 3082L,
                today = today,
                allowEarly = true
            )
            assertNull(matched?.expense)
            assertEquals(existingExpense, matched?.recordedExpense)
            assertTrue(matched?.payment?.isCompleted(month) == true)
            assertEquals(1, database.expenseDao().getAll().size)

            val created = repository.confirmRecurringPayment(
                paymentId = newPayment.id,
                month = month,
                expenseId = 3083L,
                today = today,
                allowEarly = true
            )
            assertEquals(
                Expense(3083L, "Аренда", "Жильё и ЖКХ", 12_000.0, "2026-12-07"),
                created?.expense
            )
            assertTrue(created?.payment?.isCompleted(month) == true)
            assertEquals(2, database.expenseDao().getAll().size)

            assertNull(
                repository.confirmRecurringPayment(
                    paymentId = newPayment.id,
                    month = month,
                    expenseId = 3084L,
                    today = today,
                    allowEarly = true
                )
            )
            assertEquals(2, database.expenseDao().getAll().size)
            assertEquals(2, database.recurringPaymentCompletionDao().getAll().size)
        } finally {
            database.close()
        }
    }

    @Test
    fun recurringConfirmationReusesMatchingManualExpenseAndPreservesCompletionOnTemplateEdit() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            val repository = RoomBudgetRepository(database)
            val payment = RecurringPayment(
                id = "rent-1081",
                title = "Аренда",
                amount = 25_000.0,
                category = "Жильё",
                dayOfMonth = 1
            )
            repository.replaceRecurringPayments(listOf(payment))
            repository.replaceExpenses(
                listOf(Expense(2081L, "Аренда", "Жильё", 25_000.0, "2026-11-01"))
            )

            val confirmed = repository.confirmRecurringPayment(
                paymentId = payment.id,
                month = java.time.YearMonth.of(2026, 11),
                expenseId = 2082L,
                today = LocalDate.parse("2026-11-12")
            )
            assertEquals(null, confirmed?.expense)
            assertEquals(
                Expense(2081L, "Аренда", "Жильё", 25_000.0, "2026-11-01"),
                confirmed?.recordedExpense
            )
            assertEquals(1, database.expenseDao().getAll().size)
            assertTrue(confirmed?.payment?.isCompleted(java.time.YearMonth.of(2026, 11)) == true)

            // A stale caller omitting the completion month must not erase the committed marker.
            repository.replaceRecurringPayments(
                listOf(payment.copy(amount = 26_000.0, completedMonths = emptySet()))
            )
            val persistedPayment = RoomBudgetDomainMapper.toDomainRecurringPayments(
                database.recurringPaymentDao().getAll(),
                database.recurringPaymentCompletionDao().getAll()
            ).single()
            assertTrue(persistedPayment.isCompleted(java.time.YearMonth.of(2026, 11)))
            assertEquals(1, database.expenseDao().getAll().size)
            assertEquals(2_500_000L, database.expenseDao().getById(2081L)?.amountMinorUnits)
        } finally {
            database.close()
        }
    }

    @Test
    fun restoresV2BackupInOneTransactionAndRejectsStaleExpectedSnapshot() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.expenseDao().upsertAll(
                listOf(ExpenseEntity(1L, "Старые данные", "Прочее", 100L, "2026-11-30"))
            )
            val repository = RoomBudgetRepository(database)
            val expectedCurrent = repository.readSnapshot()
            val sourceMarker = LegacyMigrationMarkerEntity(
                migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
                sourceFingerprint = "a".repeat(64),
                completedAtEpochMillis = 111L
            )
            val backupSnapshot = RoomBudgetSnapshot(
                expenses = listOf(
                    ExpenseEntity(501L, "Новый расход", "Продукты", 12_345L, "2026-12-01")
                ),
                incomeEntries = listOf(
                    IncomeEntryEntity(
                        id = "income-v2",
                        title = "Доход",
                        amountMinorUnits = 50_000_00L,
                        dateIso = "2026-12-01",
                        periodStartIso = "2026-11-24",
                        periodEndIso = "2026-12-08",
                        isLegacyAggregate = false,
                        isCarryover = false,
                        isAdditional = true,
                        linkedExpenseId = null
                    )
                ),
                categories = listOf(CategoryEntity("Продукты", 100.0, false)),
                periodCategoryPlans = listOf(
                    PeriodCategoryPlanEntity("2026-11-24", "2026-12-08", "Продукты", 100.0)
                ),
                recurringPayments = listOf(
                    RecurringPaymentEntity("rent-v2", "Аренда", 80_000_00L, "Жильё", 5, true)
                ),
                recurringPaymentCompletions = listOf(
                    RecurringPaymentCompletionEntity("rent-v2", "2026-12")
                ),
                flexiblePeriods = listOf(
                    FlexiblePeriodEntity("trip-v2", "Поездка", "2026-12-01", "2026-12-10")
                ),
                manualCategoryAllocations = listOf(
                    ManualCategoryAllocationEntity("Продукты", 100.0, false)
                ),
                budgetRedistributionTransfers = listOf(
                    BudgetRedistributionTransferEntity(
                        id = "transfer-v2",
                        periodStartIso = "2026-11-24",
                        periodEndIso = "2026-12-08",
                        fromCategoryName = "Прочее",
                        toCategoryName = "Продукты",
                        amountMinorUnits = 1_000L,
                        proposalFingerprint = "c".repeat(64),
                        appliedAtIso = "2026-12-01T10:00:00Z"
                    )
                ),
                budgetSettings = BudgetSettingsEntity(
                    baseIncomeMinorUnits = 10_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = true,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = true
                ),
                migrationMarkers = listOf(sourceMarker)
            )
            val backup = RoomBackupV2Codec.encode(
                backupSnapshot,
                mapOf("dark_theme" to true, "widget_hide_amounts" to false),
                Instant.parse("2026-12-01T10:00:00Z")
            )

            val restored = repository.restoreBackupV2(
                json = backup,
                expectedCurrentSnapshot = expectedCurrent,
                restoredAtEpochMillis = 9_999L
            )
            val actual = repository.readSnapshot()

            assertEquals(1, actual.expenses.size)
            assertEquals(501L, actual.expenses.single().id)
            assertEquals(5_000_000L, actual.incomeEntries.single().amountMinorUnits)
            assertEquals(1, actual.periodCategoryPlans.size)
            assertEquals(1, actual.recurringPayments.size)
            assertEquals(1, actual.recurringPaymentCompletions.size)
            assertEquals(1, actual.flexiblePeriods.size)
            assertEquals(1, actual.manualCategoryAllocations.size)
            assertEquals(1, actual.budgetRedistributionTransfers.size)
            assertEquals(10_000_000L, actual.budgetSettings?.baseIncomeMinorUnits)
            assertEquals(1, actual.migrationMarkers.size)
            assertEquals(LegacyRoomMigrationMapper.MIGRATION_KEY, restored.migrationMarker.migrationKey)
            assertEquals(9_999L, restored.migrationMarker.completedAtEpochMillis)
            assertTrue(restored.migrationMarker.sourceFingerprint != sourceMarker.sourceFingerprint)
            assertEquals(true, repository.isMigrationComplete())
            assertEquals(mapOf("dark_theme" to true, "widget_hide_amounts" to false), restored.retainedPreferences)
            assertEquals("2026-12-01T10:00:00Z", restored.backupCreatedAt)
            assertEquals(setOf("2026-12"), repository.readDomainSnapshot().recurringPayments.single().completedMonths)

            // Simulate an app write occurring after the safety snapshot was read.
            // A stale restore must fail without deleting or replacing that write.
            val staleExpected = repository.readSnapshot()
            database.expenseDao().upsert(
                ExpenseEntity(999L, "Параллельная запись", "Продукты", 777L, "2026-12-02")
            )
            try {
                repository.restoreBackupV2(backup, staleExpected, 10_000L)
                throw AssertionError("Restore must reject a stale pre-restore snapshot.")
            } catch (_: IllegalStateException) {
                // Expected: the transaction must not overwrite data changed since backup preparation.
            }
            assertTrue(repository.readSnapshot().expenses.any { it.id == 999L })
        } finally {
            database.close()
        }
    }

    @Test
    fun coordinatorKeepsDurablePreRestoreCopyAndCanRestoreItBack() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()
        val safetyDirectory = Files.createTempDirectory(
            context.cacheDir.toPath(),
            "room-v2-coordinator-test-"
        ).toFile()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.categoryDao().upsertAll(
                listOf(CategoryEntity("Продукты", 100.0, null))
            )
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 3_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )

            val repository = RoomBudgetRepository(database)
            val safetyStore = RoomBackupV2SafetySnapshotStore(
                directory = safetyDirectory,
                isValidBackup = { json ->
                    runCatching { RoomBackupV2Codec.decode(json) }.isSuccess
                }
            )
            val portablePreferences = {
                mapOf("dark_theme" to false, "widget_hide_amounts" to true)
            }
            val coordinator = RoomBackupV2Coordinator(
                repository = repository,
                safetyStore = safetyStore,
                currentPortablePreferences = portablePreferences
            )

            val userBackup = coordinator.exportBackup()
            val mutatedExpenses = listOf(
                Expense(701L, "Новый расход", "Продукты", 150.25, "2026-12-01")
            )
            repository.replaceExpenses(mutatedExpenses)
            val preRestoreSnapshot = repository.readSnapshot()

            val firstRestore = coordinator.restoreBackup(userBackup)
            assertEquals(emptyList<ExpenseEntity>(), repository.readSnapshot().expenses)
            assertEquals(firstRestore.safetySnapshot, safetyStore.latest())
            assertEquals(
                preRestoreSnapshot,
                RoomBackupV2Codec.decode(safetyStore.read(firstRestore.safetySnapshot)).snapshot
            )
            assertEquals(
                mapOf("dark_theme" to false, "widget_hide_amounts" to true),
                firstRestore.restored.retainedPreferences
            )

            // The rollback path saves the current state before applying the
            // latest safety image, so undo remains reversible.
            val undoRestore = coordinator.restoreLatestSafetyBackup()
            assertEquals(701L, repository.readSnapshot().expenses.single().id)
            assertEquals(
                emptyList<ExpenseEntity>(),
                RoomBackupV2Codec.decode(safetyStore.read(undoRestore.safetySnapshot))
                    .snapshot.expenses
            )
            assertTrue(repository.isMigrationComplete())
        } finally {
            database.close()
            safetyDirectory.deleteRecursively()
        }
    }

    @Test
    fun repositoryProviderRunsOnIoAndCachesOnlyVerifiedRepository() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 0.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )

            val callerThread = Thread.currentThread()
            val factoryCalls = AtomicInteger(0)
            val factoryThread = AtomicReference<Thread?>()
            val blockThread = AtomicReference<Thread?>()
            val provider = RoomBudgetRepositoryProvider(
                databaseFactory = {
                    factoryCalls.incrementAndGet()
                    factoryThread.set(Thread.currentThread())
                    database
                }
            )

            repeat(2) {
                provider.withReadyRepository { repository ->
                    blockThread.set(Thread.currentThread())
                    assertTrue(repository.isMigrationComplete())
                }
            }

            assertEquals(1, factoryCalls.get())
            assertTrue(factoryThread.get() !== callerThread)
            assertTrue(blockThread.get() !== callerThread)
        } finally {
            database.close()
        }
    }

    @Test
    fun repositoryProviderDoesNotExposeOrCacheRoomBeforeMigrationMarkerExists() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            val factoryCalls = AtomicInteger(0)
            val provider = RoomBudgetRepositoryProvider(
                databaseFactory = {
                    factoryCalls.incrementAndGet()
                    database
                }
            )
            var blockExecuted = false

            val rejected = runCatching {
                provider.withReadyRepository {
                    blockExecuted = true
                }
            }
            assertTrue(rejected.isFailure)
            assertTrue(rejected.exceptionOrNull() is IllegalStateException)
            assertFalse(blockExecuted)
            assertEquals(1, factoryCalls.get())

            // A later successful migration can make the same provider usable.
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 0.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))

            provider.withReadyRepository {
                blockExecuted = true
                assertTrue(it.isMigrationComplete())
            }
            assertTrue(blockExecuted)
            assertEquals(2, factoryCalls.get())
        } finally {
            database.close()
        }
    }

    @Test
    fun repositoryProviderRejectsInvalidCarryoverRowsAndDoesNotCacheThem() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 0.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            database.incomeEntryDao().upsert(
                IncomeEntryEntity(
                    id = "linked-carryover",
                    title = "Перенос средств",
                    amountMinorUnits = 10_000L,
                    dateIso = "2026-11-25",
                    periodStartIso = "2026-11-24",
                    periodEndIso = "2026-12-08",
                    isLegacyAggregate = false,
                    isCarryover = true,
                    isAdditional = false,
                    linkedExpenseId = 9001L
                )
            )
            database.expenseDao().upsert(
                ExpenseEntity(
                    id = 9001L,
                    title = "Перенос остатка",
                    categoryName = "Перенос средств",
                    amountMinorUnits = 9_000L,
                    dateIso = "2026-11-24"
                )
            )
            val factoryCalls = AtomicInteger(0)
            val provider = RoomBudgetRepositoryProvider(
                databaseFactory = {
                    factoryCalls.incrementAndGet()
                    database
                }
            )

            val rejected = runCatching { provider.withReadyRepository { Unit } }
            assertTrue(rejected.isFailure)
            assertTrue(rejected.exceptionOrNull() is IllegalStateException)
            assertEquals(1, factoryCalls.get())

            // A corrected database is retried through the same provider; the
            // failed readiness check must not cache an unusable repository.
            database.expenseDao().upsert(
                ExpenseEntity(
                    id = 9001L,
                    title = "Перенос остатка",
                    categoryName = "Перенос средств",
                    amountMinorUnits = 10_000L,
                    dateIso = "2026-11-24"
                )
            )
            provider.withReadyRepository { repository ->
                assertTrue(repository.isMigrationComplete())
            }
            assertEquals(2, factoryCalls.get())
        } finally {
            database.close()
        }
    }

    @Test
    fun providerCreatesAutomaticBackupOnlyAfterAChangedWriteCommits() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        val backupSnapshots = mutableListOf<RoomBudgetSnapshot>()

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 0.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            val provider = RoomBudgetRepositoryProvider(
                afterSuccessfulWrite = { repository -> backupSnapshots += repository.readSnapshot() },
                databaseFactory = { database }
            )

            provider.withReadyRepository { repository ->
                assertTrue(repository.readSnapshot().expenses.isEmpty())
            }
            assertTrue(backupSnapshots.isEmpty())

            val oneExpense = listOf(Expense(1001L, "Тестовый расход", "Продукты", 12.50, "2026-12-02"))
            provider.withWriteRepository { repository -> repository.replaceExpenses(oneExpense) }
            assertEquals(1, backupSnapshots.size)
            assertEquals(1001L, backupSnapshots.single().expenses.single().id)

            provider.withWriteRepository { repository -> repository.replaceExpenses(oneExpense) }
            assertEquals(1, backupSnapshots.size)

            val rejected = runCatching {
                provider.withWriteRepository { repository ->
                    repository.replaceExpenses(
                        listOf(
                            Expense(1002L, "Повтор", "Продукты", 5.0, "2026-12-02"),
                            Expense(1002L, "Повтор 2", "Продукты", 6.0, "2026-12-02")
                        )
                    )
                }
            }
            assertTrue(rejected.isFailure)
            assertEquals(1, backupSnapshots.size)
            assertEquals(1001L, provider.withReadyRepository { it.readSnapshot() }.expenses.single().id)
        } finally {
            database.close()
        }
    }

    @Test
    fun automaticRedistributionKeepsUndoPointForThePrecedingFinancialAction() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "room-auto-redistribution-undo-").toFile()
        val undoDirectory = root.resolve("undo")
        val restoreSafetyDirectory = root.resolve("restore-safety")
        val preferencesName = "room-auto-redistribution-undo-preferences"
        val undoSnapshotAttempts = AtomicInteger(0)

        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.categoryDao().upsertAll(
                listOf(
                    CategoryEntity("Продукты", 50.0, null),
                    CategoryEntity("Транспорт", 50.0, null)
                )
            )
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 0.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = true,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            val undoWriter = RoomActionUndoWriter(
                context = context,
                directory = undoDirectory,
                preferencesFileName = preferencesName
            )
            val provider = RoomBudgetRepositoryProvider(
                beforeSuccessfulWrite = { snapshot ->
                    undoSnapshotAttempts.incrementAndGet()
                    undoWriter.save(snapshot)
                },
                databaseFactory = { database }
            )
            val undoSource = RoomActionUndoDataSource(
                context = context,
                provider = provider,
                undoDirectory = undoDirectory,
                restoreSafetyDirectory = restoreSafetyDirectory,
                preferencesFileName = preferencesName
            )

            val original = provider.withReadyRepository { it.readSnapshot() }
            provider.withWriteRepository { repository ->
                repository.replaceExpenses(
                    listOf(Expense(1235L, "Покупка по банковскому уведомлению", "Продукты", 40.25, "2026-12-02"))
                )
            }
            assertEquals(1, undoSnapshotAttempts.get())

            val proposal = BudgetRedistributionProposal(
                periodStart = LocalDate.parse("2026-11-24"),
                periodEnd = LocalDate.parse("2026-12-08"),
                fingerprint = "b".repeat(64),
                deficits = emptyList(),
                transfers = listOf(
                    BudgetRedistributionTransfer(
                        fromCategory = "Транспорт",
                        toCategory = "Продукты",
                        amount = 25.0,
                        donorFreePercent = 50.0
                    )
                ),
                uncoveredByCategory = emptyMap()
            )
            provider.withWriteRepository(recordUndoSnapshot = false) { repository ->
                repository.applyBudgetRedistribution(proposal, "2026-12-03T12:00:00Z")
            }

            assertEquals(1, undoSnapshotAttempts.get())
            assertEquals(1, provider.withReadyRepository { it.readSnapshot() }.budgetRedistributionTransfers.size)

            val restored = undoSource.undo()
            assertNotNull(restored)
            assertEquals(original.expenses, provider.withReadyRepository { it.readSnapshot().expenses })
            assertTrue(provider.withReadyRepository { it.readSnapshot().budgetRedistributionTransfers.isEmpty() })
            assertFalse(undoSource.hasUndo())
        } finally {
            database.close()
            context.getSharedPreferences(preferencesName, 0).edit().clear().commit()
            root.deleteRecursively()
        }
    }

    @Test
    fun actionUndoRollsBackLatestImportedIncomeAndPreservesEarlierExpense() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "room-action-undo-test-").toFile()
        val undoDirectory = root.resolve("undo")
        val restoreSafetyDirectory = root.resolve("restore-safety")
        val preferencesName = "room-action-undo-test-preferences"
        try {
            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 1_000_000L,
                    savingsGoalPercent = 0.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            val undoWriter = RoomActionUndoWriter(
                context = context,
                directory = undoDirectory,
                preferencesFileName = preferencesName
            )
            val provider = RoomBudgetRepositoryProvider(
                beforeSuccessfulWrite = { snapshot -> undoWriter.save(snapshot) },
                databaseFactory = { database }
            )
            val undoSource = RoomActionUndoDataSource(
                context = context,
                provider = provider,
                undoDirectory = undoDirectory,
                restoreSafetyDirectory = restoreSafetyDirectory,
                preferencesFileName = preferencesName
            )
            val earlierExpense = Expense(1234L, "Предыдущий расход", "Продукты", 40.25, "2026-12-02")
            val expenseDataSource = RoomExpenseWriteDataSource(provider)
            val incomeDataSource = RoomIncomeWriteDataSource(provider)

            assertFalse(undoSource.hasUndo())
            expenseDataSource.save(listOf(earlierExpense))
            val importedIncome = incomeDataSource.add(
                title = "Зачисление по уведомлению",
                amount = 125.50,
                date = "2026-12-03",
                start = "2026-11-24",
                end = "2026-12-08",
                isAdditional = true,
                stableId = "tbank-notification-undo-test"
            )
            assertEquals(1, importedIncome.snapshot.incomeEntries.size)
            assertTrue(undoSource.hasUndo())

            // Undo is intentionally one action deep: it rolls back the latest
            // income import while leaving the earlier, separate expense import.
            val restored = undoSource.undo()
            assertNotNull(restored)
            assertEquals(listOf(earlierExpense), restored!!.expenses)
            assertTrue(restored.incomeEntries.isEmpty())
            val stored = provider.withReadyRepository { it.readDomainSnapshot() }
            assertEquals(listOf(earlierExpense), stored.expenses)
            assertTrue(stored.incomeEntries.isEmpty())
            assertFalse(undoSource.hasUndo())
            assertNull(undoSource.undo())
        } finally {
            database.close()
            context.getSharedPreferences(preferencesName, 0).edit().clear().commit()
            root.deleteRecursively()
        }
    }

    @Test
    fun allocationModelMigrationPreservesMoneyAndMovesLegacyReserveToVirtualPoolAtomically() = runBlocking {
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
                    baseIncomeMinorUnits = 3_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-09",
                    currentPeriodEndIso = "2026-11-23",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = true
                )
            )
            val legacyCategories = listOf(
                BudgetCategory("Продукты", 35.0),
                BudgetCategory(BudgetAllocationCalculator.RESERVE_CATEGORY, 45.0),
                BudgetCategory("Транспорт", 20.0)
            )
            val legacyExpense = Expense(901L, "Покупка", "Продукты", 123.45, "2026-11-12")
            val legacyTransfer = AppliedBudgetRedistributionTransfer(
                periodStart = LocalDate.parse("2026-11-09"),
                periodEnd = LocalDate.parse("2026-11-23"),
                fromCategory = BudgetAllocationCalculator.RESERVE_CATEGORY,
                toCategory = "Продукты",
                amount = 250.75,
                proposalFingerprint = "d".repeat(64),
                appliedAt = "2026-11-12T10:15:30Z"
            )
            repository.replaceCategories(legacyCategories)
            repository.replaceManualCategoryAllocations(legacyCategories)
            repository.replaceReportingPeriodCategoryPlans(
                mapOf(
                    ("2026-11-09" to "2026-11-23") to mapOf(
                        "Продукты" to 35.0,
                        BudgetAllocationCalculator.RESERVE_CATEGORY to 45.0,
                        "Транспорт" to 20.0
                    )
                )
            )
            repository.replaceExpenses(listOf(legacyExpense))
            repository.replaceBudgetRedistributionTransfers(listOf(legacyTransfer))
            val before = repository.readDomainSnapshot()

            repository.migrateLegacyAutomaticReserveToVirtualBuffer()
            val after = repository.readDomainSnapshot()

            assertEquals(
                listOf(legacyExpense),
                after.expenses
            )
            assertEquals(before.incomeEntries, after.incomeEntries)
            assertEquals(before.migrationMarkers, after.migrationMarkers)
            assertEquals(
                0.0,
                after.categories.single {
                    it.name == BudgetAllocationCalculator.RESERVE_CATEGORY
                }.percent,
                0.0001
            )
            assertEquals(
                0.0,
                after.manualCategoryAllocations!!.single {
                    it.name == BudgetAllocationCalculator.RESERVE_CATEGORY
                }.percent,
                0.0001
            )
            val migratedPlan = after.reportingPeriodCategoryPlans.values.single()
            assertEquals(0.0, migratedPlan[BudgetAllocationCalculator.RESERVE_CATEGORY]!!, 0.0001)
            assertEquals(45.0, BudgetAllocationCalculator.reservePercent(migratedPlan.values.toList()), 0.0001)
            val migratedTransfer = after.budgetRedistributionTransfers.single()
            assertEquals(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, migratedTransfer.fromCategory)
            assertEquals(legacyTransfer.toCategory, migratedTransfer.toCategory)
            assertEquals(legacyTransfer.amount, migratedTransfer.amount, 0.0001)
            assertEquals(legacyTransfer.proposalFingerprint, migratedTransfer.proposalFingerprint)
        } finally {
            database.close()
        }
    }

    @Test
    fun budgetRedistributionApplyAndUndoUseAtomicVerifiedRoomWrites() = runBlocking {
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
                    baseIncomeMinorUnits = 100_000L,
                    savingsGoalPercent = 0.0,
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

            val proposal = BudgetRedistributionCalculator.calculate(
                periodStart = LocalDate.parse("2026-11-09"),
                periodEnd = LocalDate.parse("2026-11-23"),
                periodIncome = 1_000.0,
                categories = listOf(
                    RedistributionCategoryInput(
                        name = "Транспорт",
                        plannedAmount = 100.0,
                        actualToDate = 300.0,
                        knownFutureExpenses = 0.0,
                        unpaidRecurringPayments = 0.0,
                        variableForecast = 0.0,
                        variableForecastUpper = 0.0,
                        hasEvidence = true,
                        protectedFromRedistribution = false
                    ),
                    RedistributionCategoryInput(
                        name = BudgetAllocationCalculator.RESERVE_CATEGORY,
                        plannedAmount = 500.0,
                        actualToDate = 0.0,
                        knownFutureExpenses = 0.0,
                        unpaidRecurringPayments = 0.0,
                        variableForecast = 0.0,
                        variableForecastUpper = 0.0,
                        hasEvidence = false,
                        protectedFromRedistribution = false
                    ),
                    RedistributionCategoryInput(
                        name = BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
                        plannedAmount = 400.0,
                        actualToDate = 0.0,
                        knownFutureExpenses = 0.0,
                        unpaidRecurringPayments = 0.0,
                        variableForecast = 0.0,
                        variableForecastUpper = 0.0,
                        hasEvidence = false,
                        protectedFromRedistribution = false
                    )
                )
            )
            assertTrue(proposal.transfers.isNotEmpty())
            assertEquals(
                BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
                proposal.transfers.first().fromCategory
            )
            assertFalse(proposal.transfers.any {
                it.fromCategory == BudgetAllocationCalculator.RESERVE_CATEGORY
            })

            val preserved = AppliedBudgetRedistributionTransfer(
                periodStart = LocalDate.parse("2026-10-24"),
                periodEnd = LocalDate.parse("2026-11-08"),
                fromCategory = "Продукты",
                toCategory = "Транспорт",
                amount = 25.50,
                proposalFingerprint = "c".repeat(64),
                appliedAt = "2026-11-01T10:00:00Z"
            )
            repository.replaceBudgetRedistributionTransfers(listOf(preserved))

            val applied = repository.applyBudgetRedistribution(
                proposal = proposal,
                appliedAt = "2026-12-02T08:00:00Z"
            )
            assertEquals(1 + proposal.transfers.size, applied.size)
            assertTrue(applied.contains(preserved))
            assertTrue(applied.any { it.proposalFingerprint == proposal.fingerprint })
            val storedLedger = repository.readSnapshot().budgetRedistributionTransfers
            assertEquals(applied.size, storedLedger.size)
            assertEquals(
                applied.sumOf { (it.amount * 100.0).toLong() },
                storedLedger.sumOf { it.amountMinorUnits }
            )

            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    repository.applyBudgetRedistribution(
                        proposal = proposal,
                        appliedAt = "2026-12-02T08:01:00Z"
                    )
                }
            }

            val afterUndo = repository.removeBudgetRedistributionProposal(proposal.fingerprint)
            assertEquals(listOf(preserved), afterUndo)
            assertEquals(
                listOf(preserved),
                repository.readDomainSnapshot().budgetRedistributionTransfers
            )
            assertThrows(IllegalStateException::class.java) {
                runBlocking { repository.removeBudgetRedistributionProposal(proposal.fingerprint) }
            }

            val manualProposal = BudgetRedistributionCalculator.manualReserveTransferProposal(
                periodStart = LocalDate.parse("2026-11-09"),
                periodEnd = LocalDate.parse("2026-11-23"),
                destinationCategory = "Личные расходы",
                amount = 175.25,
                createdAt = "2026-12-07T18:30:00Z"
            )
            val afterManualTransfer = repository.applyBudgetRedistribution(
                proposal = manualProposal,
                appliedAt = "2026-12-07T18:30:00Z"
            )
            assertEquals(2, afterManualTransfer.size)
            assertTrue(afterManualTransfer.any {
                it.fromCategory == BudgetAllocationCalculator.RESERVE_CATEGORY &&
                    it.toCategory == "Личные расходы" &&
                    it.amount == 175.25
            })
            assertEquals(
                2,
                repository.readDomainSnapshot().budgetRedistributionTransfers.size
            )
            val afterManualUndo = repository.removeBudgetRedistributionProposal(
                manualProposal.fingerprint
            )
            assertEquals(listOf(preserved), afterManualUndo)
            assertEquals(
                listOf(preserved),
                repository.readDomainSnapshot().budgetRedistributionTransfers
            )
        } finally {
            database.close()
        }
        // JUnit4 requires every @Test method to have a void/Unit return type.
        // assertThrows returns the captured exception, so keep the enclosing
        // runBlocking expression explicitly Unit-valued.
        Unit
    }

    @Test
    fun roomResetClearsAllBudgetDataPreservesMigrationGateAndReplacesLocalBackupHistory() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "room-reset-test-").toFile()
        val automaticDirectory = root.resolve("automatic")
        val undoDirectory = root.resolve("undo")
        val restoreDirectory = root.resolve("restore")
        val preferencesName = "room-reset-test-preferences"
        val preferences = context.getSharedPreferences(preferencesName, 0)
        try {
            preferences.edit()
                .putBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, true)
                .putString("income", "250000")
                .putBoolean("dark_theme", true)
                .commit()

            database.legacyMigrationMarkerDao().upsert(migrationMarker())
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 25_000_000L,
                    savingsGoalPercent = 35.0,
                    reportingFirstStartDay = 7,
                    reportingFirstEndDay = 21,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = true,
                    analyticsAutoAllocationEnabled = true,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            val repository = RoomBudgetRepository(database)
            repository.updateDomainSnapshot { current ->
                current.copy(
                    expenses = listOf(
                        Expense(991L, "Покупка", "Пользовательская", 500.0, "2026-11-25")
                    ),
                    incomeEntries = listOf(
                        IncomeEntry(
                            id = "reset-income",
                            title = "Зарплата",
                            amount = 75_000.0,
                            date = "2026-11-25",
                            periodStart = "2026-11-24",
                            periodEnd = "2026-12-08"
                        )
                    ),
                    categories = listOf(BudgetCategory("Пользовательская", 100.0)),
                    reportingPeriodCategoryPlans = mapOf(
                        ("2026-11-24" to "2026-12-08") to mapOf("Пользовательская" to 100.0)
                    ),
                    recurringPayments = listOf(
                        RecurringPayment(
                            id = "reset-rent",
                            title = "Аренда",
                            amount = 20_000.0,
                            category = "Жильё",
                            dayOfMonth = 10,
                            active = true,
                            completedMonths = setOf("2026-11")
                        )
                    ),
                    flexiblePeriods = listOf(
                        FlexiblePeriodDefinition(
                            id = "reset-flexible",
                            name = "Пользовательский период",
                            start = LocalDate.parse("2026-11-01"),
                            end = LocalDate.parse("2026-11-15")
                        )
                    ),
                    manualCategoryAllocations = listOf(BudgetCategory("Пользовательская", 100.0)),
                    budgetRedistributionTransfers = listOf(
                        AppliedBudgetRedistributionTransfer(
                            periodStart = LocalDate.parse("2026-11-24"),
                            periodEnd = LocalDate.parse("2026-12-08"),
                            fromCategory = "Пользовательская",
                            toCategory = "Резерв",
                            amount = 10.0,
                            proposalFingerprint = "d".repeat(64),
                            appliedAt = "2026-11-26T12:00:00Z"
                        )
                    )
                )
            }

            val seeded = repository.readSnapshot()
            val backupJson = RoomBackupV2Codec.encode(
                snapshot = seeded,
                retainedPreferences = mapOf("dark_theme" to true),
                createdAt = Instant.parse("2026-12-01T10:00:00Z")
            )
            val validBackup: (String) -> Boolean = {
                runCatching { RoomBackupV2Codec.decode(it) }.isSuccess
            }
            val automaticStore = RoomBackupV2SafetySnapshotStore(automaticDirectory, validBackup, 6)
            val undoStore = RoomBackupV2SafetySnapshotStore(undoDirectory, validBackup, 1)
            val restoreStore = RoomBackupV2SafetySnapshotStore(restoreDirectory, validBackup)
            automaticStore.save(backupJson, 1_000L)
            undoStore.save(backupJson, 1_000L)
            val interruptedTempFile = undoDirectory.resolve(".room-backup-v2-interrupted.tmp")
            val unrelatedUndoFile = undoDirectory.resolve("unrelated.keep")
            interruptedTempFile.writeText("interrupted")
            unrelatedUndoFile.writeText("keep")
            restoreStore.save(backupJson, 1_000L)

            val undoSnapshotAttempts = AtomicInteger(0)
            val provider = RoomBudgetRepositoryProvider(
                beforeSuccessfulWrite = { undoSnapshotAttempts.incrementAndGet() },
                databaseFactory = { database }
            )
            val resetSource = RoomBudgetResetDataSource(
                context = context,
                provider = provider,
                automaticBackupDirectory = automaticDirectory,
                actionUndoDirectory = undoDirectory,
                restoreSafetyDirectory = restoreDirectory,
                preferencesFileName = preferencesName,
                refreshWidgets = {}
            )

            val reset = resetSource.reset(
                currentPeriodStart = "2026-11-24",
                currentPeriodEnd = "2026-12-08",
                selectedReportingPeriod = 1
            )
            assertTrue(reset.cleanupWarnings.toString(), reset.cleanupWarnings.isEmpty())
            assertEquals(0, undoSnapshotAttempts.get())
            assertTrue(reset.snapshot.expenses.isEmpty())
            assertTrue(reset.snapshot.incomeEntries.isEmpty())
            assertTrue(reset.snapshot.periodIncomes.isEmpty())
            assertEquals(
                listOf(
                    BudgetCategory("Продукты", 25.0),
                    BudgetCategory("Транспорт", 10.0),
                    BudgetCategory("Жильё и ЖКХ", 20.0),
                    BudgetCategory("Кафе и развлечения", 10.0),
                    BudgetCategory("Покупки", 10.0),
                    BudgetCategory("Здоровье", 5.0),
                    BudgetCategory("Накопления", 10.0),
                    BudgetCategory("Прочее", 10.0)
                ),
                reset.snapshot.categories
            )
            assertEquals(100_000.0, reset.snapshot.monthlyIncome, 0.001)
            assertEquals(10.0, reset.snapshot.savingsGoalPercent, 0.001)
            assertEquals(9, reset.snapshot.reportingFirstStartDay)
            assertEquals(23, reset.snapshot.reportingFirstEndDay)
            assertEquals("2026-11-24", reset.snapshot.currentPeriodStart)
            assertEquals("2026-12-08", reset.snapshot.currentPeriodEnd)
            assertEquals(1, reset.snapshot.selectedReportingPeriod)
            assertFalse(reset.snapshot.autoRedistributionEnabled)
            assertFalse(reset.snapshot.analyticsAutoAllocationEnabled)
            assertNull(reset.snapshot.manualCategoryAllocations)

            val persisted = provider.withReadyRepository { it.readDomainSnapshot() }
            assertEquals(seeded.migrationMarkers, persisted.migrationMarkers)
            assertTrue(persisted.expenses.isEmpty())
            assertTrue(persisted.incomeEntries.isEmpty())
            assertTrue(persisted.reportingPeriodCategoryPlans.isEmpty())
            assertTrue(persisted.recurringPayments.isEmpty())
            assertTrue(persisted.flexiblePeriods.isEmpty())
            assertNull(persisted.manualCategoryAllocations)
            assertTrue(persisted.budgetRedistributionTransfers.isEmpty())
            assertEquals(10_000_000L, persisted.budgetSettings?.baseIncomeMinorUnits)
            assertEquals(10.0, persisted.budgetSettings?.savingsGoalPercent ?: -1.0, 0.001)

            assertEquals(0, undoStore.validCount())
            assertFalse(interruptedTempFile.exists())
            assertTrue(unrelatedUndoFile.exists())
            assertEquals(0, restoreStore.validCount())
            assertEquals(1, automaticStore.validCount())
            val cleanBackup = RoomBackupV2Codec.decode(
                automaticStore.read(requireNotNull(automaticStore.latest()))
            )
            assertTrue(cleanBackup.snapshot.expenses.isEmpty())
            assertTrue(cleanBackup.snapshot.incomeEntries.isEmpty())

            assertEquals(
                setOf(
                    BudgetStorageBackendSelection.ROOM_SELECTED_KEY,
                    RoomActionUndoWriter.RESET_CUTOFF_KEY,
                    RoomAutomaticBackupWriter.LAST_SUCCESS_KEY
                ),
                preferences.all.keys
            )
            assertFalse(preferences.contains("income"))
            assertFalse(preferences.contains("dark_theme"))
        } finally {
            database.close()
            preferences.edit().clear().commit()
            root.deleteRecursively()
        }
    }

    @Test
    fun mainDataSourceSetFactoryRoutesPrimaryAdaptersForBothBackendsWithoutOpeningRoom() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = BudgetStore(context)

        val legacy = BudgetMainDataSourceSetFactory.create(
            context = context,
            legacyStore = store,
            backendOverride = BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES
        )
        assertTrue(legacy.screen is SharedPreferencesBudgetScreenDataSource)
        assertTrue(legacy.expenses is SharedPreferencesExpenseWriteDataSource)
        assertTrue(legacy.income is SharedPreferencesIncomeWriteDataSource)
        assertTrue(legacy.categories is SharedPreferencesCategoryWriteDataSource)
        assertTrue(legacy.recurringPayments is SharedPreferencesRecurringPaymentWriteDataSource)
        assertTrue(legacy.flexiblePeriods is SharedPreferencesFlexiblePeriodWriteDataSource)
        assertTrue(legacy.redistribution is SharedPreferencesBudgetRedistributionWriteDataSource)
        assertTrue(legacy.backup is SharedPreferencesBudgetBackupDataSource)
        assertTrue(legacy.automaticBackup is SharedPreferencesBudgetAutomaticBackupDataSource)
        assertTrue(legacy.reset is SharedPreferencesBudgetResetDataSource)
        assertTrue(legacy.periodSettings is SharedPreferencesBudgetPeriodSettingsDataSource)
        assertTrue(legacy.actionUndo is SharedPreferencesBudgetActionUndoDataSource)
        assertNull(legacy.roomProvider)

        val room = BudgetMainDataSourceSetFactory.create(
            context = context,
            legacyStore = store,
            backendOverride = BudgetStorageBackendSelection.Backend.ROOM
        )
        assertTrue(room.screen is RoomBudgetScreenDataSource)
        assertTrue(room.expenses is RoomExpenseWriteDataSource)
        assertTrue(room.income is RoomIncomeWriteDataSource)
        assertTrue(room.categories is RoomCategoryWriteDataSource)
        assertTrue(room.recurringPayments is RoomRecurringPaymentWriteDataSource)
        assertTrue(room.flexiblePeriods is RoomFlexiblePeriodWriteDataSource)
        assertTrue(room.redistribution is RoomBudgetRedistributionWriteDataSource)
        assertTrue(room.backup is RoomBudgetBackupDataSource)
        assertTrue(room.automaticBackup is RoomBudgetAutomaticBackupDataSource)
        assertTrue(room.reset is RoomBudgetResetDataSource)
        assertTrue(room.periodSettings is RoomBudgetPeriodSettingsDataSource)
        assertTrue(room.actionUndo is RoomActionUndoDataSource)
        assertNotNull(room.roomProvider)
        assertSame(room.roomProvider, RoomBudgetRepositoryProvider.forContext(context.applicationContext))

        val legacyScreen = BudgetScreenDataSourceFactory.create(
            context = context,
            backendOverride = BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES,
            legacyStore = store
        )
        val roomScreen = BudgetScreenDataSourceFactory.create(
            context = context,
            backendOverride = BudgetStorageBackendSelection.Backend.ROOM
        )
        assertTrue(legacyScreen is SharedPreferencesBudgetScreenDataSource)
        assertTrue(roomScreen is RoomBudgetScreenDataSource)
    }

    private fun migrationMarker() = LegacyMigrationMarkerEntity(
        migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
        sourceFingerprint = "b".repeat(64),
        completedAtEpochMillis = 1234L
    )

}
