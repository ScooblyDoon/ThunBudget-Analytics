package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class BudgetPlanningTest {
    @Test
    fun dividesRemainingBudgetAcrossTodayAndEndDateInclusively() {
        val result = calculateDailyLimit(
            remainingBudget = 900.0,
            periodStart = LocalDate.parse("2026-11-15"),
            periodEnd = LocalDate.parse("2026-11-17"),
            today = LocalDate.parse("2026-11-15")
        )
        assertEquals(3L, result.daysRemaining)
        assertEquals(300.0, result.amountPerDay, 0.001)
    }

    @Test
    fun startsCountingFromTodayWhenPeriodAlreadyStarted() {
        val result = calculateDailyLimit(
            remainingBudget = 800.0,
            periodStart = LocalDate.parse("2026-11-01"),
            periodEnd = LocalDate.parse("2026-11-17"),
            today = LocalDate.parse("2026-11-15")
        )
        assertEquals(3L, result.daysRemaining)
        assertEquals(800.0 / 3.0, result.amountPerDay, 0.001)
    }

    @Test
    fun returnsZeroWhenPeriodHasEnded() {
        val result = calculateDailyLimit(
            remainingBudget = 500.0,
            periodStart = LocalDate.parse("2026-11-01"),
            periodEnd = LocalDate.parse("2026-11-14"),
            today = LocalDate.parse("2026-11-15")
        )
        assertEquals(0L, result.daysRemaining)
        assertEquals(0.0, result.amountPerDay, 0.001)
    }

    @Test
    fun doesNotShowNegativeDailyAllowanceWhenBudgetIsExceeded() {
        val result = calculateDailyLimit(
            remainingBudget = -120.0,
            periodStart = LocalDate.parse("2026-11-15"),
            periodEnd = LocalDate.parse("2026-11-17"),
            today = LocalDate.parse("2026-11-15")
        )
        assertEquals(0.0, result.amountPerDay, 0.001)
    }
    @Test
    fun upcomingPaymentsReduceSpendableDailyAllowanceButNotTheHeadlineRemainder() {
        val result = calculateBudgetAvailability(
            remainingBudget = 11_961.0,
            upcomingPaymentsAmount = 1_500.0,
            periodStart = LocalDate.parse("2026-11-30"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-11-30")
        )

        assertEquals(11_961.0, result.remainingBudget, 0.001)
        assertEquals(1_500.0, result.upcomingPaymentsAmount, 0.001)
        assertEquals(10_461.0, result.remainingAfterCommitments, 0.001)
        assertEquals(9L, result.daysRemaining)
        assertEquals(1_162.333333, result.amountPerDay, 0.001)
    }

    @Test
    fun screenshotBalanceMatchesCategoryNetAfterOneThousandRublePayment() {
        val result = calculateBudgetAvailability(
            remainingBudget = 866.0,
            upcomingPaymentsAmount = 1_000.0,
            periodStart = LocalDate.parse("2026-12-07"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-12-07")
        )

        assertEquals(866.0, result.remainingBudget, 0.001)
        assertEquals(-134.0, result.remainingAfterCommitments, 0.001)
        assertEquals(0.0, result.amountPerDay, 0.001)
        assertEquals(2L, result.daysRemaining)
    }

    @Test
    fun alreadyRecordedFutureExpenseIsNotDeductedAgainFromRemainingBudget() {
        // The headline summary has already subtracted this dated expense.
        // Only a separate, still-unpaid recurring template is deducted here.
        val result = calculateBudgetAvailability(
            remainingBudget = 2_500.0,
            upcomingPaymentsAmount = 0.0,
            periodStart = LocalDate.parse("2026-12-07"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-12-07")
        )

        assertEquals(2_500.0, result.remainingBudget, 0.001)
        assertEquals(2_500.0, result.remainingAfterCommitments, 0.001)
        assertEquals(1_250.0, result.amountPerDay, 0.001)
    }


    @Test
    fun categoryBudgetReconciliationDetectsElevenRublesBeyondWholePeriodBudget() {
        val result = CategoryBudgetReconciliationCalculator.calculate(
            totalPeriodBudget = 36_895.0,
            categoryBudgetAmounts = listOf(
                11_289.87,
                4_261.3725,
                1_789.0,
                5_555.0,
                2_512.0,
                3_989.0,
                4_500.0,
                3_000.0, // Physical transfer category: "Резервные средства".
                10.0
            )
        )

        assertEquals(11.24, result.overallocatedAmount.toLegacyRubles(), 0.001)
        assertEquals(0L, result.unallocatedAmount.minorUnits)
        assertEquals(100.03047, result.allocatedPercent, 0.0001)
    }

    @Test
    fun categoryBudgetReconciliationKeepsOneKopeckPrecisionWhenBudgetMatches() {
        val result = CategoryBudgetReconciliationCalculator.calculate(
            totalPeriodBudget = 100.0,
            categoryBudgetAmounts = listOf(33.33, 33.33, 33.34)
        )

        assertEquals(0L, result.variance.minorUnits)
        assertEquals(100.0, result.allocatedPercent, 0.000001)
    }
}
