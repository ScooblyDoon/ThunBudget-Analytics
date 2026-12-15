package ru.scooblydoon.thunbudget

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BankNotificationSourceSettingsStoreIntegrationTest {

    @Test
    fun allApplicationsIsDefaultAndSelectedModeUsesExplicitAllowlist() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("thunbudget_bank_import", Context.MODE_PRIVATE)
        val modeKey = "bank_notification_source_mode_v1"
        val seenKey = "bank_notification_seen_sources_v1"
        val selectedKey = "bank_notification_selected_packages_v1"
        val originalMode = preferences.getString(modeKey, null)
        val originalSeen = preferences.getString(seenKey, null)
        val originalSelected = preferences.getString(selectedKey, null)

        try {
            preferences.edit().remove(modeKey).remove(seenKey).remove(selectedKey).commit()
            val store = BankNotificationSourceSettingsStore(context)

            assertEquals(BankNotificationSourceMode.ALL_BANK_APPLICATIONS, store.mode())
            assertTrue(store.isSourceEnabled("ru.sberbankmobile", "СберБанк"))
            assertFalse(store.isSourceEnabled("com.google.android.gm", "Gmail"))

            store.recordSeenSource("ru.sberbankmobile", 100L, "СберБанк")
            store.recordSeenSource("com.other.bank", 200L, "Банк Северный")
            store.recordSeenSource("com.google.android.gm", 300L, "Gmail")
            assertEquals(
                listOf("com.other.bank", "ru.sberbankmobile"),
                store.seenSources().map { it.packageName }
            )

            store.setMode(BankNotificationSourceMode.SELECTED_APPLICATIONS)
            assertFalse(store.isSourceEnabled("ru.sberbankmobile", "СберБанк"))
            store.setSelected("ru.sberbankmobile", true)
            assertTrue(store.isSourceEnabled("ru.sberbankmobile", "СберБанк"))
            assertFalse(store.isSourceEnabled("com.google.android.gm", "Gmail"))

            store.setMode(BankNotificationSourceMode.ALL_BANK_APPLICATIONS)
            assertTrue(store.isSourceEnabled("com.other.bank", "Банк Северный"))
            assertFalse(store.isSourceEnabled("com.google.android.gm", "Gmail"))
            preferences.edit().putString(modeKey, "ALL_APPLICATIONS").commit()
            assertEquals(BankNotificationSourceMode.ALL_BANK_APPLICATIONS, store.mode())
        } finally {
            restore(preferences, modeKey, originalMode)
            restore(preferences, seenKey, originalSeen)
            restore(preferences, selectedKey, originalSelected)
        }
    }

    private fun restore(preferences: android.content.SharedPreferences, key: String, value: String?) {
        val editor = preferences.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.commit()
    }
}
