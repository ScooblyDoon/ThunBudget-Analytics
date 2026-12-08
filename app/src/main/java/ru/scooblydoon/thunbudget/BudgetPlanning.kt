package ru.scooblydoon.thunbudget

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Daily allowance for the selected reporting period.
 * The remaining budget is spread evenly over today and all remaining calendar days.
 */
data class DailyLimitSummary(
    val amountPerDay: Double,
    val daysRemaining: Long
)

fun calculateDailyLimit(
    remainingBudget: Double,
    periodStart: LocalDate,
    periodEnd: LocalDate,
    today: LocalDate
): DailyLimitSummary {
    if (periodEnd.isBefore(today) || periodEnd.isBefore(periodStart)) {
        return DailyLimitSummary(0.0, 0L)
    }
    val firstRemainingDay = maxOf(today, periodStart)
    val days = ChronoUnit.DAYS.between(firstRemainingDay, periodEnd) + 1L
    if (days <= 0L) return DailyLimitSummary(0.0, 0L)
    return DailyLimitSummary(
        amountPerDay = remainingBudget.coerceAtLeast(0.0) / days.toDouble(),
        daysRemaining = days
    )
}


/**
 * Budget availability separates the amount left after recorded transactions
 * from the amount that remains spendable after unpaid bills and dated future
 * expenses have been reserved. The headline balance is never silently changed.
 */
internal data class BudgetAvailabilitySummary(
    val remainingBudget: Double,
    val upcomingPaymentsAmount: Double,
    val remainingAfterCommitments: Double,
    val amountPerDay: Double,
    val daysRemaining: Long
)

internal fun calculateBudgetAvailability(
    remainingBudget: Double,
    upcomingPaymentsAmount: Double,
    periodStart: LocalDate,
    periodEnd: LocalDate,
    today: LocalDate
): BudgetAvailabilitySummary {
    val safeUpcomingPayments = upcomingPaymentsAmount
        .takeIf { it.isFinite() }
        ?.coerceAtLeast(0.0) ?: 0.0
    // Recorded future-dated expenses are already part of remainingBudget,
    // because ReportingPeriodBudgetSummaryCalculator includes every saved row.
    // Only unpaid recurring templates must be deducted separately here.
    val remainingAfterCommitments = remainingBudget - safeUpcomingPayments
    val dailyLimit = calculateDailyLimit(
        remainingBudget = remainingAfterCommitments,
        periodStart = periodStart,
        periodEnd = periodEnd,
        today = today
    )
    return BudgetAvailabilitySummary(
        remainingBudget = remainingBudget,
        upcomingPaymentsAmount = safeUpcomingPayments,
        remainingAfterCommitments = remainingAfterCommitments,
        amountPerDay = dailyLimit.amountPerDay,
        daysRemaining = dailyLimit.daysRemaining
    )
}


/**
 * The one source of truth for the overall remaining balance in a reporting
 * period. Overview and home-screen widgets must use the same period, income
 * fallback and expense selection, including legacy date strings accepted by
 * the Overview screen.
 */
internal data class ReportingPeriodBudgetSummary(
    val periodIncome: Double,
    val carryoverIncome: Double,
    val effectiveIncome: Double,
    val plannedBudget: Double,
    val spent: Double,
    val remaining: Double
)

internal object ReportingPeriodBudgetSummaryCalculator {
    fun calculate(
        expenses: List<Expense>,
        periodIncomes: List<PeriodIncome>,
        monthlyIncomeFallback: Double,
        periodStart: LocalDate,
        periodEnd: LocalDate,
        firstStartDay: Int,
        firstEndDay: Int
    ): ReportingPeriodBudgetSummary {
        require(!periodEnd.isBefore(periodStart)) {
            "Окончание отчётного периода не может быть раньше начала."
        }

        val periodStartIso = periodStart.toString()
        val periodEndIso = periodEnd.toString()
        val periodIncomeRow = periodIncomes.firstOrNull {
            it.start == periodStartIso && it.end == periodEndIso
        }
        val periodIncome = periodIncomeRow?.amount ?: 0.0
        val carryoverIncome = AnalyticsBudgetCalculator.carryoverBefore(
            periodStartIso,
            periodIncomes,
            expenses,
            firstStartDay,
            firstEndDay
        )
        val effectiveIncome = periodIncome + carryoverIncome
        val periodIncomeIsDefined = periodIncomeRow != null || carryoverIncome != 0.0
        val plannedBudget = AnalyticsBudgetCalculator.periodCategoryBudget(
            periodIncome = effectiveIncome,
            monthlyIncomeFallback = monthlyIncomeFallback,
            categoryPercent = 100.0,
            start = periodStart,
            end = periodEnd,
            periodIncomeIsDefined = periodIncomeIsDefined
        )

        // Keep exactly the same inclusive date-string boundaries and signed
        // amount handling as the established Overview calculation. Some
        // legacy/imported rows can contain a date suffix; a strict LocalDate
        // parser in the widget used to silently omit those rows.
        val spent = expenses.asSequence()
            .filter { it.date >= periodStartIso && it.date <= periodEndIso }
            .sumOf { it.amount }

        return ReportingPeriodBudgetSummary(
            periodIncome = periodIncome,
            carryoverIncome = carryoverIncome,
            effectiveIncome = effectiveIncome,
            plannedBudget = plannedBudget,
            spent = spent,
            remaining = plannedBudget - spent
        )
    }
}


/**
 * Reconciles the sum of all visible category limits (including the physical
 * manual-reserve category) against the single reporting-period budget.
 * Values are converted to kopecks before aggregation so card-level display
 * rounding cannot hide an over-allocation.
 */
internal data class CategoryBudgetReconciliation(
    val totalPeriodBudget: Money,
    val allocatedCategoryBudget: Money
) {
    val variance: Money
        get() = allocatedCategoryBudget - totalPeriodBudget

    val overallocatedAmount: Money
        get() = Money(variance.minorUnits.coerceAtLeast(0L))

    val unallocatedAmount: Money
        get() = Money((-variance.minorUnits).coerceAtLeast(0L))

    val allocatedPercent: Double
        get() = if (totalPeriodBudget.minorUnits > 0L) {
            allocatedCategoryBudget.minorUnits.toDouble() * 100.0 /
                totalPeriodBudget.minorUnits.toDouble()
        } else 0.0
}

internal object CategoryBudgetReconciliationCalculator {
    fun calculate(
        totalPeriodBudget: Double,
        categoryBudgetAmounts: List<Double>
    ): CategoryBudgetReconciliation {
        val total = Money.fromLegacyRubles(totalPeriodBudget)
        val allocated = categoryBudgetAmounts.fold(Money(0L)) { sum, amount ->
            sum + Money.fromLegacyRubles(amount)
        }
        return CategoryBudgetReconciliation(
            totalPeriodBudget = total,
            allocatedCategoryBudget = allocated
        )
    }
}
