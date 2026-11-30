package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
