package ru.scooblydoon.thunbudget

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises the Settings restore source used after Room cutover:
 * legacy v1 archive -> validated v2 conversion -> durable pre-restore copy ->
 * transactional Room replacement -> restore-previous rollback.
 */
@RunWith(AndroidJUnit4::class)
class LegacyBackupV1RoomRestoreIntegrationTest {

    @Test
    fun restoresLegacyV1ThroughRoomBackupSourceAndCanRollBackWithoutChangingDeviceState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferencesName = "legacy_v1_room_restore_integration_test"
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()
        val safetyDirectory = Files.createTempDirectory(
            context.cacheDir.toPath(),
            "legacy-v1-room-restore-safety-"
        ).toFile()

        val externalFolderUri = "content://ru.scooblydoon.thunbudget.test/backup-folder"

        try {
            assertTrue(
                preferences.edit()
                    .clear()
                    .putBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, true)
                    .putBoolean(BudgetStorageBackendSelection.ROOM_MIGRATION_IN_PROGRESS_KEY, false)
                    .putBoolean("dark_theme", false)
                    .putBoolean("widget_hide_amounts", true)
                    .putBoolean("payment_notification_permission_requested", true)
                    .putString(ExternalBackupSettings.URI_KEY, externalFolderUri)
                    .commit()
            )

            // An already-live Room installation with data that must be protected
            // if a user chooses to restore an older portable backup.
            database.legacyMigrationMarkerDao().upsert(
                LegacyMigrationMarkerEntity(
                    migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
                    sourceFingerprint = "a".repeat(64),
                    completedAtEpochMillis = 123L
                )
            )
            database.expenseDao().upsert(
                ExpenseEntity(
                    id = 1L,
                    title = "Текущий расход",
                    categoryName = "Старые",
                    amountMinorUnits = 12_345L,
                    dateIso = "2026-11-25"
                )
            )
            database.categoryDao().upsert(
                CategoryEntity("Старые", 100.0, false)
            )
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 2_000_000L,
                    savingsGoalPercent = 15.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 1,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )

            val provider = RoomBudgetRepositoryProvider(
                databaseFactory = { database }
            )
            val backupSource = RoomBudgetBackupDataSource(
                context = context,
                provider = provider,
                restoreSafetyDirectory = safetyDirectory,
                preferencesFileName = preferencesName
            )
            val beforeRestore = provider.withReadyRepository { it.readSnapshot() }

            val legacyBackupData = createLegacyV1Data()
            val legacyBackup = JSONObject()
                .put("app", "ThunBudget")
                .put("schemaVersion", 1)
                .put("createdAt", "2026-11-20T10:00:00Z")
                .put("data", legacyBackupData)
                .toString()

            val restored = backupSource.restoreBackup(legacyBackup)
            assertEquals(1, restored.snapshot.expenses.size)
            assertEquals(401L, restored.snapshot.expenses.single().id)
            assertEquals(12550L,
                Money.fromLegacyRubles(restored.snapshot.expenses.single().amount).minorUnits)
            assertEquals(2, restored.snapshot.incomeEntries.size)
            assertEquals(
                1_100_000L,
                restored.snapshot.incomeEntries.sumOf {
                    Money.fromLegacyRubles(it.amount).minorUnits
                }
            )
            assertEquals(
                100_000L,
                Money.fromLegacyRubles(
                    restored.snapshot.incomeEntries.single { it.isAdditional }.amount
                ).minorUnits
            )
            assertEquals(listOf("Продукты", "Транспорт"),
                restored.snapshot.categories.map { it.name })
            assertEquals(1, restored.snapshot.reportingPeriodCategoryPlans.size)
            assertEquals(1, restored.snapshot.recurringPayments.size)
            assertEquals(setOf("2026-11"),
                restored.snapshot.recurringPayments.single().completedMonths)
            assertEquals(1, restored.snapshot.flexiblePeriods.size)
            assertEquals(2, restored.snapshot.manualCategoryAllocations?.size)
            assertEquals(50_000L * 100L,
                restored.snapshot.let { Money.fromLegacyRubles(it.monthlyIncome).minorUnits })
            assertTrue(backupSource.hasPreviousRestoreBackup())

            // Only portable settings from the archive may be applied. The Room
            // selector, local OS permission state and selected folder are device state.
            assertTrue(preferences.getBoolean("dark_theme", false))
            assertFalse(preferences.getBoolean("widget_hide_amounts", true))
            assertTrue(preferences.getBoolean("payment_notification_permission_requested", false))
            assertEquals(externalFolderUri, preferences.getString(ExternalBackupSettings.URI_KEY, null))
            assertTrue(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
            assertFalse(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_MIGRATION_IN_PROGRESS_KEY, true))

            // A malformed legacy archive must not replace the live Room snapshot.
            val invalidLegacyData = createLegacyV1Data().put("unknown_financial_field", "unexpected")
            val invalidLegacyBackup = JSONObject()
                .put("app", "ThunBudget")
                .put("schemaVersion", 1)
                .put("createdAt", "2026-11-20T10:00:00Z")
                .put("data", invalidLegacyData)
                .toString()
            val beforeRejectedRestore = provider.withReadyRepository { it.readSnapshot() }
            val rejected = runCatching { backupSource.restoreBackup(invalidLegacyBackup) }
            assertTrue(rejected.isFailure)
            assertEquals(
                beforeRejectedRestore,
                provider.withReadyRepository { it.readSnapshot() }
            )
            assertEquals(401L, provider.withReadyRepository {
                it.readSnapshot().expenses.single().id
            })

            // Restore previous returns the exact Room and portable-device state
            // captured before the v1 restore, while installation-local flags survive.
            val rolledBack = backupSource.restorePreviousBackup()
            assertEquals(1L, rolledBack.snapshot.expenses.single().id)
            assertEquals("Текущий расход", rolledBack.snapshot.expenses.single().title)
            assertEquals(20_000L * 100L, Money.fromLegacyRubles(rolledBack.snapshot.monthlyIncome).minorUnits)
            val afterRollback = provider.withReadyRepository { it.readSnapshot() }
            assertEquals(beforeRestore.expenses, afterRollback.expenses)
            assertEquals(beforeRestore.categories, afterRollback.categories)
            assertEquals(beforeRestore.budgetSettings, afterRollback.budgetSettings)
            assertFalse(preferences.getBoolean("dark_theme", true))
            assertTrue(preferences.getBoolean("widget_hide_amounts", false))
            assertTrue(preferences.getBoolean("payment_notification_permission_requested", false))
            assertEquals(externalFolderUri, preferences.getString(ExternalBackupSettings.URI_KEY, null))
            assertTrue(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
            assertTrue(provider.withReadyRepository { it.isMigrationComplete() })
        } finally {
            database.close()
            preferences.edit().clear().commit()
            safetyDirectory.deleteRecursively()
        }
    }

    private fun createLegacyV1Data(): JSONObject {
        val incomeEntries = JSONArray()
            .put(
                JSONObject()
                    .put("id", "legacy-v1-salary")
                    .put("title", "Зарплата")
                    .put("amount", 10_000.0)
                    .put("date", "2026-11-23")
                    .put("periodStart", "2026-11-09")
                    .put("periodEnd", "2026-11-23")
                    .put("isLegacyAggregate", false)
                    .put("isCarryover", false)
                    .put("isAdditional", false)
            )
            .put(
                JSONObject()
                    .put("id", "legacy-v1-extra")
                    .put("title", "Дополнительный доход")
                    .put("amount", 1_000.0)
                    .put("date", "2026-11-20")
                    .put("periodStart", "2026-11-09")
                    .put("periodEnd", "2026-11-23")
                    .put("isLegacyAggregate", false)
                    .put("isCarryover", false)
                    .put("isAdditional", true)
            )

        val recurringPayments = JSONArray().put(
            JSONObject()
                .put("id", "legacy-v1-rent")
                .put("title", "Аренда")
                .put("amount", 5_000.0)
                .put("category", "Жильё")
                .put("dayOfMonth", 15)
                .put("active", true)
                .put("completedMonths", JSONArray().put("2026-11"))
        )

        val periodPlans = JSONArray().put(
            JSONObject()
                .put("start", "2026-11-09")
                .put("end", "2026-11-23")
                .put(
                    "shares",
                    JSONArray()
                        .put(JSONObject().put("name", "Продукты").put("percent", 70.0))
                        .put(JSONObject().put("name", "Транспорт").put("percent", 30.0))
                )
        )

        return JSONObject()
            .put(
                "expenses",
                JSONArray().put(
                    JSONObject()
                        .put("id", 401L)
                        .put("title", "Продукты")
                        .put("category", "Продукты")
                        .put("amount", 125.50)
                        .put("date", "2026-11-12")
                ).toString()
            )
            .put(
                "categories",
                JSONArray()
                    .put(JSONObject().put("name", "Продукты").put("percent", 70.0))
                    .put(JSONObject().put("name", "Транспорт").put("percent", 30.0))
                    .toString()
            )
            .put("income", "50000")
            .put("savings", "10")
            .put("period_start", "2026-11-09")
            .put("period_end", "2026-11-23")
            .put("selected_reporting_period", 0)
            .put(
                "period_incomes",
                JSONArray().put(
                    JSONObject()
                        .put("start", "2026-11-09")
                        .put("end", "2026-11-23")
                        .put("amount", 11_000.0)
                        .put("earnedAmount", 11_000.0)
                        .put("carryoverAmount", 0.0)
                        .put("additionalAmount", 1_000.0)
                ).toString()
            )
            .put("income_entries", incomeEntries.toString())
            .put("recurring_payments_v1", recurringPayments.toString())
            .put("flexible_periods_v1", JSONArray().put(
                JSONObject()
                    .put("id", "legacy-v1-flex")
                    .put("name", "Отпуск")
                    .put("start", "2026-11-10")
                    .put("end", "2026-11-18")
            ).toString())
            .put("reporting_period_category_plans_v1", periodPlans.toString())
            .put(
                "analytics_manual_allocation_snapshot",
                JSONArray()
                    .put(JSONObject().put("name", "Продукты").put("percent", 60.0))
                    .put(JSONObject().put("name", "Транспорт").put("percent", 40.0))
                    .toString()
            )
            .put(
                BudgetStore.REDISTRIBUTION_LEDGER_KEY,
                BudgetRedistributionLedgerCodec.encode(emptyList())
            )
            .put("reporting_first_start_day", "9")
            .put("reporting_first_end_day", "23")
            .put(BudgetStore.AUTO_REDISTRIBUTION_ENABLED_KEY, true)
            .put("analytics_auto_allocation", true)
            .put("dark_theme", true)
            .put("widget_hide_amounts", false)
            .put("payment_notification_permission_requested", true)
    }
}
