package ru.scooblydoon.thunbudget

import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale

/**
 * All monetary inputs are amounts for one exact reporting period, in rubles.
 * Variable forecasts cover only the remaining days of the period.
 */
data class RedistributionCategoryInput(
    val name: String,
    val plannedAmount: Double,
    val actualToDate: Double,
    val knownFutureExpenses: Double = 0.0,
    val unpaidRecurringPayments: Double = 0.0,
    val variableForecast: Double = 0.0,
    val variableForecastUpper: Double = variableForecast,
    val hasEvidence: Boolean = true,
    val protectedFromRedistribution: Boolean? = null,
    val priorityCategory: Boolean = false,
    val minimumProtectedRemainingPercent: Double = 20.0
)

data class BudgetRedistributionDeficit(
    val category: String,
    val actualSpend: Double,
    val projectedSpend: Double,
    val plannedAmount: Double,
    val amount: Double
)

data class BudgetRedistributionTransfer(
    val fromCategory: String,
    val toCategory: String,
    val amount: Double,
    val donorFreePercent: Double,
    /** Maximum amount available to move from this donor at this allocation step, after safety rules. */
    val availableBeforeTransfer: Double = amount
)

data class BudgetRedistributionDonorDiagnostic(
    val category: String,
    val plannedAmount: Double,
    val actualToDate: Double,
    val knownFutureExpenses: Double,
    val unpaidRecurringPayments: Double,
    val conservativeForecast: Double,
    val remainingAmount: Double,
    val protectedMinimum: Double,
    val transferableAmount: Double,
    val freePercent: Double,
    val deficit: Double,
    val eligibleAsDonor: Boolean,
    val reason: String,
    val isVirtualBuffer: Boolean = false
)

data class BudgetRedistributionProposal(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val fingerprint: String,
    val deficits: List<BudgetRedistributionDeficit>,
    val transfers: List<BudgetRedistributionTransfer>,
    val uncoveredByCategory: Map<String, Double>,
    val donorDiagnostics: List<BudgetRedistributionDonorDiagnostic> = emptyList()
) {
    val totalTransferred: Double get() = transfers.sumOf { it.amount }
    val totalUncovered: Double get() = uncoveredByCategory.values.sumOf { it }
}

data class AppliedBudgetRedistributionTransfer(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val fromCategory: String,
    val toCategory: String,
    val amount: Double,
    val proposalFingerprint: String,
    val appliedAt: String
)

object BudgetRedistributionCalculator {
    private const val EPSILON_CENTS = 0L
    // Changes to donor eligibility or allocation order must invalidate proposals
    // produced by older engines, so a partially compensated deficit can be retried
    // using the remaining effective category balances without repeating old transfers.
    private const val FINGERPRINT_MODEL_VERSION = "pooled-donors-pro-rata-v2"

    private data class Donor(
        val name: String,
        val availableCents: Long,
        val freePercent: Double,
        val reserve: Boolean
    )

    /**
     * Expected overspending uses the central forecast. Donor availability uses
     * the conservative upper forecast and subtracts known commitments and explicit
     * protected floors. The virtual unallocated pool is considered first, then
     * ordinary category balances are pooled within the 20% / 15% / 10% priority tiers.
     * A separately assigned manual reserve is protected from automatic use.
     */
    fun calculate(
        periodStart: LocalDate,
        periodEnd: LocalDate,
        periodIncome: Double,
        categories: List<RedistributionCategoryInput>,
        fingerprintCategories: List<RedistributionCategoryInput> = categories
    ): BudgetRedistributionProposal {
        require(!periodEnd.isBefore(periodStart)) { "Некорректные даты отчётного периода." }
        require(periodIncome.isFinite()) { "Доход периода должен быть конечным числом." }
        require(categories.map { normalized(it.name) }.distinct().size == categories.size) {
            "Названия категорий должны быть уникальными."
        }
        categories.forEach(::validateInput)
        require(fingerprintCategories.map { normalized(it.name) }.distinct().size == fingerprintCategories.size) {
            "Названия категорий для отпечатка должны быть уникальными."
        }
        require(fingerprintCategories.map { normalized(it.name) }.toSet() == categories.map { normalized(it.name) }.toSet()) {
            "Набор категорий для расчёта и отпечатка должен совпадать."
        }
        fingerprintCategories.forEach(::validateInput)

        val inputFingerprint = fingerprint(periodStart, periodEnd, periodIncome, fingerprintCategories)
        val incomeAllowsTransfers = periodIncome > 0.0

        fun cents(value: Double): Long = toCents(value)
        fun money(value: Long): Double = value / 100.0

        val budgets = categories.associate { it.name to cents(it.plannedAmount) }
        val projectedSpend = categories.associate { input ->
            input.name to sumCents(
                input.actualToDate,
                input.knownFutureExpenses,
                input.unpaidRecurringPayments,
                input.variableForecast
            )
        }
        val conservativeSpend = categories.associate { input ->
            input.name to sumCents(
                input.actualToDate,
                input.knownFutureExpenses,
                input.unpaidRecurringPayments,
                maxOf(input.variableForecast, input.variableForecastUpper)
            )
        }

        val deficits = categories.mapNotNull { input ->
            // The virtual pool has no transactions and cannot be a deficit recipient.
            val planned = budgets.getValue(input.name)
            val projected = projectedSpend.getValue(input.name)
            val deficit = (projected - planned).coerceAtLeast(0L)
            if (isUnallocatedBuffer(input.name) || deficit <= EPSILON_CENTS) null else {
                BudgetRedistributionDeficit(
                    category = input.name,
                    actualSpend = input.actualToDate,
                    projectedSpend = money(projected),
                    plannedAmount = money(planned),
                    amount = money(deficit)
                )
            }
        }.sortedWith(
            compareByDescending<BudgetRedistributionDeficit> { cents(it.amount) }
                .thenBy { normalized(it.category) }
        )

        val donorDiagnostics = categories.map { input ->
            val reserve = isUnallocatedBuffer(input.name)
            val manualReserve = normalized(input.name) ==
                normalized(BudgetAllocationCalculator.RESERVE_CATEGORY)
            val alwaysProtectedSavings = normalized(input.name).contains("накоп")
            val protectedByDefault = BudgetRedistributionProtectionDefaults
                .isProtectedByDefault(input.name)
            val explicitlyProtected = input.protectedFromRedistribution == true
            val defaultProtected = input.protectedFromRedistribution == null && protectedByDefault
            val protected = manualReserve || explicitlyProtected || defaultProtected || alwaysProtectedSavings
            val planned = budgets.getValue(input.name)
            val actual = cents(input.actualToDate)
            val future = cents(input.knownFutureExpenses)
            val recurring = cents(input.unpaidRecurringPayments)
            val conservativeVariable = cents(maxOf(input.variableForecast, input.variableForecastUpper))
            val spent = conservativeSpend.getValue(input.name)
            val remaining = (planned - spent).coerceAtLeast(0L)
            val freePercent = if (planned > 0L) remaining.toDouble() * 100.0 / planned else 0.0
            val protectedFloor = if (input.priorityCategory && planned > 0L) {
                // `planned` is already in kopecks. Round the protected floor upward
                // so fractional kopecks can never reduce the guaranteed minimum.
                BigDecimal.valueOf(planned)
                    .multiply(BigDecimal.valueOf(input.minimumProtectedRemainingPercent))
                    .divide(BigDecimal.valueOf(100), 0, RoundingMode.CEILING)
                    .longValueExact()
            } else 0L
            val transferable = (remaining - protectedFloor).coerceAtLeast(0L)
            // A real current-period expense or dated commitment is also evidence
            // that a category is active, even without long historical data.
            val evidenceEligible = reserve || input.hasEvidence ||
                input.actualToDate > 0.0 ||
                input.knownFutureExpenses > 0.0 ||
                input.unpaidRecurringPayments > 0.0
            val eligible = incomeAllowsTransfers && !protected &&
                transferable > EPSILON_CENTS && evidenceEligible
            val reason = when {
                reserve && transferable > EPSILON_CENTS ->
                    "Виртуальный буфер — первый источник компенсации."
                reserve ->
                    "Виртуальный буфер пуст."
                manualReserve ->
                    "Ручной резерв защищён от автоматического списания."
                alwaysProtectedSavings ->
                    "Накопления всегда защищены."
                explicitlyProtected ->
                    "В настройках категории запрещена передача остатка."
                defaultProtected ->
                    "Категория защищена правилом по умолчанию."
                !incomeAllowsTransfers ->
                    "Доход выбранного периода не определён или равен нулю."
                remaining <= EPSILON_CENTS ->
                    "Свободного остатка нет после фактических расходов и обязательств."
                transferable <= EPSILON_CENTS ->
                    "Весь остаток удерживается установленным минимальным резервом категории."
                !evidenceEligible ->
                    "Нет истории, фактических расходов или обязательств для подтверждения активности."
                else ->
                    "Доступна для автоматической компенсации."
            }
            BudgetRedistributionDonorDiagnostic(
                category = input.name,
                plannedAmount = money(planned),
                actualToDate = money(actual),
                knownFutureExpenses = money(future),
                unpaidRecurringPayments = money(recurring),
                conservativeForecast = money(conservativeVariable),
                remainingAmount = money(remaining),
                protectedMinimum = money(protectedFloor),
                transferableAmount = money(transferable),
                freePercent = freePercent,
                deficit = deficits.firstOrNull {
                    it.category.equals(input.name, ignoreCase = true)
                }?.amount ?: 0.0,
                eligibleAsDonor = eligible,
                reason = reason,
                isVirtualBuffer = reserve
            )
        }
        val donors = donorDiagnostics.asSequence()
            .filter { it.eligibleAsDonor }
            .map { diagnostic ->
                Donor(
                    name = diagnostic.category,
                    availableCents = cents(diagnostic.transferableAmount),
                    freePercent = diagnostic.freePercent,
                    reserve = diagnostic.isVirtualBuffer
                )
            }
            .sortedWith(
                compareByDescending<Donor> { it.reserve }
                    .thenByDescending { donorTier(it.freePercent) }
                    .thenByDescending { it.freePercent }
                    .thenByDescending { it.availableCents }
                    .thenBy { normalized(it.name) }
            )
            .toList()

        // The category balances already represent money left after actual spending,
        // known future expenses, recurring commitments and explicit protection floors.
        // Do not subtract another percentage of total income: that double-reserves money
        // and can block compensation even when the visible category balances cover it.
        val donorRemaining = donors.associate { it.name to it.availableCents }.toMutableMap()
        val transfers = mutableListOf<BudgetRedistributionTransfer>()
        val uncovered = linkedMapOf<String, Double>()

        data class ProRataAllocation(
            val donor: Donor,
            val availableBeforeTransfer: Long,
            var allocatedCents: Long,
            val roundingRemainder: BigDecimal
        )

        deficits.forEach { deficit ->
            var need = cents(deficit.amount)

            // The virtual unallocated pool is always consumed before real categories.
            donors.filter { it.reserve }.forEach { donor ->
                if (need <= EPSILON_CENTS) return@forEach
                val available = donorRemaining[donor.name] ?: 0L
                if (available <= EPSILON_CENTS) return@forEach
                val moved = minOf(need, available)
                transfers += BudgetRedistributionTransfer(
                    fromCategory = donor.name,
                    toCategory = deficit.category,
                    amount = money(moved),
                    donorFreePercent = donor.freePercent,
                    availableBeforeTransfer = money(available)
                )
                donorRemaining[donor.name] = available - moved
                need -= moved
            }

            // Preserve the established 20% / 15% / 10% donor priority bands.
            // Inside a band, pool the remaining balances and split the required
            // amount proportionally. This lets several small category balances
            // jointly cover a deficit instead of rejecting each one for being <5%.
            for (tier in 3 downTo 0) {
                if (need <= EPSILON_CENTS) break
                val activeDonors = donors.filter { donor ->
                    !donor.reserve &&
                        donorTier(donor.freePercent) == tier &&
                        !donor.name.equals(deficit.category, ignoreCase = true) &&
                        (donorRemaining[donor.name] ?: 0L) > EPSILON_CENTS
                }
                if (activeDonors.isEmpty()) continue

                val availableByDonor = activeDonors.map { donor ->
                    donor to (donorRemaining[donor.name] ?: 0L)
                }
                val totalAvailable = availableByDonor.sumOf { it.second }
                if (totalAvailable <= EPSILON_CENTS) continue
                val target = minOf(need, totalAvailable)
                val denominator = BigDecimal.valueOf(totalAvailable)

                val allocations = availableByDonor.map { (donor, available) ->
                    val numerator = BigDecimal.valueOf(target)
                        .multiply(BigDecimal.valueOf(available))
                    val baseAllocation = numerator
                        .divideToIntegralValue(denominator)
                        .longValueExact()
                    ProRataAllocation(
                        donor = donor,
                        availableBeforeTransfer = available,
                        allocatedCents = baseAllocation,
                        roundingRemainder = numerator.remainder(denominator)
                    )
                }

                // Largest-remainder rounding preserves the exact kopeck total.
                var roundingCents = target - allocations.sumOf { it.allocatedCents }
                allocations.sortedWith(
                    compareByDescending<ProRataAllocation> { it.roundingRemainder }
                        .thenByDescending { it.donor.freePercent }
                        .thenByDescending { it.availableBeforeTransfer }
                        .thenBy { normalized(it.donor.name) }
                ).forEach { allocation ->
                    if (roundingCents > 0L &&
                        allocation.allocatedCents < allocation.availableBeforeTransfer
                    ) {
                        allocation.allocatedCents += 1L
                        roundingCents -= 1L
                    }
                }
                check(roundingCents == 0L) {
                    "Не удалось распределить сумму компенсации с точностью до копейки."
                }

                allocations
                    .filter { it.allocatedCents > EPSILON_CENTS }
                    .sortedWith(
                        compareByDescending<ProRataAllocation> { it.donor.freePercent }
                            .thenByDescending { it.availableBeforeTransfer }
                            .thenBy { normalized(it.donor.name) }
                    )
                    .forEach { allocation ->
                        transfers += BudgetRedistributionTransfer(
                            fromCategory = allocation.donor.name,
                            toCategory = deficit.category,
                            amount = money(allocation.allocatedCents),
                            donorFreePercent = allocation.donor.freePercent,
                            availableBeforeTransfer = money(allocation.availableBeforeTransfer)
                        )
                        donorRemaining[allocation.donor.name] =
                            allocation.availableBeforeTransfer - allocation.allocatedCents
                        need -= allocation.allocatedCents
                    }
            }

            if (need > EPSILON_CENTS) uncovered[deficit.category] = money(need)
        }

        return BudgetRedistributionProposal(
            periodStart = periodStart,
            periodEnd = periodEnd,
            fingerprint = inputFingerprint,
            deficits = deficits,
            transfers = transfers,
            uncoveredByCategory = uncovered,
            donorDiagnostics = donorDiagnostics
        )
    }

    /** Sums budget-only adjustments for a cycle made up of exact reporting periods. */
    fun effectiveCategoryPercent(
        adjustedCategoryBudget: Double,
        totalPeriodBudget: Double,
        fallbackPercent: Double
    ): Double {
        require(adjustedCategoryBudget.isFinite() && totalPeriodBudget.isFinite() && fallbackPercent.isFinite())
        return if (totalPeriodBudget > 0.0) {
            adjustedCategoryBudget.coerceAtLeast(0.0) / totalPeriodBudget * 100.0
        } else fallbackPercent
    }

    /**
     * Converts the effective percentage shown on Overview back into the stored
     * period-plan percentage. Existing budget-only redistribution adjustments
     * are already included in the visible percentage and must not be applied twice.
     */
    fun planPercentForEditedEffectivePercent(
        editedEffectivePercent: Double,
        redistributionAdjustment: Double,
        totalPeriodBudget: Double,
        categoryPlanIncomeBasis: Double = totalPeriodBudget
    ): Double {
        require(editedEffectivePercent.isFinite() && redistributionAdjustment.isFinite())
        require(totalPeriodBudget.isFinite() && totalPeriodBudget >= 0.0)
        require(categoryPlanIncomeBasis.isFinite() && categoryPlanIncomeBasis >= 0.0)
        if (totalPeriodBudget == 0.0) {
            // With no period budget the card falls back to the configured share itself.
            return editedEffectivePercent.coerceIn(0.0, 100.0)
        }
        // First recover the exact visible ruble budget, remove only this category's
        // ledger adjustment, then divide by the same basis that builds its plan amount.
        val editedEffectiveAmount = totalPeriodBudget * editedEffectivePercent / 100.0
        val baseCategoryAmount = (editedEffectiveAmount - redistributionAdjustment).coerceAtLeast(0.0)
        if (categoryPlanIncomeBasis == 0.0) return 0.0
        return (baseCategoryAmount / categoryPlanIncomeBasis * 100.0).coerceIn(0.0, 100.0)
    }

    /**
     * Converts a batch of user-edited, visible Overview shares back to the
     * selected period plan. The reserve is always the remainder to 100%;
     * redistribution offsets are removed before the plan is persisted.
     */
    /**
     * Converts visible, explicitly assigned category shares back to the stored
     * period plan. The manual reserve is an editable assigned category; the
     * leftover percentage remains the virtual unallocated buffer.
     */
    fun planPercentsForEditedEffectiveShares(
        editedRegularShares: Map<String, Double>,
        redistributionAdjustments: Map<String, Double>,
        totalPeriodBudget: Double,
        reserveCategoryName: String = BudgetAllocationCalculator.RESERVE_CATEGORY
    ): Map<String, Double> {
        require(totalPeriodBudget.isFinite() && totalPeriodBudget >= 0.0)
        require(reserveCategoryName.isNotBlank())
        require(editedRegularShares.keys.none {
            it.equals("Перенос средств", ignoreCase = true) ||
                it.equals(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true)
        }) {
            "Технический перенос и виртуальный буфер нельзя сохранять как категории."
        }
        require(editedRegularShares.keys.all { it.isNotBlank() })
        require(editedRegularShares.values.all { it.isFinite() && it in 0.0..100.0 }) {
            "Каждая доля должна находиться в диапазоне 0–100%."
        }
        val visibleAssignedTotal = editedRegularShares.values.sum()
        require(visibleAssignedTotal <= 100.000001) {
            "Сумма распределённых долей не может превышать 100%."
        }

        val adjustmentPercents = editedRegularShares.mapValues { (name, _) ->
            val adjustment = redistributionAdjustments[name] ?: 0.0
            require(adjustment.isFinite()) {
                "Перераспределение категории содержит некорректную сумму."
            }
            if (totalPeriodBudget > 0.0) adjustment / totalPeriodBudget * 100.0 else 0.0
        }
        val minimumBasePercents = adjustmentPercents.mapValues { (_, adjustmentPercent) ->
            (-adjustmentPercent).coerceAtLeast(0.0)
        }
        val requestedBasePercents = editedRegularShares.mapValues { (name, percent) ->
            maxOf(minimumBasePercents[name] ?: 0.0, percent - (adjustmentPercents[name] ?: 0.0))
        }
        val minimumTotal = minimumBasePercents.values.sum()
        require(minimumTotal.isFinite() && minimumTotal <= 100.000001) {
            "Уже выполненные перераспределения превышают доступные 100% бюджета."
        }

        // If the virtual buffer funded an overspend, the sum of real-category
        // ledger adjustments is positive. Reversing it restores the initial
        // assigned sum without filling the residual buffer into a real category.
        val realAdjustmentTotal = adjustmentPercents.values.sum()
        val minTotal = minimumTotal.coerceAtMost(100.0)
        val targetAssignedTotal = (visibleAssignedTotal - realAdjustmentTotal)
            .coerceIn(minTotal, 100.0)
        val discretionaryByName = requestedBasePercents.mapValues { (name, value) ->
            (value - (minimumBasePercents[name] ?: 0.0)).coerceAtLeast(0.0)
        }
        val discretionaryTotal = discretionaryByName.values.sum()
        require(discretionaryTotal.isFinite()) {
            "Не удалось рассчитать остаток долей после перераспределения."
        }
        val targetDiscretionary = (targetAssignedTotal - minTotal).coerceAtLeast(0.0)
        val discretionaryScale = if (discretionaryTotal > 0.0) {
            minOf(1.0, targetDiscretionary / discretionaryTotal)
        } else 0.0
        val result = editedRegularShares.keys.associateWithTo(linkedMapOf()) { name ->
            (minimumBasePercents[name] ?: 0.0) +
                (discretionaryByName[name] ?: 0.0) * discretionaryScale
        }
        require(result.values.all { it.isFinite() && it >= -0.000001 } &&
            result.values.sum() <= 100.0001
        ) {
            "Не удалось сохранить доли категорий в пределах 100%."
        }
        return result.mapValues { (_, percent) -> percent.coerceAtLeast(0.0) }
    }

    fun netAdjustmentsForPeriods(
        periods: List<Pair<LocalDate, LocalDate>>,
        appliedTransfers: List<AppliedBudgetRedistributionTransfer>
    ): Map<String, Double> {
        require(periods.all { !it.second.isBefore(it.first) })
        val periodSet = periods.toSet()
        val adjustments = linkedMapOf<String, Long>()
        appliedTransfers.filter { (it.periodStart to it.periodEnd) in periodSet }.forEach { transfer ->
            validateTransfer(transfer)
            val amount = toCents(transfer.amount)
            adjustments[transfer.fromCategory] = (adjustments[transfer.fromCategory] ?: 0L) - amount
            adjustments[transfer.toCategory] = (adjustments[transfer.toCategory] ?: 0L) + amount
        }
        return adjustments.mapValues { (_, cents) -> cents / 100.0 }.filterValues { it != 0.0 }
    }

    /**
     * Returns exact amounts received from the virtual unallocated buffer
     * during this reporting period. Used to reverse only an unfunded buffer
     * overdraw when reconciling visible category budgets.
     */
    fun virtualBufferTransferDebits(
        periodStart: LocalDate,
        periodEnd: LocalDate,
        appliedTransfers: List<AppliedBudgetRedistributionTransfer>
    ): Map<String, Double> {
        require(!periodEnd.isBefore(periodStart))
        val debits = linkedMapOf<String, Long>()
        appliedTransfers
            .filter {
                it.periodStart == periodStart &&
                    it.periodEnd == periodEnd &&
                    isUnallocatedBuffer(it.fromCategory)
            }
            .forEach { transfer ->
                validateTransfer(transfer)
                val cents = toCents(transfer.amount)
                debits[transfer.toCategory] = Math.addExact(
                    debits[transfer.toCategory] ?: 0L,
                    cents
                )
            }
        return debits.mapValues { (_, cents) -> cents / 100.0 }
            .filterValues { it > 0.0 }
    }

    fun netAdjustments(
        periodStart: LocalDate,
        periodEnd: LocalDate,
        appliedTransfers: List<AppliedBudgetRedistributionTransfer>
    ): Map<String, Double> {
        val adjustments = linkedMapOf<String, Long>()
        appliedTransfers
            .filter { it.periodStart == periodStart && it.periodEnd == periodEnd }
            .forEach { transfer ->
                validateTransfer(transfer)
                val amount = toCents(transfer.amount)
                adjustments[transfer.fromCategory] =
                    (adjustments[transfer.fromCategory] ?: 0L) - amount
                adjustments[transfer.toCategory] =
                    (adjustments[transfer.toCategory] ?: 0L) + amount
            }
        return adjustments.mapValues { (_, amount) -> amount / 100.0 }
            .filterValues { it != 0.0 }
    }

    /**
     * Builds a one-off user-authorized transfer from the editable manual reserve.
     * This deliberately bypasses automatic donor eligibility: the user chooses
     * the destination and amount, while the UI must validate the available balance.
     */
    fun manualReserveTransferProposal(
        periodStart: LocalDate,
        periodEnd: LocalDate,
        destinationCategory: String,
        amount: Double,
        createdAt: String
    ): BudgetRedistributionProposal {
        require(!periodEnd.isBefore(periodStart)) { "Некорректные даты отчётного периода." }
        val destination = destinationCategory.trim()
        require(destination.isNotBlank()) { "Выбери категорию-получателя." }
        require(!destination.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true) &&
            !destination.equals(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true) &&
            !destination.equals("Перенос средств", ignoreCase = true)
        ) { "Ручной резерв можно переводить только в обычную категорию." }
        require(amount.isFinite() && amount > 0.0) { "Сумма перевода должна быть больше нуля." }
        require(createdAt.isNotBlank()) { "Не указано время ручного перевода." }
        val roundedAmount = toCents(amount) / 100.0
        require(roundedAmount > 0.0) { "Сумма перевода меньше одной копейки." }
        val canonical = listOf(
            "manual-reserve-transfer",
            periodStart.toString(),
            periodEnd.toString(),
            normalized(BudgetAllocationCalculator.RESERVE_CATEGORY),
            normalized(destination),
            decimal(roundedAmount),
            createdAt
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        val fingerprint = digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
        return BudgetRedistributionProposal(
            periodStart = periodStart,
            periodEnd = periodEnd,
            fingerprint = fingerprint,
            deficits = emptyList(),
            transfers = listOf(
                BudgetRedistributionTransfer(
                    fromCategory = BudgetAllocationCalculator.RESERVE_CATEGORY,
                    toCategory = destination,
                    amount = roundedAmount,
                    donorFreePercent = 0.0,
                    availableBeforeTransfer = roundedAmount
                )
            ),
            uncoveredByCategory = emptyMap()
        )
    }

    fun shouldApplyAutomatically(
        enabled: Boolean,
        proposal: BudgetRedistributionProposal,
        existingLedger: List<AppliedBudgetRedistributionTransfer>
    ): Boolean =
        enabled &&
            proposal.transfers.isNotEmpty() &&
            existingLedger.none { it.proposalFingerprint == proposal.fingerprint }

    fun appendAppliedTransfers(
        proposal: BudgetRedistributionProposal,
        existingLedger: List<AppliedBudgetRedistributionTransfer>,
        appliedAt: String
    ): List<AppliedBudgetRedistributionTransfer> {
        require(proposal.transfers.isNotEmpty()) { "В предложении нет переводов для применения." }
        require(proposal.fingerprint.matches(Regex("[0-9a-f]{64}"))) { "Некорректный отпечаток предложения." }
        check(existingLedger.none { it.proposalFingerprint == proposal.fingerprint }) {
            "Это предложение уже было применено."
        }
        val added = proposal.transfers.map { transfer ->
            AppliedBudgetRedistributionTransfer(
                periodStart = proposal.periodStart,
                periodEnd = proposal.periodEnd,
                fromCategory = transfer.fromCategory,
                toCategory = transfer.toCategory,
                amount = transfer.amount,
                proposalFingerprint = proposal.fingerprint,
                appliedAt = appliedAt
            ).also(::validateTransfer)
        }
        return existingLedger + added
    }

    private fun validateInput(input: RedistributionCategoryInput) {
        require(input.name.isNotBlank()) { "Название категории не может быть пустым." }
        val values = listOf(
            input.plannedAmount,
            input.actualToDate,
            input.knownFutureExpenses,
            input.unpaidRecurringPayments,
            input.variableForecast,
            input.variableForecastUpper,
            input.minimumProtectedRemainingPercent
        )
        require(values.dropLast(1).all { it.isFinite() && it >= 0.0 }) {
            "Суммы категории должны быть конечными и неотрицательными."
        }
        require(input.minimumProtectedRemainingPercent in 0.0..95.0) {
            "Защищённый остаток должен находиться в диапазоне 0–95%."
        }
    }

    private fun validateTransfer(transfer: AppliedBudgetRedistributionTransfer) {
        require(!transfer.periodEnd.isBefore(transfer.periodStart))
        require(transfer.fromCategory.isNotBlank() && transfer.toCategory.isNotBlank())
        require(!transfer.fromCategory.equals(transfer.toCategory, ignoreCase = true))
        require(transfer.amount.isFinite() && transfer.amount > 0.0)
        require(transfer.proposalFingerprint.matches(Regex("[0-9a-f]{64}")))
        require(transfer.appliedAt.isNotBlank())
    }

    private fun fingerprint(
        periodStart: LocalDate,
        periodEnd: LocalDate,
        periodIncome: Double,
        categories: List<RedistributionCategoryInput>
    ): String {
        val canonical = buildString {
            append(FINGERPRINT_MODEL_VERSION).append('|')
            append(periodStart).append('|').append(periodEnd).append('|')
            append(decimal(periodIncome)).append('\n')
            categories.sortedBy { normalized(it.name) }.forEach { input ->
                append(normalized(input.name)).append('|')
                append(decimal(input.plannedAmount)).append('|')
                append(decimal(input.actualToDate)).append('|')
                append(decimal(input.knownFutureExpenses)).append('|')
                append(decimal(input.unpaidRecurringPayments)).append('|')
                append(decimal(input.variableForecast)).append('|')
                append(decimal(input.variableForecastUpper)).append('|')
                append(input.hasEvidence).append('|')
                append(input.protectedFromRedistribution).append('|')
                append(input.priorityCategory).append('|')
                append(decimal(input.minimumProtectedRemainingPercent)).append('\n')
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun decimal(value: Double): String =
        BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

    private fun sumCents(vararg amounts: Double): Long =
        amounts.sumOf(::toCents)

    private fun toCents(value: Double): Long =
        BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP)
            .movePointRight(2).longValueExact()

    private fun normalized(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace('ё', 'е')

    private fun isUnallocatedBuffer(name: String): Boolean =
        normalized(name) == normalized(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY)

    private fun donorTier(freePercent: Double): Int = when {
        freePercent >= 20.0 -> 3
        freePercent >= 15.0 -> 2
        freePercent >= 10.0 -> 1
        else -> 0
    }
}
