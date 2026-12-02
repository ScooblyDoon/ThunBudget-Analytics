package ru.scooblydoon.thunbudget

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BudgetAutomaticBackupRoomIntegrationTest {

    @Test
    fun rotatesSixVerifiedRoomBackupsAndRestoresLatestAndPreviousState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "room-auto-backup-test-").toFile()
        val autoDirectory = root.resolve("automatic")
        val safetyDirectory = root.resolve("safety")
        val preferencesName = "room-auto-backup-test-preferences"
        try {
            database.legacyMigrationMarkerDao().upsert(
                LegacyMigrationMarkerEntity(
                    migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
                    sourceFingerprint = "a".repeat(64),
                    completedAtEpochMillis = 1L
                )
            )
            database.categoryDao().upsertAll(listOf(CategoryEntity("Продукты", 100.0, null)))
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
            val provider = RoomBudgetRepositoryProvider(databaseFactory = { database })
            val source = RoomBudgetAutomaticBackupDataSource(
                context = context,
                provider = provider,
                automaticBackupDirectory = autoDirectory,
                restoreSafetyDirectory = safetyDirectory,
                preferencesFileName = preferencesName
            )
            assertEquals(0, source.automaticBackupCount())
            assertNull(source.restoreAutomaticBackup())
            source.saveAutomaticBackup()
            val repository = provider.withReadyRepository { it }
            for (id in 901L..906L) {
                repository.replaceExpenses(
                    listOf(Expense(id, "Снимок $id", "Продукты", 25.50, "2026-12-01"))
                )
                source.saveAutomaticBackup()
            }
            assertEquals(6, source.automaticBackupCount())
            assertTrue(source.hasAutomaticBackup())
            repository.replaceExpenses(
                listOf(Expense(999L, "Текущая операция", "Продукты", 50.0, "2026-12-02"))
            )
            assertEquals(906L, source.restoreAutomaticBackup()!!.snapshot.expenses.single().id)
            assertTrue(source.hasPreviousRestoreBackup())
            assertEquals(999L, source.restorePreviousBackup()!!.snapshot.expenses.single().id)
        } finally {
            database.close()
            context.getSharedPreferences(preferencesName, 0).edit().clear().commit()
            root.deleteRecursively()
        }
    }
}
