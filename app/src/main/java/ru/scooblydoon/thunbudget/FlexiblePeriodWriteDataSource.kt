package ru.scooblydoon.thunbudget

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Suspend write boundary for the user's custom reporting-period definitions.
 * Both implementations enforce the same continuous-sequence rules before persistence.
 */
internal fun interface FlexiblePeriodWriteDataSource {
    suspend fun save(periods: List<FlexiblePeriodDefinition>): List<FlexiblePeriodDefinition>
}

/** Active legacy adapter. The existing automatic backup remains part of the save operation. */
internal class SharedPreferencesFlexiblePeriodWriteDataSource(
    private val store: BudgetStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : FlexiblePeriodWriteDataSource {
    override suspend fun save(
        periods: List<FlexiblePeriodDefinition>
    ): List<FlexiblePeriodDefinition> = withContext(ioDispatcher) {
        val normalized = FlexiblePeriodRules.validateSequence(periods)
        store.saveFlexiblePeriods(normalized)
        normalized
    }
}

/** Future Room adapter. The provider will reject writes before a verified Room import. */
internal class RoomFlexiblePeriodWriteDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : FlexiblePeriodWriteDataSource {
    override suspend fun save(
        periods: List<FlexiblePeriodDefinition>
    ): List<FlexiblePeriodDefinition> {
        val normalized = FlexiblePeriodRules.validateSequence(periods)
        provider.withReadyRepository { repository ->
            repository.replaceFlexiblePeriods(normalized)
        }
        return normalized
    }
}
