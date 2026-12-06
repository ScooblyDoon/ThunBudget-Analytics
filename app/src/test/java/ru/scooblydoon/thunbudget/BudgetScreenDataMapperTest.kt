package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetScreenDataMapperTest {

    @Test
    fun mapsRoomDomainSnapshotToOneMainScreenReadModel() {
        val start = "2026-11-24"
        val end = "2026-12-08"
        val marker = LegacyMigrationMarkerEntity(
            migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
            sourceFingerprint = "d".repeat(64),
            completedAtEpochMillis = 1234L
        )
        val settings = BudgetSettingsEntity(
            baseIncomeMinorUnits = 8_500_000L,
            savingsGoalPercent = 12.5,
            reportingFirstStartDay = 9,
            reportingFirstEndDay = 23,
            currentPeriodStartIso = start,
            currentPeriodEndIso = end,
            selectedReportingPeriod = 1,
            autoRedistributionEnabled = true,
            analyticsAutoAllocationEnabled = false,
            manualCategoryAllocationSnapshotPresent = false
        )
        val entries = listOf(
            IncomeEntry(
                id = "primary",
                title = "Зарплата",
                amount = 50_000.0,
                date = end,
                periodStart = start,
                periodEnd = end
            ),
            IncomeEntry(
                id = "carryover",
                title = "Перенос остатка",
                amount = 1_200.25,
                date = start,
                periodStart = start,
                periodEnd = end,
                isCarryover = true,
                linkedExpenseId = 51L
            ),
            IncomeEntry(
                id = "additional",
                title = "Премия",
                amount = 250.50,
                date = "2026-12-01",
                periodStart = start,
                periodEnd = end,
                isAdditional = true
            )
        )
        val domain = RoomBudgetDomainSnapshot(
            expenses = listOf(Expense(51L, "Покупка", "Продукты", 1_050.75, "2026-12-01")),
            incomeEntries = entries,
            categories = listOf(BudgetCategory("Продукты", 40.0), BudgetCategory("Резерв", 60.0)),
            reportingPeriodCategoryPlans = mapOf(
                (start to end) to mapOf("Продукты" to 40.0, "Резерв" to 60.0)
            ),
            recurringPayments = listOf(
                RecurringPayment(
                    id = "rent-1",
                    title = "Аренда",
                    amount = 25_000.0,
                    category = "Жильё",
                    dayOfMonth = 10,
                    completedMonths = setOf("2026-11")
                )
            ),
            flexiblePeriods = listOf(
                FlexiblePeriodDefinition(
                    id = "holiday",
                    name = "Отпуск",
                    start = LocalDate.parse("2026-12-01"),
                    end = LocalDate.parse("2026-12-07")
                )
            ),
            manualCategoryAllocations = null,
            budgetRedistributionTransfers = listOf(
                AppliedBudgetRedistributionTransfer(
                    periodStart = LocalDate.parse(start),
                    periodEnd = LocalDate.parse(end),
                    fromCategory = "Резерв",
                    toCategory = "Продукты",
                    amount = 100.25,
                    proposalFingerprint = "e".repeat(64),
                    appliedAt = "2026-11-25T10:00:00Z"
                )
            ),
            budgetSettings = settings,
            migrationMarkers = listOf(marker)
        )

        val result = BudgetScreenDataMapper.fromRoom(domain)

        assertEquals(domain.expenses, result.expenses)
        assertEquals(entries, result.incomeEntries)
        assertEquals(domain.categories, result.categories)
        assertEquals(domain.reportingPeriodCategoryPlans, result.reportingPeriodCategoryPlans)
        assertEquals(domain.recurringPayments, result.recurringPayments)
        assertEquals(domain.flexiblePeriods, result.flexiblePeriods)
        assertNull(result.manualCategoryAllocations)
        assertEquals(domain.budgetRedistributionTransfers, result.budgetRedistributionTransfers)
        assertEquals(85_000.0, result.monthlyIncome, 0.0001)
        assertEquals(12.5, result.savingsGoalPercent, 0.0001)
        assertEquals(9, result.reportingFirstStartDay)
        assertEquals(23, result.reportingFirstEndDay)
        assertEquals(start, result.currentPeriodStart)
        assertEquals(end, result.currentPeriodEnd)
        assertEquals(1, result.selectedReportingPeriod)
        assertTrue(result.autoRedistributionEnabled)
        assertEquals(false, result.analyticsAutoAllocationEnabled)

        val period = result.periodIncomes.single()
        assertEquals(start, period.start)
        assertEquals(end, period.end)
        assertEquals(51_450.75, period.amount, 0.0001)
        assertEquals(50_250.50, period.earnedAmount, 0.0001)
        assertEquals(1_200.25, period.carryoverAmount, 0.0001)
        assertEquals(250.50, period.additionalAmount, 0.0001)
    }

    @Test
    fun periodIncomeAggregationIsSinglePassCompatibleForIndependentFlagsAndOrdering() {
        val entries = listOf(
            IncomeEntry(
                id = "later-base",
                title = "Зарплата",
                amount = 100.10,
                date = "2026-11-25",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08"
            ),
            IncomeEntry(
                id = "later-carry-extra",
                title = "Перенос и возврат",
                amount = 0.20,
                date = "2026-11-24",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08",
                isCarryover = true,
                isAdditional = true
            ),
            IncomeEntry(
                id = "earlier-income",
                title = "Доход",
                amount = 10.01,
                date = "2026-10-25",
                periodStart = "2026-10-24",
                periodEnd = "2026-11-08"
            ),
            IncomeEntry(
                id = "later-extra",
                title = "Кэшбэк",
                amount = 5.05,
                date = "2026-12-01",
                periodStart = "2026-11-24",
                periodEnd = "2026-12-08",
                isAdditional = true
            )
        )

        val result = BudgetScreenDataMapper.aggregatePeriodIncomes(entries)

        assertEquals(listOf("2026-10-24", "2026-11-24"), result.map { it.start })
        val earlier = result[0]
        assertEquals(10.01, earlier.amount, 0.0001)
        assertEquals(10.01, earlier.earnedAmount, 0.0001)
        assertEquals(0.0, earlier.carryoverAmount, 0.0001)
        assertEquals(0.0, earlier.additionalAmount, 0.0001)

        val later = result[1]
        assertEquals(105.35, later.amount, 0.0001)
        assertEquals(105.15, later.earnedAmount, 0.0001)
        assertEquals(0.20, later.carryoverAmount, 0.0001)
        assertEquals(5.25, later.additionalAmount, 0.0001)
    }

    @Test
    fun roomPeriodIncomeAggregationUsesIntegerKopecksAndSeparatesCarryover() {
        val start = "2026-11-09"
        val end = "2026-11-23"
        val entries = listOf(
            IncomeEntry("base", "Доход", 54_000.10, end, start, end),
            IncomeEntry("carry", "Перенос", 0.20, start, start, end, isCarryover = true, linkedExpenseId = 5L),
            IncomeEntry("extra", "Дополнительный доход", 700.05, "2026-11-15", start, end, isAdditional = true)
        )

        val period = BudgetScreenDataMapper.aggregatePeriodIncomes(entries).single()

        assertEquals(54_700.35, period.amount, 0.0001)
        assertEquals(54_700.15, period.earnedAmount, 0.0001)
        assertEquals(0.20, period.carryoverAmount, 0.0001)
        assertEquals(700.05, period.additionalAmount, 0.0001)
    }
}
