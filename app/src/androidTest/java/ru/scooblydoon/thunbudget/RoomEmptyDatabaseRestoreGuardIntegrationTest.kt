package ru.scooblydoon.thunbudget

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomEmptyDatabaseRestoreGuardIntegrationTest {

    @Test
    fun emergencyRestoreRefusesToOverwriteAnyNonEmptyDatabase() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        try {
            seed(source, expenseId = 100L, fingerprint = "c".repeat(64))
            seed(target, expenseId = 200L, fingerprint = "d".repeat(64))
            val backup = RoomBackupV2Codec.encode(
                RoomBudgetRepository(source).readSnapshot(),
                emptyMap()
            )

            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    RoomBudgetRepository(target).restoreVerifiedBackupIntoEmptyDatabase(
                        json = backup,
                        restoredAtEpochMillis = 4_000L
                    )
                }
            }

            val stillPresent = RoomBudgetRepository(target).readSnapshot()
            assertEquals(200L, stillPresent.expenses.single().id)
            assertEquals("d".repeat(64), stillPresent.migrationMarkers.single().sourceFingerprint)
        } finally {
            source.close()
            target.close()
        }
    }

    private suspend fun seed(
        database: ThunBudgetDatabase,
        expenseId: Long,
        fingerprint: String
    ) {
        database.legacyMigrationMarkerDao().upsert(
            LegacyMigrationMarkerEntity(
                migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
                sourceFingerprint = fingerprint,
                completedAtEpochMillis = 1L
            )
        )
        database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))
        database.expenseDao().upsert(
            ExpenseEntity(
                id = expenseId,
                title = "Существующий расход",
                categoryName = "Продукты",
                amountMinorUnits = 5_000L,
                dateIso = "2026-12-02"
            )
        )
        database.budgetSettingsDao().upsert(
            BudgetSettingsEntity(
                baseIncomeMinorUnits = 3_000_000L,
                savingsGoalPercent = 10.0,
                reportingFirstStartDay = 9,
                reportingFirstEndDay = 23,
                currentPeriodStartIso = "2026-11-24",
                currentPeriodEndIso = "2026-12-08",
                selectedReportingPeriod = 0,
                autoRedistributionEnabled = false,
                analyticsAutoAllocationEnabled = false,
                manualCategoryAllocationSnapshotPresent = false
            )
        )
    }
}
