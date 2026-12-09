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
    fun upcomingPaymentsAreForecastOnlyAndDoNotReduceActualDailyAllowance() {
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
        assertEquals(1_329.0, result.amountPerDay, 0.001)
    }

    @Test
    fun futureCommitmentsAreSeparatedFromActualSpendingAndShowShortfall() {
        val result = calculateCategoryBudgetAvailability(
            budget = 97.0,
            actualSpent = 0.0,
            reservedAmount = 2_390.0
        )

        assertEquals(0.0, result.actualSpent, 0.001)
        assertEquals(2_390.0, result.reservedAmount, 0.001)
        assertEquals(97.0, result.fundedCommitments, 0.001)
        assertEquals(97.0, result.freeToSpend, 0.001)
        assertEquals(0.0, result.actualOverspend, 0.001)
        assertEquals(2_293.0, result.commitmentShortfall, 0.001)
        assertEquals(-2_293.0, result.remainingAfterCommitments, 0.001)
    }

    @Test
    fun fullyCoveredCommitmentsLeaveOnlyTheTrulyFreeAmount() {
        val result = calculateCategoryBudgetAvailability(
            budget = 500.0,
            actualSpent = 100.0,
            reservedAmount = 150.0
        )

        assertEquals(400.0, result.freeToSpend, 0.001)
        assertEquals(150.0, result.fundedCommitments, 0.001)
        assertEquals(0.0, result.commitmentShortfall, 0.001)
        assertEquals(0.0, result.actualOverspend, 0.001)
        assertEquals(80.0, result.freePercent!!, 0.001)
    }

    @Test
    fun actualOverspendAndCommitmentShortfallRemainSeparate() {
        val result = calculateCategoryBudgetAvailability(
            budget = 100.0,
            actualSpent = 120.0,
            reservedAmount = 30.0
        )

        assertEquals(20.0, result.actualOverspend, 0.001)
        assertEquals(30.0, result.commitmentShortfall, 0.001)
        assertEquals(0.0, result.fundedCommitments, 0.001)
        assertEquals(0.0, result.freeToSpend, 0.001)
        assertEquals(-50.0, result.remainingAfterCommitments, 0.001)
    }

    @Test
    fun signedRefundAmountsPreserveThePreviousFreeBalanceCalculation() {
        val result = calculateCategoryBudgetAvailability(
            budget = 100.0,
            actualSpent = -20.0,
            reservedAmount = 10.0
        )

        assertEquals(-20.0, result.actualSpent, 0.001)
        assertEquals(110.0, result.remainingAfterCommitments, 0.001)
        assertEquals(120.0, result.freeToSpend, 0.001)
        assertEquals(120.0, result.freePercent!!, 0.001)
        assertEquals(0.0, result.actualOverspend, 0.001)
        assertEquals(0.0, result.commitmentShortfall, 0.001)
    }

    @Test
    fun categoryAvailabilityTreatsMissingBudgetAsUnfundedCommitments() {
        val result = calculateCategoryBudgetAvailability(
            budget = 0.0,
            actualSpent = 0.0,
            reservedAmount = 650.0
        )

        assertEquals(0.0, result.actualOverspend, 0.001)
        assertEquals(650.0, result.commitmentShortfall, 0.001)
        assertEquals(null, result.freePercent)
    }

    @Test
    fun invalidCategoryAmountsAreSafelyNormalized() {
        val result = calculateCategoryBudgetAvailability(
            budget = Double.NaN,
            actualSpent = Double.POSITIVE_INFINITY,
            reservedAmount = -20.0
        )

        assertEquals(0.0, result.budget, 0.001)
        assertEquals(0.0, result.actualSpent, 0.001)
        assertEquals(0.0, result.reservedAmount, 0.001)
        assertEquals(0.0, result.commitmentShortfall, 0.001)
    }

    @Test
    fun screenshotForecastDoesNotReduceTheActualDailyAllowance() {
        val result = calculateBudgetAvailability(
            remainingBudget = 866.0,
            upcomingPaymentsAmount = 1_000.0,
            periodStart = LocalDate.parse("2026-12-07"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-12-07")
        )

        assertEquals(866.0, result.remainingBudget, 0.001)
        assertEquals(-134.0, result.remainingAfterCommitments, 0.001)
        assertEquals(433.0, result.amountPerDay, 0.001)
        assertEquals(2L, result.daysRemaining)
    }

    @Test
    fun screenshotWithEightyFourActualRublesAndFuturePaymentsKeepsPositiveDailyAllowance() {
        val result = calculateBudgetAvailability(
            remainingBudget = 84.0,
            upcomingPaymentsAmount = 3_040.0,
            periodStart = LocalDate.parse("2026-12-09"),
            periodEnd = LocalDate.parse("2026-12-15"),
            today = LocalDate.parse("2026-12-09")
        )

        assertEquals(84.0, result.remainingBudget, 0.001)
        assertEquals(-2_956.0, result.remainingAfterCommitments, 0.001)
        assertEquals(12.0, result.amountPerDay, 0.001)
        assertEquals(7L, result.daysRemaining)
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
    fun virtualBufferOverdrawOfSeventeenKopecksIsRemovedFromRecipientAndPhysicalReserveIsPreserved() {
        val result = CategoryBudgetReconciliationCalculator.reconcile(
            totalPeriodBudget = 36_895.0,
            categoryBudgetAmounts = linkedMapOf(
                "Продукты" to 11_290.0,
                "Транспорт" to 4_250.17,
                "Жильё и ЖКХ" to 1_789.0,
                "Кафе и развлечения" to 5_555.0,
                "Личные расходы" to 2_512.0,
                "Здоровье" to 3_989.0,
                "Непредвиденные расходы" to 4_500.0,
                "Резервные средства" to 3_000.0,
                "Другое" to 10.0
            ),
            preferredReductionAmounts = mapOf("Транспорт" to 0.17),
            protectedCategoryNames = setOf("Резервные средства")
        )

        assertEquals(36_895.0, result.allocatedCategoryBudget.toLegacyRubles(), 0.001)
        assertEquals(0.0, result.overallocatedAmount.toLegacyRubles(), 0.001)
        assertEquals(0.0, result.unallocatedAmount.toLegacyRubles(), 0.001)
        assertEquals(4_250.0, result.categoryBudgetAmounts["Транспорт"]!!.toLegacyRubles(), 0.001)
        assertEquals(3_000.0, result.categoryBudgetAmounts["Резервные средства"]!!.toLegacyRubles(), 0.001)
        assertEquals(100.0, result.allocatedPercent, 0.000001)
    }

    @Test
    fun baseShareOverAllocationIsBalancedProportionallyWithoutChangingPhysicalReserve() {
        val result = CategoryBudgetReconciliationCalculator.reconcile(
            totalPeriodBudget = 36_895.0,
            categoryBudgetAmounts = linkedMapOf(
                "Продукты" to 11_289.87,
                "Транспорт" to 4_261.37,
                "Жильё и ЖКХ" to 1_789.0,
                "Кафе и развлечения" to 5_555.0,
                "Личные расходы" to 2_512.0,
                "Здоровье" to 3_989.0,
                "Непредвиденные расходы" to 4_500.0,
                "Резервные средства" to 3_000.0,
                "Другое" to 10.0
            ),
            protectedCategoryNames = setOf("Резервные средства")
        )

        assertEquals(36_895.0, result.allocatedCategoryBudget.toLegacyRubles(), 0.001)
        assertEquals(0.0, result.overallocatedAmount.toLegacyRubles(), 0.001)
        assertEquals(3_000.0, result.categoryBudgetAmounts["Резервные средства"]!!.toLegacyRubles(), 0.001)
        assertEquals(100.0, result.allocatedPercent, 0.000001)
    }

    @Test
    fun virtualBufferTransferDebitsIncludeOnlyMatchingPeriodVirtualBufferTransfers() {
        val start = LocalDate.parse("2026-11-24")
        val end = LocalDate.parse("2026-12-08")
        val fingerprint = "a".repeat(64)
        val ledger = listOf(
            AppliedBudgetRedistributionTransfer(
                periodStart = start,
                periodEnd = end,
                fromCategory = BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
                toCategory = "Транспорт",
                amount = 0.17,
                proposalFingerprint = fingerprint,
                appliedAt = "2026-12-08T10:00:00Z"
            ),
            AppliedBudgetRedistributionTransfer(
                periodStart = start,
                periodEnd = end,
                fromCategory = BudgetAllocationCalculator.RESERVE_CATEGORY,
                toCategory = "Продукты",
                amount = 7.0,
                proposalFingerprint = fingerprint,
                appliedAt = "2026-12-08T10:01:00Z"
            ),
            AppliedBudgetRedistributionTransfer(
                periodStart = start.minusDays(14),
                periodEnd = start.minusDays(1),
                fromCategory = BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
                toCategory = "Здоровье",
                amount = 2.0,
                proposalFingerprint = fingerprint,
                appliedAt = "2026-11-24T10:00:00Z"
            )
        )

        val debits = BudgetRedistributionCalculator.virtualBufferTransferDebits(start, end, ledger)

        assertEquals(0.17, debits["Транспорт"]!!, 0.001)
        assertEquals(false, debits.containsKey("Продукты"))
        assertEquals(false, debits.containsKey("Здоровье"))
    }

    @Test
    fun categoryBudgetReconciliationKeepsOneKopeckPrecisionWhenBudgetMatches() {
        val result = CategoryBudgetReconciliationCalculator.reconcile(
            totalPeriodBudget = 100.0,
            categoryBudgetAmounts = linkedMapOf(
                "Продукты" to 33.33,
                "Транспорт" to 33.33,
                "Жильё и ЖКХ" to 33.34
            )
        )

        assertEquals(100.0, result.allocatedCategoryBudget.toLegacyRubles(), 0.001)
        assertEquals(0.0, result.variance.toLegacyRubles(), 0.001)
        assertEquals(100.0, result.allocatedPercent, 0.000001)
    }

}
