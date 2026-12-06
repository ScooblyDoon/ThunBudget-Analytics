package ru.scooblydoon.thunbudget

import java.util.Locale

/**
 * Immutable result of the operation-history filters and sorting controls.
 *
 * The UI remembers this value by its inputs so unrelated recompositions do not
 * repeatedly scan and sort the full expense ledger.
 */
internal data class ExpenseHistorySelection(
    val filteredExpenses: List<Expense>,
    val sortedExpenses: List<Expense>,
    val totalAmount: Double
)

/** Pure history selection logic; the UI and tests share the same rules. */
internal object ExpenseHistorySelector {

    fun select(
        expenses: List<Expense>,
        amountLimit: Double,
        query: String,
        categoryFilter: String,
        yearFilter: String,
        monthFilter: String,
        dayFilter: String,
        fromDate: String?,
        toDate: String?,
        sort: String,
        ascending: Boolean
    ): ExpenseHistorySelection {
        val normalizedQuery = query.trim().lowercase(Locale("ru", "RU"))
        val filtered = expenses.filter { expense ->
            expense.amount <= amountLimit &&
                (normalizedQuery.isBlank() ||
                    expense.title.lowercase(Locale("ru", "RU")).contains(normalizedQuery) ||
                    expense.category.lowercase(Locale("ru", "RU")).contains(normalizedQuery)) &&
                (categoryFilter == "Все категории" || expense.category == categoryFilter) &&
                (yearFilter == "Все годы" || expense.date.startsWith(yearFilter)) &&
                (monthFilter == "Все месяцы" || expense.date.substring(5, 7) == monthFilter) &&
                (dayFilter == "Все числа" || expense.date.substring(8, 10) == dayFilter) &&
                (fromDate == null || expense.date >= fromDate) &&
                (toDate == null || expense.date <= toDate)
        }
        val sorted = when (sort) {
            "Название" -> if (ascending) filtered.sortedBy { it.title.lowercase() }
                else filtered.sortedByDescending { it.title.lowercase() }
            "Категория" -> if (ascending) filtered.sortedBy { it.category.lowercase() }
                else filtered.sortedByDescending { it.category.lowercase() }
            "Сумма" -> if (ascending) filtered.sortedBy { it.amount }
                else filtered.sortedByDescending { it.amount }
            else -> if (ascending) filtered.sortedBy { it.date }
                else filtered.sortedByDescending { it.date }
        }
        return ExpenseHistorySelection(
            filteredExpenses = filtered,
            sortedExpenses = sorted,
            totalAmount = filtered.sumOf { it.amount }
        )
    }
}
