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
            "com.wildberries.ru" to "Wildberries (маркетплейс)",
            "ru.ozon.app" to "Ozon",
            "ru.ozon.app.android" to "Ozon",
            "ru.mts.android" to "МТС",
            "ru.mw" to "QIWI Wallet",
            "ru.yoo.money" to "ЮMoney",
            "ru.elplat.elplat2" to "Элплат"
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
            "cb.ibank",
            "com.banksoyuz.artsofte",
            "com.bifit.atbbank",
            "com.bifit.mobile.citizen.MCBank",
            "com.bifit.mobile.citizen.belsocbank",
            "com.bifit.mobile.citizen.cfb",
            "com.bifit.mobile.citizen.efbank",
            "com.bifit.mobile.citizen.icbru",
            "com.bifit.mobile.citizen.invb",
            "com.bifit.mobile.citizen.kbnk",
            "com.bifit.mobile.citizen.mbb",
            "com.bifit.mobile.citizen.moskb",
            "com.bifit.mobile.citizen.nkbank",
            "com.bifit.mobile.citizen.okbank",
            "com.bifit.mobile.citizen.tenderbank",
            "com.bifit.mobile.citizen.thbank",
            "com.bifit.mobile.citizen.zarech",
            "com.bifit.mobile.private.bbr",
            "com.bifit.nrb",
            "com.bifit.pmobile.isbank",
            "com.bifit.rncbbeta",
            "com.bifit.vfbank",
            "com.bpc.crossplatform_trading.bpc_trading",
            "com.bssys.aversretail",
            "com.bssys.gutaretail",
            "com.bssys.novikomretail",
            "com.bssys.roscapretail",
            "com.bssys.stroylesretail",
            "com.bssys.uralfdretail",
            "com.bssys.vbrrretail",
            "com.citibank.mobile.ru",
            "com.compassplus.mobicash.customer",
            "com.credituralbank.CUBmobilenew",
            "com.energobank.digital",
            "com.finservice.mobile",
            "com.hicebank.android",
            "com.idamob.tinkoff.android",
            "com.idamobile.android.LockoBank",
            "com.inbank.mobilebank",
            "com.intervale.packages",
            "com.intervale.sbp.atlas",
            "com.isimplelab.ibank.chelind",
            "com.isimplelab.ibank.kubankredit",
            "com.isimplelab.ibank.solidarnost",
            "com.isimplelab.ibank.toyota",
            "com.isimplelab.ionic.gorbank.prod",
            "com.isimplelab.ionic.kazan.fl",
            "com.isimplelab.ionic.round.prod",
            "com.isimplelab.ionic.slavia.prod",
            "com.isimplelab.ionic.standart",
            "com.isimplelab.isimpleceo.uglemet",
            "com.isimplelab.isimplemobile.payjet",
            "com.ltech.unistream",
            "com.metkombank.mobile",
            "com.mifors.izhcombank",
            "com.mmonline.mobile",
            "com.mob.android",
            "com.openbank.rencredit",
            "com.openwaygroup.ic.panda.poidem",
            "com.priobank.prio",
            "com.snb.online",
            "com.tatsotsbank.dbomobile",
            "com.timerbank.retail",
            "com.yandex.bank",
            "cz.bsc.rc",
            "logo.com.mbanking",
            "ru.akbars.mobile",
            "ru.albank.online.aebit",
            "ru.alfabank.mobile.android",
            "ru.artsofte.russiafl",
            "ru.avangard.packages",
            "ru.avangard.sbp_client",
            "ru.bank_hlynov.xbank",
            "ru.bankuralsib.mb.android",
            "ru.bcs.bcsbank",
            "ru.briginvest.sense",
            "ru.bspb",
            "ru.centrinvest.mobilebanking2018",
            "ru.chelyabinvestbank.investpay",
            "ru.emb.android",
            "ru.faktura.jtbank.person",
            "ru.finambank.app",
            "ru.ftc.faktura.absolutbank",
            "ru.ftc.faktura.agropromkredit",
            "ru.ftc.faktura.agroros",
            "ru.ftc.faktura.akcept",
            "ru.ftc.faktura.akibank",
            "ru.ftc.faktura.alefbank",
            "ru.ftc.faktura.alexbank",
            "ru.ftc.faktura.baikalinvestbank",
            "ru.ftc.faktura.banksaratov",
            "ru.ftc.faktura.bgfbank",
            "ru.ftc.faktura.derzhava",
            "ru.ftc.faktura.dolinsk",
            "ru.ftc.faktura.etbank",
            "ru.ftc.faktura.expobank",
            "ru.ftc.faktura.finbank",
            "ru.ftc.faktura.forshtadt",
            "ru.ftc.faktura.gaztransbank",
            "ru.ftc.faktura.intesabank",
            "ru.ftc.faktura.iturup",
            "ru.ftc.faktura.kbb",
            "ru.ftc.faktura.kbhmb",
            "ru.ftc.faktura.kremlevskiy",
            "ru.ftc.faktura.lanta",
            "ru.ftc.faktura.maritimebank",
            "ru.ftc.faktura.mfkbank",
            "ru.ftc.faktura.moscombank",
            "ru.ftc.faktura.multibank",
            "ru.ftc.faktura.nipbank",
            "ru.ftc.faktura.nokss",
            "ru.ftc.faktura.novobank",
            "ru.ftc.faktura.ns",
            "ru.ftc.faktura.nsbank",
            "ru.ftc.faktura.nskbl",
            "ru.ftc.faktura.orbank",
            "ru.ftc.faktura.primsoc",
            "ru.ftc.faktura.pskb",
            "ru.ftc.faktura.razvitiestolica",
            "ru.ftc.faktura.resokreditbank",
            "ru.ftc.faktura.rostfinance",
            "ru.ftc.faktura.sdm",
            "ru.ftc.faktura.siab",
            "ru.ftc.faktura.solidbank",
            "ru.ftc.faktura.tkbbank",
            "ru.ftc.faktura.united",
            "ru.ftc.faktura.venetsbank",
            "ru.ftc.faktura.vesta",
            "ru.ftc.faktura.vlbb",
            "ru.ftc.faktura.zemskybank",
            "ru.gazprombank.android.mobilebank.app",
            "ru.gebank.ib",
            "ru.ibam.retailmobile",
            "ru.ilb.bbmobile",
            "ru.ipb.ubsmobile",
            "ru.isfront.android.kt",
            "ru.krk.ubsmobile",
            "ru.mcbankrus.MCBankRus",
            "ru.mkb.mobile",
            "ru.modulbank.app",
            "ru.mts.money",
            "ru.nbd.android",
            "ru.otpbank.mobile",
            "ru.raiffeisennews",
            "ru.rosbank.android",
            "ru.rosdorbank.physical",
            "ru.rshb.dbo",
            "ru.rshb.ownfinance",
            "ru.rubank.ubsmobile",
            "ru.rusnarbank.correqts.retail",
            "ru.sberbankmobile",
            "ru.sbi.android",
            "ru.simpls.brs2.mobbank",
            "ru.skbbank.ib",
            "ru.sngb.dbo.client.android",
            "ru.sovcomcard.halva.v1",
            "ru.sovcomcard.halva.v2",
            "ru.tochka.bank",
            "ru.ucb.android",
            "ru.unicredit.android",
            "ru.uralprombank.mobilebanknew.googleplay",
            "ru.uralsibbank",
            "ru.vtb24.mobilebanking.android",
            "ru.vtkbank.android",
            "ru.wildberries.razz",
            "ru.zenit.android",
            "ru.zhuck.webapp",
        )

        bankPackages.forEach { packageName ->
            assertTrue(
                "Известное банковское приложение должно распознаваться без app label: $packageName",
                BankNotificationApplicationRegistry.isBankApplication(packageName, null)
            )
            assertTrue(
                "Для банковского приложения должен находиться адаптер: $packageName",
                BankNotificationSourceAdapterRegistry.resolve(packageName) != null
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
