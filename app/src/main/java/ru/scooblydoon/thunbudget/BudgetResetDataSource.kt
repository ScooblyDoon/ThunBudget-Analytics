package ru.scooblydoon.thunbudget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Common result returned by legacy and Room full-budget reset implementations. */
internal interface BudgetResetOutcome {
    val snapshot: BudgetScreenDataSnapshot
    val cleanupWarnings: List<String>
}

internal interface BudgetResetDataSource {
    suspend fun reset(
        currentPeriodStart: String,
        currentPeriodEnd: String,
        selectedReportingPeriod: Int
    ): BudgetResetOutcome?
}

internal data class SharedPreferencesBudgetResetResult(
    override val snapshot: BudgetScreenDataSnapshot,
    override val cleanupWarnings: List<String> = emptyList()
) : BudgetResetOutcome

/** Keeps the existing legacy reset semantics behind the same selected-backend contract. */
internal class SharedPreferencesBudgetResetDataSource(
    private val store: BudgetStore
) : BudgetResetDataSource {
    override suspend fun reset(
        currentPeriodStart: String,
        currentPeriodEnd: String,
        selectedReportingPeriod: Int
    ): BudgetResetOutcome? = withContext(Dispatchers.IO) {
        require(selectedReportingPeriod in 0..1)
        val start = java.time.LocalDate.parse(currentPeriodStart).toString()
        val end = java.time.LocalDate.parse(currentPeriodEnd).toString()
        require(!java.time.LocalDate.parse(end).isBefore(java.time.LocalDate.parse(start))) {
            "Окончание отчётного периода раньше его начала."
        }
        if (!store.resetAllData()) return@withContext null
        store.savePeriodSelection(selectedReportingPeriod, start, end)
        SharedPreferencesBudgetResetResult(
            snapshot = SharedPreferencesBudgetScreenDataSource(store).load()
        )
    }
}
