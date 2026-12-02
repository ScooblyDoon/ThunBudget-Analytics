package ru.scooblydoon.thunbudget

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomDatabaseCorruptionRecoveryIntegrationTest {

    @Test
    fun providerRebuildsCorruptSelectedDatabaseFromNewestVerifiedRoomBackup() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "room-corruption-recovery-").toFile()
        val automaticDirectory = root.resolve("automatic")
        val safetyDirectory = root.resolve("safety")
        val undoDirectory = root.resolve("undo")
        val preferencesName = "room-corruption-recovery-preferences"
        val preferences = context.getSharedPreferences(preferencesName, 0)
        val olderDatabase = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        val newerDatabase = Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
        var recoveredDatabase: ThunBudgetDatabase? = null
        try {
            assertTrue(
                preferences.edit()
                    .putBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, true)
                    .putBoolean("dark_theme", false)
                    .commit()
            )

            seed(olderDatabase, expenseId = 41L, amountMinorUnits = 1_250L, fingerprint = "a".repeat(64))
            seed(newerDatabase, expenseId = 42L, amountMinorUnits = 2_750L, fingerprint = "b".repeat(64))

            val backupStore = RoomBackupV2SafetySnapshotStore(
                directory = automaticDirectory,
                isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
                maxSnapshots = 6
            )
            val olderJson = RoomBackupV2Codec.encode(
                RoomBudgetRepository(olderDatabase).readSnapshot(),
                mapOf("dark_theme" to true),
                Instant.parse("2026-12-02T10:00:00Z")
            )
            val newerJson = RoomBackupV2Codec.encode(
                RoomBudgetRepository(newerDatabase).readSnapshot(),
                mapOf("dark_theme" to true),
                Instant.parse("2026-12-02T10:02:00Z")
            )
            backupStore.save(olderJson, createdAtEpochMillis = 1_000L)
            backupStore.save(newerJson, createdAtEpochMillis = 2_000L)

            val recovery = RoomDatabaseCorruptionRecovery(
                context = context,
                recreateDatabase = {
                    Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java)
                        .build()
                        .also { recoveredDatabase = it }
                },
                automaticBackupDirectory = automaticDirectory,
                restoreSafetyDirectory = safetyDirectory,
                actionUndoDirectory = undoDirectory,
                preferencesFileName = preferencesName,
                nowEpochMillis = { 3_000L }
            )
            val provider = RoomBudgetRepositoryProvider(
                recoverCorruptedDatabase = { cause -> recovery.recover(cause) },
                databaseFactory = {
                    throw SQLiteDatabaseCorruptException("database disk image is malformed")
                }
            )

            val restored = provider.withReadyRepository { it.readDomainSnapshot() }

            assertEquals(42L, restored.expenses.single().id)
            assertEquals(27.5, restored.expenses.single().amount, 0.000001)
            assertEquals(1, restored.categories.size)
            assertEquals("b".repeat(64), backupStore.latest()?.let {
                RoomBackupV2Codec.decode(backupStore.read(it)).snapshot.migrationMarkers.single().sourceFingerprint
            })
            assertEquals(false, preferences.getBoolean("dark_theme", true))
            assertEquals("automatic", preferences.getString(
                RoomDatabaseCorruptionRecovery.LAST_RECOVERY_SOURCE_KEY,
                null
            ))
            assertTrue(preferences.getString(RoomDatabaseCorruptionRecovery.LAST_RECOVERY_AT_KEY, null) != null)
        } finally {
            olderDatabase.close()
            newerDatabase.close()
            recoveredDatabase?.close()
            preferences.edit().clear().commit()
            root.deleteRecursively()
        }
    }

    @Test
    fun keepsCorruptDatabaseUntouchedWhenNoVerifiedInternalBackupExists() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "room-corruption-no-backup-").toFile()
        val preferencesName = "room-corruption-no-backup-preferences"
        val preferences = context.getSharedPreferences(preferencesName, 0)
        var rebuildCalls = 0
        try {
            preferences.edit()
                .putBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, true)
                .commit()
            val recovery = RoomDatabaseCorruptionRecovery(
                context = context,
                recreateDatabase = {
                    rebuildCalls++
                    Room.inMemoryDatabaseBuilder(context, ThunBudgetDatabase::class.java).build()
                },
                automaticBackupDirectory = root.resolve("automatic"),
                restoreSafetyDirectory = root.resolve("safety"),
                actionUndoDirectory = root.resolve("undo"),
                preferencesFileName = preferencesName
            )

            assertThrows(RoomDatabaseRecoveryException::class.java) {
                runBlocking {
                    recovery.recover(
                        SQLiteDatabaseCorruptException("database disk image is malformed")
                    )
                }
            }
            assertEquals(0, rebuildCalls)
            assertTrue(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
        } finally {
            preferences.edit().clear().commit()
            root.deleteRecursively()
        }
    }

    @Test
    fun classifiesStructuralCorruptionButNotOrdinaryStorageErrors() {
        assertTrue(
            RoomDatabaseCorruptionClassifier.isCorruption(
                SQLiteDatabaseCorruptException("database disk image is malformed")
            )
        )
        assertFalse(
            RoomDatabaseCorruptionClassifier.isCorruption(
                SQLiteException("unable to open database file")
            )
        )
    }

    private suspend fun seed(
        database: ThunBudgetDatabase,
        expenseId: Long,
        amountMinorUnits: Long,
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
                title = "Тестовый расход",
                categoryName = "Продукты",
                amountMinorUnits = amountMinorUnits,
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
