package ru.scooblydoon.thunbudget


import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import java.time.LocalDate
import java.time.YearMonth
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BudgetStorageBackendCutoverStateAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = context.getSharedPreferences(
        "budget_storage_cutover_state_test",
        Context.MODE_PRIVATE
    )

    @Before
    fun clearPreferences() {
        check(preferences.edit().clear().commit())
    }

    @After
    fun cleanUp() {
        check(preferences.edit().clear().commit())
    }

    @Test
    fun firstLaunchLocksLegacyFinancialWritesUntilRoomIsSelected() {
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        assertTrue(BudgetStorageBackendSelection.isMigrationLocked(preferences))
        assertFalse(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
    }

    @Test
    fun interruptedMigrationKeepsTheLockAcrossProcessRestart() {
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        assertTrue(BudgetStorageBackendSelection.isMigrationLocked(preferences))
    }

    @Test
    fun successfulCutoverAtomicallySelectsRoomAndReleasesTheLock() {
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        assertTrue(BudgetStorageBackendSelection.markRoomSelected(preferences))
        assertTrue(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
        assertFalse(BudgetStorageBackendSelection.isMigrationLocked(preferences))
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
    }

    @Test
    fun legacyStoreInitializationIsSkippedAfterMigrationLockIsInstalled() {
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        var initializationExecuted = false

        assertFalse(
            BudgetStorageBackendSelection.runLegacyStoreInitializationIfAllowed(preferences) {
                initializationExecuted = true
            }
        )
        assertFalse(initializationExecuted)
    }

    @Test
    fun explicitLegacyNormalizationRequiresTheDurableMigrationLock() {
        var initializationExecuted = false
        val rejected = runCatching {
            BudgetStorageBackendSelection.withLockedLegacyStoreInitialization(preferences) {
                initializationExecuted = true
            }
        }
        assertTrue(rejected.isFailure)
        assertFalse(initializationExecuted)

        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        BudgetStorageBackendSelection.withLockedLegacyStoreInitialization(preferences) {
            initializationExecuted = true
        }
        assertTrue(initializationExecuted)
    }

    @Test
    fun loadingLegacyPeriodIncomeDoesNotMigrateOrRewriteDataWhileLocked() {
        val rawLegacySummary =
            """[{"start":"2026-11-09","end":"2026-11-23","amount":125000.0}]"""
        check(
            preferences.edit()
                .putString("period_incomes", rawLegacySummary)
                .putString(IncomeLedgerRepository.ENTRIES_KEY, "{malformed")
                .putBoolean(IncomeLedgerRepository.MIGRATION_KEY, false)
                .commit()
        )
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))

        val store = BudgetStore(
            context,
            preferencesFileName = "budget_storage_cutover_state_test"
        )
        val periods = store.loadPeriodIncomes()

        assertEquals(1, periods.size)
        assertEquals(125000.0, periods.single().amount, 0.0)
        assertEquals(rawLegacySummary, preferences.getString("period_incomes", null))
        assertEquals("{malformed", preferences.getString(IncomeLedgerRepository.ENTRIES_KEY, null))
        assertFalse(preferences.getBoolean(IncomeLedgerRepository.MIGRATION_KEY, false))
        assertTrue(BudgetStorageBackendSelection.isMigrationLocked(preferences))
    }

    @Test
    fun legacyExpenseReplacementKeepsLinkedCarryoverExpenseAndIncomeConsistent() {
        val expenseId = 601L
        val periodStart = "2026-11-24"
        val periodEnd = "2026-12-08"
        val entry = IncomeEntry(
            id = "carryover-601",
            title = "Перенос остатка",
            amount = 100.0,
            date = periodStart,
            periodStart = periodStart,
            periodEnd = periodEnd,
            isCarryover = true,
            linkedExpenseId = expenseId
        )
        val legacyExpenses =
            """[{"id":601,"title":"Перенос остатка","category":"Перенос средств","amount":100.0,"date":"2026-11-24"}]"""
        check(
            preferences.edit()
                .putString("expenses", legacyExpenses)
                .putString("categories", """[{"name":"Перенос средств","percent":0.0}]""")
                .putString("income", "100000")
                .putString("savings", "10")
                .putString("period_incomes", "[]")
                .putString(
                    IncomeLedgerRepository.ENTRIES_KEY,
                    IncomeLedgerRepository(preferences).encodeForPersistence(listOf(entry))
                )
                .putBoolean(IncomeLedgerRepository.MIGRATION_KEY, true)
                .commit()
        )

        val store = BudgetStore(
            context,
            preferencesFileName = "budget_storage_cutover_state_test"
        )
        store.saveExpenses(
            listOf(
                Expense(
                    id = expenseId,
                    title = "Перенос остатка",
                    category = "Перенос средств",
                    amount = 125.0,
                    date = periodStart
                )
            )
        )

        assertEquals(125.0, store.loadExpenses().single().amount, 0.0)
        assertEquals(125.0, store.loadIncomeEntries().single().amount, 0.0)
        assertEquals(125.0, store.loadPeriodIncomes().single().carryoverAmount, 0.0)

        // Removing the transfer expense also removes its linked carryover income,
        // matching the semantics of RoomBudgetRepository.replaceExpenses().
        store.saveExpenses(emptyList())
        assertTrue(store.loadExpenses().isEmpty())
        assertTrue(store.loadIncomeEntries().isEmpty())
        assertTrue(store.loadPeriodIncomes().isEmpty())
    }

    @Test
    fun legacyCarryoverIncomeInsertAndDeleteCommitBothLedgersTogether() {
        val expenseId = 602L
        val periodStart = "2026-11-24"
        val periodEnd = "2026-12-08"
        val legacyExpenses =
            """[{"id":602,"title":"Перенос остатка","category":"Перенос средств","amount":100.0,"date":"2026-11-24"}]"""
        check(
            preferences.edit()
                .putString("expenses", legacyExpenses)
                .putString("categories", """[{"name":"Перенос средств","percent":0.0}]""")
                .putString("income", "100000")
                .putString("savings", "10")
                .putString("period_incomes", "[]")
                .putString(
                    IncomeLedgerRepository.ENTRIES_KEY,
                    IncomeLedgerRepository(preferences).encodeForPersistence(emptyList())
                )
                .putBoolean(IncomeLedgerRepository.MIGRATION_KEY, true)
                .commit()
        )
        val store = BudgetStore(
            context,
            preferencesFileName = "budget_storage_cutover_state_test"
        )

        val backupWarning = store.addIncomeEntryAtomically(
            title = "Перенос средств",
            amount = 150.0,
            date = periodStart,
            start = periodStart,
            end = periodEnd,
            isCarryover = true,
            linkedExpenseId = expenseId
        )
        assertTrue(backupWarning == null)
        assertEquals(150.0, store.loadExpenses().single().amount, 0.0)
        assertEquals(150.0, store.loadIncomeEntries().single().amount, 0.0)

        val incomeId = store.loadIncomeEntries().single().id
        val deleteWarning = store.deleteIncomeEntryAtomically(incomeId)
        assertTrue(deleteWarning == null)
        assertTrue(store.loadExpenses().isEmpty())
        assertTrue(store.loadIncomeEntries().isEmpty())
    }

    @Test
    fun recurringConfirmationKeepsAnAlreadyRecordedCarryoverExpenseAndIncomeLinked() {
        val expenseId = 603L
        val periodStart = "2026-11-24"
        val periodEnd = "2026-12-08"
        val transferExpense = Expense(
            id = expenseId,
            title = "Перенос остатка",
            category = "Перенос средств",
            amount = 100.0,
            date = periodStart
        )
        val carryoverIncome = IncomeEntry(
            id = "carryover-recurring-603",
            title = "Перенос остатка",
            amount = 100.0,
            date = periodStart,
            periodStart = periodStart,
            periodEnd = periodEnd,
            isCarryover = true,
            linkedExpenseId = expenseId
        )
        check(
            preferences.edit()
                .putString(
                    "expenses",
                    """[{"id":603,"title":"Перенос остатка","category":"Перенос средств","amount":100.0,"date":"2026-11-24"}]"""
                )
                .putString("categories", """[{"name":"Перенос средств","percent":0.0}]""")
                .putString("income", "100000")
                .putString("savings", "10")
                .putString("period_incomes", "[]")
                .putString(
                    IncomeLedgerRepository.ENTRIES_KEY,
                    IncomeLedgerRepository(preferences).encodeForPersistence(listOf(carryoverIncome))
                )
                .putBoolean(IncomeLedgerRepository.MIGRATION_KEY, true)
                .commit()
        )
        val payment = RecurringPayment(
            id = "transfer-template-603",
            title = transferExpense.title,
            amount = transferExpense.amount,
            category = transferExpense.category,
            dayOfMonth = 24
        )
        RecurringPaymentStore(context, "budget_storage_cutover_state_test").save(listOf(payment))

        val store = BudgetStore(
            context,
            preferencesFileName = "budget_storage_cutover_state_test"
        )
        val result = store.confirmRecurringPaymentAtomically(
            paymentId = payment.id,
            month = YearMonth.of(2026, 11),
            expenseId = 9999L,
            today = LocalDate.parse("2026-11-25")
        )

        assertEquals(transferExpense, result?.recordedExpense)
        assertEquals(null, result?.createdExpense)
        assertEquals(listOf(transferExpense), store.loadExpenses())
        assertEquals(listOf(carryoverIncome), store.loadIncomeEntries())
        assertTrue(store.loadRecurringPayments().single().isCompleted(YearMonth.of(2026, 11)))
        assertEquals(100.0, store.loadPeriodIncomes().single().carryoverAmount, 0.0)
    }

    @Test
    fun legacyRecoveryReplacementCannotClearAnActiveMigrationLock() {
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        val editor = BudgetStorageBackendSelection.preserveBackendSelection(
            preferences,
            preferences.edit().clear()
        ).putString("restored_expenses", "[]")

        assertTrue(editor.commit())
        assertTrue(BudgetStorageBackendSelection.isMigrationLocked(preferences))
        assertFalse(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
    }

    @Test
    fun legacyReplacementPreservesAnAlreadySelectedRoomBackend() {
        check(
            preferences.edit()
                .putBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, true)
                .commit()
        )
        val editor = BudgetStorageBackendSelection.preserveBackendSelection(
            preferences,
            preferences.edit().clear()
        ).putString("restored_expenses", "[]")

        assertTrue(editor.commit())
        assertTrue(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false))
        assertFalse(BudgetStorageBackendSelection.isMigrationLocked(preferences))
    }

    @Test
    fun selectedRoomInstallationClearsAStaleMigrationLock() {
        check(
            preferences.edit()
                .putBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, true)
                .putBoolean(BudgetStorageBackendSelection.ROOM_MIGRATION_IN_PROGRESS_KEY, true)
                .commit()
        )
        assertTrue(BudgetStorageBackendSelection.beginMigrationBeforeUi(preferences))
        assertFalse(BudgetStorageBackendSelection.isMigrationLocked(preferences))
    }
}
