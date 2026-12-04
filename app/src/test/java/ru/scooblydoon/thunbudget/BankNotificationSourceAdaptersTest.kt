package ru.scooblydoon.thunbudget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BankNotificationSourceAdaptersTest {

    @Test
    fun exactTBankPackageUsesLegacyAdapter() {
        val adapter = BankNotificationSourceAdapterRegistry.resolve(
            TBankNotificationParser.T_BANK_PACKAGE
        )

        assertSame(TBankNotificationSourceAdapter, adapter)
        assertTrue(
            adapter!!.accepts(
                TBankNotificationParser.OperationType.UNKNOWN,
                null
            )
        )
    }

    @Test
    fun otherPackagesUseStrictGenericAdapter() {
        val adapter = BankNotificationSourceAdapterRegistry.resolve("ru.vtb.android")

        assertSame(GenericBankNotificationSourceAdapter, adapter)
        assertTrue(
            adapter!!.accepts(
                TBankNotificationParser.OperationType.PURCHASE,
                12_500L
            )
        )
        assertFalse(
            adapter.accepts(
                TBankNotificationParser.OperationType.PURCHASE,
                null
            )
        )
        assertFalse(
            adapter.accepts(
                TBankNotificationParser.OperationType.UNKNOWN,
                12_500L
            )
        )
    }

    @Test
    fun blankPackageDoesNotResolveToAnAdapter() {
        assertTrue(BankNotificationSourceAdapterRegistry.resolve(" ") == null)
    }

    @Test
    fun adaptersKeepSeparateDeduplicationNamespaces() {
        assertTrue(TBankNotificationSourceAdapter.deduplicationNamespace == "tbank")
        assertTrue(GenericBankNotificationSourceAdapter.deduplicationNamespace == "bank")
    }
}
