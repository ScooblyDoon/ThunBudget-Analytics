package ru.scooblydoon.thunbudget

import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyRoomMigrationImporterTest {

    private fun batch(): LegacyRoomMigrationBatch =
        LegacyRoomMigrationMapper.map(
            LegacyRoomMigrationSnapshot(
                expenses = listOf(
                    Expense(
                        id = 301L,
                        title = "Кофе",
                        category = "Кафе",
                        amount = 125.50,
                        date = "2026-11-10"
                    )
                ),
                incomeEntries = listOf(
                    IncomeEntry(
                        id = "income-301",
                        title = "Зарплата",
                        amount = 10_000.0,
                        date = "2026-11-23",
                        periodStart = "2026-11-09",
                        periodEnd = "2026-11-23"
                    )
                ),
                categories = listOf(BudgetCategory("Кафе", 100.0)),
                reportingPeriodCategoryPlans = emptyMap(),
                recurringPayments = emptyList(),
                flexiblePeriods = emptyList(),
                manualCategoryAllocations = null,
                budgetRedistributionTransfers = emptyList(),
                settings = LegacyRoomMigrationSettings(
                    monthlyIncomeRubles = 50_000.0,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-09",
                    currentPeriodEndIso = "2026-11-23",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    incomeLedgerMigrationCompleted = true
                )
            )
        )

    private class FakeStore(
        var snapshot: LegacyRoomDatabaseSnapshot = LegacyRoomDatabaseSnapshot()
    ) : LegacyRoomMigrationStore {
        var insertBatchCalls = 0
        var insertMarkerCalls = 0
        var failAfterPartialBatchWrite = false
        var corruptReadBack = false
        var failMarkerWrite = false

        override suspend fun <T> inTransaction(block: suspend () -> T): T {
            val before = snapshot
            return try {
                block()
            } catch (error: Throwable) {
                snapshot = before
                throw error
            }
        }

        override suspend fun readSnapshot(): LegacyRoomDatabaseSnapshot = snapshot

        override suspend fun insertBatch(batch: LegacyRoomMigrationBatch) {
            insertBatchCalls++
            if (failAfterPartialBatchWrite) {
                snapshot = snapshot.copy(
                    expenses = batch.expenses,
                    categories = batch.categories
                )
                throw IllegalStateException("Simulated partial write failure.")
            }

            snapshot = snapshot.copy(
                expenses = batch.expenses,
                incomeEntries = batch.incomeEntries,
                categories = batch.categories,
                periodCategoryPlans = batch.periodCategoryPlans,
                recurringPayments = batch.recurringPayments,
                recurringPaymentCompletions = batch.recurringPaymentCompletions,
                flexiblePeriods = batch.flexiblePeriods,
                manualCategoryAllocations = batch.manualCategoryAllocations,
                budgetRedistributionTransfers = batch.budgetRedistributionTransfers,
                budgetSettings = listOf(batch.budgetSettings)
            )
            if (corruptReadBack) {
                snapshot = snapshot.copy(
                    expenses = batch.expenses.map { it.copy(amountMinorUnits = it.amountMinorUnits + 1L) }
                )
            }
        }

        override suspend fun insertMigrationMarker(marker: LegacyMigrationMarkerEntity) {
            insertMarkerCalls++
            if (failMarkerWrite) throw IllegalStateException("Simulated marker write failure.")
            snapshot = snapshot.copy(migrationMarkers = snapshot.migrationMarkers + marker)
        }
    }

    @Test
    fun importsAllRowsAndWritesMarkerOnlyAfterSuccessfulReconciliation() = runBlocking {
        val batch = batch()
        val store = FakeStore()

        val result = LegacyRoomMigrationImporter(store).import(batch, completedAtEpochMillis = 1234L)

        assertEquals(LegacyRoomMigrationImportResult.IMPORTED, result)
        assertTrue(store.snapshot.matches(batch))
        assertEquals(1, store.snapshot.migrationMarkers.size)
        assertEquals(batch.sourceFingerprint, store.snapshot.migrationMarkers.single().sourceFingerprint)
        assertEquals(1, store.insertBatchCalls)
        assertEquals(1, store.insertMarkerCalls)
    }

    @Test
    fun repeatedImportWithSameFingerprintIsAnIdempotentNoOp() = runBlocking {
        val batch = batch()
        val store = FakeStore()
        val importer = LegacyRoomMigrationImporter(store)

        assertEquals(LegacyRoomMigrationImportResult.IMPORTED, importer.import(batch, 1234L))
        assertEquals(LegacyRoomMigrationImportResult.ALREADY_IMPORTED, importer.import(batch, 9999L))

        assertEquals(1, store.insertBatchCalls)
        assertEquals(1, store.insertMarkerCalls)
        assertEquals(1234L, store.snapshot.migrationMarkers.single().completedAtEpochMillis)
    }

    @Test
    fun refusesAConflictingSourceFingerprintWithoutOverwritingExistingRows() = runBlocking {
        val batch = batch()
        val store = FakeStore()
        val importer = LegacyRoomMigrationImporter(store)
        importer.import(batch, 1234L)
        val before = store.snapshot
        val differentSource = batch.copy(sourceFingerprint = "c".repeat(64))

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { importer.import(differentSource, 5678L) }
        }

        assertEquals(before, store.snapshot)
        assertEquals(1, store.insertBatchCalls)
    }

    @Test
    fun refusesToImportIntoANonEmptyDatabaseWithoutItsMarker() = runBlocking {
        val batch = batch()
        val initial = LegacyRoomDatabaseSnapshot(
            categories = listOf(CategoryEntity("Existing", 100.0, false))
        )
        val store = FakeStore(initial)

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { LegacyRoomMigrationImporter(store).import(batch, 1234L) }
        }

        assertEquals(initial, store.snapshot)
        assertEquals(0, store.insertBatchCalls)
        assertEquals(0, store.insertMarkerCalls)
    }

    @Test
    fun mismatchedReadBackRollsBackAndNeverWritesTheMarker() = runBlocking {
        val batch = batch()
        val store = FakeStore().apply { corruptReadBack = true }

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { LegacyRoomMigrationImporter(store).import(batch, 1234L) }
        }

        assertTrue(store.snapshot.isCompletelyEmpty())
        assertEquals(1, store.insertBatchCalls)
        assertEquals(0, store.insertMarkerCalls)
    }

    @Test
    fun partialTableWriteFailureRollsBackTheWholeTransaction() = runBlocking {
        val batch = batch()
        val store = FakeStore().apply { failAfterPartialBatchWrite = true }

        assertThrows(IllegalStateException::class.java) {
            runBlocking { LegacyRoomMigrationImporter(store).import(batch, 1234L) }
        }

        assertTrue(store.snapshot.isCompletelyEmpty())
        assertEquals(0, store.insertMarkerCalls)
    }

    @Test
    fun markerWriteFailureRollsBackRowsAndMarkerTogether() = runBlocking {
        val batch = batch()
        val store = FakeStore().apply { failMarkerWrite = true }

        assertThrows(IllegalStateException::class.java) {
            runBlocking { LegacyRoomMigrationImporter(store).import(batch, 1234L) }
        }

        assertTrue(store.snapshot.isCompletelyEmpty())
        assertEquals(1, store.insertMarkerCalls)
    }

    @Test
    fun refusesAnExistingMarkerWhenItsRowsNoLongerMatchTheSource() = runBlocking {
        val batch = batch()
        val tampered = LegacyRoomDatabaseSnapshot(
            expenses = batch.expenses.map { it.copy(amountMinorUnits = it.amountMinorUnits + 1L) },
            incomeEntries = batch.incomeEntries,
            categories = batch.categories,
            periodCategoryPlans = batch.periodCategoryPlans,
            recurringPayments = batch.recurringPayments,
            recurringPaymentCompletions = batch.recurringPaymentCompletions,
            flexiblePeriods = batch.flexiblePeriods,
            manualCategoryAllocations = batch.manualCategoryAllocations,
            budgetRedistributionTransfers = batch.budgetRedistributionTransfers,
            budgetSettings = listOf(batch.budgetSettings),
            migrationMarkers = listOf(batch.migrationMarker(1234L))
        )
        val store = FakeStore(tampered)

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { LegacyRoomMigrationImporter(store).import(batch, 5678L) }
        }

        assertEquals(tampered, store.snapshot)
        assertEquals(0, store.insertBatchCalls)
    }

    @Test
    fun rejectsMalformedFingerprintBeforeEnteringTransaction() = runBlocking {
        val store = FakeStore()
        val invalid = batch().copy(sourceFingerprint = "not-a-sha256")

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { LegacyRoomMigrationImporter(store).import(invalid, 1234L) }
        }

        assertTrue(store.snapshot.isCompletelyEmpty())
        assertEquals(0, store.insertBatchCalls)
    }
}
