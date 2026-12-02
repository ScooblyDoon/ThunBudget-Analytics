package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Test

class ExternalBackupSnapshotDataSourceRoutingTest {

    @Test
    fun keepsExistingInstallationsOnSharedPreferencesByDefault() {
        assertEquals(
            BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES,
            BudgetStorageBackendSelection.resolve(roomSelected = false)
        )
    }

    @Test
    fun selectsRoomOnlyWhenExplicitCutoverFlagIsSet() {
        assertEquals(
            BudgetStorageBackendSelection.Backend.ROOM,
            BudgetStorageBackendSelection.resolve(roomSelected = true)
        )
    }
}
