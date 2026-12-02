package ru.scooblydoon.thunbudget

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exercises the production legacy-preflight and migration-runner path with an
 * isolated SharedPreferences file and a real SQLite-backed Room database.
 * No application/user preferences or on-device financial records are touched.
 */
@RunWith(AndroidJUnit4::class)
class LegacyRoomMigrationPreflightRoomIntegrationTest {

    companion object {
        private const val TEST_PREFERENCES = "legacy_room_preflight_integration_test"
        private const val PERIOD_START = "2026-11-09"
        private const val PERIOD_END = "2026-11-23"
        private const val CARRYOVER_EXPENSE_ID = 7001L
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences by lazy {
        context.getSharedPreferences(TEST_PREFERENCES, Context.MODE_PRIVATE)
    }
    private val safetyDirectory by lazy { File(context.filesDir, "migration-safety") }

    @Before
    fun setUp() {
        assertTrue(preferences.edit().clear().commit())
    }

    @After
    fun tearDown() {
        assertTrue(preferences.edit().clear().commit())
    }

    @Test
    fun importsRealLegacyPreferenceSnapshotIntoRoomAndIsIdempotent() = runBlocking {
        seedLegacyPreferences()
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))

        val sourceBeforeMigration = preferences.all.toMap()
        val store = BudgetStore(context, TEST_PREFERENCES)
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()
        val savedSafetySnapshots = mutableListOf<SavedLegacyRoomSafetySnapshot>()

        try {
            // Match MainActivity's explicit normalization step while the durable
            // migration gate is held and before the source fingerprint is captured.
            store.prepareLegacyFinancialStoreForRoomMigration()

            fun newRunner(now: Long) = LegacyRoomMigrationRunner(
                currentSourcePreferences = { preferences.all },
                preparePreflight = {
                    store.prepareRoomMigrationPreflight().also {
                        savedSafetySnapshots += it.safetySnapshot
                    }
                },
                createStore = { RoomLegacyRoomMigrationStore(database) },
                nowEpochMillis = { now }
            )

            val first = newRunner(1_735_000_000_000L).migrate()
            assertEquals(LegacyRoomMigrationImportResult.IMPORTED, first.importResult)
            assertEquals(sourceBeforeMigration, preferences.all.toMap())
            assertFalse(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
            assertTrue(BudgetStorageBackendSelection.isMigrationLocked(preferences))

            // Verify through the same provider/readiness gate used by production
            // Room screen and write adapters, not only through migration DAOs.
            val provider = RoomBudgetRepositoryProvider(databaseFactory = { database })
            val snapshot = provider.withReadyRepository { it.readSnapshot() }

            assertEquals(first.targetDataFingerprint, snapshot.migrationMarkers.single().sourceFingerprint)
            assertEquals(1, snapshot.expenses.size)
            assertEquals(CARRYOVER_EXPENSE_ID, snapshot.expenses.single().id)
            assertEquals(12_575L, snapshot.expenses.single().amountMinorUnits)
            assertEquals(3, snapshot.incomeEntries.size)
            assertEquals(5_487_600L, snapshot.incomeEntries.sumOf { it.amountMinorUnits })
            assertEquals(12_575L, snapshot.incomeEntries.single { it.isCarryover }.amountMinorUnits)
            assertEquals(CARRYOVER_EXPENSE_ID, snapshot.incomeEntries.single { it.isCarryover }.linkedExpenseId)
            assertEquals(listOf("Продукты", "Транспорт", "Перенос средств"),
                snapshot.categories.sortedBy { it.sortOrder }.map { it.name })
            assertEquals(3, snapshot.periodCategoryPlans.size)
            assertEquals(1, snapshot.recurringPayments.size)
            assertEquals(2, snapshot.recurringPaymentCompletions.size)
            assertEquals(1, snapshot.flexiblePeriods.size)
            assertEquals(3, snapshot.manualCategoryAllocations.size)
            assertEquals(1, snapshot.budgetRedistributionTransfers.size)
            assertEquals(25_050L, snapshot.budgetRedistributionTransfers.single().amountMinorUnits)
            assertEquals(10_000_000L, snapshot.budgetSettings?.baseIncomeMinorUnits)
            assertEquals(0, snapshot.budgetSettings?.selectedReportingPeriod)
            assertTrue(snapshot.budgetSettings?.manualCategoryAllocationSnapshotPresent == true)

            // A repeated startup after interruption must reconcile to the same
            // target and keep the original marker timestamp rather than duplicate data.
            val second = newRunner(1_735_000_100_000L).migrate()
            assertEquals(LegacyRoomMigrationImportResult.ALREADY_IMPORTED, second.importResult)
            assertEquals(first.completedAtEpochMillis, second.completedAtEpochMillis)
            assertEquals(snapshot, provider.withReadyRepository { it.readSnapshot() })
            assertEquals(sourceBeforeMigration, preferences.all.toMap())

            // Production commits the selector only after the provider and all
            // domain tables have passed verification.
            assertTrue(BudgetStorageBackendSelection.markRoomSelected(preferences))
            assertTrue(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
            assertFalse(BudgetStorageBackendSelection.isMigrationLocked(preferences))
            assertNotNull(first.safetySnapshot)
        } finally {
            database.close()
            savedSafetySnapshots.forEach { saved ->
                File(safetyDirectory, saved.fileName).delete()
            }
        }
    }

    private fun seedLegacyPreferences() {
        val expenseRows = JSONArray().put(
            JSONObject()
                .put("id", CARRYOVER_EXPENSE_ID)
                .put("title", "Перенос остатка")
                .put("category", "Перенос средств")
                .put("amount", 125.75)
                .put("date", PERIOD_START)
        )

        val categories = JSONArray()
            .put(category("Продукты", 60.0))
            .put(category("Транспорт", 30.0))
            .put(category("Перенос средств", 10.0))

        val incomeEntries = listOf(
            IncomeEntry(
                id = "salary-legacy-test",
                title = "Зарплата",
                amount = 54_000.0,
                date = PERIOD_END,
                periodStart = PERIOD_START,
                periodEnd = PERIOD_END
            ),
            IncomeEntry(
                id = "additional-legacy-test",
                title = "Дополнительный доход",
                amount = 750.25,
                date = "2026-11-15",
                periodStart = PERIOD_START,
                periodEnd = PERIOD_END,
                isAdditional = true
            ),
            IncomeEntry(
                id = "carryover-legacy-test",
                title = "Перенос остатка",
                amount = 125.75,
                date = PERIOD_START,
                periodStart = PERIOD_START,
                periodEnd = PERIOD_END,
                isCarryover = true,
                linkedExpenseId = CARRYOVER_EXPENSE_ID
            )
        )
        val canonicalIncome = IncomeLedgerRepository(preferences)
            .encodeForPersistence(incomeEntries)

        val periodIncome = JSONArray().put(
            JSONObject()
                .put("start", PERIOD_START)
                .put("end", PERIOD_END)
                .put("amount", 54_876.0)
                .put("earnedAmount", 54_750.25)
                .put("carryoverAmount", 125.75)
                .put("additionalAmount", 750.25)
        )

        val recurringPayments = JSONArray().put(
            JSONObject()
                .put("id", "transport-pass-legacy-test")
                .put("title", "Проездной")
                .put("amount", 3_000.0)
                .put("category", "Транспорт")
                .put("dayOfMonth", 12)
                .put("active", true)
                .put("completedMonths", JSONArray().put("2026-10").put("2026-11"))
        )

        val flexiblePeriods = JSONArray().put(
            JSONObject()
                .put("id", "holiday-legacy-test")
                .put("name", "Отпуск")
                .put("start", "2026-11-01")
                .put("end", "2026-11-14")
        )

        val periodPlans = JSONArray().put(
            JSONObject()
                .put("start", PERIOD_START)
                .put("end", PERIOD_END)
                .put(
                    "shares",
                    JSONArray()
                        .put(JSONObject().put("name", "Продукты").put("percent", 60.0))
                        .put(JSONObject().put("name", "Транспорт").put("percent", 30.0))
                        .put(JSONObject().put("name", "Перенос средств").put("percent", 10.0))
                )
        )

        val manualAllocations = JSONArray()
            .put(category("Продукты", 50.0))
            .put(category("Транспорт", 30.0))
            .put(category("Перенос средств", 20.0))

        val redistributionLedger = BudgetRedistributionLedgerCodec.encode(
            listOf(
                AppliedBudgetRedistributionTransfer(
                    periodStart = LocalDate.parse(PERIOD_START),
                    periodEnd = LocalDate.parse(PERIOD_END),
                    fromCategory = "Транспорт",
                    toCategory = "Продукты",
                    amount = 250.50,
                    proposalFingerprint = "a".repeat(64),
                    appliedAt = "2026-11-15T12:00:00Z"
                )
            )
        )

        assertTrue(
            preferences.edit()
                .putString("expenses", expenseRows.toString())
                .putString("categories", categories.toString())
                .putString("income", "100000")
                .putString("savings", "10")
                .putString("period_start", PERIOD_START)
                .putString("period_end", PERIOD_END)
                .putInt("selected_reporting_period", 0)
                .putString("period_incomes", periodIncome.toString())
                .putString(IncomeLedgerRepository.ENTRIES_KEY, canonicalIncome)
                .putBoolean(IncomeLedgerRepository.MIGRATION_KEY, true)
                .putString("recurring_payments_v1", recurringPayments.toString())
                .putString("flexible_periods_v1", flexiblePeriods.toString())
                .putString("reporting_period_category_plans_v1", periodPlans.toString())
                .putString("analytics_manual_allocation_snapshot", manualAllocations.toString())
                .putString(BudgetStore.REDISTRIBUTION_LEDGER_KEY, redistributionLedger)
                .putString("reporting_first_start_day", "9")
                .putString("reporting_first_end_day", "23")
                .putBoolean(BudgetStore.AUTO_REDISTRIBUTION_ENABLED_KEY, true)
                .putBoolean("analytics_auto_allocation", false)
                .putBoolean("dark_theme", true)
                .commit()
        )
    }

    private fun category(name: String, percent: Double): JSONObject =
        JSONObject().put("name", name).put("percent", percent)
}
