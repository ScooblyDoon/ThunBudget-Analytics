package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class BudgetWidgetSizingTest {
    @Test fun horizontalVariantStartsAtTwoByOne() {
        assertEquals(
            BudgetWidgetLayout.COMPACT_HORIZONTAL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 130f, 51f)
        )
    }

    @Test fun verticalVariantStartsAtOneByTwo() {
        assertEquals(
            BudgetWidgetLayout.COMPACT_VERTICAL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.VERTICAL, 57f, 117f)
        )
    }

    @Test fun horizontalTwoByTwoRevealsAdditionalMetrics() {
        assertEquals(
            BudgetWidgetLayout.COMPACT_DETAILS,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 130f, 117f)
        )
    }

    @Test fun narrowVerticalWidgetRevealsMoreInformationWhenExpandedDownward() {
        assertEquals(
            BudgetWidgetLayout.VERTICAL_TALL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.VERTICAL, 57f, 190f)
        )
    }

    @Test fun widerWidgetGrowsIntoMediumLayout() {
        assertEquals(
            BudgetWidgetLayout.MEDIUM,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 220f, 110f)
        )
    }

    @Test fun narrowerWidgetGrowsDownIntoTallLayout() {
        assertEquals(
            BudgetWidgetLayout.TALL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 150f, 220f)
        )
    }

    @Test fun widgetGrowsIntoLargeLayoutWhenBothAxesAreExpanded() {
        assertEquals(
            BudgetWidgetLayout.LARGE,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 260f, 220f)
        )
    }

    @Test fun forecastCombinesActualRunRateAndKnownFutureCosts() {
        val forecast = BudgetWidgetForecastCalculator.calculate(
            periodStart = java.time.LocalDate.parse("2026-11-01"),
            periodEnd = java.time.LocalDate.parse("2026-11-06"),
            today = java.time.LocalDate.parse("2026-11-03"),
            expenses = listOf(
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-01"), 1_000.0, "Продукты"),
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-03"), 2_000.0, "Продукты"),
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-04"), 500.0, "Продукты"),
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-07"), 700.0, "Продукты")
            ),
            reservedRecurring = 300.0,
            plannedBudget = 20_000.0
        )

        assertEquals(3_000.0, forecast.actualSpent, 0.001)
        assertEquals(6_800.0, forecast.expectedSpent!!, 0.001)
        assertEquals(13_200.0, forecast.expectedRemaining!!, 0.001)
    }

    @Test fun forecastIsUnavailableWithoutActualSpendingHistory() {
        val forecast = BudgetWidgetForecastCalculator.calculate(
            periodStart = java.time.LocalDate.parse("2026-11-01"),
            periodEnd = java.time.LocalDate.parse("2026-11-06"),
            today = java.time.LocalDate.parse("2026-11-03"),
            expenses = listOf(BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-04"), 500.0, "Продукты")),
            reservedRecurring = 300.0,
            plannedBudget = 20_000.0
        )

        assertEquals(0.0, forecast.actualSpent, 0.001)
        org.junit.Assert.assertNull(forecast.expectedSpent)
        org.junit.Assert.assertNull(forecast.expectedRemaining)
    }

    @Test fun carryoverTransferDoesNotInflateDailyRunRate() {
        val forecast = BudgetWidgetForecastCalculator.calculate(
            periodStart = java.time.LocalDate.parse("2026-11-01"),
            periodEnd = java.time.LocalDate.parse("2026-11-04"),
            today = java.time.LocalDate.parse("2026-11-02"),
            expenses = listOf(
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-01"), 1_000.0, "Продукты"),
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-02"), 9_000.0, "Перенос средств")
            ),
            reservedRecurring = 0.0,
            plannedBudget = 30_000.0
        )

        assertEquals(10_000.0, forecast.actualSpent, 0.001)
        // The transfer is part of the actual total, but only 1,000 ₽ / 2 days
        // is used for the daily run rate across the two remaining days.
        assertEquals(11_000.0, forecast.expectedSpent!!, 0.001)
    }

    @Test fun forecastOnLastDayDoesNotAddAnyRemainingDailyRunRate() {
        val forecast = BudgetWidgetForecastCalculator.calculate(
            periodStart = java.time.LocalDate.parse("2026-11-01"),
            periodEnd = java.time.LocalDate.parse("2026-11-03"),
            today = java.time.LocalDate.parse("2026-11-03"),
            expenses = listOf(
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-01"), 1_000.0, "Продукты"),
                BudgetWidgetForecastExpense(java.time.LocalDate.parse("2026-11-03"), 2_000.0, "Продукты")
            ),
            reservedRecurring = 300.0,
            plannedBudget = 20_000.0
        )

        assertEquals(3_300.0, forecast.expectedSpent!!, 0.001)
        assertEquals(16_700.0, forecast.expectedRemaining!!, 0.001)
    }

    @Test fun expandedVerticalVariantCanRevealFullLayout() {
        assertEquals(
            BudgetWidgetLayout.LARGE,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.VERTICAL, 260f, 240f)
        )
    }

    @Test fun widgetBalanceMatchesOverviewWhenExpenseDateHasLegacyTimeSuffix() {
        val today = LocalDate.parse("2026-12-03")
        val start = "2026-11-24"
        val end = "2026-12-08"
        val snapshot = BudgetScreenDataSnapshot(
            expenses = listOf(
                Expense(1L, "Обычные расходы", "Продукты", 28_519.0, "2026-12-02"),
                // Overview has historically accepted this in-range date string;
                // a strict LocalDate parser in the widget used to drop 370 ₽.
                Expense(2L, "Импортированная операция", "Продукты", 370.0, "2026-12-03 16:29"),
                Expense(3L, "Следующий период", "Продукты", 500.0, "2026-12-09")
            ),
            incomeEntries = emptyList(),
            periodIncomes = listOf(
                PeriodIncome(
                    start = start,
                    end = end,
                    amount = 36_892.0,
                    earnedAmount = 36_892.0
                )
            ),
            categories = listOf(BudgetCategory("Продукты", 100.0)),
            reportingPeriodCategoryPlans = emptyMap(),
            recurringPayments = emptyList(),
            flexiblePeriods = emptyList(),
            manualCategoryAllocations = null,
            budgetRedistributionTransfers = emptyList(),
            monthlyIncome = 100_000.0,
            savingsGoalPercent = 10.0,
            reportingFirstStartDay = 9,
            reportingFirstEndDay = 23,
            currentPeriodStart = start,
            currentPeriodEnd = end,
            selectedReportingPeriod = 1,
            autoRedistributionEnabled = false,
            analyticsAutoAllocationEnabled = false
        )

        val summary = BudgetWidgetSummaryFactory.createFromSnapshot(
            snapshot = snapshot,
            today = today
        )

        assertEquals(LocalDate.parse(start), summary.periodStart)
        assertEquals(LocalDate.parse(end), summary.periodEnd)
        assertEquals(36_892.0, summary.plannedBudget, 0.001)
        assertEquals(28_889.0, summary.spent, 0.001)
        assertEquals(8_003.0, summary.remaining, 0.001)
    }

    @Test fun widgetSummaryKeepsPendingPaymentsAsForecastWithoutReducingActualDailyAllowance() {
        val today = LocalDate.parse("2026-09-10")
        val snapshot = BudgetScreenDataSnapshot(
            expenses = listOf(
                Expense(1L, "Покупки в периоде", "Продукты", 4_000.0, "2026-09-10"),
                Expense(2L, "До периода", "Продукты", 1_000.0, "2026-09-08"),
                Expense(3L, "После периода", "Продукты", 2_000.0, "2026-09-24")
            ),
            incomeEntries = emptyList(),
            periodIncomes = listOf(
                PeriodIncome(
                    start = "2026-09-09",
                    end = "2026-09-23",
                    amount = 20_000.0,
                    earnedAmount = 20_000.0
                )
            ),
            categories = listOf(BudgetCategory("Продукты", 25.0)),
            reportingPeriodCategoryPlans = emptyMap(),
            recurringPayments = listOf(
                RecurringPayment(
                    title = "Абонентская плата",
                    amount = 5_000.0,
                    category = "Связь",
                    dayOfMonth = 15
                )
            ),
            flexiblePeriods = emptyList(),
            manualCategoryAllocations = null,
            budgetRedistributionTransfers = emptyList(),
            monthlyIncome = 100_000.0,
            savingsGoalPercent = 10.0,
            reportingFirstStartDay = 9,
            reportingFirstEndDay = 23,
            currentPeriodStart = "2026-09-09",
            currentPeriodEnd = "2026-09-23",
            selectedReportingPeriod = 0,
            autoRedistributionEnabled = false,
            analyticsAutoAllocationEnabled = false
        )

        val summary = BudgetWidgetSummaryFactory.createFromSnapshot(
            snapshot = snapshot,
            today = today,
            isDarkTheme = true,
            hideAmounts = true
        )

        assertEquals(LocalDate.parse("2026-09-09"), summary.periodStart)
        assertEquals(LocalDate.parse("2026-09-23"), summary.periodEnd)
        assertEquals(20_000.0, summary.periodIncome, 0.001)
        assertEquals(20_000.0, summary.plannedBudget, 0.001)
        assertEquals(4_000.0, summary.spent, 0.001)
        assertEquals(16_000.0, summary.remaining, 0.001)
        assertEquals(5_000.0, summary.upcomingPaymentsAmount, 0.001)
        assertEquals(14L, summary.daysRemaining)
        // The 5,000 ₽ recurring payment remains a forecast and does not
        // reduce the actual 16,000 ₽ balance used for the daily allowance.
        assertEquals(16_000.0 / 14.0, summary.dailyAvailableAmount, 0.001)
        assertEquals(20, summary.progressPercent)
        assertEquals(1, summary.categoryRisks.size)
        assertEquals("Продукты", summary.categoryRisks.single().name)
        assertEquals("Абонентская плата", summary.upcomingPayments.single().title)
        assertTrue(summary.isDarkTheme)
        assertTrue(summary.hideAmounts)
    }
}
