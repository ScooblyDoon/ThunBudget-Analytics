package ru.scooblydoon.thunbudget

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationSourceDisplayNameIntegrationTest {

    @Test
    fun tBankUsesStableDisplayName() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        assertEquals(
            "Т-Банк",
            notificationSourceDisplayName(context, TBankNotificationParser.T_BANK_PACKAGE)
        )
    }

    @Test
    fun sberPackageFallbackIsReadableWhenPackageLabelIsUnavailable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        assertEquals(
            "СберБанк",
            notificationSourceDisplayName(context, "ru.sberbankmobile_test")
        )
    }

    @Test
    fun installedApplicationIsShownByItsActualLabel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val expectedLabel = context.packageManager
            .getApplicationLabel(context.applicationInfo)
            .toString()

        assertEquals(
            expectedLabel,
            notificationSourceDisplayName(context, context.packageName)
        )
        assertNotEquals(context.packageName, expectedLabel)
    }
}
