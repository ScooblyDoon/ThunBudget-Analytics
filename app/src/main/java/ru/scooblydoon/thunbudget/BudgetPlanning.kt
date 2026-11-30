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
 * Values shown as immediately available budget.
 * Pending recurring payments remain informational obligations and are not deducted
 * from the balance or daily allowance; forecasting can still include them separately.
 */
internal data class BudgetAvailabilitySummary(
    val remainingBudget: Double,
    val upcomingPaymentsAmount: Double,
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
    val dailyLimit = calculateDailyLimit(
        remainingBudget = remainingBudget,
        periodStart = periodStart,
        periodEnd = periodEnd,
        today = today
    )
    return BudgetAvailabilitySummary(
        remainingBudget = remainingBudget,
        upcomingPaymentsAmount = upcomingPaymentsAmount.coerceAtLeast(0.0),
        amountPerDay = dailyLimit.amountPerDay,
        daysRemaining = dailyLimit.daysRemaining
    )
}
