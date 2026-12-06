package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpenseHistorySelectorTest {

    @Test
    fun filtersByRussianSearchCategoryDateRangeAndAmountLimit() {
        val expenses = listOf(
            Expense(1L, "Кофейня", "Кафе", 125.0, "2026-03-15"),
            Expense(2L, "Магнит", "Продукты", 100.0, "2026-03-16"),
            Expense(3L, "Такси", "Транспорт", 500.0, "2025-03-16"),
            Expense(4L, "Аптека", "Здоровье", 1000.0, "2026-04-02"),
            Expense(5L, "Магазин у дома", "Продукты", 1200.0, "2026-03-16")
        )

        val result = ExpenseHistorySelector.select(
            expenses = expenses,
            amountLimit = 1000.0,
            query = "  ПРОДУКТЫ ",
            categoryFilter = "Все категории",
            yearFilter = "2026",
            monthFilter = "03",
            dayFilter = "16",
            fromDate = "2026-03-01",
            toDate = "2026-03-31",
            sort = "Дата",
            ascending = false
        )

        assertEquals(listOf(2L), result.filteredExpenses.map { it.id })
        assertEquals(listOf(2L), result.sortedExpenses.map { it.id })
        assertEquals(100.0, result.totalAmount, 0.001)
    }

    @Test
    fun categoryFilterRemainsExactAndSearchMatchesTitleWithoutCaseSensitivity() {
        val expenses = listOf(
            Expense(1L, "МАГНИТ", "Продукты", 100.0, "2026-03-16"),
            Expense(2L, "Магнит", "продукты", 200.0, "2026-03-17"),
            Expense(3L, "Магнит Косметик", "Быт", 300.0, "2026-03-18")
        )

        val result = ExpenseHistorySelector.select(
            expenses = expenses,
            amountLimit = 1000.0,
            query = "магнит",
            categoryFilter = "Продукты",
            yearFilter = "Все годы",
            monthFilter = "Все месяцы",
            dayFilter = "Все числа",
            fromDate = null,
            toDate = null,
            sort = "Название",
            ascending = true
        )

        assertEquals(listOf(1L), result.filteredExpenses.map { it.id })
    }

    @Test
    fun sortingSupportsAllExistingSortOptionsAndBothDirections() {
        val expenses = listOf(
            Expense(1L, "Бета", "Транспорт", 300.0, "2026-03-18"),
            Expense(2L, "Альфа", "Продукты", 100.0, "2026-03-16"),
            Expense(3L, "Гамма", "Кафе", 200.0, "2026-03-17")
        )
        fun ordered(sort: String, ascending: Boolean) =
            ExpenseHistorySelector.select(
                expenses = expenses,
                amountLimit = 1000.0,
                query = "",
                categoryFilter = "Все категории",
                yearFilter = "Все годы",
                monthFilter = "Все месяцы",
                dayFilter = "Все числа",
                fromDate = null,
                toDate = null,
                sort = sort,
                ascending = ascending
            ).sortedExpenses.map { it.id }

        assertEquals(listOf(2L, 1L, 3L), ordered("Название", true))
        assertEquals(listOf(3L, 1L, 2L), ordered("Название", false))
        assertEquals(listOf(2L, 3L, 1L), ordered("Дата", true))
        assertEquals(listOf(1L, 3L, 2L), ordered("Дата", false))
        assertEquals(listOf(3L, 2L, 1L), ordered("Категория", true))
        assertEquals(listOf(1L, 2L, 3L), ordered("Категория", false))
        assertEquals(listOf(2L, 3L, 1L), ordered("Сумма", true))
        assertEquals(listOf(1L, 3L, 2L), ordered("Сумма", false))
    }

    @Test
    fun unrecognizedSortOptionFallsBackToDate() {
        val expenses = listOf(
            Expense(1L, "Бета", "Транспорт", 300.0, "2026-03-18"),
            Expense(2L, "Альфа", "Продукты", 100.0, "2026-03-16")
        )
        val result = ExpenseHistorySelector.select(
            expenses = expenses,
            amountLimit = 1000.0,
            query = "",
            categoryFilter = "Все категории",
            yearFilter = "Все годы",
            monthFilter = "Все месяцы",
            dayFilter = "Все числа",
            fromDate = null,
            toDate = null,
            sort = "дата",
            ascending = true
        )
        assertEquals(listOf(2L, 1L), result.sortedExpenses.map { it.id })
        assertTrue(result.filteredExpenses.isNotEmpty())
    }
}
