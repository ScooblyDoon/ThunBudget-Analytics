package ru.scooblydoon.thunbudget

import java.math.BigDecimal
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
 * Budget availability keeps the actual balance and actual daily allowance
 * separate from a forecast that includes unpaid bills. Upcoming commitments
 * never change recorded spending, the headline balance, or the daily allowance.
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
    // Daily allowance is based only on the actual remaining budget. Upcoming
    // payments are a forecast and must not consume factual available money.
    val dailyLimit = calculateDailyLimit(
        remainingBudget = remainingBudget,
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
 * Category-level view that keeps recorded spending and available money factual.
 * Future commitments are shown only as a forecast and never reduce the actual
 * amount remaining or the actual-spending progress indicator.
 */
internal data class CategoryBudgetAvailabilitySummary(
    val budget: Double,
    val actualSpent: Double,
    /** Forecast total of upcoming commitments; no money is actually reserved. */
    val reservedAmount: Double,
    /** Actual amount remaining after recorded spending only. */
    val freeToSpend: Double,
    val fundedCommitments: Double,
    val actualOverspend: Double,
    val commitmentShortfall: Double,
    val remainingAfterCommitments: Double,
    val freePercent: Double?
)

internal fun calculateCategoryBudgetAvailability(
    budget: Double,
    actualSpent: Double,
    reservedAmount: Double
): CategoryBudgetAvailabilitySummary {
    val safeBudget = budget.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    // Preserve signed ledger amounts (e.g. refunds) exactly as the previous
    // category calculation did; only non-finite values are normalized.
    val safeActualSpent = actualSpent.takeIf { it.isFinite() } ?: 0.0
    val safeReservedAmount = reservedAmount.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0

    val availableAfterActual = (safeBudget - safeActualSpent).coerceAtLeast(0.0)
    val fundedCommitments = minOf(safeReservedAmount, availableAfterActual)
    val commitmentShortfall = (safeReservedAmount - fundedCommitments).coerceAtLeast(0.0)
    val actualOverspend = (safeActualSpent - safeBudget).coerceAtLeast(0.0)
    val freeToSpend = availableAfterActual
    val remainingAfterCommitments = safeBudget - safeActualSpent - safeReservedAmount

    return CategoryBudgetAvailabilitySummary(
        budget = safeBudget,
        actualSpent = safeActualSpent,
        reservedAmount = safeReservedAmount,
        freeToSpend = freeToSpend,
        fundedCommitments = fundedCommitments,
        actualOverspend = actualOverspend,
        commitmentShortfall = commitmentShortfall,
        remainingAfterCommitments = remainingAfterCommitments,
        freePercent = safeBudget.takeIf { it > 0.0 }?.let {
            availableAfterActual / it * 100.0
        }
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
 * Holds the exact category limits after balancing them against one reporting-period
 * budget. The physical reserve is an ordinary named category, not the virtual buffer.
 */
internal data class CategoryBudgetReconciliation(
    val totalPeriodBudget: Money,
    val categoryBudgetAmounts: Map<String, Money>
) {
    val allocatedCategoryBudget: Money
        get() = categoryBudgetAmounts.values.fold(Money(0L)) { sum, amount -> sum + amount }

    val variance: Money
        get() = allocatedCategoryBudget - totalPeriodBudget

    val overallocatedAmount: Money
        get() = Money(variance.minorUnits.coerceAtLeast(0L))

    val unallocatedAmount: Money
        get() = Money((totalPeriodBudget.minorUnits - allocatedCategoryBudget.minorUnits).coerceAtLeast(0L))

    val allocatedPercent: Double
        get() = if (totalPeriodBudget.minorUnits > 0L) {
            allocatedCategoryBudget.minorUnits.toDouble() * 100.0 /
                totalPeriodBudget.minorUnits.toDouble()
        } else 0.0
}

/**
 * Reconciles category limits in kopecks, not rounded display rubles.
 *
 * Priority:
 * 1. Reverse any overdraw from recipients funded by the virtual buffer.
 * 2. If a separate base-plan mismatch remains, reduce regular category limits
 *    proportionally while preserving the physical manual-reserve category.
 * 3. Only as a last resort touch protected categories, so the sum can never
 *    exceed the total period budget.
 *
 * This changes budget limits only; it never creates, deletes, or edits cash transactions.
 */
internal object CategoryBudgetReconciliationCalculator {
    fun reconcile(
        totalPeriodBudget: Double,
        categoryBudgetAmounts: Map<String, Double>,
        preferredReductionAmounts: Map<String, Double> = emptyMap(),
        protectedCategoryNames: Set<String> = emptySet()
    ): CategoryBudgetReconciliation {
        require(totalPeriodBudget.isFinite()) {
            "Общий бюджет периода должен быть конечным числом."
        }
        require(categoryBudgetAmounts.keys.all { it.isNotBlank() }) {
            "У каждой категории должно быть название."
        }
        require(categoryBudgetAmounts.values.all { it.isFinite() }) {
            "Лимит категории должен быть конечным числом."
        }
        require(preferredReductionAmounts.values.all { it.isFinite() }) {
            "Корректировка переноса должна быть конечным числом."
        }

        val total = Money.fromLegacyRubles(totalPeriodBudget.coerceAtLeast(0.0))
        val amounts = categoryBudgetAmounts.mapValuesTo(linkedMapOf()) { (_, amount) ->
            Money.fromLegacyRubles(amount.coerceAtLeast(0.0)).minorUnits
        }
        val protectedNames = protectedCategoryNames.map {
            normalizeCategoryName(it)
        }.toSet()

        fun currentAllocated(): Long = amounts.values.sum()
        fun reduceFrom(capacities: Map<String, Long>, requested: Long) {
            if (requested <= 0L || capacities.isEmpty()) return
            val reductions = allocateProportionally(requested, capacities)
            reductions.forEach { (name, amount) ->
                amounts[name] = ((amounts[name] ?: 0L) - amount).coerceAtLeast(0L)
            }
        }

        var overage = (currentAllocated() - total.minorUnits).coerceAtLeast(0L)
        if (overage > 0L) {
            // First reverse only the portion of a virtual-buffer transfer that
            // could not be funded by the non-negative buffer balance.
            val preferredCapacities = preferredReductionAmounts.mapNotNull { (name, preferred) ->
                val available = amounts[name] ?: 0L
                val isProtected = normalizeCategoryName(name) in protectedNames
                val preferredCents = Money.fromLegacyRubles(preferred.coerceAtLeast(0.0)).minorUnits
                val capacity = minOf(available, preferredCents)
                if (capacity > 0L && !isProtected) name to capacity else null
            }.toMap()
            reduceFrom(preferredCapacities, overage)
            overage = (currentAllocated() - total.minorUnits).coerceAtLeast(0L)
        }

        if (overage > 0L) {
            val flexibleCapacities = amounts.filter { (name, amount) ->
                amount > 0L && normalizeCategoryName(name) !in protectedNames
            }
            reduceFrom(flexibleCapacities, overage)
            overage = (currentAllocated() - total.minorUnits).coerceAtLeast(0L)
        }

        if (overage > 0L) {
            // Safety fallback: never allow category caps to exceed the period budget.
            reduceFrom(amounts.filterValues { it > 0L }, overage)
        }

        return CategoryBudgetReconciliation(
            totalPeriodBudget = total,
            categoryBudgetAmounts = amounts.mapValues { (_, amount) -> Money(amount.coerceAtLeast(0L)) }
        )
    }

    private data class ProportionalShare(
        val name: String,
        val capacity: Long,
        val amount: Long,
        val remainder: BigDecimal
    )

    /**
     * Splits a reduction in whole kopecks using the largest-remainder method.
     * The result sums to the requested amount (or available capacity) exactly.
     */
    private fun allocateProportionally(
        requested: Long,
        capacities: Map<String, Long>
    ): Map<String, Long> {
        val usable = capacities.filterValues { it > 0L }
        if (requested <= 0L || usable.isEmpty()) return emptyMap()
        val totalCapacity = usable.values.sum()
        val target = minOf(requested, totalCapacity)
        if (target <= 0L || totalCapacity <= 0L) return emptyMap()

        val divisor = BigDecimal.valueOf(totalCapacity)
        val shares = usable.map { (name, capacity) ->
            val quotientAndRemainder = BigDecimal.valueOf(target)
                .multiply(BigDecimal.valueOf(capacity))
                .divideAndRemainder(divisor)
            ProportionalShare(
                name = name,
                capacity = capacity,
                amount = quotientAndRemainder[0].longValueExact(),
                remainder = quotientAndRemainder[1]
            )
        }
        val result = shares.associateTo(linkedMapOf()) { it.name to it.amount }
        var leftover = target - result.values.sum()
        shares.sortedWith(
            compareByDescending<ProportionalShare> { it.remainder }
                .thenBy { normalizeCategoryName(it.name) }
        ).forEach { share ->
            if (leftover > 0L && (result[share.name] ?: 0L) < share.capacity) {
                result[share.name] = (result[share.name] ?: 0L) + 1L
                leftover -= 1L
            }
        }
        check(leftover == 0L) {
            "Не удалось распределить корректировку бюджета до копейки."
        }
        return result.filterValues { it > 0L }
    }

    private fun normalizeCategoryName(value: String): String =
        value.trim().lowercase(java.util.Locale.ROOT).replace('ё', 'е')
}
