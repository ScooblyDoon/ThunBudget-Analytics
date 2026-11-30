package ru.scooblydoon.thunbudget

import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.util.Locale

enum class BudgetWidgetAxis { HORIZONTAL, VERTICAL }

enum class BudgetWidgetLayout {
    COMPACT_HORIZONTAL,
    COMPACT_VERTICAL,
    COMPACT_DETAILS,
    VERTICAL_TALL,
    MEDIUM,
    TALL,
    LARGE
}

internal object BudgetWidgetLayoutSelector {
    fun select(
        axis: BudgetWidgetAxis,
        widthDp: Float,
        heightDp: Float
    ): BudgetWidgetLayout {
        val width = widthDp.coerceAtLeast(0f)
        val height = heightDp.coerceAtLeast(0f)

        // A 1-cell-wide vertical widget gets its own narrow tall layout.
        // Every additional row/column reveals more detail instead of leaving
        // the original compact card unchanged.
        if (width < 100f) {
            return if (height >= 180f) BudgetWidgetLayout.VERTICAL_TALL
            else BudgetWidgetLayout.COMPACT_VERTICAL
        }
        if (width >= 210f && height >= 180f) return BudgetWidgetLayout.LARGE
        if (width >= 210f && height >= 100f) return BudgetWidgetLayout.MEDIUM
        if (height >= 180f) return BudgetWidgetLayout.TALL
        if (height >= 100f) return BudgetWidgetLayout.COMPACT_DETAILS

        return if (axis == BudgetWidgetAxis.VERTICAL) {
            BudgetWidgetLayout.COMPACT_VERTICAL
        } else {
            BudgetWidgetLayout.COMPACT_HORIZONTAL
        }
    }
}

internal data class BudgetWidgetUpcomingPayment(
    val title: String,
    val amount: Double,
    val dueDate: LocalDate,
    val isOverdue: Boolean
)

internal data class BudgetWidgetCategoryRisk(
    val name: String,
    val spent: Double,
    val planned: Double,
    val remainingPercent: Double
)

internal data class BudgetWidgetForecastExpense(
    val date: LocalDate,
    val amount: Double,
    val category: String
)

internal data class BudgetWidgetForecast(
    val actualSpent: Double,
    val expectedSpent: Double?,
    val expectedRemaining: Double?
)

internal object BudgetWidgetForecastCalculator {
    fun calculate(
        periodStart: LocalDate,
        periodEnd: LocalDate,
        today: LocalDate,
        expenses: List<BudgetWidgetForecastExpense>,
        reservedRecurring: Double,
        plannedBudget: Double
    ): BudgetWidgetForecast {
        val inPeriod = expenses.filter { expense ->
            !expense.date.isBefore(periodStart) && !expense.date.isAfter(periodEnd)
        }
        val actualItems = inPeriod.filter { !it.date.isAfter(today) }
        val actualSpent = actualItems.sumOf { it.amount.coerceAtLeast(0.0) }
        // Carryover is an internal budget transfer, not a repeatable day-to-day purchase.
        val runRateSpent = actualItems.asSequence()
            .filterNot { it.category.equals("Перенос средств", ignoreCase = true) }
            .sumOf { it.amount.coerceAtLeast(0.0) }
        val futureEntered = inPeriod.asSequence()
            .filter { it.date.isAfter(today) }
            .sumOf { it.amount.coerceAtLeast(0.0) }

        val elapsedDays = if (today.isBefore(periodStart)) {
            0L
        } else {
            ChronoUnit.DAYS.between(periodStart, minOf(today, periodEnd)) + 1L
        }
        val daysAfterToday = when {
            today.isBefore(periodStart) -> ChronoUnit.DAYS.between(periodStart, periodEnd) + 1L
            !today.isBefore(periodEnd) -> 0L
            else -> ChronoUnit.DAYS.between(today, periodEnd)
        }

        // Without any ordinary spending history, a daily run-rate forecast would be misleading.
        val expectedSpent = if (runRateSpent > 0.0 && elapsedDays > 0L) {
            val averageActualPerDay = runRateSpent / elapsedDays.toDouble()
            actualSpent + futureEntered +
                reservedRecurring.coerceAtLeast(0.0) +
                averageActualPerDay * daysAfterToday.coerceAtLeast(0L)
        } else {
            null
        }
        return BudgetWidgetForecast(
            actualSpent = actualSpent,
            expectedSpent = expectedSpent,
            expectedRemaining = expectedSpent?.let { plannedBudget - it }
        )
    }
}

internal data class BudgetWidgetSummary(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val periodIncome: Double,
    val plannedBudget: Double,
    val spent: Double,
    val actualSpent: Double,
    val forecastTotal: Double?,
    val forecastRemaining: Double?,
    val remaining: Double,
    val reservedRecurring: Double,
    val safeRemaining: Double,
    val dailySafeAmount: Double,
    val daysRemaining: Long,
    val progressPercent: Int,
    val categoryRisks: List<BudgetWidgetCategoryRisk>,
    val upcomingPayments: List<BudgetWidgetUpcomingPayment>,
    val isDarkTheme: Boolean,
    val hideAmounts: Boolean,
    val updatedAt: LocalDate
)

internal object BudgetWidgetSummaryFactory {
    private const val CATEGORY_RISK_THRESHOLD_PERCENT = 25.0

    fun create(
        context: android.content.Context,
        today: LocalDate = LocalDate.now()
    ): BudgetWidgetSummary {
        val store = BudgetStore(context.applicationContext)
        val firstStartDay = store.loadFirstPeriodStartDay()
        val firstEndDay = store.loadFirstPeriodEndDay()
        val range = ReportingPeriodCalculator.periodFor(today, firstStartDay, firstEndDay)
        val start = range.start
        val end = range.end

        val periodIncomes = store.loadPeriodIncomes()
        val incomeEntries = store.loadIncomeEntries()
        val expenses = store.loadExpenses()
        val periodIncomeRow = periodIncomes.firstOrNull {
            it.start == start.toString() && it.end == end.toString()
        }
        val periodIncome = periodIncomeRow?.amount ?: 0.0
        val carryover = AnalyticsBudgetCalculator.carryoverBefore(
            start.toString(),
            periodIncomes,
            expenses,
            firstStartDay,
            firstEndDay
        )
        val effectiveIncome = periodIncome + carryover
        val reportingCycleIncome = AnalyticsBudgetCalculator.reportingCycleIncome(
            periodIncomes,
            YearMonth.from(today),
            firstStartDay,
            firstEndDay
        ).totalIncome
        val monthlyFallback = reportingCycleIncome.takeIf { it > 0.0 } ?: store.loadIncome()
        val periodIncomeIsDefined = periodIncomeRow != null || carryover != 0.0

        val planned = AnalyticsBudgetCalculator.periodCategoryBudget(
            periodIncome = effectiveIncome,
            monthlyIncomeFallback = monthlyFallback,
            categoryPercent = 100.0,
            start = start,
            end = end,
            periodIncomeIsDefined = periodIncomeIsDefined
        )

        val periodExpenses = expenses.filter { expense ->
            runCatching {
                val date = LocalDate.parse(expense.date)
                !date.isBefore(start) && !date.isAfter(end)
            }.getOrDefault(false)
        }
        val spent = periodExpenses.sumOf { it.amount.coerceAtLeast(0.0) }
        val remaining = planned - spent
        val daysRemaining = if (end.isBefore(today)) 0L else
            ChronoUnit.DAYS.between(maxOf(today, start), end) + 1L

        val recurring = unpaidRecurringPayments(
            store.loadRecurringPayments(),
            periodExpenses,
            start,
            end,
            today
        )
        val reserved = recurring.sumOf { it.amount.coerceAtLeast(0.0) }
        val safeRemaining = remaining - reserved
        val dailySafeAmount = if (daysRemaining > 0L) safeRemaining / daysRemaining.toDouble() else 0.0

        val categories = store.loadCategories()
        val manualSnapshot = store.loadManualAllocationSnapshot() ?: categories
        val useManualSnapshot = store.loadAutoAllocationEnabled()
        val currentShares = categories.map { category ->
            val manualShare = manualSnapshot.firstOrNull {
                it.name.equals(category.name, ignoreCase = true)
            }?.percent
            category.name to if (useManualSnapshot && manualShare != null) {
                manualShare
            } else {
                category.percent
            }
        }
        val savedPlans = if (store.loadAutoAllocationEnabled()) {
            store.loadReportingPeriodCategoryPlans()
        } else {
            emptyMap()
        }
        val sharesForPeriod = ReportingPeriodCategoryPlanCalculator.periodPlan(
            currentShares,
            savedPlans,
            start,
            end
        )
        val adjustments = BudgetRedistributionCalculator.netAdjustments(
            start,
            end,
            store.loadBudgetRedistributionLedger()
        )
        val categoryRisks = categories.asSequence()
            .filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
            .mapNotNull { category ->
                val percent = sharesForPeriod.entries.firstOrNull {
                    it.key.equals(category.name, ignoreCase = true)
                }?.value ?: 0.0
                val categoryPlan = AnalyticsBudgetCalculator.periodCategoryBudget(
                    periodIncome = effectiveIncome,
                    monthlyIncomeFallback = monthlyFallback,
                    categoryPercent = percent,
                    start = start,
                    end = end,
                    periodIncomeIsDefined = periodIncomeIsDefined
                ) + (adjustments[category.name] ?: 0.0)
                val categorySpent = periodExpenses.asSequence()
                    .filter { it.category.equals(category.name, ignoreCase = true) }
                    .sumOf { it.amount.coerceAtLeast(0.0) }
                val remainingPercent = AnalyticsBudgetCalculator.metrics(
                    categoryPlan.coerceAtLeast(0.0),
                    categorySpent
                ).remainingPercent ?: return@mapNotNull null
                if (remainingPercent <= CATEGORY_RISK_THRESHOLD_PERCENT) {
                    BudgetWidgetCategoryRisk(
                        name = category.name,
                        spent = categorySpent,
                        planned = categoryPlan.coerceAtLeast(0.0),
                        remainingPercent = remainingPercent
                    )
                } else {
                    null
                }
            }
            .sortedBy { it.remainingPercent }
            .take(3)
            .toList()

        val datedExpenses = periodExpenses.mapNotNull { expense ->
            runCatching {
                BudgetWidgetForecastExpense(
                    date = LocalDate.parse(expense.date),
                    amount = expense.amount,
                    category = expense.category
                )
            }.getOrNull()
        }
        val forecast = BudgetWidgetForecastCalculator.calculate(
            periodStart = start,
            periodEnd = end,
            today = today,
            expenses = datedExpenses,
            reservedRecurring = reserved,
            plannedBudget = planned
        )
        val progress = if (planned > 0.0) {
            (forecast.actualSpent / planned * 100.0).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val preferences = context.getSharedPreferences("thunbudget", android.content.Context.MODE_PRIVATE)

        return BudgetWidgetSummary(
            periodStart = start,
            periodEnd = end,
            periodIncome = effectiveIncome,
            plannedBudget = planned,
            spent = spent,
            actualSpent = forecast.actualSpent,
            forecastTotal = forecast.expectedSpent,
            forecastRemaining = forecast.expectedRemaining,
            remaining = remaining,
            reservedRecurring = reserved,
            safeRemaining = safeRemaining,
            dailySafeAmount = dailySafeAmount,
            daysRemaining = daysRemaining,
            progressPercent = progress,
            categoryRisks = categoryRisks,
            upcomingPayments = recurring.sortedBy { it.dueDate }.take(2),
            isDarkTheme = store.loadDarkTheme(),
            hideAmounts = preferences.getBoolean("widget_hide_amounts", false),
            updatedAt = today
        )
    }

    private fun unpaidRecurringPayments(
        payments: List<RecurringPayment>,
        expenses: List<Expense>,
        periodStart: LocalDate,
        periodEnd: LocalDate,
        today: LocalDate
    ): List<BudgetWidgetUpcomingPayment> {
        if (periodEnd.isBefore(periodStart)) return emptyList()
        val result = mutableListOf<BudgetWidgetUpcomingPayment>()
        var month = YearMonth.from(periodStart)
        val lastMonth = YearMonth.from(periodEnd)

        while (!month.isAfter(lastMonth)) {
            payments.filter { it.active && !it.isCompleted(month) }.forEach { payment ->
                val dueDate = payment.dueDate(month)
                if (dueDate.isBefore(periodStart) || dueDate.isAfter(periodEnd)) return@forEach

                // Confirming a recurring payment creates the matching expense and marks
                // the month complete. This extra match also protects manually entered
                // future expenses from being reserved a second time.
                val alreadyRecorded = expenses.any { expense ->
                    expense.date == dueDate.toString() &&
                        expense.title.equals(payment.title, ignoreCase = true) &&
                        expense.category.equals(payment.category, ignoreCase = true) &&
                        kotlin.math.abs(expense.amount - payment.amount) < 0.01
                }
                if (!alreadyRecorded) {
                    result += BudgetWidgetUpcomingPayment(
                        title = payment.title,
                        amount = payment.amount,
                        dueDate = dueDate,
                        isOverdue = dueDate.isBefore(today)
                    )
                }
            }
            month = month.plusMonths(1)
        }
        return result.sortedBy { it.dueDate }
    }

    fun formatMoney(value: Double): String =
        String.format(Locale("ru", "RU"), "%,.0f ₽", value)

    fun formatCompactMoney(value: Double): String {
        val absolute = kotlin.math.abs(value)
        val prefix = if (value < 0.0) "−" else ""
        return when {
            absolute >= 1_000_000.0 -> prefix + String.format(Locale("ru", "RU"), "%.1fм", absolute / 1_000_000.0)
            absolute >= 100_000.0 -> prefix + String.format(Locale("ru", "RU"), "%.0fк", absolute / 1_000.0)
            absolute >= 10_000.0 -> prefix + String.format(Locale("ru", "RU"), "%.1fк", absolute / 1_000.0)
            else -> prefix + String.format(Locale("ru", "RU"), "%.0f", absolute)
        }
    }
}
