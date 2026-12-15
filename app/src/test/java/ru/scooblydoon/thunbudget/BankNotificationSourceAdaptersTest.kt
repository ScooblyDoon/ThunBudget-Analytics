package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    fun genericAdapterKeepsRecognizedOperationsForManualReviewWhenAmountIsMissing() {
        val adapter = BankNotificationSourceAdapterRegistry.resolve("ru.vtb.android")

        assertSame(GenericBankNotificationSourceAdapter, adapter)
        assertTrue(
            adapter!!.accepts(
                TBankNotificationParser.OperationType.PURCHASE,
                12_500L
            )
        )
        assertTrue(
            adapter.accepts(
                TBankNotificationParser.OperationType.PURCHASE,
                null
            )
        )
        assertTrue(
            adapter.accepts(
                TBankNotificationParser.OperationType.TRANSFER_IN,
                null
            )
        )
        assertFalse(
            adapter.accepts(
                TBankNotificationParser.OperationType.UNKNOWN,
                12_500L
            )
        )
        assertFalse(
            adapter.accepts(
                TBankNotificationParser.OperationType.BALANCE_NOTICE,
                null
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
        assertFalse(
            adapter.accepts(
                TBankNotificationParser.OperationType.UNKNOWN,
                null
            )
        )
        assertFalse(
            adapter.accepts(
                TBankNotificationParser.OperationType.BALANCE_NOTICE,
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
    fun sberTransferWithUnicodeSpacesIsParsedAndBalanceAmountIsNotSelected() {
        val title = "−\u202F5\u202F₽ Альфа"
        val body = "35,81\u202F₽ ••8551"
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = title,
                text = body,
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(500L, event.amountKopecks)
        assertEquals("Альфа", event.merchant)
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "$title\n$body"
            )
        )
        assertFalse(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Остаток на карте 35,81\u202F₽ ••8551"
            )
        )
    }

    @Test
    fun sberSignedKnownMerchantIsParsedAsPurchaseAndCardBalanceIsIgnored() {
        val title = "− 94,99 ₽ Магнит"
        val balance = "5,82 ₽ ••8551"
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = title,
                text = balance,
                bigText = balance,
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(9_499L, event.amountKopecks)
        assertEquals("Магнит", event.merchant)
        assertEquals("Продукты", event.category)
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage("$title\n$balance")
        )
    }

    @Test
    fun sberEmojiMinusAndNonBreakingHyphenParseTBankTransferAndIgnoreBalance() {
        val title = "\u2796 2 ₽ Т\u2011Банк"
        val balance = "📉 33,81 ₽ ••8551"
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = title,
                text = balance,
                bigText = balance,
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(200L, event.amountKopecks)
        assertTrue(event.merchant.orEmpty().contains("Т-Банк", ignoreCase = true))
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage("$title\n$balance")
        )
    }

    @Test
    fun sberEmojiMinusParsesIngoTransferAndIgnoresBalance() {
        val title = "\u2796 1 ₽ Инго Банк"
        val balance = "📉 32,81 ₽ ••8551"
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = title,
                text = balance,
                bigText = balance,
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(100L, event.amountKopecks)
        assertEquals("Инго Банк", event.merchant)
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage("$title\n$balance")
        )
    }

    @Test
    fun sberSignedUnknownPersonIsNotGuessedAsMerchantPurchase() {
        val title = "− 94,99 ₽ Иван Петров"
        val balance = "5,82 ₽ ••8551"
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = title,
                text = balance,
                bigText = balance,
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertEquals(null, event)
        // Do not guess whether this is a purchase or person-to-person transfer,
        // but do retain it so it can be reviewed as an unrecognized financial push.
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage("$title\n$balance")
        )
    }

    @Test
    fun sberEmojiPlusParsesIncomingSbpCreditAndSeparatesCardBalance() {
        val title = "\u2795 70 ₽ по СБП от МАРК МИХАЙЛОВИЧ П."
        val balanceAndDescription = "100,81 ₽ ••8551 \"Перевод денежных средств\""
        val notificationText = "$title\n$balanceAndDescription"
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = title,
                text = balanceAndDescription,
                bigText = balanceAndDescription,
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(7_000L, event.amountKopecks)
        assertEquals("МАРК МИХАЙЛОВИЧ П", event.merchant)
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(notificationText)
        )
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
    fun sberAndAlfaSourcesAreRecognizedForBoundedCaptureDiagnostics() {
        assertTrue(isLikelyBankNotificationSource("ru.sberbankmobile", "СберБанк"))
        assertTrue(isLikelyBankNotificationSource("com.vendor.wrapper", "Альфа-Банк"))
        assertFalse(isLikelyBankNotificationSource("com.android.systemui", "System UI"))
    }

    @Test
    fun mailBrowserAndRetailAppsAreRejectedEvenWhenTheirNotificationTextLooksFinancial() {
        val nonBankApps = listOf(
            "com.google.android.gm" to "Gmail",
            "com.microsoft.office.outlook" to "Outlook",
            "ru.mail.mailapp" to "Почта",
            "com.android.chrome" to "Chrome",
            "com.yandex.market" to "Яндекс Маркет",
            "com.wildberries.ru" to "Wildberries",
            "ru.ozon.app" to "Ozon",
            "ru.ozon.app.android" to "Ozon",
            "ru.mts.android" to "МТС"
        )
        nonBankApps.forEach { (packageName, label) ->
            assertFalse(
                "Non-bank app must not be a source: $packageName / $label",
                BankNotificationApplicationRegistry.isBankApplication(packageName, label)
            )
            assertEquals(null, BankNotificationSourceAdapterRegistry.resolve(packageName, label))
        }

        val promotionalPaymentText = "Акция: оплатите покупку на 999 ₽ сегодня"
        assertTrue(BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(promotionalPaymentText))
        val mailInput = TBankNotificationParser.Input(
            packageName = "com.google.android.gm",
            title = "Gmail",
            text = promotionalPaymentText,
            postTimeMillis = 1L,
            sourceApplicationLabel = "Gmail"
        )
        assertEquals(null, TBankNotificationParser.parse(mailInput))
        assertEquals(null, TBankNotificationParser.createManualReviewCandidate(mailInput))
    }

    @Test
    fun bankAppsAreAcceptedByKnownBrandsOrExplicitBankLabelWithoutAllowlistingThreeVendors() {
        assertTrue(BankNotificationApplicationRegistry.isBankApplication("ru.sberbankmobile", "СберБанк"))
        assertTrue(BankNotificationApplicationRegistry.isBankApplication("com.idamob.tinkoff.android", "Т-Банк"))
        assertTrue(BankNotificationApplicationRegistry.isBankApplication("ru.vtb24.mobilebanking.android", "ВТБ"))
        assertTrue(BankNotificationApplicationRegistry.isBankApplication("ru.alfabank.mobile.android", "Альфа-Банк"))
        assertTrue(BankNotificationApplicationRegistry.isBankApplication("com.unknown.vendor.bankapp", "Банк Северный"))
        assertTrue(BankNotificationApplicationRegistry.isBankApplication("com.vendor.wrapper", "Почта Банк"))
        assertFalse(BankNotificationApplicationRegistry.isBankApplication("com.mail.app", "Почта"))
        assertFalse(BankNotificationApplicationRegistry.isBankApplication("ru.ozon.app", "Ozon"))
        assertTrue(BankNotificationApplicationRegistry.isBankApplication("ru.ozon.bank", "Ozon Банк"))
    }

    @Test
    fun nspkParticipantDirectoryPackagesAndBankingPlatformsAreRecognizedWithoutLabels() {
        val bankPackages = listOf(
            "ru.mts.money",                         // МТС Банк
            "ru.artsofte.russiafl",                 // АБ Россия
            "ru.sngb.dbo.client.android",           // Сургутнефтегазбанк
            "ru.nbd.android",                       // НБД Банк
            "ru.sbi.android",                       // Эс-Би-Ай Банк
            "ru.ucb.android",                       // ЮниКредит Банк
            "ru.rosbank.android",                   // Росбанк
            "com.openwaygroup.ic.panda.poidem",     // Банк Пойдём
            "com.bifit.rncbbeta",                   // РНКБ
            "com.bssys.vbrrretail",                 // ВБРР
            "com.bssys.roscapretail",               // Банк ДОМ.РФ
            "com.bifit.pmobile.isbank",             // Ишбанк
            "ru.ftc.faktura.nskbl",                 // Левобережный
            "ru.ftc.faktura.kremlevskiy",           // Кремлёвский
            "ru.ftc.faktura.pskb",                  // ПСКБ
            "com.bifit.mobile.citizen.icbru",       // ИК Банк
            "com.isimplelab.ionic.kazan.fl",        // Банк Казани
            "com.intervale.packages",               // Intervale banking clients
            "ru.ilb.bbmobile",                      // Быстробанк
            "com.bpc.crossplatform_trading.bpc_trading", // Севергазбанк
            "com.mob.android",                      // Мособлбанк
            "ru.krk.ubsmobile"                      // Крокус-Банк
        )

        bankPackages.forEach { packageName ->
            assertTrue(
                "Известное банковское приложение должно распознаваться без app label: $packageName",
                BankNotificationApplicationRegistry.isBankApplication(packageName, null)
            )
            assertSame(
                "Для банка должен использоваться общий парсер: $packageName",
                GenericBankNotificationSourceAdapter,
                BankNotificationSourceAdapterRegistry.resolve(packageName)
            )
        }
    }

    @Test
    fun additionalRussianBankPackagesAreRecognizedForBoundedCaptureDiagnostics() {
        assertTrue(isLikelyBankNotificationSource("ru.homecredit.mycredit", null))
        assertTrue(isLikelyBankNotificationSource("ru.letobank.Prometheus", null))
    }

    @Test
    fun sberSignedHomeCreditCounterpartyIsRecognizedAsOutgoingTransfer() {
        val title = "− 4 ₽ Хоум Кредит"
        val balance = "90,00 ₽ ••1234"
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = title,
                text = balance,
                bigText = balance,
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(400L, event.amountKopecks)
        assertEquals("Хоум Кредит", event.merchant)
    }

    @Test
    fun expandedRussianBankIdentifiersAreIncludedAndNonBankWalletsAreExcluded() {
        listOf(
            "ru.zhuck.webapp",                    // Точка Банк
            "ru.akbars.mobile",                   // Ак Барс
            "com.idamobile.android.crediteuropa", // Кредит Европа Банк
            "cz.bsc.rc",                          // Ренессанс Банк
            "ru.bspb",                            // Банк Санкт-Петербург
            "com.bankffin.portfolio",             // Цифра банк
            "ru.mcbankrus.MCBankRus"              // МС Банк Рус
        ).forEach { packageName ->
            assertTrue(
                "Источник должен попадать в диагностический журнал: $packageName",
                isLikelyBankNotificationSource(packageName, null)
            )
            assertSame(
                "Все распознанные банковские приложения используют общий парсер",
                GenericBankNotificationSourceAdapter,
                BankNotificationSourceAdapterRegistry.resolve(packageName)
            )
        }
        listOf("ru.yoo.money", "ru.mw", "ru.lewis.dbo", "ru.cupis.wallet").forEach { packageName ->
            assertFalse(
                "Платёжный кошелёк не является банковским приложением: $packageName",
                isLikelyBankNotificationSource(packageName, null)
            )
            assertEquals(null, BankNotificationSourceAdapterRegistry.resolve(packageName))
        }
    }

    @Test
    fun sberSignedBspbCounterpartyIsRecognizedAsOutgoingTransfer() {
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = "− 7 ₽ БСПБ",
                text = "90,00 ₽ ••1234",
                postTimeMillis = 1L,
                sourceApplicationLabel = "СберБанк"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(700L, event.amountKopecks)
        assertEquals("БСПБ", event.merchant)
    }

    @Test
    fun counterpartyCueRecognizesAdditionalRussianBankBrandsWithoutChangingGenericRouting() {
        listOf("Уралсиб", "Московский Кредитный Банк", "Модульбанк", "Точка", "Банк ДОМ.РФ", "Синара").forEach {
            assertTrue(containsKnownBankCounterpartyCue(it))
        }
        assertSame(
            GenericBankNotificationSourceAdapter,
            BankNotificationSourceAdapterRegistry.resolve("ru.example.anybank")
        )
        assertEquals(null, BankNotificationSourceAdapterRegistry.resolve("com.google.android.gm", "Gmail"))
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
