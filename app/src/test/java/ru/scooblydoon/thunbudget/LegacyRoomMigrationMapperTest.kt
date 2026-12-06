package ru.scooblydoon.thunbudget

import java.time.LocalDate
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyRoomMigrationMapperTest {

    private val periodStart = "2026-11-09"
    private val periodEnd = "2026-11-23"

    private fun snapshot(
        settings: LegacyRoomMigrationSettings = LegacyRoomMigrationSettings(
            monthlyIncomeRubles = 100_000.0,
            savingsGoalPercent = 12.5,
            reportingFirstStartDay = 9,
            reportingFirstEndDay = 23,
            currentPeriodStartIso = periodStart,
            currentPeriodEndIso = periodEnd,
            selectedReportingPeriod = 0,
            autoRedistributionEnabled = true,
            analyticsAutoAllocationEnabled = false,
            incomeLedgerMigrationCompleted = true
        ),
        expenses: List<Expense> = listOf(
            Expense(101L, "Продукты", "Продукты", 1500.25, "2026-11-10"),
            Expense(102L, "Автобус", "Транспорт", 75.0, "2026-11-11")
        ),
        incomeEntries: List<IncomeEntry> = listOf(
            IncomeEntry(
                id = "income-main-1",
                title = "Зарплата",
                amount = 54_000.0,
                date = periodEnd,
                periodStart = periodStart,
                periodEnd = periodEnd
            ),
            IncomeEntry(
                id = "income-carry-1",
                title = "Перенос средств",
                amount = 1_500.25,
                date = periodStart,
                periodStart = periodStart,
                periodEnd = periodEnd,
                isCarryover = true,
                linkedExpenseId = 101L
            ),
            IncomeEntry(
                id = "income-additional-1",
                title = "Дополнительный доход",
                amount = 750.10,
                date = "2026-11-15",
                periodStart = periodStart,
                periodEnd = periodEnd,
                isAdditional = true
            )
        ),
        categories: List<BudgetCategory> = listOf(
            BudgetCategory("Продукты", 45.0, true, priorityCategory = true, minimumProtectedRemainingPercent = 35.0),
            BudgetCategory("Транспорт", 20.0, false),
            BudgetCategory("Перенос средств", 0.0, true)
        ),
        plans: Map<Pair<String, String>, Map<String, Double>> = mapOf(
            (periodStart to periodEnd) to mapOf("Продукты" to 45.0, "Транспорт" to 20.0)
        ),
        recurringPayments: List<RecurringPayment> = listOf(
            RecurringPayment(
                id = "rent-1",
                title = "Аренда",
                amount = 25_000.50,
                category = "Жильё",
                dayOfMonth = 10,
                active = true,
                completedMonths = setOf("2026-10", "2026-11")
            )
        ),
        flexiblePeriods: List<FlexiblePeriodDefinition> = listOf(
            FlexiblePeriodDefinition("trip-1", "Отпуск", LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-10")),
            FlexiblePeriodDefinition("trip-2", "Отпуск 2", LocalDate.parse("2026-11-11"), LocalDate.parse("2026-11-30"))
        ),
        manualAllocation: List<BudgetCategory>? = listOf(
            BudgetCategory("Продукты", 50.0, true, priorityCategory = true, minimumProtectedRemainingPercent = 40.0),
            BudgetCategory("Транспорт", 50.0, false)
        ),
        transfers: List<AppliedBudgetRedistributionTransfer> = listOf(
            AppliedBudgetRedistributionTransfer(
                periodStart = LocalDate.parse(periodStart),
                periodEnd = LocalDate.parse(periodEnd),
                fromCategory = "Транспорт",
                toCategory = "Продукты",
                amount = 125.50,
                proposalFingerprint = "a".repeat(64),
                appliedAt = "2026-11-12T10:15:30.000Z"
            )
        )
    ) = LegacyRoomMigrationSnapshot(
        expenses = expenses,
        incomeEntries = incomeEntries,
        categories = categories,
        reportingPeriodCategoryPlans = plans,
        recurringPayments = recurringPayments,
        flexiblePeriods = flexiblePeriods,
        manualCategoryAllocations = manualAllocation,
        budgetRedistributionTransfers = transfers,
        settings = settings
    )

    @Test
    fun mapsAllFinancialRecordsToExactKopecksAndPreservesIdsAndFlags() {
        val batch = LegacyRoomMigrationMapper.map(snapshot())

        assertEquals(2, batch.expenses.size)
        assertEquals(102L, batch.expenses[0].id)
        assertEquals(150025L, batch.expenses.first { it.id == 101L }.amountMinorUnits)
        assertEquals("Продукты", batch.expenses.first { it.id == 101L }.categoryName)

        assertEquals(3, batch.incomeEntries.size)
        val primary = batch.incomeEntries.first { it.id == "income-main-1" }
        assertEquals(5_400_000L, primary.amountMinorUnits)
        assertTrue(!primary.isLegacyAggregate && !primary.isCarryover && !primary.isAdditional)
        val carryover = batch.incomeEntries.first { it.id == "income-carry-1" }
        assertEquals(150025L, carryover.amountMinorUnits)
        assertTrue(carryover.isCarryover)
        assertEquals(101L, carryover.linkedExpenseId)
        val additional = batch.incomeEntries.first { it.id == "income-additional-1" }
        assertEquals(75010L, additional.amountMinorUnits)
        assertTrue(additional.isAdditional)

        assertEquals(2, batch.summary.expenseCount)
        assertEquals(3, batch.summary.incomeEntryCount)
        assertEquals(5_625_035L, batch.summary.incomeTotalMinorUnits)
    }

    @Test
    fun legacyPeriodAggregateIsNotImportedAsASecondIncomeLedger() {
        val batch = LegacyRoomMigrationMapper.map(snapshot())
        // The mapper receives the canonical journal only; period_incomes is intentionally absent.
        assertEquals(setOf("income-main-1", "income-carry-1", "income-additional-1"), batch.incomeEntries.map { it.id }.toSet())
        assertEquals(5_625_035L, batch.summary.incomeTotalMinorUnits)
    }

    @Test
    fun rejectsCarryoverRowsWithMissingExpenseReferences() {
        val source = snapshot().copy(
            expenses = emptyList()
        )
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source)
        }
    }

    @Test
    fun rejectsCarryoverRowsWhoseAmountDiffersFromTheLinkedExpense() {
        val original = snapshot()
        val source = original.copy(
            expenses = listOf(
                original.expenses.first().copy(amount = 1_500.24),
                original.expenses.last()
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source)
        }
    }

    @Test
    fun rejectsMultipleCarryoverRowsLinkedToTheSameExpense() {
        val source = snapshot()
        val secondCarryover = source.incomeEntries.first { it.linkedExpenseId != null }
            .copy(id = "income-carry-duplicate")
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(
                source.copy(incomeEntries = source.incomeEntries + secondCarryover)
            )
        }
    }

    @Test
    fun preservesCategoryHistoryRecurringCompletionsAndUserPeriods() {
        val batch = LegacyRoomMigrationMapper.map(snapshot())

        assertEquals(3, batch.categories.size)
        assertEquals(listOf(0, 1, 2), batch.categories.map { it.sortOrder })
        assertEquals(listOf(0, 1), batch.manualCategoryAllocations.map { it.sortOrder })
        assertEquals(true, batch.categories.first { it.name == "Продукты" }.protectedFromRedistribution)
        assertEquals(true, batch.categories.first { it.name == "Продукты" }.priorityCategory)
        assertEquals(35.0, batch.categories.first { it.name == "Продукты" }.minimumProtectedRemainingPercent, 0.001)
        assertEquals(true, batch.manualCategoryAllocations.first { it.categoryName == "Продукты" }.priorityCategory)
        assertEquals(40.0, batch.manualCategoryAllocations.first { it.categoryName == "Продукты" }.minimumProtectedRemainingPercent, 0.001)
        assertEquals(2, batch.periodCategoryPlans.size)
        assertEquals(1, batch.recurringPayments.size)
        assertEquals(2, batch.recurringPaymentCompletions.size)
        assertEquals(setOf("2026-10", "2026-11"), batch.recurringPaymentCompletions.map { it.yearMonth }.toSet())
        assertEquals(2, batch.flexiblePeriods.size)
        assertEquals("trip-1", batch.flexiblePeriods.first().id)
        assertEquals(2, batch.manualCategoryAllocations.size)
    }

    @Test
    fun mapsSettingsAndBudgetOnlyTransfersWithoutTreatingThemAsExpenses() {
        val batch = LegacyRoomMigrationMapper.map(snapshot())

        assertEquals(10_000_000L, batch.budgetSettings.baseIncomeMinorUnits)
        assertEquals(12.5, batch.budgetSettings.savingsGoalPercent!!, 0.0)
        assertEquals(9, batch.budgetSettings.reportingFirstStartDay)
        assertEquals(23, batch.budgetSettings.reportingFirstEndDay)
        assertEquals(periodStart, batch.budgetSettings.currentPeriodStartIso)
        assertEquals(0, batch.budgetSettings.selectedReportingPeriod)
        assertEquals(true, batch.budgetSettings.autoRedistributionEnabled)
        assertEquals(false, batch.budgetSettings.analyticsAutoAllocationEnabled)
        assertTrue(batch.budgetSettings.manualCategoryAllocationSnapshotPresent)

        assertEquals(1, batch.budgetRedistributionTransfers.size)
        assertEquals(12550L, batch.budgetRedistributionTransfers.single().amountMinorUnits)
        assertEquals("2026-11-12T10:15:30.000Z", batch.budgetRedistributionTransfers.single().appliedAtIso)
        assertEquals(2, batch.summary.expenseCount)
        assertEquals(150025L + 7500L, batch.summary.expenseTotalMinorUnits)
    }

    @Test
    fun transferIdsAndSourceFingerprintAreDeterministic() {
        val original = snapshot()
        val reordered = original.copy(
            expenses = original.expenses.reversed(),
            incomeEntries = original.incomeEntries.reversed(),
            recurringPayments = original.recurringPayments.reversed(),
            flexiblePeriods = original.flexiblePeriods.reversed(),
            budgetRedistributionTransfers = original.budgetRedistributionTransfers.reversed()
        )
        val first = LegacyRoomMigrationMapper.map(original)
        val second = LegacyRoomMigrationMapper.map(reordered)

        assertEquals(first.sourceFingerprint, second.sourceFingerprint)
        assertEquals(
            first.budgetRedistributionTransfers.single().id,
            second.budgetRedistributionTransfers.single().id
        )
        assertEquals(64, first.sourceFingerprint.length)
    }

    @Test
    fun sourceFingerprintChangesWhenUserVisibleCategoryOrderChanges() {
        val original = snapshot()
        val reorderedCategories = original.copy(categories = original.categories.reversed())
        val reorderedManualSnapshot = original.copy(
            manualCategoryAllocations = original.manualCategoryAllocations?.reversed()
        )

        assertNotEquals(
            LegacyRoomMigrationMapper.map(original).sourceFingerprint,
            LegacyRoomMigrationMapper.map(reorderedCategories).sourceFingerprint
        )
        assertNotEquals(
            LegacyRoomMigrationMapper.map(original).sourceFingerprint,
            LegacyRoomMigrationMapper.map(reorderedManualSnapshot).sourceFingerprint
        )
    }

    @Test
    fun sourceFingerprintChangesWhenPriorityFloorOrFlagChanges() {
        val original = snapshot()
        val changedCategory = original.copy(
            categories = original.categories.map {
                if (it.name == "Продукты") it.copy(minimumProtectedRemainingPercent = 36.0) else it
            }
        )
        val changedManual = original.copy(
            manualCategoryAllocations = original.manualCategoryAllocations?.map {
                if (it.name == "Продукты") it.copy(priorityCategory = false) else it
            }
        )
        assertNotEquals(
            LegacyRoomMigrationMapper.map(original).sourceFingerprint,
            LegacyRoomMigrationMapper.map(changedCategory).sourceFingerprint
        )
        assertNotEquals(
            LegacyRoomMigrationMapper.map(original).sourceFingerprint,
            LegacyRoomMigrationMapper.map(changedManual).sourceFingerprint
        )
    }

    @Test
    fun sourceFingerprintChangesWhenPersistedFinancialDataChanges() {
        val original = snapshot()
        val changed = original.copy(
            expenses = original.expenses + Expense(103L, "Кофе", "Кафе", 99.0, "2026-11-12")
        )
        assertNotEquals(
            LegacyRoomMigrationMapper.map(original).sourceFingerprint,
            LegacyRoomMigrationMapper.map(changed).sourceFingerprint
        )
    }

    @Test
    fun createsStableMigrationMarkerWithSourceFingerprint() {
        val batch = LegacyRoomMigrationMapper.map(snapshot())
        val marker = batch.migrationMarker(completedAtEpochMillis = 1234L)

        assertEquals(LegacyRoomMigrationMapper.MIGRATION_KEY, marker.migrationKey)
        assertEquals(batch.sourceFingerprint, marker.sourceFingerprint)
        assertEquals(1234L, marker.completedAtEpochMillis)
    }

    @Test
    fun refusesToMigrateUntilLegacyIncomeJournalMigrationHasCompleted() {
        val source = snapshot(
            settings = snapshot().settings.copy(incomeLedgerMigrationCompleted = false)
        )
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source)
        }
    }

    @Test
    fun rejectsDuplicateIdsInvalidPeriodsAndInvalidAmountsInsteadOfDroppingRows() {
        val source = snapshot()
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source.copy(expenses = source.expenses + source.expenses.first()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source.copy(expenses = listOf(source.expenses.first().copy(amount = Double.NaN))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source.copy(incomeEntries = listOf(source.incomeEntries.first().copy(periodEnd = "2026-11-01"))))
        }
    }

    @Test
    fun detectsOverflowWhenCalculatingReconciliationTotals() {
        val huge = 50_000_000_000_000_000.0
        val source = snapshot(
            expenses = listOf(
                Expense(201L, "Большая сумма 1", "Прочее", huge, "2026-11-10"),
                Expense(202L, "Большая сумма 2", "Прочее", huge, "2026-11-11")
            ),
            incomeEntries = emptyList(),
            recurringPayments = emptyList(),
            flexiblePeriods = emptyList(),
            manualAllocation = null,
            transfers = emptyList()
        )
        assertThrows(ArithmeticException::class.java) {
            LegacyRoomMigrationMapper.map(source)
        }
    }
    @Test
    fun preservesExactCategoryLabelsAcrossCurrentHistoricalAndManualPlans() {
        val source = snapshot(
            categories = listOf(
                BudgetCategory(" Продукты ", 45.0, true),
                BudgetCategory("Транспорт", 20.0, false)
            ),
            plans = mapOf(
                (periodStart to periodEnd) to mapOf(" Продукты " to 45.0, "Транспорт" to 20.0)
            ),
            manualAllocation = listOf(
                BudgetCategory(" Продукты ", 50.0, true),
                BudgetCategory("Транспорт", 50.0, false)
            )
        )

        val batch = LegacyRoomMigrationMapper.map(source)

        assertTrue(batch.categories.any { it.name == " Продукты " })
        assertTrue(batch.periodCategoryPlans.any { it.categoryName == " Продукты " })
        assertTrue(batch.manualCategoryAllocations.any { it.categoryName == " Продукты " })
    }

    @Test
    fun refusesToSilentlyDropAnEmptyHistoricalPeriodPlan() {
        val source = snapshot(
            plans = mapOf((periodStart to periodEnd) to emptyMap())
        )

        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source)
        }
    }

    @Test
    fun distinguishesMissingManualSnapshotFromAnIntentionallyEmptySnapshot() {
        val missing = LegacyRoomMigrationMapper.map(snapshot(manualAllocation = null))
        val intentionallyEmpty = LegacyRoomMigrationMapper.map(snapshot(manualAllocation = emptyList()))

        assertTrue(!missing.budgetSettings.manualCategoryAllocationSnapshotPresent)
        assertTrue(intentionallyEmpty.budgetSettings.manualCategoryAllocationSnapshotPresent)
        assertEquals(emptyList<ManualCategoryAllocationEntity>(), intentionallyEmpty.manualCategoryAllocations)
        assertNotEquals(missing.sourceFingerprint, intentionallyEmpty.sourceFingerprint)
    }

    @Test
    fun rejectsPositiveLegacyAmountsThatRoundDownToZeroKopecks() {
        val source = snapshot(
            expenses = listOf(Expense(901L, "Слишком малая сумма", "Прочее", 0.001, "2026-11-10")),
            incomeEntries = emptyList(),
            recurringPayments = emptyList(),
            flexiblePeriods = emptyList(),
            manualAllocation = null,
            transfers = emptyList()
        )

        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationMapper.map(source)
        }
    }

    @Test
    fun sourceFingerprintIsIndependentOfTheDeviceDefaultLocale() {
        val originalLocale = Locale.getDefault()
        try {
            val rootFingerprint = LegacyRoomMigrationMapper.map(snapshot()).sourceFingerprint
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val turkishFingerprint = LegacyRoomMigrationMapper.map(snapshot()).sourceFingerprint

            assertEquals(rootFingerprint, turkishFingerprint)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

}
