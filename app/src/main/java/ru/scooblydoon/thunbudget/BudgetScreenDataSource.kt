package ru.scooblydoon.thunbudget

import android.content.Context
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
 * The read contract used by the future asynchronous main-screen hydration path.
 * Implementations must return one internally consistent domain snapshot.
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
    context: Context
) : BudgetScreenDataSource {
    private val appContext = context.applicationContext

    override suspend fun load(): BudgetScreenDataSnapshot = withContext(Dispatchers.IO) {
        val store = BudgetStore(appContext)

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
 * Future Room source. The provider enforces the migration marker and settings
 * gate and runs the database read on Dispatchers.IO. It is not selected by the
 * production app until every write caller and the cutover/rollback path are ready.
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
    internal fun aggregatePeriodIncomes(entries: List<IncomeEntry>): List<PeriodIncome> =
        entries.groupBy { it.periodStart to it.periodEnd }
            .map { (period, rows) ->
                fun total(predicate: (IncomeEntry) -> Boolean): Money =
                    rows.asSequence()
                        .filter(predicate)
                        .map { Money.fromLegacyRubles(it.amount) }
                        .fold(Money(0L), Money::plus)

                PeriodIncome(
                    start = period.first,
                    end = period.second,
                    amount = total { true }.toLegacyRubles(),
                    earnedAmount = total { !it.isCarryover }.toLegacyRubles(),
                    carryoverAmount = total { it.isCarryover }.toLegacyRubles(),
                    additionalAmount = total { it.isAdditional }.toLegacyRubles()
                )
            }
            .sortedBy { it.start }
}
