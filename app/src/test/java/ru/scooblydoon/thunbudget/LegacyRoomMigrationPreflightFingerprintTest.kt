package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LegacyRoomMigrationPreflightFingerprintTest {

    @Test
    fun fingerprintDoesNotDependOnPreferenceIterationOrder() {
        val first = linkedMapOf<String, Any?>(
            "income" to "125000.00",
            "dark_theme" to true,
            "selected_reporting_period" to 1
        )
        val second = linkedMapOf<String, Any?>(
            "selected_reporting_period" to 1,
            "dark_theme" to true,
            "income" to "125000.00"
        )

        assertEquals(
            LegacyRoomMigrationPreflightFingerprint.calculate(first),
            LegacyRoomMigrationPreflightFingerprint.calculate(second)
        )
    }

    @Test
    fun fingerprintChangesWhenAnySupportedBackupFieldChanges() {
        val original = mapOf<String, Any?>(
            "expenses" to "[]",
            "income" to "125000.00"
        )
        val changed = mapOf<String, Any?>(
            "expenses" to """[{"id":1}]""",
            "income" to "125000.00"
        )

        assertNotEquals(
            LegacyRoomMigrationPreflightFingerprint.calculate(original),
            LegacyRoomMigrationPreflightFingerprint.calculate(changed)
        )
    }

    @Test
    fun unknownAndDeviceOnlyFieldsDoNotAffectTheBackupSourceFingerprint() {
        val original = mapOf<String, Any?>("income" to "125000.00")
        val withLocalFields = mapOf<String, Any?>(
            "income" to "125000.00",
            "payment_notification_permission_requested" to true,
            "external_backup_tree_uri" to "content://tree/local",
            "future_ui_field" to "ignored by the current backup contract"
        )

        assertEquals(
            LegacyRoomMigrationPreflightFingerprint.calculate(original),
            LegacyRoomMigrationPreflightFingerprint.calculate(withLocalFields)
        )
    }
}
