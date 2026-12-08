package ru.scooblydoon.thunbudget

import java.time.LocalDate
import java.time.YearMonth

/**
 * A six-month rolling allocation proposal. The current month is deliberately excluded:
 * in December the sample is June 1 through November 30.
 */
data class AllocationExpense(val category: String, val amount: Double, val date: LocalDate)

data class AllocationSuggestion(
    val category: String,
    val suggestedPercent: Double?,
    val hasExpenseHistory: Boolean,
    val totalSpent: Double
)

data class AllocationWindow(val from: LocalDate, val to: LocalDate)

object BudgetAllocationCalculator {
    const val RESERVE_CATEGORY = "Резервные средства"
    const val UNALLOCATED_BUFFER_CATEGORY = "Нераспределённые средства"

    fun windowFor(asOf: LocalDate, expenses: List<AllocationExpense> = emptyList()): AllocationWindow {
        val lastCompletedMonth = YearMonth.from(asOf).minusMonths(1)
        val availableMonths = expenses.asSequence()
            .map { YearMonth.from(it.date) }
            .filter { !it.isAfter(lastCompletedMonth) }
            .distinct()
            .sorted()
            .toList()
        val firstMonth = when {
            availableMonths.isEmpty() -> lastCompletedMonth.minusMonths(5)
            availableMonths.size >= 6 -> lastCompletedMonth.minusMonths(5)
            else -> availableMonths.first()
        }
        return AllocationWindow(firstMonth.atDay(1), lastCompletedMonth.atEndOfMonth())
    }

    fun suggest(
        categories: List<String>,
        expenses: List<AllocationExpense>,
        asOf: LocalDate
    ): List<AllocationSuggestion> {
        val consumptionExpenses = expenses.filterNot { it.category.equals("Перенос средств", ignoreCase = true) }
        val window = windowFor(asOf, consumptionExpenses)
        val knownCategories = categories.filterNot {
            it.equals(RESERVE_CATEGORY, ignoreCase = true) ||
                it.equals(UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true) ||
                it.equals("Перенос средств", ignoreCase = true)
        }
        val totals = knownCategories.associateWith { category ->
            consumptionExpenses.asSequence()
                .filter { it.category.equals(category, ignoreCase = true) }
                .filter { !it.date.isBefore(window.from) && !it.date.isAfter(window.to) }
                .sumOf { it.amount.coerceAtLeast(0.0) }
        }
        val grandTotal = totals.values.sum()
        return knownCategories.map { category ->
            val spent = totals[category] ?: 0.0
            AllocationSuggestion(
                category = category,
                suggestedPercent = if (spent > 0.0 && grandTotal > 0.0) spent / grandTotal * 100.0 else null,
                hasExpenseHistory = spent > 0.0,
                totalSpent = spent
            )
        }
    }

    fun freePercent(cap: Double, spent: Double): Double? =
        if (cap > 0.0) (cap - spent) / cap * 100.0 else null

    data class Deficit(
        val category: String,
        val actualSpend: Double,
        val projectedSpend: Double,
        val plannedAmount: Double,
        val amount: Double
    )
    data class Transfer(val fromCategory: String, val toCategory: String, val amount: Double, val donorFreePercent: Double)
    data class Redistribution(
        val transfers: List<Transfer>,
        val updatedPercents: Map<String, Double>,
        val deficits: List<Deficit> = emptyList(),
        val uncoveredByCategory: Map<String, Double> = emptyMap()
    ) {
        val totalTransferred: Double get() = transfers.sumOf { it.amount }
        val totalUncovered: Double get() = uncoveredByCategory.values.sumOf { it.coerceAtLeast(0.0) }
    }

    /**
     * Covers actual overspending from the virtual unallocated pool first, then
     * from categories whose forecast remains safely below their planned limit.
     * The explicitly assigned manual reserve is protected from automatic use.
     *
     * forecastSpentByCategory is the expected total spend for the selected period
     * (actual spend to date plus the forecast for its remaining days). Ordinary
     * donors share one global safety buffer of [safetyBufferPercent] percent of period income.
     * [protectedDonorCategories] and name-based critical categories are never used as donors.
     * When [donorEvidenceAvailableCategories] is supplied, ordinary categories without usable history
     * are excluded. [donorForecastSpentByCategory] should use the conservative upper forecast.
     */
    fun redistribute(
        categories: List<Pair<String, Double>>,
        spentByCategory: Map<String, Double>,
        budgetPerPercent: Double,
        forecastSpentByCategory: Map<String, Double> = emptyMap(),
        safetyBufferPercent: Double = 2.0,
        protectedDonorCategories: Set<String> = emptySet(),
        donorEvidenceAvailableCategories: Set<String>? = null,
        donorForecastSpentByCategory: Map<String, Double> = forecastSpentByCategory
    ): Redistribution {
        if (!budgetPerPercent.isFinite() || budgetPerPercent < 0.0) {
            return Redistribution(emptyList(), categories.toMap())
        }

        // "Перенос средств" is a technical period-closing entry, never a
        // spending category, deficit, reserve or donor in redistribution.
        val configuredCategories = categories.filterNot {
            it.first.equals("Перенос средств", ignoreCase = true)
        }
        val unallocatedPercent = (
            100.0 - configuredCategories.sumOf { it.second.coerceAtLeast(0.0) }
        ).coerceIn(0.0, 100.0)
        val budgetCategories = if (unallocatedPercent > 0.0001) {
            configuredCategories + (UNALLOCATED_BUFFER_CATEGORY to unallocatedPercent)
        } else configuredCategories

        fun isReserve(name: String): Boolean =
            name.equals(UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true)
        fun isManualReserve(name: String): Boolean =
            name.equals(RESERVE_CATEGORY, ignoreCase = true)
        val protectedNames = protectedDonorCategories.mapTo(mutableSetOf()) {
            it.trim().lowercase(java.util.Locale.ROOT)
        }
        val evidenceNames = donorEvidenceAvailableCategories?.mapTo(mutableSetOf()) {
            it.trim().lowercase(java.util.Locale.ROOT)
        }
        fun isProtected(name: String): Boolean =
            isManualReserve(name) ||
                name.equals("Накопления", ignoreCase = true) ||
                name.trim().lowercase(java.util.Locale.ROOT) in protectedNames ||
                BudgetRedistributionProtectionDefaults.isProtectedByDefault(name)
        fun hasEvidence(name: String): Boolean =
            evidenceNames == null || name.trim().lowercase(java.util.Locale.ROOT) in evidenceNames

        val updated = categories.toMap().toMutableMap().also {
            if (unallocatedPercent > 0.0001) it[UNALLOCATED_BUFFER_CATEGORY] = unallocatedPercent
        }
        val caps = budgetCategories.associate { it.first to it.second.coerceAtLeast(0.0) * budgetPerPercent }
        val actual = budgetCategories.associate { (name, _) -> name to (spentByCategory[name] ?: 0.0).coerceAtLeast(0.0) }
        val projected = budgetCategories.associate { (name, _) ->
            name to maxOf(actual[name] ?: 0.0, (forecastSpentByCategory[name] ?: actual[name] ?: 0.0).coerceAtLeast(0.0))
        }

        // Cover both an existing overspend and a predicted end-of-period overspend.
        // The current fact is retained for the proposal UI; the transfer amount is
        // based on the forecasted total spend, not only the amount already spent.
        val deficits = budgetCategories.mapNotNull { (name, _) ->
            val actualSpend = actual[name] ?: 0.0
            val projectedSpend = projected[name] ?: actualSpend
            val plannedAmount = caps[name] ?: 0.0
            val deficit = projectedSpend - plannedAmount
            if (deficit > 0.0001 && !isReserve(name)) {
                Deficit(name, actualSpend, projectedSpend, plannedAmount, deficit)
            } else {
                null
            }
        }.sortedByDescending { it.amount }

        val globalOrdinaryBuffer = (safetyBufferPercent.takeIf { it.isFinite() } ?: 0.0)
            .coerceAtLeast(0.0) * budgetPerPercent
        val donors = budgetCategories.mapNotNull { (name, _) ->
            val cap = caps[name] ?: 0.0
            val donorForecastSpend = donorForecastSpentByCategory[name]
                ?: (projected[name] ?: (actual[name] ?: 0.0))
            val conservativeSpend = maxOf(actual[name] ?: 0.0, donorForecastSpend.coerceAtLeast(0.0))
            val effectiveFreePercent = freePercent(cap, conservativeSpend)
            val reserve = isReserve(name)
            val available = (cap - conservativeSpend).coerceAtLeast(0.0)
            val eligible = cap > 0.0 && available > 0.0001 &&
                !isProtected(name) &&
                (reserve || (hasEvidence(name) && effectiveFreePercent != null && effectiveFreePercent > 5.0))
            if (eligible) Triple(name, available, effectiveFreePercent ?: 100.0) else null
        }.sortedWith(
            compareByDescending<Triple<String, Double, Double>> { isReserve(it.first) }
                .thenByDescending { if (isReserve(it.first)) Int.MAX_VALUE else donorTier(it.third) }
                .thenByDescending { it.third }
                .thenByDescending { it.second }
        )
        // Hold one safety buffer across the combined ordinary-donor pool.
        // Subtracting the same 2% from every donor multiplies the reserve by donor count.
        var ordinaryDonorAvailable = (
            donors.filterNot { isReserve(it.first) }.sumOf { it.second } - globalOrdinaryBuffer
        ).coerceAtLeast(0.0)

        val transfers = mutableListOf<Transfer>()
        val uncoveredByCategory = mutableMapOf<String, Double>()
        val donorRemaining = donors.associate { it.first to it.second }.toMutableMap()
        deficits.forEach { deficit ->
            var uncovered = deficit.amount
            donors.forEach donorLoop@ { donor ->
                if (uncovered <= 0.0001 || donor.first == deficit.category) return@donorLoop
                val donorRemainingAmount = donorRemaining[donor.first] ?: 0.0
                if (donorRemainingAmount <= 0.0) return@donorLoop
                val available = if (isReserve(donor.first)) {
                    donorRemainingAmount
                } else {
                    minOf(donorRemainingAmount, ordinaryDonorAvailable)
                }
                if (available <= 0.0) return@donorLoop
                val amount = minOf(uncovered, available)
                transfers += Transfer(donor.first, deficit.category, amount, donor.third)
                donorRemaining[donor.first] = donorRemainingAmount - amount
                if (!isReserve(donor.first)) ordinaryDonorAvailable -= amount
                uncovered -= amount
            }
            if (uncovered > 0.0001) uncoveredByCategory[deficit.category] = uncovered
        }

        if (budgetPerPercent > 0.0) {
            transfers.forEach { transfer ->
                val points = transfer.amount / budgetPerPercent
                updated[transfer.toCategory] = (updated[transfer.toCategory] ?: 0.0) + points
                updated[transfer.fromCategory] = ((updated[transfer.fromCategory] ?: 0.0) - points).coerceAtLeast(0.0)
            }
        }
        return Redistribution(transfers, updated, deficits, uncoveredByCategory)
    }

    private fun donorTier(freePercent: Double): Int = when {
        freePercent >= 20.0 -> 3
        freePercent >= 15.0 -> 2
        freePercent >= 10.0 -> 1
        else -> 0
    }

    /** Unassigned percentage outside the explicitly configured category shares. */
    fun reservePercent(categoryPercents: List<Double>): Double =
        (100.0 - categoryPercents.filter { it.isFinite() }.sum()).coerceIn(0.0, 100.0)

    /**
     * Persists explicitly assigned shares only. The remainder is a virtual
     * unallocated pool; the manual reserve stays an explicit category.
     */
    fun withReserve(categoryPercents: List<Pair<String, Double>>): List<Pair<String, Double>> {
        val assigned = categoryPercents
            .filterNot { it.first.equals("Перенос средств", ignoreCase = true) }
            .map { (name, percent) ->
                name to (percent.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0)
            }
        require(assigned.none {
            it.first.equals(UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true)
        }) {
            "«$UNALLOCATED_BUFFER_CATEGORY» — виртуальная системная сумма, её нельзя сохранять как обычную категорию."
        }
        val manualReserve = assigned.firstOrNull {
            it.first.equals(RESERVE_CATEGORY, ignoreCase = true)
        } ?: (RESERVE_CATEGORY to 0.0)
        require(manualReserve.second <= 100.0) {
            "Доля ручного резерва не может превышать 100%."
        }
        // The manual reserve is an explicit user choice. When regular shares
        // exceed the remaining allocation, normalize only those regular shares;
        // never silently rewrite the manually assigned reserve percentage.
        val regularCategories = assigned.filterNot {
            it.first.equals(RESERVE_CATEGORY, ignoreCase = true)
        }
        val regularCapacity = (100.0 - manualReserve.second).coerceAtLeast(0.0)
        val regularTotal = regularCategories.sumOf { it.second }
        val normalizedRegular = if (regularTotal > regularCapacity && regularTotal > 0.0) {
            regularCategories.map { (name, percent) ->
                name to (percent * regularCapacity / regularTotal)
            }
        } else regularCategories
        val normalized = normalizedRegular + manualReserve
        return if (categoryPercents.any { it.first.equals("Перенос средств", ignoreCase = true) }) {
            normalized + ("Перенос средств" to 0.0)
        } else normalized
    }

    /**
     * Normalizes neither regular categories nor the manual reserve.
     * Used when the user edits one Overview category: all untouched shares stay
     * byte-for-byte identical and the unassigned remainder stays virtual.
     */
    fun withReservePreservingShares(
        categoryPercents: List<Pair<String, Double>>
    ): List<Pair<String, Double>> {
        val hasTechnicalTransfer = categoryPercents.any {
            it.first.equals("Перенос средств", ignoreCase = true)
        }
        val assigned = categoryPercents.filterNot {
            it.first.equals("Перенос средств", ignoreCase = true)
        }
        require(assigned.none {
            it.first.equals(UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true)
        }) {
            "«$UNALLOCATED_BUFFER_CATEGORY» — виртуальная системная сумма, её нельзя сохранять как обычную категорию."
        }
        require(assigned.all { (name, percent) ->
            name.isNotBlank() && percent.isFinite() && percent in 0.0..100.0
        }) {
            "Каждая доля должна иметь название и находиться в диапазоне 0–100%."
        }
        require(assigned.map { it.first.trim().lowercase(java.util.Locale.ROOT) }.distinct().size == assigned.size) {
            "Названия категорий должны быть уникальными."
        }
        val manualReserve = assigned.firstOrNull {
            it.first.equals(RESERVE_CATEGORY, ignoreCase = true)
        } ?: (RESERVE_CATEGORY to 0.0)
        val total = assigned.sumOf { it.second }
        require(total <= 100.000001) {
            "Сумма долей после изменения составляет ${String.format(java.util.Locale("ru", "RU"), "%.3f", total)}%. Уменьши долю или проверь ручной резерв."
        }
        val result = if (assigned.any { it.first.equals(RESERVE_CATEGORY, ignoreCase = true) }) {
            assigned
        } else {
            assigned + manualReserve
        }
        return if (hasTechnicalTransfer) result + ("Перенос средств" to 0.0) else result
    }
}


/**
 * Default protection is reserved for categories with fixed financial obligations
 * that are not safely inferred from the ordinary category balance.
 *
 * Housing and utility categories are deliberately not protected by name:
 * dated future expenses and unpaid recurring commitments are already deducted
 * from donor availability, and any remaining balance can cover a real overspend.
 * The user can still explicitly protect any category in its settings.
 */
object BudgetRedistributionProtectionDefaults {
    fun isProtectedByDefault(categoryName: String): Boolean {
        val normalized = categoryName.trim()
            .lowercase(java.util.Locale.ROOT)
            .replace('ё', 'е')
        val protectedTerms = listOf(
            "ипотек", "кредит", "долг", "страх", "налог", "накоп"
        )
        return protectedTerms.any(normalized::contains)
    }
}
