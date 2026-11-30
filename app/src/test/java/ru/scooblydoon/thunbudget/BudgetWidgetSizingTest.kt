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
                java.time.LocalDate.parse("2026-11-01") to 1_000.0,
                java.time.LocalDate.parse("2026-11-03") to 2_000.0,
                java.time.LocalDate.parse("2026-11-04") to 500.0,
                java.time.LocalDate.parse("2026-11-07") to 700.0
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
            expenses = listOf(java.time.LocalDate.parse("2026-11-04") to 500.0),
            reservedRecurring = 300.0,
            plannedBudget = 20_000.0
        )

        assertEquals(0.0, forecast.actualSpent, 0.001)
        org.junit.Assert.assertNull(forecast.expectedSpent)
        org.junit.Assert.assertNull(forecast.expectedRemaining)
    }

    @Test fun forecastOnLastDayDoesNotAddAnyRemainingDailyRunRate() {
        val forecast = BudgetWidgetForecastCalculator.calculate(
            periodStart = java.time.LocalDate.parse("2026-11-01"),
            periodEnd = java.time.LocalDate.parse("2026-11-03"),
            today = java.time.LocalDate.parse("2026-11-03"),
            expenses = listOf(
                java.time.LocalDate.parse("2026-11-01") to 1_000.0,
                java.time.LocalDate.parse("2026-11-03") to 2_000.0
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
