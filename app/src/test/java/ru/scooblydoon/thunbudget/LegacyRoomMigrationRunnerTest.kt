package ru.scooblydoon.thunbudget

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyRoomMigrationRunnerTest {

    private class FakeStore : LegacyRoomMigrationStore {
        var snapshot = LegacyRoomDatabaseSnapshot()
        var insertBatchCalls = 0
        var integrityCheckCalls = 0

        override suspend fun verifyDatabaseIntegrity() {
            integrityCheckCalls++
        }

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
            snapshot = LegacyRoomDatabaseSnapshot(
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
        }

        override suspend fun insertMigrationMarker(marker: LegacyMigrationMarkerEntity) {
            snapshot = snapshot.copy(migrationMarkers = snapshot.migrationMarkers + marker)
        }
    }

    private fun batch(): LegacyRoomMigrationBatch {
        val settings = BudgetSettingsEntity(
            baseIncomeMinorUnits = 10_000_000L,
            savingsGoalPercent = 10.0,
            reportingFirstStartDay = 9,
            reportingFirstEndDay = 23,
            currentPeriodStartIso = null,
            currentPeriodEndIso = null,
            selectedReportingPeriod = null,
            autoRedistributionEnabled = false,
            analyticsAutoAllocationEnabled = false,
            manualCategoryAllocationSnapshotPresent = false
        )
        return LegacyRoomMigrationBatch(
            expenses = emptyList(),
            incomeEntries = emptyList(),
            categories = emptyList(),
            periodCategoryPlans = emptyList(),
            recurringPayments = emptyList(),
            recurringPaymentCompletions = emptyList(),
            flexiblePeriods = emptyList(),
            manualCategoryAllocations = emptyList(),
            budgetRedistributionTransfers = emptyList(),
            budgetSettings = settings,
            sourceFingerprint = "a".repeat(64),
            summary = LegacyRoomMigrationSummary(
                expenseCount = 0,
                expenseTotalMinorUnits = 0L,
                expenseTotalsByCategoryMinorUnits = emptyMap(),
                incomeEntryCount = 0,
                incomeTotalMinorUnits = 0L,
                incomeTotalsByPeriodMinorUnits = emptyMap(),
                categoryCount = 0,
                periodCategoryPlanCount = 0,
                recurringPaymentCount = 0,
                recurringPaymentCompletionCount = 0,
                flexiblePeriodCount = 0,
                manualCategoryAllocationCount = 0,
                budgetRedistributionTransferCount = 0,
                budgetRedistributionTotalMinorUnits = 0L
            )
        )
    }

    private fun preflight(
        source: Map<String, *>,
        batch: LegacyRoomMigrationBatch = batch()
    ): LegacyRoomMigrationPreflightResult {
        val fingerprint = LegacyRoomMigrationPreflightFingerprint.calculate(source)
        return LegacyRoomMigrationPreflightResult(
            safetySnapshot = SavedLegacyRoomSafetySnapshot(
                fileName = "room-migration-1234-${fingerprint.take(12)}-00000000-0000-0000-0000-000000000000.tbsnap",
                sourceFingerprint = fingerprint,
                payloadSha256 = "b".repeat(64),
                byteCount = 10L,
                createdAtEpochMillis = 1234L
            ),
            sourcePreferencesFingerprint = fingerprint,
            batch = batch
        )
    }

    @Test
    fun createsRoomOnlyAfterPreflightAndReturnsVerifiedMigrationSummary() = runBlocking {
        val source = mapOf("income" to "100000")
        val prepared = preflight(source)
        val events = mutableListOf<String>()
        val store = FakeStore()

        val result = LegacyRoomMigrationRunner(
            currentSourcePreferences = { source },
            preparePreflight = {
                events += "preflight"
                prepared
            },
            createStore = {
                events += "open-room"
                store
            },
            nowEpochMillis = { 5678L }
        ).migrate()

        assertEquals(listOf("preflight", "open-room"), events)
        assertEquals(LegacyRoomMigrationImportResult.IMPORTED, result.importResult)
        assertEquals(5678L, result.completedAtEpochMillis)
        assertEquals(prepared.safetySnapshot, result.safetySnapshot)
        assertEquals(prepared.batch.summary, result.summary)
        // These hashes intentionally cover different inputs: the raw legacy
        // preferences vs. the normalized Room rows. The marker stores the latter.
        assertEquals(prepared.batch.sourceFingerprint, result.targetDataFingerprint)
        assertNotEquals(result.sourcePreferencesFingerprint, result.targetDataFingerprint)
        assertTrue(store.snapshot.matches(prepared.batch))
        assertEquals(1, store.integrityCheckCalls)
    }

    @Test
    fun refusesToOpenRoomWhenPreflightFingerprintDoesNotMatchCurrentSource() = runBlocking {
        val prepared = preflight(mapOf("income" to "100000"))
        var roomOpened = false

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                LegacyRoomMigrationRunner(
                    currentSourcePreferences = { mapOf("income" to "200000") },
                    preparePreflight = { prepared },
                    createStore = {
                        roomOpened = true
                        FakeStore()
                    }
                ).migrate()
            }
        }

        assertEquals(false, roomOpened)
    }

    @Test
    fun refusesImportWhenPreferencesChangeWhileRoomIsOpening() = runBlocking {
        val oldSource = mapOf("income" to "100000")
        val prepared = preflight(oldSource)
        var currentSource = oldSource
        val store = FakeStore()

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                LegacyRoomMigrationRunner(
                    currentSourcePreferences = { currentSource },
                    preparePreflight = { prepared },
                    createStore = {
                        currentSource = mapOf("income" to "125000")
                        store
                    }
                ).migrate()
            }
        }

        assertEquals(0, store.insertBatchCalls)
        assertTrue(store.snapshot.isCompletelyEmpty())
    }

    @Test
    fun refusesPreflightWhenSafetySnapshotFingerprintIsDifferent() = runBlocking {
        val prepared = preflight(mapOf("income" to "100000")).copy(
            safetySnapshot = preflight(mapOf("income" to "200000")).safetySnapshot
        )
        var roomOpened = false

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                LegacyRoomMigrationRunner(
                    currentSourcePreferences = { mapOf("income" to "100000") },
                    preparePreflight = { prepared },
                    createStore = {
                        roomOpened = true
                        FakeStore()
                    }
                ).migrate()
            }
        }

        assertEquals(false, roomOpened)
    }

    @Test
    fun rebuildsOnlyTheCorruptPreCutoverRoomStoreAndRetriesFromTheSameLegacySnapshot() = runBlocking {
        val source = mapOf("income" to "100000")
        val prepared = preflight(source)
        val corruptStore = object : LegacyRoomMigrationStore {
            override suspend fun <T> inTransaction(block: suspend () -> T): T {
                throw RoomDatabaseIntegrityException("database disk image is malformed")
            }
            override suspend fun readSnapshot(): LegacyRoomDatabaseSnapshot =
                throw RoomDatabaseIntegrityException("database disk image is malformed")
            override suspend fun insertBatch(batch: LegacyRoomMigrationBatch) = Unit
            override suspend fun insertMigrationMarker(marker: LegacyMigrationMarkerEntity) = Unit
        }
        val recoveredStore = FakeStore()
        var rebuildCalls = 0

        val result = LegacyRoomMigrationRunner(
            currentSourcePreferences = { source },
            preparePreflight = { prepared },
            createStore = { corruptStore },
            nowEpochMillis = { 6789L },
            recreateStoreAfterCorruption = { cause ->
                assertTrue(RoomDatabaseCorruptionClassifier.isCorruption(cause))
                rebuildCalls++
                recoveredStore
            }
        ).migrate()

        assertEquals(1, rebuildCalls)
        assertEquals(LegacyRoomMigrationImportResult.IMPORTED, result.importResult)
        assertEquals(6789L, result.completedAtEpochMillis)
        assertTrue(recoveredStore.snapshot.matches(prepared.batch))
    }

    @Test
    fun doesNotRebuildRoomForNonCorruptionFailures() = runBlocking {
        val source = mapOf("income" to "100000")
        val prepared = preflight(source)
        val failingStore = object : LegacyRoomMigrationStore {
            override suspend fun <T> inTransaction(block: suspend () -> T): T {
                throw IllegalStateException("temporary permission failure")
            }
            override suspend fun readSnapshot(): LegacyRoomDatabaseSnapshot = LegacyRoomDatabaseSnapshot()
            override suspend fun insertBatch(batch: LegacyRoomMigrationBatch) = Unit
            override suspend fun insertMigrationMarker(marker: LegacyMigrationMarkerEntity) = Unit
        }
        var rebuildCalls = 0

        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                LegacyRoomMigrationRunner(
                    currentSourcePreferences = { source },
                    preparePreflight = { prepared },
                    createStore = { failingStore },
                    recreateStoreAfterCorruption = {
                        rebuildCalls++
                        FakeStore()
                    }
                ).migrate()
            }
        }
        assertEquals(0, rebuildCalls)
    }

    @Test
    fun rebuildsWhenRoomOpenFailsBeforeImporterCanReadAnyTable() = runBlocking {
        val source = mapOf("income" to "100000")
        val prepared = preflight(source)
        val recoveredStore = FakeStore()
        var createCalls = 0
        var rebuildCalls = 0

        val result = LegacyRoomMigrationRunner(
            currentSourcePreferences = { source },
            preparePreflight = { prepared },
            createStore = {
                createCalls++
                throw RoomDatabaseIntegrityException("file is not a database")
            },
            nowEpochMillis = { 7_000L },
            recreateStoreAfterCorruption = { cause ->
                assertTrue(RoomDatabaseCorruptionClassifier.isCorruption(cause))
                rebuildCalls++
                recoveredStore
            }
        ).migrate()

        assertEquals(1, createCalls)
        assertEquals(1, rebuildCalls)
        assertEquals(LegacyRoomMigrationImportResult.IMPORTED, result.importResult)
        assertTrue(recoveredStore.snapshot.matches(prepared.batch))
        assertEquals(1, recoveredStore.integrityCheckCalls)
    }

    @Test
    fun rebuildsWhenPostImportRoomIntegrityCheckFailsBeforeCutover() = runBlocking {
        val source = mapOf("income" to "100000")
        val prepared = preflight(source)
        val recoveredStore = FakeStore()
        var rebuildCalls = 0
        val partiallyVerifiedStore = object : LegacyRoomMigrationStore {
            var snapshot = LegacyRoomDatabaseSnapshot()
            var insertBatchCalls = 0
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
                snapshot = LegacyRoomDatabaseSnapshot(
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
            }
            override suspend fun insertMigrationMarker(marker: LegacyMigrationMarkerEntity) {
                snapshot = snapshot.copy(migrationMarkers = snapshot.migrationMarkers + marker)
            }
            override suspend fun verifyDatabaseIntegrity() {
                throw RoomDatabaseIntegrityException("SQLite quick_check failed")
            }
        }

        val result = LegacyRoomMigrationRunner(
            currentSourcePreferences = { source },
            preparePreflight = { prepared },
            createStore = { partiallyVerifiedStore },
            nowEpochMillis = { 8_000L },
            recreateStoreAfterCorruption = { cause ->
                assertTrue(RoomDatabaseCorruptionClassifier.isCorruption(cause))
                rebuildCalls++
                recoveredStore
            }
        ).migrate()

        assertEquals(1, partiallyVerifiedStore.insertBatchCalls)
        assertEquals(1, rebuildCalls)
        assertEquals(LegacyRoomMigrationImportResult.IMPORTED, result.importResult)
        assertTrue(recoveredStore.snapshot.matches(prepared.batch))
        assertEquals(1, recoveredStore.integrityCheckCalls)
    }
}
