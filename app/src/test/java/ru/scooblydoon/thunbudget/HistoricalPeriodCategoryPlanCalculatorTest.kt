package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoricalPeriodCategoryPlanCalculatorTest {
    private val categories = listOf(
        BudgetCategory("Жильё и ЖКХ", 30.0),
        BudgetCategory("Продукты", 50.0),
        BudgetCategory("Ремонт", 10.0),
        BudgetCategory(BudgetAllocationCalculator.RESERVE_CATEGORY, 10.0)
    )

    private fun history(): List<AllocationExpense> = buildList {
        for (month in 6..11) {
            val yearMonth = java.time.YearMonth.of(2026, month)
            val utilityPaymentDay = if (month == 6) 9 else 12
            add(AllocationExpense("Жильё и ЖКХ", 10_000.0, yearMonth.atDay(utilityPaymentDay)))
            add(AllocationExpense("Продукты", 5_000.0, yearMonth.atDay(16)))
            add(AllocationExpense("Продукты", 3_000.0, yearMonth.atDay(26)))
        }
    }

    @Test
    fun monthlyUtilityBillStaysInTheReportingPeriodWhereItWasHistoricallyPaid() {
        val expenses = history()
        val asOf = LocalDate.parse("2026-12-06")
        val firstPeriod = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = expenses,
            targetStart = LocalDate.parse("2026-12-09"),
            targetEnd = LocalDate.parse("2026-12-23"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = asOf,
            fallbackPeriodIncome = 30_000.0
        )!!
        val secondPeriod = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = expenses,
            targetStart = LocalDate.parse("2026-12-24"),
            targetEnd = LocalDate.parse("2027-01-08"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = asOf,
            fallbackPeriodIncome = 30_000.0
        )!!

        assertEquals(6, firstPeriod.historyPeriodCount)
        assertEquals(5, secondPeriod.historyPeriodCount)
        assertEquals(10_000.0, firstPeriod.averageSpendByCategory["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(0.0, secondPeriod.averageSpendByCategory["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(33.333333, firstPeriod.percentages["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(0.0, secondPeriod.percentages["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(16.666667, firstPeriod.percentages["Продукты"]!!, 0.001)
        assertEquals(10.0, secondPeriod.percentages["Продукты"]!!, 0.001)
    }

    @Test
    fun usesActualIncomeFromEachHistoricalPeriodInsteadOfApplyingCurrentIncomeToAllPeriods() {
        val periodIncomes = buildMap {
            for (month in 6..11) {
                val proposal = ReportingPeriodCalculator.propose(
                    java.time.YearMonth.of(2026, month), 9, 23
                )
                val firstIncome = if (month == 6) 30_000.0 else 60_000.0
                put(proposal.first.start.toString() to proposal.first.end.toString(), firstIncome)
                put(proposal.second.start.toString() to proposal.second.end.toString(), 50_000.0)
            }
        }
        val result = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = history(),
            targetStart = LocalDate.parse("2026-12-09"),
            targetEnd = LocalDate.parse("2026-12-23"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = LocalDate.parse("2026-12-06"),
            periodIncomeByRange = periodIncomes,
            fallbackPeriodIncome = 30_000.0
        )!!

        // The six comparable first periods had total income of 330,000 ₽.
        assertEquals(18.181818, result.percentages["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(9.090909, result.percentages["Продукты"]!!, 0.001)
        assertEquals(10.0, result.percentages["Ремонт"]!!, 0.001)
    }

    @Test
    fun categoryWithoutAnyHistoryKeepsItsBaseShareAndCanBeEditedManually() {
        val result = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = history(),
            targetStart = LocalDate.parse("2026-12-09"),
            targetEnd = LocalDate.parse("2026-12-23"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = LocalDate.parse("2026-12-06"),
            fallbackPeriodIncome = 30_000.0
        )!!

        assertFalse(result.categoriesWithAnyHistory.contains("Ремонт"))
        assertEquals(10.0, result.percentages["Ремонт"]!!, 0.001)
        assertEquals(70.0, result.percentages.values.sum(), 0.001)
        assertEquals(10.0, result.percentages[BudgetAllocationCalculator.RESERVE_CATEGORY]!!, 0.001)
        assertEquals(30.0, BudgetAllocationCalculator.reservePercent(result.percentages.values.toList()), 0.001)
    }

    @Test
    fun zeroSpendingInTheTargetSlotIsDifferentFromANewCategoryWithNoHistory() {
        val result = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = history(),
            targetStart = LocalDate.parse("2026-12-24"),
            targetEnd = LocalDate.parse("2027-01-08"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = LocalDate.parse("2026-12-06"),
            fallbackPeriodIncome = 30_000.0
        )!!

        assertTrue(result.categoriesWithAnyHistory.contains("Жильё и ЖКХ"))
        assertEquals(0.0, result.averageSpendByCategory["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(0.0, result.percentages["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(10.0, result.percentages["Ремонт"]!!, 0.001)
    }

    @Test
    fun incompleteOldestPeriodIsExcludedFromHistoricalAverage() {
        val expenses = history().filterNot {
            it.category == "Жильё и ЖКХ" && it.date == LocalDate.parse("2026-06-09")
        } + AllocationExpense(
            "Жильё и ЖКХ", 12_000.0, LocalDate.parse("2026-06-10")
        )
        val result = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = expenses,
            targetStart = LocalDate.parse("2026-12-09"),
            targetEnd = LocalDate.parse("2026-12-23"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = LocalDate.parse("2026-12-06"),
            fallbackPeriodIncome = 30_000.0
        )!!

        assertEquals(5, result.historyPeriodCount)
        assertEquals(10_000.0, result.averageSpendByCategory["Жильё и ЖКХ"]!!, 0.001)
    }

    @Test
    fun internalTransfersAndFutureOrCurrentPeriodExpensesDoNotAffectThePlan() {
        val expenses = history() + listOf(
            AllocationExpense("Жильё и ЖКХ", 500_000.0, LocalDate.parse("2026-12-01")),
            AllocationExpense("Продукты", 900_000.0, LocalDate.parse("2026-12-07")),
            AllocationExpense("Перенос средств", 100_000.0, LocalDate.parse("2026-11-12"))
        )
        val result = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = expenses,
            targetStart = LocalDate.parse("2026-12-09"),
            targetEnd = LocalDate.parse("2026-12-23"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = LocalDate.parse("2026-12-06"),
            fallbackPeriodIncome = 30_000.0
        )!!

        assertEquals(10_000.0, result.averageSpendByCategory["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(5_000.0, result.averageSpendByCategory["Продукты"]!!, 0.001)
    }

    @Test
    fun returnsNullWhenThereIsNoCompletedComparablePeriod() {
        val result = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = categories,
            expenses = listOf(
                AllocationExpense("Жильё и ЖКХ", 10_000.0, LocalDate.parse("2026-12-02"))
            ),
            targetStart = LocalDate.parse("2026-12-09"),
            targetEnd = LocalDate.parse("2026-12-23"),
            firstStartDay = 9,
            firstEndDay = 23,
            asOf = LocalDate.parse("2026-12-06"),
            fallbackPeriodIncome = 30_000.0
        )

        assertNull(result)
    }
}
