package ru.scooblydoon.thunbudget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Persists the active reporting-period selection without rewriting categories
 * or unrelated budget settings.
 */
internal interface BudgetPeriodSettingsDataSource {
    suspend fun saveSelection(
        selectedPeriod: Int,
        periodStart: String,
        periodEnd: String
    ): BudgetScreenDataSnapshot
}

internal class SharedPreferencesBudgetPeriodSettingsDataSource(
    private val store: BudgetStore
) : BudgetPeriodSettingsDataSource {
    override suspend fun saveSelection(
        selectedPeriod: Int,
        periodStart: String,
        periodEnd: String
    ): BudgetScreenDataSnapshot = withContext(Dispatchers.IO) {
        validatePeriodSelection(selectedPeriod, periodStart, periodEnd)
        store.savePeriodSelection(selectedPeriod, periodStart, periodEnd)
        SharedPreferencesBudgetScreenDataSource(store).load()
    }
}

internal class RoomBudgetPeriodSettingsDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : BudgetPeriodSettingsDataSource {
    override suspend fun saveSelection(
        selectedPeriod: Int,
        periodStart: String,
        periodEnd: String
    ): BudgetScreenDataSnapshot {
        validatePeriodSelection(selectedPeriod, periodStart, periodEnd)
        val updated = provider.withWriteRepository { repository ->
            repository.updateDomainSnapshot { current ->
                val settings = requireNotNull(current.budgetSettings) {
                    "В Room отсутствуют настройки бюджета."
                }
                current.copy(
                    budgetSettings = settings.copy(
                        currentPeriodStartIso = periodStart,
                        currentPeriodEndIso = periodEnd,
                        selectedReportingPeriod = selectedPeriod
                    )
                )
            }
        }
        return BudgetScreenDataMapper.fromRoom(updated)
    }
}

private fun validatePeriodSelection(
    selectedPeriod: Int,
    periodStart: String,
    periodEnd: String
) {
    require(selectedPeriod in -1..1) { "Некорректный индекс выбранного отчётного периода." }
    val start = java.time.LocalDate.parse(periodStart)
    val end = java.time.LocalDate.parse(periodEnd)
    require(!end.isBefore(start)) { "Окончание отчётного периода раньше его начала." }
}
