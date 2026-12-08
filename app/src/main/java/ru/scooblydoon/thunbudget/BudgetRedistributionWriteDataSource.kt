package ru.scooblydoon.thunbudget

import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class BudgetRedistributionWriteResult(
    val snapshot: BudgetScreenDataSnapshot,
    val backupWarning: String? = null
)

/** Suspend boundary for atomic changes to the applied budget-transfer ledger. */
internal interface BudgetRedistributionWriteDataSource {
    suspend fun apply(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): BudgetRedistributionWriteResult

    /** A user-initiated transfer creates its own Undo point. */
    suspend fun applyManual(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): BudgetRedistributionWriteResult

    suspend fun removeProposal(fingerprint: String): BudgetRedistributionWriteResult

    suspend fun removePeriod(start: LocalDate, end: LocalDate): BudgetRedistributionWriteResult
}

/** Active legacy adapter; preserves the existing undo and automatic-backup behavior. */
internal class SharedPreferencesBudgetRedistributionWriteDataSource(
    private val store: BudgetStore
) : BudgetRedistributionWriteDataSource {
    override suspend fun apply(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): BudgetRedistributionWriteResult = withContext(Dispatchers.IO) {
        // This is an automatic follow-up to the preceding financial action.
        // Keep that action's undo snapshot instead of replacing it with a
        // snapshot that already contains the imported transaction.
        store.applyBudgetRedistribution(proposal, appliedAt)
        BudgetRedistributionWriteResult(
            snapshot = SharedPreferencesBudgetScreenDataSource(store).load()
        )
    }

    override suspend fun applyManual(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): BudgetRedistributionWriteResult = withContext(Dispatchers.IO) {
        // Unlike automatic compensation, a manual reserve transfer is an independent
        // user action and must be undoable without reverting an earlier expense.
        store.prepareUndoSnapshot()
        store.applyBudgetRedistribution(proposal, appliedAt)
        BudgetRedistributionWriteResult(
            snapshot = SharedPreferencesBudgetScreenDataSource(store).load()
        )
    }

    override suspend fun removeProposal(
        fingerprint: String
    ): BudgetRedistributionWriteResult = withContext(Dispatchers.IO) {
        store.prepareUndoSnapshot()
        store.removeBudgetRedistributionProposal(fingerprint)
        BudgetRedistributionWriteResult(
            snapshot = SharedPreferencesBudgetScreenDataSource(store).load()
        )
    }

    override suspend fun removePeriod(
        start: LocalDate,
        end: LocalDate
    ): BudgetRedistributionWriteResult = withContext(Dispatchers.IO) {
        store.prepareUndoSnapshot()
        store.removeBudgetRedistributionForPeriod(start, end)
        BudgetRedistributionWriteResult(
            snapshot = SharedPreferencesBudgetScreenDataSource(store).load()
        )
    }
}

/** Future Room adapter; both mutations require the verified migration gate. */
internal class RoomBudgetRedistributionWriteDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : BudgetRedistributionWriteDataSource {
    override suspend fun apply(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): BudgetRedistributionWriteResult = provider.withWriteRepository(recordUndoSnapshot = false) { repository ->
        repository.applyBudgetRedistribution(proposal, appliedAt)
        BudgetRedistributionWriteResult(
            snapshot = BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
        )
    }

    override suspend fun applyManual(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): BudgetRedistributionWriteResult = provider.withWriteRepository(recordUndoSnapshot = true) { repository ->
        repository.applyBudgetRedistribution(proposal, appliedAt)
        BudgetRedistributionWriteResult(
            snapshot = BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
        )
    }

    override suspend fun removeProposal(
        fingerprint: String
    ): BudgetRedistributionWriteResult = provider.withWriteRepository { repository ->
        repository.removeBudgetRedistributionProposal(fingerprint)
        BudgetRedistributionWriteResult(
            snapshot = BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
        )
    }

    override suspend fun removePeriod(
        start: LocalDate,
        end: LocalDate
    ): BudgetRedistributionWriteResult = provider.withWriteRepository { repository ->
        repository.removeBudgetRedistributionForPeriod(start, end)
        BudgetRedistributionWriteResult(
            snapshot = BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
        )
    }
}
