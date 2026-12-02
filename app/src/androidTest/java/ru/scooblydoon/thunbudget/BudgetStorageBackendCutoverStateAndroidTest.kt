import org.junit.Assert.assertEquals
package ru.scooblydoon.thunbudget

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
