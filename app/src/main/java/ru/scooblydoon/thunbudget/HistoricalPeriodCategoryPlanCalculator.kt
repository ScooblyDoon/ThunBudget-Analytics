package ru.scooblydoon.thunbudget

import java.time.LocalDate
import java.time.YearMonth

/**
 * Historical plan for one target reporting period.
 *
 * The comparison set contains only completed historical periods that occupy
 * the same slot (first or second) in the configured reporting cycle. This
 * prevents a monthly bill paid in the first period from being spread over
 * both periods of the month.
 */
data class HistoricalPeriodCategoryPlan(
    val targetStart: LocalDate,
    val targetEnd: LocalDate,
    val historyPeriodCount: Int,
    val historyFrom: LocalDate,
    val historyTo: LocalDate,
    val averageSpendByCategory: Map<String, Double>,
    val categoriesWithAnyHistory: Set<String>,
    val percentages: Map<String, Double>
)

internal object HistoricalPeriodCategoryPlanCalculator {
    private const val TRANSFER_CATEGORY = "Перенос средств"

    private fun slotOf(
        range: ReportingDateRange,
        firstStartDay: Int,
        firstEndDay: Int
    ): Int? {
        val proposal = runCatching {
            ReportingPeriodCalculator.propose(
                YearMonth.from(range.start),
                firstStartDay,
                firstEndDay
            )
        }.getOrNull() ?: return null

        return when {
            range.start == proposal.first.start && range.end == proposal.first.end -> 0
            range.start == proposal.second.start && range.end == proposal.second.end -> 1
            else -> null
        }
    }

    /**
     * Builds an editable percentage proposal for [targetStart]..[targetEnd].
     *
     * Every prior completed period in the same reporting-cycle slot is included,
     * starting after the oldest potentially partial period in the local expense
     * history. Periods with no spend in a category contribute zero to its average.
     *
     * Categories that have never had an expense retain their current base share.
     * Categories with history in another slot, but no spending in the target slot,
     * receive zero for this slot. The unallocated remainder becomes the reserve.
     *
     * Returns null when there is no usable same-slot spending history yet; callers
     * should then keep the base plan rather than manufacture a new allocation.
     */
    fun calculate(
        categories: List<BudgetCategory>,
        expenses: List<AllocationExpense>,
        targetStart: LocalDate,
        targetEnd: LocalDate,
        firstStartDay: Int,
        firstEndDay: Int,
        asOf: LocalDate,
        periodIncomeByRange: Map<Pair<String, String>, Double> = emptyMap(),
        fallbackPeriodIncome: Double = 0.0
    ): HistoricalPeriodCategoryPlan? {
        require(!targetEnd.isBefore(targetStart))
        require(firstStartDay in 1..31 && firstEndDay in firstStartDay..31)

        val targetRange = ReportingDateRange(targetStart, targetEnd)
        val targetSlot = slotOf(targetRange, firstStartDay, firstEndDay) ?: return null
        val budgetCategories = categories.filterNot {
            it.name.equals(TRANSFER_CATEGORY, ignoreCase = true) ||
                it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
        }
        if (budgetCategories.isEmpty()) return null

        val categoryNames = budgetCategories.map { it.name.trim().lowercase(java.util.Locale.ROOT) }.toSet()
        val knownExpenses = expenses.filter { expense ->
            expense.amount.isFinite() && expense.amount > 0.0 &&
                !expense.date.isAfter(asOf) && expense.date.isBefore(targetStart) &&
                expense.category.trim().lowercase(java.util.Locale.ROOT) in categoryNames &&
                !expense.category.equals(TRANSFER_CATEGORY, ignoreCase = true)
        }
        val earliestExpenseDate = knownExpenses.minOfOrNull { it.date } ?: return null
        val earliestKnownPeriod = ReportingPeriodCalculator.periodFor(
            earliestExpenseDate,
            firstStartDay,
            firstEndDay
        )

        val comparablePeriods = mutableListOf<ReportingDateRange>()
        var cursor = ReportingPeriodCalculator.periodFor(
            targetStart.minusDays(1),
            firstStartDay,
            firstEndDay
        )
        var safetyCounter = 0
        while (!cursor.start.isBefore(earliestKnownPeriod.start) && safetyCounter < 2_000) {
            safetyCounter += 1
            val isOldestPotentiallyPartialPeriod = cursor.start == earliestKnownPeriod.start &&
                earliestExpenseDate.isAfter(earliestKnownPeriod.start)
            if (
                !isOldestPotentiallyPartialPeriod &&
                cursor.end.isBefore(asOf) &&
                slotOf(cursor, firstStartDay, firstEndDay) == targetSlot
            ) {
                comparablePeriods += cursor
            }
            cursor = ReportingPeriodCalculator.periodFor(
                cursor.start.minusDays(1),
                firstStartDay,
                firstEndDay
            )
        }
        if (comparablePeriods.isEmpty()) return null

        val sortedPeriods = comparablePeriods.sortedBy { it.start }
        val averageSpendByCategory = budgetCategories.associate { category ->
            val total = sortedPeriods.sumOf { period ->
                knownExpenses.asSequence()
                    .filter { it.category.equals(category.name, ignoreCase = true) }
                    .filter { !it.date.isBefore(period.start) && !it.date.isAfter(period.end) }
                    .sumOf { it.amount }
            }
            category.name to (total / sortedPeriods.size.toDouble())
        }

        val hasRecordedComparableIncome = sortedPeriods.any { period ->
            (period.start.toString() to period.end.toString()) in periodIncomeByRange
        }
        val incomeByComparablePeriod = sortedPeriods.mapNotNull { period ->
            val key = period.start.toString() to period.end.toString()
            val income = if (hasRecordedComparableIncome) {
                periodIncomeByRange[key]?.takeIf { it.isFinite() && it > 0.0 }
            } else {
                fallbackPeriodIncome.takeIf { it.isFinite() && it > 0.0 }
            } ?: return@mapNotNull null
            period to income
        }
        val totalHistoricalIncome = incomeByComparablePeriod.sumOf { it.second }
        if (totalHistoricalIncome <= 0.0) return null

        val categoriesWithAnyHistory = knownExpenses
            .mapTo(mutableSetOf()) { it.category.trim().lowercase(java.util.Locale.ROOT) }
        val categoriesWithHistoryNames = budgetCategories
            .filter { it.name.trim().lowercase(java.util.Locale.ROOT) in categoriesWithAnyHistory }
            .map { it.name }
            .toSet()

        // Ordinary categories are recalculated from same-slot spend. The
        // manually assigned reserve stays unchanged; any remaining share
        // remains outside all categories as the virtual unallocated buffer.
        val historicalSpendByCategory = budgetCategories.associate { category ->
            val total = incomeByComparablePeriod.sumOf { (period, _) ->
                knownExpenses.asSequence()
                    .filter { it.category.equals(category.name, ignoreCase = true) }
                    .filter { !it.date.isBefore(period.start) && !it.date.isAfter(period.end) }
                    .sumOf { it.amount }
            }
            category.name to total
        }

        val rawShares = budgetCategories.map { category ->
            val share = if (category.name in categoriesWithHistoryNames) {
                (historicalSpendByCategory[category.name] ?: 0.0) /
                    totalHistoricalIncome * 100.0
            } else {
                category.percent.coerceIn(0.0, 100.0)
            }
            category.name to share
        }
        val manualReserve = categories.firstOrNull {
            it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
        }?.percent?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 0.0
        val availableForRegular = (100.0 - manualReserve).coerceAtLeast(0.0)
        val requestedRegularTotal = rawShares.sumOf { it.second.coerceAtLeast(0.0) }
        val regularScale = if (requestedRegularTotal > availableForRegular && requestedRegularTotal > 0.0) {
            availableForRegular / requestedRegularTotal
        } else 1.0
        val normalized = rawShares.associateTo(linkedMapOf()) { (name, percent) ->
            name to (percent.coerceAtLeast(0.0) * regularScale)
        }
        if (categories.any {
                it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
            }
        ) {
            normalized[BudgetAllocationCalculator.RESERVE_CATEGORY] = manualReserve
        }
        normalized[TRANSFER_CATEGORY] = 0.0

        return HistoricalPeriodCategoryPlan(
            targetStart = targetStart,
            targetEnd = targetEnd,
            historyPeriodCount = sortedPeriods.size,
            historyFrom = sortedPeriods.first().start,
            historyTo = sortedPeriods.last().end,
            averageSpendByCategory = averageSpendByCategory,
            categoriesWithAnyHistory = categoriesWithHistoryNames,
            percentages = normalized
        )
    }
}
