package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

class BudgetForecastCalculatorTest {
    private val startDay = 9
    private val endDay = 23


    @Test fun forecastBacktestInputKeyChangesWhenFinancialInputsChange() {
        val expense = ForecastExpense("Продукты", 1500.0, LocalDate.parse("2026-11-25"))
        val base = ForecastBacktestInputKey(
            expenses = listOf(expense),
            categories = listOf("Продукты"),
            asOf = LocalDate.parse("2026-11-26"),
            firstStartDay = startDay,
            firstEndDay = endDay
        )

        assertEquals(base, base.copy())
        assertTrue(base != base.copy(expenses = listOf(expense.copy(amount = 1501.0))))
        assertTrue(base != base.copy(categories = listOf("Продукты", "Транспорт")))
        assertTrue(base != base.copy(asOf = LocalDate.parse("2026-11-27")))
        assertTrue(base != base.copy(firstStartDay = 10))
        assertTrue(base != base.copy(firstEndDay = 22))
    }

    @Test fun usesAllCompletedReportingPeriodsAcrossMonths() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты", "Транспорт"),
            expenses = listOf(
                ForecastExpense("Продукты", 1000.0, LocalDate.parse("2026-08-10")),
                ForecastExpense("Продукты", 2000.0, LocalDate.parse("2026-09-10")),
                ForecastExpense("Транспорт", 500.0, LocalDate.parse("2026-09-12"))
            ),
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 3
        )
        assertEquals(7, result.historyPeriods)
        assertEquals(7, result.reportingPeriods.size)
        assertTrue(result.totalMonthlyForecast > 0.0)
    }

    @Test fun indexedForecastAggregationPreservesCaseInsensitiveCategoryMatching() {
        val expenses = listOf(
            ForecastExpense("Продукты", 1000.0, LocalDate.parse("2026-09-10")),
            ForecastExpense("ПРОДУКТЫ", 1200.0, LocalDate.parse("2026-09-25")),
            ForecastExpense("ПрОдукты", 1100.0, LocalDate.parse("2026-10-10")),
            ForecastExpense("Продукты", 1300.0, LocalDate.parse("2026-10-25")),
            ForecastExpense("ПРОДУКТЫ", 1400.0, LocalDate.parse("2026-11-10")),
            ForecastExpense("ПрОдукты", 250.0, LocalDate.parse("2026-11-25")),
            ForecastExpense("Продукты", 350.0, LocalDate.parse("2026-11-26")),
            ForecastExpense("Транспорт", 100.0, LocalDate.parse("2026-11-25")),
            ForecastExpense("Продукты", 99_999.0, LocalDate.parse("2026-11-27"))
        )
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты", "ПРОДУКТЫ"),
            expenses = expenses,
            asOf = LocalDate.parse("2026-11-26"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 12
        )

        assertEquals(2, result.categories.size)
        val mixedCase = result.categories[0]
        val uppercase = result.categories[1]
        assertTrue(mixedCase.forecastForPeriod > 0.0)
        assertEquals(mixedCase.forecastForPeriod, uppercase.forecastForPeriod, 0.001)
        assertEquals(mixedCase.averagePeriodSpend, uppercase.averagePeriodSpend, 0.001)
        assertEquals(mixedCase.historyPeriods, uppercase.historyPeriods)
        assertEquals(result.reportingPeriods.size + 1, mixedCase.historyPeriods)
    }

    @Test fun excludesCurrentPeriodActualsFromHistoricalBaseline() {
        val base = listOf(
            ForecastExpense("Продукты", 3000.0, LocalDate.parse("2026-10-10")),
            ForecastExpense("Продукты", 2400.0, LocalDate.parse("2026-10-25"))
        )
        val withoutNewExpense = BudgetForecastCalculator.calculate(
            listOf("Продукты"), base, LocalDate.parse("2026-11-26"),
            startDay, endDay, 6, nextPeriodDays = 12
        )
        val withNewExpense = BudgetForecastCalculator.calculate(
            listOf("Продукты"),
            base + ForecastExpense("Продукты", 7000.0, LocalDate.parse("2026-11-26")),
            LocalDate.parse("2026-11-26"), startDay, endDay, 6, nextPeriodDays = 12
        )
        val increase = withNewExpense.totalPeriodForecast - withoutNewExpense.totalPeriodForecast
        assertTrue("A new actual expense must adjust the forecast, not be added one-for-one", increase > 0.0)
        assertTrue("The projection must not grow by the full transaction amount", increase < 7000.0)
    }

    @Test fun currentPeriodPaceIsBlendedWithHistoricalDailyRate() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = listOf(
                ForecastExpense("Продукты", 3000.0, LocalDate.parse("2026-10-10")),
                ForecastExpense("Продукты", 900.0, LocalDate.parse("2026-11-25"))
            ),
            asOf = LocalDate.parse("2026-11-26"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 12
        )
        assertTrue(result.categories.single().forecastForPeriod > 0.0)
        assertTrue(result.categories.single().forecastForPeriod < 900.0 / 3.0 * 12.0)
    }

    @Test fun currentPaceIsUsedWhenThereIsNoCompletedHistory() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Транспорт"),
            expenses = listOf(
                ForecastExpense("Транспорт", 1500.0, LocalDate.parse("2026-11-25")),
                ForecastExpense("Транспорт", 1500.0, LocalDate.parse("2026-11-26"))
            ),
            asOf = LocalDate.parse("2026-11-26"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 12
        )
        assertEquals(1, result.historyPeriods)
        assertEquals(12000.0, result.categories.single().forecastForPeriod, 0.001)
    }

    @Test fun oneLargeExpenseInNewCategoryIsNotExtrapolatedWithoutEvidence() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Ремонт"),
            expenses = listOf(ForecastExpense("Ремонт", 7000.0, LocalDate.parse("2026-11-25"))),
            asOf = LocalDate.parse("2026-11-26"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 12
        )
        assertEquals(0.0, result.totalPeriodForecast, 0.001)
    }

    @Test fun completedPeriodEndingOnAsOfDateIsIncluded() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = listOf(ForecastExpense("Продукты", 1000.0, LocalDate.parse("2026-10-10"))),
            asOf = LocalDate.parse("2026-11-08"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6
        )
        assertEquals(2, result.historyPeriods)
    }

    @Test fun categoriesWithoutAnySpendingRemainAtZero() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты", "Накопления"),
            expenses = listOf(ForecastExpense("Продукты", 1200.0, LocalDate.parse("2026-10-10"))),
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6
        )
        val savings = result.categories.single { it.category == "Накопления" }
        assertEquals(0.0, savings.forecastForPeriod, 0.001)
    }

    @Test fun highOutlierInOldPeriodIsCappedWhenEnoughHistoryExists() {
        val rows = listOf(
            "2026-06-10" to 1000.0,
            "2026-07-10" to 1100.0,
            "2026-08-10" to 900.0,
            "2026-09-10" to 1200.0,
            "2026-10-10" to 10000.0
        ).map { ForecastExpense("Здоровье", it.second, LocalDate.parse(it.first)) }
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Здоровье"),
            expenses = rows,
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 15
        )
        assertTrue(result.totalPeriodForecast < 5000.0)
    }


    @Test fun intermittentCategoryKeepsZeroSpendPeriodsInItsBaseline() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Подарки"),
            expenses = listOf(ForecastExpense("Подарки", 3000.0, LocalDate.parse("2026-08-10"))),
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 3,
            nextPeriodDays = 15
        )
        assertEquals(7, result.reportingPeriods.size)
        assertTrue("Zero-spend periods must reduce an intermittent category's baseline",
            result.totalPeriodForecast > 0.0 && result.totalPeriodForecast < 3000.0)
    }

    @Test fun historyIsNotTruncatedAtSixOrTwelveMonths() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = listOf(
                ForecastExpense("Продукты", 1500.0, LocalDate.parse("2025-01-10")),
                ForecastExpense("Продукты", 1800.0, LocalDate.parse("2026-10-10"))
            ),
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 15
        )
        assertTrue("The forecast must retain more than a year of completed periods",
            result.reportingPeriods.size > 20)
        assertEquals(2025, result.historyFrom!!.year)
    }

    @Test fun oneLargeCurrentPeriodPurchaseCannotRaisePaceAboveTwiceHistoricalRate() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = listOf(
                ForecastExpense("Продукты", 1500.0, LocalDate.parse("2026-10-10")),
                ForecastExpense("Продукты", 10000.0, LocalDate.parse("2026-11-09"))
            ),
            asOf = LocalDate.parse("2026-11-09"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 15
        )
        assertTrue("A one-day spike must be capped and blended, not projected as a new habit",
            result.totalPeriodForecast < 1200.0)
    }

    @Test fun expensesAfterAsOfAreExcludedFromForecastEvidence() {
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = listOf(
                ForecastExpense("Продукты", 1500.0, LocalDate.parse("2026-10-10")),
                ForecastExpense("Продукты", 50000.0, LocalDate.parse("2026-11-27"))
            ),
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 15
        )
        assertTrue("Future-dated transactions must not influence the forecast",
            result.totalPeriodForecast < 2000.0)
    }


    @Test fun detectsDampedPositiveTrendWithoutExtrapolatingFullSpike() {
        val rows = listOf(
            "2026-06-10" to 1000.0,
            "2026-07-10" to 1100.0,
            "2026-08-10" to 1200.0,
            "2026-09-10" to 1800.0,
            "2026-10-10" to 2000.0,
            "2026-11-10" to 2400.0
        ).map { ForecastExpense("Продукты", it.second, LocalDate.parse(it.first)) }
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = rows,
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 15
        )
        assertTrue("A multi-period rise should be identified", result.categories.single().trendPercent > 0.0)
        assertTrue("Trend adjustment must remain damped", result.categories.single().trendPercent <= 15.0)
    }

    @Test fun classifiesIntermittentCategoriesByFrequencyAndEventSize() {
        val rows = listOf(
            ForecastExpense("Подарки", 6000.0, LocalDate.parse("2026-06-10")),
            ForecastExpense("Подарки", 3000.0, LocalDate.parse("2026-09-10"))
        )
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Подарки"),
            expenses = rows,
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 15
        )
        val category = result.categories.single()
        assertEquals("Редкие расходы", category.profile)
        assertTrue("A sparse category should use an expected-value forecast", category.forecastForPeriod > 0.0)
        assertTrue(category.forecastHighForPeriod > category.forecastLowForPeriod)
    }

    @Test fun exposesWiderRangeForMoreVolatileCategories() {
        val stable = (0..7).map { i ->
            ForecastExpense("Продукты", 1500.0, LocalDate.parse("2026-04-10").plusMonths(i.toLong()))
        }
        val volatile = listOf(
            300.0, 6000.0, 500.0, 7000.0, 400.0, 6500.0, 350.0, 6000.0
        ).mapIndexed { i, amount ->
            ForecastExpense("Развлечения", amount, LocalDate.parse("2026-04-10").plusMonths(i.toLong()))
        }
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты", "Развлечения"),
            expenses = stable + volatile,
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 15
        )
        val regular = result.categories.first { it.category == "Продукты" }
        val erratic = result.categories.first { it.category == "Развлечения" }
        val regularWidth = regular.forecastHighForPeriod - regular.forecastLowForPeriod
        val erraticWidth = erratic.forecastHighForPeriod - erratic.forecastLowForPeriod
        assertTrue("Unstable history should produce a wider planning range", erraticWidth > regularWidth)
    }

    @Test fun flagsAnUnusuallyFastCurrentPeriodPace() {
        val rows = (0..5).map { i ->
            ForecastExpense("Продукты", 1500.0, LocalDate.parse("2026-05-10").plusMonths(i.toLong()))
        } + ForecastExpense("Продукты", 5000.0, LocalDate.parse("2026-11-25"))
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = rows,
            asOf = LocalDate.parse("2026-11-25"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 10
        )
        assertTrue("A large current-period acceleration should be flagged", result.categories.single().currentPeriodAnomaly)
    }


    @Test fun backtestUsesRollingOriginHistoryAndReturnsErrorMetrics() {
        val rows = (0..8).map { i ->
            ForecastExpense(
                "Продукты",
                1000.0 + i * 100.0,
                LocalDate.parse("2026-02-10").plusMonths(i.toLong())
            )
        }
        val result = BudgetForecastBacktester.evaluate(
            categories = listOf("Продукты"),
            expenses = rows,
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay
        )
        assertTrue("At least one future period must be validated", result.evaluatedPeriods > 0)
        assertTrue(result.evaluatedCategoryPeriods >= result.evaluatedPeriods)
        assertTrue(result.actualSpend > 0.0)
        assertTrue(result.forecastSpend >= 0.0)
        assertTrue(result.meanAbsoluteError != null && result.meanAbsoluteError >= 0.0)
        assertTrue(result.weightedAbsolutePercentageError != null)
    }

    @Test fun backtestDoesNotClaimAccuracyWithoutEnoughTrainingHistory() {
        val result = BudgetForecastBacktester.evaluate(
            categories = listOf("Продукты"),
            expenses = listOf(
                ForecastExpense("Продукты", 1000.0, LocalDate.parse("2026-10-10")),
                ForecastExpense("Продукты", 1200.0, LocalDate.parse("2026-10-25"))
            ),
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay
        )
        assertEquals(0, result.evaluatedPeriods)
        assertEquals(null, result.weightedAbsolutePercentageError)
    }


    @Test fun backtestCountsZeroSpendPeriodsInsteadOfDroppingThem() {
        val result = BudgetForecastBacktester.evaluate(
            categories = listOf("Подарки"),
            expenses = listOf(
                ForecastExpense("Подарки", 5000.0, LocalDate.parse("2026-02-10"))
            ),
            asOf = LocalDate.parse("2026-11-24"),
            firstStartDay = startDay,
            firstEndDay = endDay
        )
        assertTrue("Zero-spend periods are still forecast observations", result.evaluatedPeriods > 0)
        assertEquals(null, result.weightedAbsolutePercentageError)
    }


    @Test fun intermittentForecastUsesEventSizeAndGapBetweenEvents() {
        val rows = listOf(
            "2026-05-10" to 1000.0,
            "2026-06-25" to 1000.0
        ).map { ForecastExpense("Нерегулярный платёж", it.second, LocalDate.parse(it.first)) }
        val result = BudgetForecastCalculator.calculate(
            categories = listOf("Нерегулярный платёж"),
            expenses = rows,
            asOf = LocalDate.parse("2026-08-09"),
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 6,
            nextPeriodDays = 92
        )
        val category = result.categories.single()
        assertEquals("Редкие расходы", category.profile)
        // The two events are three reporting periods apart: 1,000 / 3 ₽ per period.
        // The 92-day horizon spans exactly the six completed periods in this fixture.
        assertEquals(2000.0, category.forecastForPeriod, 0.01)
    }


    @Test fun annualSeasonalityRequiresTwoCompleteComparableCycles() {
        val rows = (0 until 29).flatMap { offset ->
            val month = YearMonth.of(2024, 1).plusMonths(offset.toLong())
            val base = ForecastExpense("Путешествия", 1000.0, month.atDay(10))
            if (month.monthValue == 7) {
                listOf(base, ForecastExpense("Путешествия", 5000.0, month.atDay(15)))
            } else listOf(base)
        }
        val mature = CalendarSeasonalityModel.estimate(
            category = "Путешествия",
            expenses = rows,
            asOf = LocalDate.parse("2026-06-30"),
            targetMonth = YearMonth.of(2026, 7)
        )
        assertTrue("Two complete annual cycles should be available", mature.completeCycles >= 2)
        assertTrue("Repeated July peaks should raise the July factor", mature.factor > 1.0)
        assertTrue(mature.factor <= 1.8)

        val immature = CalendarSeasonalityModel.estimate(
            category = "Путешествия",
            expenses = rows,
            asOf = LocalDate.parse("2025-06-30"),
            targetMonth = YearMonth.of(2025, 7)
        )
        assertEquals(1.0, immature.factor, 0.001)
        assertEquals(0, immature.completeCycles)
    }

    @Test fun rollingOriginErrorsCalibrateTheCategoryForecastRange() {
        val rows = (0..31).flatMap { offset ->
            val month = YearMonth.of(2024, 1).plusMonths(offset.toLong())
            listOf(
                ForecastExpense("Продукты", 800.0 + (offset % 4) * 70.0, month.atDay(12)),
                ForecastExpense("Продукты", 900.0 + (offset % 3) * 80.0, month.atDay(26))
            )
        }
        val asOf = LocalDate.parse("2026-10-23")
        val backtest = BudgetForecastBacktester.evaluate(
            categories = listOf("Продукты"),
            expenses = rows,
            asOf = asOf,
            firstStartDay = startDay,
            firstEndDay = endDay
        )
        val band = backtest.calibration.forCategory("Продукты")
        assertTrue("The rolling-origin test should collect enough residuals", band != null && band.observations >= 8)
        assertTrue("An 80% empirical radius should be available", band?.radius != null)

        val forecast = BudgetForecastCalculator.calculate(
            categories = listOf("Продукты"),
            expenses = rows,
            asOf = asOf,
            firstStartDay = startDay,
            firstEndDay = endDay,
            monthsToAnalyze = 0,
            nextPeriodDays = 16,
            calibration = backtest.calibration,
            forecastStartDate = LocalDate.parse("2026-10-24"),
            forecastEndDate = LocalDate.parse("2026-11-08")
        ).categories.single()
        assertTrue(forecast.intervalMethod.contains("80%"))
        assertEquals(band!!.observations, forecast.calibrationSamples)
        assertTrue(forecast.forecastLowForPeriod <= forecast.forecastForPeriod)
        assertTrue(forecast.forecastHighForPeriod >= forecast.forecastForPeriod)
    }

    @Test fun projectionIncludesFutureEnteredExpensesAndEachForecastComponentExactlyOnce() {
        val projection = BudgetForecastProjectionCalculator.calculate(
            actualToDate = 9514.0,
            futureEnteredExpenses = 7000.0,
            variableForecast = 41392.0,
            recurringPayments = 1800.0,
            availableIncome = 36881.0
        )
        assertEquals(59706.0, projection.expectedSpend, 0.001)
        assertEquals(-22825.0, projection.balance, 0.001)
        assertEquals(22825.0, projection.deficit, 0.001)
        assertEquals(0.0, projection.surplus, 0.001)
    }

    @Test fun projectionSeparatesSurplusFromDeficit() {
        val projection = BudgetForecastProjectionCalculator.calculate(
            actualToDate = 1000.0,
            futureEnteredExpenses = 500.0,
            variableForecast = 1500.0,
            recurringPayments = 500.0,
            availableIncome = 5000.0
        )
        assertEquals(3500.0, projection.expectedSpend, 0.001)
        assertEquals(1500.0, projection.balance, 0.001)
        assertEquals(0.0, projection.deficit, 0.001)
        assertEquals(1500.0, projection.surplus, 0.001)
    }

}
