package ru.scooblydoon.thunbudget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupKeyPolicyTest {

    @Test
    fun everySupportedPreferenceTypeHasAnExplicitBackupRestorePath() {
        val supportedEntries = listOf(
            "expenses" to "[]",
            "categories" to "[]",
            "income" to "100000",
            "savings" to "10",
            "period_start" to "2026-11-24",
            "period_end" to "2026-12-08",
            "period_incomes" to "[]",
            "income_entries" to "[]",
            "recurring_payments_v1" to "[]",
            "flexible_periods_v1" to "[]",
            "reporting_period_category_plans_v1" to "[]",
            "analytics_manual_allocation_snapshot" to "[]",
            "budget_redistribution_ledger_v1" to "ThunBudget-BudgetRedistribution-Ledger-v1\n",
            "dashboard_order" to "[\"period\",\"budget\",\"income\",\"categories\"]",
            "navigation_order" to "[0,1,2,3,4,5]",
            "reporting_first_start_day" to "9",
            "reporting_first_end_day" to "23",
            "assistant_memory_v1" to "{\"schemaVersion\":1}",
            "assistant_recognition_aliases_v1" to "{\"schemaVersion\":1,\"aliases\":{}}",
            "merchant_category_rules_v1" to "[{\"merchant\":\"Магнит\",\"category\":\"Продукты\"}]",
            "dark_theme" to false,
            "income_ledger_migration_v1" to true,
            "budget_auto_redistribution_enabled" to false,
            "analytics_auto_allocation" to true,
            "widget_hide_amounts" to true,
            "selected_reporting_period" to 0
        )

        supportedEntries.forEach { (key, value) ->
            assertTrue("$key must be accepted by backup export", BackupKeyPolicy.isSupported(key, value))
            assertTrue("$key must be accepted by backup restore", BackupKeyPolicy.isSupported(key, value))
        }
    }

    @Test
    fun deviceSpecificAndInternalStateAreNotIncludedInUserBackups() {
        val excludedEntries = listOf(
            "payment_notification_permission_requested" to true,
            "external_backup_tree_uri" to "content://tree/example",
            "external_backup_last_success" to "2026-12-01T10:00:00Z",
            "external_backup_last_error" to "",
            "_auto_backup" to "{}",
            "_auto_backup_1" to "{}",
            "_auto_backup_date" to "2026-12-01",
            "_pre_restore_backup" to "{}",
            "_undo_snapshot" to "{}",
            "selected_reporting_period" to 3
        )

        excludedEntries.forEach { (key, value) ->
            assertFalse("$key must not be exported/restored", BackupKeyPolicy.isSupported(key, value))
        }
    }

    @Test
    fun legacyDevicePermissionFlagIsRecognizedButNeverBackedUp() {
        assertTrue(
            BackupKeyPolicy.isLegacyDeviceOnlyKey(
                "payment_notification_permission_requested",
                true
            )
        )
        assertFalse(
            BackupKeyPolicy.isLegacyDeviceOnlyKey(
                "payment_notification_permission_requested",
                "true"
            )
        )
        assertFalse(
            BackupKeyPolicy.isLegacyDeviceOnlyKey(
                "dark_theme",
                true
            )
        )
        assertFalse(BackupKeyPolicy.isSupported("payment_notification_permission_requested", true))
        assertFalse(BackupKeyPolicy.isSupported("unknown", null))
    }

    @Test
    fun unknownKeysAndIncorrectPreferenceTypesAreRejected() {
        assertFalse(BackupKeyPolicy.isSupported("future_unknown_key", "value"))
        assertFalse(BackupKeyPolicy.isSupported("future_unknown_flag", true))
        assertFalse(BackupKeyPolicy.isSupported("expenses", true))
        assertFalse(BackupKeyPolicy.isSupported("widget_hide_amounts", "true"))
        assertFalse(BackupKeyPolicy.isSupported("selected_reporting_period", "0"))
        assertFalse(BackupKeyPolicy.isSupported("income", 100000))
        assertFalse(BackupKeyPolicy.isSupported("income", 100000L))
    }
    @Test
    fun knownBackupKeysRemainDetectableWhenTheirStoredTypesAreWrong() {
        assertTrue(BackupKeyPolicy.isKnownKey("expenses"))
        assertTrue(BackupKeyPolicy.isKnownKey("selected_reporting_period"))
        assertTrue(BackupKeyPolicy.isKnownKey("payment_notification_permission_requested"))
        assertFalse(BackupKeyPolicy.isKnownKey("future_unknown_key"))
    }

}
