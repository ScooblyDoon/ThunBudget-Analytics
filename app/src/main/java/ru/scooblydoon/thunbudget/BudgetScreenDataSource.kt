package ru.scooblydoon.thunbudget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One consistent read model for the financial data displayed by the main screen.
 *
 * OS permissions, theme, navigation order, collapsed UI state, and undo availability
 * remain device-local and are intentionally not part of this domain snapshot.
 */
internal data class BudgetScreenDataSnapshot(
    val expenses: List<Expense>,
    val incomeEntries: List<IncomeEntry>,
    val periodIncomes: List<PeriodIncome>,
    val categories: List<BudgetCategory>,
    val reportingPeriodCategoryPlans: Map<Pair<String, String>, Map<String, Double>>,
    val recurringPayments: List<RecurringPayment>,
    val flexiblePeriods: List<FlexiblePeriodDefinition>,
    val manualCategoryAllocations: List<BudgetCategory>?,
    val budgetRedistributionTransfers: List<AppliedBudgetRedistributionTransfer>,
    val monthlyIncome: Double,
    val savingsGoalPercent: Double,
    val reportingFirstStartDay: Int,
    val reportingFirstEndDay: Int,
    val currentPeriodStart: String?,
    val currentPeriodEnd: String?,
    val selectedReportingPeriod: Int?,
    val autoRedistributionEnabled: Boolean,
    val analyticsAutoAllocationEnabled: Boolean
)

/**
 * One read contract for the main screen before and after the verified Room cutover.
 * Both implementations return the same DTO: SharedPreferences preserves legacy
 * read order, while Room supplies a transactional domain snapshot.
 */
internal fun interface BudgetScreenDataSource {
    suspend fun load(): BudgetScreenDataSnapshot
}

/**
 * Current production source. All SharedPreferences and JSON work is executed
 * off the main thread. This keeps the old store authoritative while providing
 * exactly the same DTO that the Room source will return after cutover.
 */
internal class SharedPreferencesBudgetScreenDataSource(
    private val store: BudgetStore
) : BudgetScreenDataSource {

    override suspend fun load(): BudgetScreenDataSnapshot = withContext(Dispatchers.IO) {

        // Loading period aggregates first also completes the legacy income-journal
        // migration when an older installation still needs that compatibility step.
        val periodIncomes = store.loadPeriodIncomes()
        val incomeEntries = store.loadIncomeEntries()

        BudgetScreenDataSnapshot(
            expenses = store.loadExpenses(),
            incomeEntries = incomeEntries,
            periodIncomes = periodIncomes,
            categories = store.loadCategories(),
            reportingPeriodCategoryPlans = store.loadReportingPeriodCategoryPlans(),
            recurringPayments = store.loadRecurringPayments(),
            flexiblePeriods = store.loadFlexiblePeriods(),
            manualCategoryAllocations = store.loadManualAllocationSnapshot(),
            budgetRedistributionTransfers = store.loadBudgetRedistributionLedger(),
            monthlyIncome = store.loadIncome(),
            savingsGoalPercent = store.loadSavingsGoal(),
            reportingFirstStartDay = store.loadFirstPeriodStartDay(),
            reportingFirstEndDay = store.loadFirstPeriodEndDay(),
            currentPeriodStart = store.loadPeriodStart(),
            currentPeriodEnd = store.loadPeriodEnd(),
            selectedReportingPeriod = store.loadSelectedPeriod(),
            autoRedistributionEnabled = store.loadAutoRedistributionEnabled(),
            analyticsAutoAllocationEnabled = store.loadAutoAllocationEnabled()
        )
    }
}

/**
 * Room source selected after the verified startup cutover. The provider checks
 * the migration marker and settings gate and performs the transactional read on
 * Dispatchers.IO. The main data-source set supplies the same provider to all
 * production Room write adapters.
 */
internal class RoomBudgetScreenDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : BudgetScreenDataSource {
    override suspend fun load(): BudgetScreenDataSnapshot =
        provider.withReadyRepository { repository ->
            BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
        }
}

/** Pure mapping between the verified Room snapshot and the main-screen DTO. */
internal object BudgetScreenDataMapper {

    private data class PeriodIncomeAccumulator(
        var amount: Money = Money(0L),
        var earnedAmount: Money = Money(0L),
        var carryoverAmount: Money = Money(0L),
        var additionalAmount: Money = Money(0L)
    )

    fun fromRoom(snapshot: RoomBudgetDomainSnapshot): BudgetScreenDataSnapshot {
        val settings = requireNotNull(snapshot.budgetSettings) {
            "В снимке Room отсутствуют настройки бюджета."
        }
        val monthlyIncome = settings.baseIncomeMinorUnits
            ?.let(::Money)
            ?.toLegacyRubles()
            ?: 100_000.0

        return BudgetScreenDataSnapshot(
            expenses = snapshot.expenses,
            incomeEntries = snapshot.incomeEntries,
            periodIncomes = aggregatePeriodIncomes(snapshot.incomeEntries),
            categories = snapshot.categories,
            reportingPeriodCategoryPlans = snapshot.reportingPeriodCategoryPlans,
            recurringPayments = snapshot.recurringPayments,
            flexiblePeriods = snapshot.flexiblePeriods,
            manualCategoryAllocations = snapshot.manualCategoryAllocations,
            budgetRedistributionTransfers = snapshot.budgetRedistributionTransfers,
            monthlyIncome = monthlyIncome,
            savingsGoalPercent = settings.savingsGoalPercent ?: 10.0,
            reportingFirstStartDay = settings.reportingFirstStartDay ?: 9,
            reportingFirstEndDay = settings.reportingFirstEndDay ?: 23,
            currentPeriodStart = settings.currentPeriodStartIso,
            currentPeriodEnd = settings.currentPeriodEndIso,
            selectedReportingPeriod = settings.selectedReportingPeriod,
            autoRedistributionEnabled = settings.autoRedistributionEnabled == true,
            analyticsAutoAllocationEnabled = settings.analyticsAutoAllocationEnabled == true
        )
    }

    /**
     * Room stores income in integer kopecks. Aggregate period totals in that
     * exact representation and convert only once for the legacy UI model.
     */
    internal fun aggregatePeriodIncomes(entries: List<IncomeEntry>): List<PeriodIncome> {
        // Convert each entry to exact kopecks once and update all period totals
        // in the same pass. Carryover and additional flags remain independent.
        val totalsByPeriod = linkedMapOf<Pair<String, String>, PeriodIncomeAccumulator>()
        entries.forEach { entry ->
            val period = entry.periodStart to entry.periodEnd
            val totals = totalsByPeriod.getOrPut(period) { PeriodIncomeAccumulator() }
            val amount = Money.fromLegacyRubles(entry.amount)
            totals.amount += amount
            if (entry.isCarryover) {
                totals.carryoverAmount += amount
            } else {
                totals.earnedAmount += amount
            }
            if (entry.isAdditional) {
                totals.additionalAmount += amount
            }
        }

        return totalsByPeriod.map { (period, totals) ->
            PeriodIncome(
                start = period.first,
                end = period.second,
                amount = totals.amount.toLegacyRubles(),
                earnedAmount = totals.earnedAmount.toLegacyRubles(),
                carryoverAmount = totals.carryoverAmount.toLegacyRubles(),
                additionalAmount = totals.additionalAmount.toLegacyRubles()
            )
        }.sortedBy { it.start }
    }
}
