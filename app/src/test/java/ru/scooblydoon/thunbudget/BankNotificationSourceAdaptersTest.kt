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
    fun SberPackagesUseSberSpecificAdapterBeforeGenericFallback() {
        val adapter = BankNotificationSourceAdapterRegistry.resolve("ru.sberbankmobile")

        assertSame(SberBankNotificationSourceAdapter, adapter)
        assertTrue(
            adapter!!.accepts(
                TBankNotificationParser.OperationType.TRANSFER_OUT,
                400L
            )
        )
        assertFalse(
            adapter.accepts(
                TBankNotificationParser.OperationType.TRANSFER_OUT,
                null
            )
        )
    }

    @Test
    fun sberAdapterRecognizesUnknownBankBrandAfterSignedNegativeAmount() {
        val prepared = SberBankNotificationSourceAdapter.prepare(
            TBankNotificationParser.Input(
                packageName = "com.vendor.securebank.wrapper",
                title = "СберБанк",
                text = "− 3 ₽ Альфа-Банк\n45,81 ₽ ••8551",
                postTimeMillis = 1L
            )
        )

        assertTrue(prepared.title.orEmpty().contains("Исходящий перевод"))
    }

    @Test
    fun sberAdapterRecognizesCompoundBankNamesAfterSignedAmount() {
        val prepared = SberBankNotificationSourceAdapter.prepare(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = "СберБанк",
                text = "− 3 ₽ Газпромбанк\n45,81 ₽ ••8551",
                postTimeMillis = 1L
            )
        )

        assertTrue(prepared.title.orEmpty().contains("Исходящий перевод"))
    }

    @Test
    fun sberAdapterDoesNotInferCounterpartyFromBareNegativeAmount() {
        val prepared = SberBankNotificationSourceAdapter.prepare(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = "СберБанк",
                text = "− 3 ₽\n45,81 ₽ ••8551",
                postTimeMillis = 1L
            )
        )

        assertFalse(prepared.title.orEmpty().contains("Исходящий перевод"))
    }

    @Test
    fun sberApplicationLabelSelectsSberAdapterWhenPackageNameIsVendorWrapped() {
        assertSame(
            SberBankNotificationSourceAdapter,
            BankNotificationSourceAdapterRegistry.resolve(
                "com.vendor.securebank.wrapper",
                "СберБанк"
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
