package ru.scooblydoon.thunbudget

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class TBankNotificationParserTest {
    private fun input(text: String, title: String = "Т-Банк", key: String? = null) =
        TBankNotificationParser.Input(
            packageName = TBankNotificationParser.T_BANK_PACKAGE,
            title = title,
            text = text,
            postTimeMillis = 1_795_000_000_000L,
            notificationKey = key
        )

    @Test fun groupSummaryNotificationsAreIdentifiedForFiltering() {
        val summaryFlag = android.app.Notification.FLAG_GROUP_SUMMARY
        assertTrue(isTBankGroupSummaryNotification(summaryFlag))
        assertFalse(isTBankGroupSummaryNotification(0))
        assertFalse(isTBankGroupSummaryNotification(android.app.Notification.FLAG_AUTO_CANCEL))
        val event = TBankNotificationParser.parse(
            input("− 1 ₽ Т-Банк", title = "Исходящий перевод", key = "group-summary-key")
                .copy(packageName = "ru.sberbankmobile")
        )
        val key = event?.notificationKey.orEmpty()
        assertTrue(
            shouldIgnoreGroupedNotification(
                true, event, listOf(event), setOf(key), setOf(key)
            )
        )
        assertFalse(
            shouldIgnoreGroupedNotification(
                true, event, listOf(event), emptySet(), setOf(key)
            )
        )
        assertFalse(
            shouldIgnoreGroupedNotification(
                true, event, listOf(event), setOf(key), emptySet()
            )
        )
        assertFalse(
            shouldIgnoreGroupedNotification(
                false, event, listOf(event), setOf(key), setOf(key)
            )
        )
    }

    @Test fun groupedSummaryIsOnlySuppressedWhenMatchingSiblingWasAlreadyQueued() {
        val summary = TBankNotificationParser.parse(
            input("− 1 ₽ Т-Банк", title = "Исходящий перевод", key = "summary-key")
                .copy(packageName = "ru.sberbankmobile")
        )!!
        val activeChildNotYetQueued = summary.copy(
            notificationKey = "child-key",
            safeDeduplicationKey = "bank:ru.sberbankmobile:child-key"
        )
        assertFalse(
            shouldIgnoreGroupedNotification(
                true, summary, listOf(activeChildNotYetQueued), emptySet(), setOf("child-key")
            )
        )
        assertTrue(
            shouldIgnoreGroupedNotification(
                true, summary, listOf(activeChildNotYetQueued), setOf("child-key"), setOf("child-key")
            )
        )
    }

    @Test fun groupedSberTopUpIsNotSuppressedByDifferentSameAmountTBankIncomingTransfer() {
        val tBankIncoming = TBankNotificationParser.parse(
            input("+ 1 ₽ по СБП от отправителя", title = "Т-Банк", key = "tbank-in-1")
                .copy(packageName = TBankNotificationParser.T_BANK_PACKAGE)
        )!!
        val sberTopUp = TBankNotificationParser.parse(
            input(
                "Пополнение на 1 ₽, счет RU...\nОстаток 48,81 ₽",
                title = "СберБанк",
                key = "sber-top-up-1"
            ).copy(packageName = TBankNotificationParser.T_BANK_PACKAGE)
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, sberTopUp.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, sberTopUp.flow)
        assertEquals(100L, sberTopUp.amountKopecks)
        // The parser sees the same type and amount, but the original bank texts
        // are different. They must never be treated as duplicate group items.
        assertTrue(areSameGroupedBankNotificationEvents(tBankIncoming, sberTopUp))
        assertFalse(
            shouldIgnoreGroupedNotification(
                true,
                sberTopUp,
                listOf(tBankIncoming),
                setOf(tBankIncoming.notificationKey.orEmpty()),
                emptySet()
            )
        )
    }

    @Test fun groupedNotificationDedupRequiresIdenticalOriginalTextNotJustSameAmount() {
        val topUpPayload = "СберБанк\nПополнение на 1 ₽, счет RU...\nОстаток 48,81 ₽"
        val sbpPayload = "Т-Банк\n+ 1 ₽ по СБП от отправителя\n1,81 ₽ ••8551"
        assertNotEquals(
            normalizeGroupedNotificationPayload(topUpPayload),
            normalizeGroupedNotificationPayload(sbpPayload)
        )
    }

    @Test fun groupedSummaryIsOnlySuppressedWhenChildIsTheSameTransaction() {
        val summary = TBankNotificationParser.parse(
            input(
                "− 1 ₽ Т-Банк\n0,81 ₽ ••8551",
                title = "СберБанк"
            ).copy(packageName = "ru.sberbankmobile")
        )!!
        val sameChild = summary.copy(
            notificationKey = "child-key",
            safeDeduplicationKey = "bank:ru.sberbankmobile:child-key"
        )
        val differentAmount = sameChild.copy(amountKopecks = 200L)
        val differentTime = sameChild.copy(observedAtMillis = summary.observedAtMillis + 5_001L)

        assertTrue(areSameGroupedBankNotificationEvents(summary, sameChild))
        assertFalse(areSameGroupedBankNotificationEvents(summary, differentAmount))
        assertFalse(areSameGroupedBankNotificationEvents(summary, differentTime))
    }

    @Test fun groupSummaryIsSuppressedOnlyWhenChildContainsAParsedAmountAndDirection() {
        val transaction = TBankNotificationParser.parse(
            input("− 1 ₽ Т-Банк", title = "Исходящий перевод")
                .copy(packageName = "ru.sberbankmobile")
        )
        val balance = TBankNotificationParser.parse(
            input("Баланс карты 1 000 ₽", title = "СберБанк")
                .copy(packageName = "ru.sberbankmobile")
        )
        val unrelated = TBankNotificationParser.parse(
            input("Ваш заказ доставлен", title = "СберБанк")
                .copy(packageName = "ru.sberbankmobile")
        )

        assertTrue(isParseableBankNotificationCandidate(transaction))
        assertFalse(isParseableBankNotificationCandidate(balance))
        assertFalse(isParseableBankNotificationCandidate(unrelated))
        assertFalse(isParseableBankNotificationCandidate(null))
    }

    @Test fun parsesTransactionFromAnotherBankPackage() {
        val event = TBankNotificationParser.parse(
            input("Покупка Магнит 100 ₽", title = "ВТБ", key = "notification-42")
                .copy(packageName = "ru.vtb.android")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(10_000L, event.amountKopecks)
        assertEquals("bank:ru.vtb.android:notification-42", event.safeDeduplicationKey)
    }

    @Test fun parsesSberTopUpNotificationAndDoesNotUseFollowingAccountBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Пополнение на 1 ₽, счет RU...\nОстаток 48,81 ₽",
                title = "СберБанк",
                key = "sber-top-up-ru-account"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(100L, event.amountKopecks)
        assertEquals("bank:ru.sberbankmobile:sber-top-up-ru-account", event.safeDeduplicationKey)
    }

    @Test fun parsesSberTopUpWhenBankAccountNotificationUsesTBankSourcePackage() {
        val event = TBankNotificationParser.parse(
            input(
                "Пополнение на 1 ₽, счет RU...",
                title = "СберБанк",
                key = "sber-top-up-tbank-source"
            ).copy(packageName = TBankNotificationParser.T_BANK_PACKAGE)
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(100L, event.amountKopecks)
    }

    @Test fun parsesPositiveSignedSberSbpTransferAndIgnoresCardBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "+ 13 ₽ по СБП от отправителя\n13,81 ₽ •• 8551 \"Перевод\"",
                title = "СберБанк",
                key = "sber-sbp-in-13"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(1_300L, event.amountKopecks)
        assertEquals("bank:ru.sberbankmobile:sber-sbp-in-13", event.safeDeduplicationKey)
    }

    @Test fun parsesSberTransferUsingResolvedApplicationLabelAsSourceIdentity() {
        val event = TBankNotificationParser.parse(
            input("— 1 ₽ Т-Банк\n48,81 ₽ ••8551", title = "СберБанк", key = "sber-label-source")
                .copy(
                    packageName = "com.vendor.securebank.wrapper",
                    sourceApplicationLabel = "СберБанк"
                )
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(100L, event.amountKopecks)
        assertEquals(
            "bank:com.vendor.securebank.wrapper:sber-label-source",
            event.safeDeduplicationKey
        )
    }

    @Test fun parsesSberOutgoingTransferToInoBankAndIgnoresCardBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "− 2 ₽ Ино Банк\n40,81 ₽ ••8551",
                title = "СберБанк",
                key = "sber-outgoing-ino-2"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(200L, event.amountKopecks)
        assertEquals("Ино Банк", event.merchant)
        assertEquals(
            "bank:ru.sberbankmobile:sber-outgoing-ino-2",
            event.safeDeduplicationKey
        )
    }

    @Test fun parsesSberOutgoingTransferToAlfaBankAndIgnoresCardBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "− 3 ₽ Альфа-Банк\n45,81 ₽ ••8551",
                title = "СберБанк",
                key = "sber-outgoing-alfa-3"
            ).copy(
                packageName = "com.vendor.securebank.wrapper",
                sourceApplicationLabel = "СберБанк"
            )
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(300L, event.amountKopecks)
        assertEquals("Альфа-Банк", event.merchant)
        assertEquals("bank:com.vendor.securebank.wrapper:sber-outgoing-alfa-3", event.safeDeduplicationKey)
    }

    @Test fun parsesSberOutgoingTransferToCompoundBankNameAndIgnoresCardBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "− 3 ₽ Газпромбанк\n45,81 ₽ ••8551",
                title = "СберБанк",
                key = "sber-outgoing-gazprom-3"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(300L, event.amountKopecks)
    }

    @Test fun parsesSberNegativeTransferWithAllCommonUnicodeDashCharacters() {
        listOf("-", "−", "–", "—").forEachIndexed { index, sign ->
            val event = TBankNotificationParser.parse(
                input("$sign 1 ₽ Т-Банк\n48,81 ₽ ••8551", title = "СберБанк", key = "sber-dash-$index")
                    .copy(packageName = "ru.sberbankmobile")
            )!!

            assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
            assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
            assertEquals(100L, event.amountKopecks)
        }
    }

    @Test fun parsesSberOutgoingTransferWhenSignedAmountIsInMessageBody() {
        val event = TBankNotificationParser.parse(
            input(
                "− 1 ₽ Т-Банк\n0,81 ₽ ••8551",
                title = "СберБанк",
                key = "sber-outgoing-body-only"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(100L, event.amountKopecks)
        assertEquals("Другое", event.category)
    }

    @Test fun sberBareNegativeAmountWithoutCounterpartyDoesNotGuessExpense() {
        assertNull(
            TBankNotificationParser.parse(
                input("− 1 ₽", title = "СберБанк")
                    .copy(packageName = "ru.sberbankmobile")
            )
        )
    }

    @Test fun parsesSberNegativeTransferToTBankFromSignedTitleAndSeparateBalanceLine() {
        val event = TBankNotificationParser.parse(
            input(
                "0,81 ₽ ••8551",
                title = "− 4 ₽ Т-Банк",
                key = "sber-outgoing-tbank-4"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(400L, event.amountKopecks)
        assertEquals("Другое", event.category)
        assertEquals(
            "bank:ru.sberbankmobile:sber-outgoing-tbank-4",
            event.safeDeduplicationKey
        )
    }

    @Test fun parsesNegativeSignedSberSbpTransferAsExpenseAndIgnoresCardBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "- 13 ₽ по СБП получателю\n1 013,81 ₽ •• 8551",
                title = "СберБанк",
                key = "sber-sbp-out-13"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(1_300L, event.amountKopecks)
        assertEquals("Другое", event.category)
    }

    @Test fun parsesUnicodeMinusSignedSberSbpTransfer() {
        val event = TBankNotificationParser.parse(
            input("− 13 ₽ по СБП получателю", title = "СберБанк", key = "sber-sbp-unicode-minus")
                .copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(1_300L, event.amountKopecks)
    }

    @Test fun parsesOutgoingSberCardToCardTransferWithoutSbpLabel() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевод с карты *1234 на карту *5678 1 500 ₽. Баланс карты 5 000 ₽",
                title = "СберБанк",
                key = "sber-card-transfer-out"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(150_000L, event.amountKopecks)
        assertEquals("Другое", event.category)
        assertEquals("bank:ru.sberbankmobile:sber-card-transfer-out", event.safeDeduplicationKey)
    }

    @Test fun parsesSberOutgoingTransferWhenNotificationSaysTransferredFromCard() {
        val event = TBankNotificationParser.parse(
            input(
                "С карты переведено 750 ₽",
                title = "СберБанк",
                key = "sber-card-transfer-sent"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(75_000L, event.amountKopecks)
    }

    @Test fun doesNotAcceptSberTransferTitleWithoutAnAmountFromGenericBankSource() {
        assertNull(
            TBankNotificationParser.parse(
                input("Перевод с карты", title = "СберБанк")
                    .copy(packageName = "ru.sberbankmobile")
            )
        )
    }

    @Test fun parsesSberCardTopUpAndIgnoresFollowingBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Пополнение карты *8551 на 500 ₽. Баланс карты 1 013,81 ₽",
                title = "СберБанк",
                key = "sber-topup-1"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(50_000L, event.amountKopecks)
    }

    @Test fun positiveAmountWithoutSbpOrIncomingPhraseDoesNotGuessDirection() {
        assertNull(
            TBankNotificationParser.parse(
                input("+ 13 ₽").copy(packageName = "ru.sberbankmobile")
            )
        )
    }

    @Test fun ignoresUnrelatedMessagesFromAnotherApp() {
        assertNull(
            TBankNotificationParser.parse(
                input("Ваш заказ будет доставлен завтра").copy(packageName = "com.example.shopping")
            )
        )
    }

    @Test fun ignoresOtherAppMessagesWithoutAnExplicitAmount() {
        assertNull(
            TBankNotificationParser.parse(
                input("Покупка в Магните").copy(packageName = "ru.vtb.android")
            )
        )
    }

    @Test fun parsesPurchaseAndMapsSupermarket() {
        val event = TBankNotificationParser.parse(input("Покупка Магнит 1 250,50 ₽"))!!
        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(125050L, event.amountKopecks)
        assertEquals("Продукты", event.category)
    }

    @Test fun mapsGasStationToTransport() {
        val event = TBankNotificationParser.parse(input("Покупка Газпромнефть 2 100 ₽"))!!
        assertEquals("Транспорт", event.category)
    }

    @Test fun mapsCafeAndEntertainment() {
        val event = TBankNotificationParser.parse(input("Оплата Kula Bar 850 ₽"))!!
        assertEquals("Кафе и развлечения", event.category)
    }

    @Test fun mapsPharmacyToHealth() {
        val event = TBankNotificationParser.parse(input("Покупка Аптека 540 ₽"))!!
        assertEquals("Здоровье", event.category)
    }

    @Test fun unknownMerchantUsesConfiguredCatchAllCategory() {
        val event = TBankNotificationParser.parse(
            input("Покупка Неизвестный магазин 300 ₽")
        )!!

        assertEquals("Другое", event.category)
    }

    @Test fun learnedMerchantRuleOverridesBuiltInCategory() {
        val event = TBankNotificationParser.parse(
            input("Покупка Магнит 300 ₽").copy(
                availableCategories = listOf("Покупки", "Прочее"),
                userCategoryRules = listOf(
                    UserCategoryKeywordRule("Покупки", listOf("Магнит"))
                )
            )
        )!!

        assertEquals("Покупки", event.category)
    }

    @Test fun genericBankParserRecognizesRurAndAmountBeforeMerchant() {
        val event = TBankNotificationParser.parse(
            input(
                "Karta *2190: Oplata 141 RUB; UBER BV; data: 08/07/2016 15:38; dostupno 423211.56 RUB",
                title = "VTB",
                key = "generic-vtb-amount-first"
            ).copy(packageName = "ru.vtb.mobilebanking")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(14_100L, event.amountKopecks)
        assertEquals("RUB", event.currency)
        assertEquals("UBER BV", event.merchant)
    }

    @Test fun genericBankParserRecognizesTransliteratedAlfaDebitWithoutTreatingBankNameAsMerchant() {
        val event = TBankNotificationParser.parse(
            input(
                "Dobry den. S Vashego scheta 40817******9145 spisano 3000000.00 rub. Alfa-Bank",
                title = "Alfa-Bank",
                key = "generic-alfa-translit"
            ).copy(packageName = "ru.alfabank.mobile.android")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(300_000_000L, event.amountKopecks)
        assertEquals(null, event.merchant)
    }

    @Test fun genericBankParserRecognizesOzonSignedTopUpInRur() {
        val event = TBankNotificationParser.parse(
            input(
                "+5 188.50 RUR Popolnenie. Ostatok 6 244.50 RUR. Card *1593",
                title = "Ozon Bank",
                key = "generic-ozon-topup"
            ).copy(packageName = "ru.ozon.fintech")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(518_850L, event.amountKopecks)
        assertEquals("RUB", event.currency)
    }

    @Test fun genericBankParserRecognizesYandexIncomingTransferAndIgnoresAvailableBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Пополнение на 25000.00 RUB. 26.08.2023 07:56. Доступно 25000.00 RUB. Входящий перевод",
                title = "Yandex Bank",
                key = "generic-yandex-in"
            ).copy(packageName = "ru.yandex.bank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(2_500_000L, event.amountKopecks)
    }

    @Test fun genericBankParserRecognizesGazpromMerchantBeforeOperationClause() {
        val event = TBankNotificationParser.parse(
            input(
                "Telecard; Card7895; 06.04.13 14:43:54; MCDONALDS 24443; Oplata; 277 RUR; dostupno: 212069.96 RUR",
                title = "Gazprombank",
                key = "generic-gazprom-purchase"
            ).copy(packageName = "ru.gazprombank.android.mobilebank.app")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(27_700L, event.amountKopecks)
        assertEquals("MCDONALDS 24443", event.merchant)
    }

    @Test fun genericBankParserRecognizesMtsAmountFirstDebit() {
        val event = TBankNotificationParser.parse(
            input(
                "Оплата 510,60 RUB OOO U DOMA Остаток: 9 668,48 RUB; *0924",
                title = "МТС Банк",
                key = "generic-mts-purchase"
            ).copy(packageName = "ru.mts.money")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(51_060L, event.amountKopecks)
        assertEquals("OOO U DOMA", event.merchant)
    }

    @Test fun genericBankParserRecognizesPsBTransliteratedPayment() {
        val event = TBankNotificationParser.parse(
            input(
                "Oplata Avtoplatezha 9051234567, so scheta 526280..3115 na summu 600 RUR 06.12.18 12:23:42",
                title = "PSB",
                key = "generic-psb-payment"
            ).copy(packageName = "logo.com.mbanking")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(60_000L, event.amountKopecks)
    }

    @Test fun genericBankTransferToOwnAccountIsInternalNotExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевод на свой счёт 1 000 RUB",
                title = "Unknown bank",
                key = "generic-own-transfer-ru"
            ).copy(packageName = "ru.example.unknownbank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertEquals(100_000L, event.amountKopecks)
        assertNull(event.category)
    }

    @Test fun genericBankTransliteratedTransferToOwnAccountIsInternalNotExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "Perevod na svoi schet 1 000 RUR",
                title = "Unknown bank",
                key = "generic-own-transfer-translit"
            ).copy(packageName = "ru.example.unknownbank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertEquals(100_000L, event.amountKopecks)
        assertNull(event.category)
    }

    @Test fun genericBankTransferAmbiguousBarePerevodIsNotAutomaticallyClassified() {
        val event = TBankNotificationParser.parse(
            input(
                "Perevod 500 RUB",
                title = "Unknown bank",
                key = "generic-ambiguous-perevod"
            ).copy(packageName = "ru.example.unknownbank")
        )
        assertNull(event)
    }

    @Test fun genericBankIncomingVerbPostupiloIsRecognizedAndBalanceIsIgnored() {
        val event = TBankNotificationParser.parse(
            input(
                "Поступило 1 250,00 RUB. Остаток 8 750,00 RUB",
                title = "Unknown bank",
                key = "generic-postupilo"
            ).copy(packageName = "ru.example.anybank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(125_000L, event.amountKopecks)
    }

    @Test fun genericBankIncomingVerbZachislenoIsRecognizedAndAvailableBalanceIsIgnored() {
        val event = TBankNotificationParser.parse(
            input(
                "Зачислено 800 RUB. Доступно 12 300 RUB",
                title = "Unknown bank",
                key = "generic-zachisleno"
            ).copy(packageName = "ru.example.anybank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(80_000L, event.amountKopecks)
    }

    @Test fun genericBankOperationLabelPrihodRecognizesIncomeAndIgnoresBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Приход 1 250,00 RUB; Остаток 8 750,00 RUB",
                title = "Unknown bank",
                key = "generic-prihod-label"
            ).copy(packageName = "ru.example.anybank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(125_000L, event.amountKopecks)
        assertEquals("RUB", event.currency)
    }

    @Test fun genericBankOperationLabelRaskhodRecognizesExpenseAndIgnoresBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Расход 650,50 RUB; Остаток 12 300,00 RUB",
                title = "Unknown bank",
                key = "generic-raskhod-label"
            ).copy(packageName = "ru.example.anybank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(65_050L, event.amountKopecks)
        assertEquals("RUB", event.currency)
    }

    @Test fun genericBankCardPopolnenaIsRecognizedAsIncoming() {
        val event = TBankNotificationParser.parse(
            input(
                "Карта пополнена на 500 RUB. Остаток 3 500 RUB",
                title = "Unknown bank",
                key = "generic-card-popolnena"
            ).copy(packageName = "ru.example.anybank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(50_000L, event.amountKopecks)
    }

    @Test fun genericBankSberFriendlySalaryCreditIsRecognizedAndBalanceIsIgnored() {
        val event = TBankNotificationParser.parse(
            input(
                "Радость! Зарплата пришла 85 000,00 ₽. Остаток 92 000,00 ₽",
                title = "СберБанк",
                key = "sber-friendly-salary"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(8_500_000L, event.amountKopecks)
    }

    @Test fun sberFriendlySalaryStylesAreRecognizedAsIncome() {
        val messages = listOf(
            "Зарплата! Пусть хватит на всё, что хотите 85 000 ₽. Остаток 92 000 ₽",
            "Зарплата на твои хотелки 85 000 ₽. Остаток 92 000 ₽",
            "Уи-и-и! Твоя награда за труд! (≧◡≦) 85 000 ₽. Остаток 92 000 ₽"
        )

        messages.forEachIndexed { index, message ->
            val event = TBankNotificationParser.parse(
                input(
                    message,
                    title = "СберБанк",
                    key = "sber-friendly-salary-style-$index"
                ).copy(packageName = "ru.sberbankmobile")
            )!!

            assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
            assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
            assertEquals(8_500_000L, event.amountKopecks)
        }
    }

    @Test fun sberFriendlyInsufficientFundsMessageDoesNotCreateExpense() {
        assertNull(
            TBankNotificationParser.parse(
                input(
                    "Упс! Не хватает денег для покупки 1 200 ₽. Доступно 500 ₽",
                    title = "СберБанк",
                    key = "sber-friendly-insufficient-funds"
                ).copy(packageName = "ru.sberbankmobile")
            )
        )
    }

    @Test fun sberAnimeFriendlyPurchaseIsExpenseAndBalanceIsIgnored() {
        val event = TBankNotificationParser.parse(
            input(
                "Тинь-динь (⌒▽⌒)☆ оплата прошла 1 200 ₽. Остаток 9 000 ₽",
                title = "СберБанк",
                key = "sber-anime-purchase"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(120_000L, event.amountKopecks)
    }

    @Test fun genericBankSberFriendlyIncomingFromPersonPreservesCounterpartyAndIgnoresBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Деньги прилетели от Иван Петров 3 500 ₽. Доступно 12 000 ₽",
                title = "СберБанк",
                key = "sber-friendly-incoming-person"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(350_000L, event.amountKopecks)
        assertEquals("Иван Петров", event.merchant)
    }

    @Test fun sberFriendlyOutgoingTransferPhraseIsExpenseAndBalanceIsIgnored() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевели деньги со скоростью света 3 500 ₽. Остаток 12 000 ₽",
                title = "СберБанк",
                key = "sber-friendly-outgoing-transfer"
            ).copy(packageName = "ru.sberbankmobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(350_000L, event.amountKopecks)
        assertEquals("Другое", event.category)
    }

    @Test fun genericBankFriendlyTransferPhraseDoesNotGuessDirection() {
        assertNull(
            TBankNotificationParser.parse(
                input(
                    "Перевели деньги со скоростью света 3 500 ₽",
                    title = "Unknown bank",
                    key = "generic-friendly-ambiguous-transfer"
                ).copy(packageName = "ru.example.unknownbank")
            )
        )
    }

    @Test fun genericVtbAmountFirstPaymentWithBalanceUsesTransactionAmount() {
        val event = TBankNotificationParser.parse(
            input(
                "Oplata 180.00 RUB Karta *1183 FRESH KAFE Balans 128.49 RUB",
                title = "ВТБ",
                key = "vtb-amount-first-payment"
            ).copy(packageName = "ru.vtb24.mobile")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(18_000L, event.amountKopecks)
        assertEquals("RUB", event.currency)
    }

    @Test fun genericGazpromCardPaymentUsesOperationAmountAndIgnoresFeeAndBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Telecard; Card0210; Oplata; Summa 6500 RUR; komissiya: 19.5 RUR; 30.10.14 19:18:20; HBANK PEREVOD SCHET; dostupno: 112114.67 RUR",
                title = "Газпромбанк",
                key = "gazprom-payment-fee"
            ).copy(packageName = "ru.gazprombank.android")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(650_000L, event.amountKopecks)
        assertEquals("RUB", event.currency)
    }

    @Test fun genericForeignCurrencyPurchaseIsNotMislabelledAsRubles() {
        assertNull(
            TBankNotificationParser.parse(
                input(
                    "Оплата VC *7891; 03.09 14:15; FEEDBIN.ME>SAN FRANCISC US; 3,00 USD; Курс:34.0500, 102,15 RUB; Остаток: 2 489,00 RUB",
                    title = "МТС Банк",
                    key = "mts-foreign-currency-purchase"
                ).copy(packageName = "ru.mtsbank")
            )
        )
    }

    @Test fun genericGazpromCompactCyrillicRubleSuffixAndOneDecimalAreParsed() {
        val event = TBankNotificationParser.parse(
            input(
                "Оплата 1 329,9р GAZPROMNEFT AZS 001 Доступно 10 383,51р",
                title = "Газпромбанк",
                key = "gazprom-compact-ruble"
            ).copy(packageName = "ru.gazprombank.android")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(132_990L, event.amountKopecks)
        assertEquals("RUB", event.currency)
    }

    @Test fun genericGazpromRefundWithCompactRubleSuffixRemainsReview() {
        val event = TBankNotificationParser.parse(
            input(
                "*1119 Возврат 1 757р OZON NON3DS Доступно 121 856,64р",
                title = "Газпромбанк",
                key = "gazprom-refund-compact-ruble"
            ).copy(packageName = "ru.gazprombank.android")
        )!!

        assertEquals(TBankNotificationParser.OperationType.REFUND, event.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
        assertEquals(175_700L, event.amountKopecks)
        assertEquals("RUB", event.currency)
    }

    @Test fun genericGazpromPreAuthorizationIsNotImportedAsPurchase() {
        assertNull(
            TBankNotificationParser.parse(
                input(
                    "*0372 Предавторизация ok 1329.9р GAZPROMNEFT AZS 001 Доступно 10383.51р",
                    title = "Газпромбанк",
                    key = "gazprom-preauthorization"
                ).copy(packageName = "ru.gazprombank.android")
            )
        )
    }

    @Test fun genericMtsIncomingCreditIgnoresAvailableBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "Зачисление 4,00 RUB MTSB pr. Andropova Остаток: 180,25 RUB; *1607",
                title = "МТС Банк",
                key = "mts-incoming-credit"
            ).copy(packageName = "ru.mtsbank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(400L, event.amountKopecks)
    }

    @Test fun genericOzonSbpOwnAccountTopUpIsInternalNotIncome() {
        val event = TBankNotificationParser.parse(
            input(
                "Пополнение со своего счёта через СБП на 1 000 ₽ из Тинькофф Банк. Баланс 57 701 ₽",
                title = "Банк Ozon",
                key = "ozon-sbp-own-account-topup"
            ).copy(packageName = "ru.ozon.finance")
        )!!

        assertEquals(TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertEquals(100_000L, event.amountKopecks)
    }

    @Test fun genericOzonSbpTopUpWithCounterpartyIsIncoming() {
        val event = TBankNotificationParser.parse(
            input(
                "Пополнение через СБП. 730 RUB. Михаил Юрьевич Х.",
                title = "Банк Ozon",
                key = "ozon-sbp-topup"
            ).copy(packageName = "ru.ozon.finance")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(73_000L, event.amountKopecks)
    }

    @Test fun alfaIncomingSbpFromOwnAccountIsInternalNotIncome() {
        val event = TBankNotificationParser.parse(
            input(
                "Поступление на счёт 408*24710 суммы 1 000.00 RUR из Sberbank of Russia со своего счёта через СБП; 07.08.2022 10:53:10",
                title = "Альфа-Банк",
                key = "alfa-sbp-own-account-incoming"
            ).copy(packageName = "ru.alfabank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertEquals(100_000L, event.amountKopecks)
    }

    @Test fun genericBankReversalRemainsReviewInsteadOfIncomeOrExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "Otmena operatsii: 500 RUB. Pokupka canceled",
                title = "Unknown bank",
                key = "generic-reversal"
            ).copy(packageName = "ru.example.unknownbank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.REVERSAL, event.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
    }

    @Test fun genericBankBareSignedAmountIsNotAutomaticallyIncome() {
        assertNull(
            TBankNotificationParser.parse(
                input("+ 500 RUR", title = "Unknown bank", key = "generic-bare-plus")
                    .copy(packageName = "ru.example.unknownbank")
            )
        )
    }

    @Test fun eventTimestampPrefersNotificationWhenAndFallsBackToPostTime() {
        val notificationWhen = java.time.Instant.parse("2026-12-03T00:30:00Z").toEpochMilli()
        val postTime = java.time.Instant.parse("2026-12-03T00:31:00Z").toEpochMilli()
        val resolved = TBankNotificationParser.eventTimestampMillis(notificationWhen, postTime)

        assertEquals(notificationWhen, resolved)
        assertEquals(postTime, TBankNotificationParser.eventTimestampMillis(0L, postTime))
        assertEquals(postTime, TBankNotificationParser.eventTimestampMillis(-1L, postTime))

        val event = TBankNotificationParser.parse(
            input("Покупка Магнит 100 ₽").copy(postTimeMillis = resolved)
        )!!
        assertEquals(notificationWhen, event.observedAtMillis)
        assertEquals(
            "2026-12-03",
            java.time.Instant.ofEpochMilli(event.observedAtMillis)
                .atZone(java.time.ZoneId.of("Asia/Krasnoyarsk"))
                .toLocalDate()
                .toString()
        )
    }

    @Test fun unknownMerchantExpenseGoesToOther() {
        val event = TBankNotificationParser.parse(input("Покупка Неизвестный магазин 300 ₽"))!!
        assertEquals("Другое", event.category)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
    }

    @Test fun offlineCatalogCanonicalizesMerchantAndCategory() {
        val event = TBankNotificationParser.parse(
            input("Покупка PYATEROCHKA KRASNOYARSK 125 1 250 ₽")
        )!!

        assertEquals("Пятёрочка", event.merchant)
        assertEquals("Продукты", event.category)
    }

    @Test fun incomingTransferPreservesNamedCounterparty() {
        val event = TBankNotificationParser.parse(
            input("Перевод от Иван Петров 2 000 ₽")
        )!!

        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals("Иван Петров", event.merchant)
    }

    @Test fun incomingCreditPreservesNamedCounterparty() {
        val event = TBankNotificationParser.parse(
            input("Зачисление от ООО Ромашка 2 000 ₽")
        )!!

        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals("ООО Ромашка", event.merchant)
    }

    @Test fun incomingTransferIsIncomeCandidateNotExpense() {
        val event = TBankNotificationParser.parse(input("Поступление от Иван 5 000 ₽"))!!
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertNull(event.category)
    }

    @Test fun cardTopUpIsIncomeCandidate() {
        val event = TBankNotificationParser.parse(input("Пополнение на 1 ₽, счет RUB…", title = "СберБанк"))!!
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(100L, event.amountKopecks)
        assertNull(event.category)
    }

    @Test fun purchaseAmountIgnoresCardBalanceAndCashbackDetails() {
        val event = TBankNotificationParser.parse(
            input("Покупка на 220,96 ₽, кэшбэк 11 ₽, остаток 5 000 ₽", title = "Магнит")
        )!!
        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(22096L, event.amountKopecks)
        assertEquals("Продукты", event.category)
    }

    @Test fun purchaseBodyPrepositionDoesNotReplaceDescriptiveBankNotificationTitle() {
        val title = TBankNotificationParser.combineNotificationTitles(
            "Т-Банк",
            "Транспорт Красноярска"
        )
        val event = TBankNotificationParser.parse(
            input(
                "Покупка на 48 ₽, счет карты *4747",
                title = title ?: "Транспорт Красноярска"
            )
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(4_800L, event.amountKopecks)
        assertEquals("Транспорт Красноярска", event.merchant)
    }

    @Test fun purchaseWithoutMerchantDoesNotTreatTheWordNaAsMerchant() {
        val event = TBankNotificationParser.parse(
            input("Покупка на 48 ₽, счет карты *4747")
        )!!

        assertEquals(4_800L, event.amountKopecks)
        assertNull(event.merchant)
    }

    @Test fun outgoingTransferUsesTransferAmountAndIgnoresFollowingBalance() {
        val event = TBankNotificationParser.parse(
            input("Перевод на 10 ₽, счет RUB. Марк П. Баланс 9 426,47 ₽")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(1_000L, event.amountKopecks)
        assertNull(event.merchant)
        assertEquals("Другое", event.category)
    }

    @Test fun incomingTopUpUsesAmountAndIgnoresFollowingBalance() {
        val event = TBankNotificationParser.parse(
            input("Пополнение на 10 ₽, счет RUB. Баланс 9 426,47 ₽", title = "СберБанк")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(1_000L, event.amountKopecks)
        assertNull(event.category)
    }

    @Test fun transactionAmountWinsOverBalanceAndCommissionForWithdrawal() {
        val event = TBankNotificationParser.parse(
            input("Снятие наличных 5 000 ₽, комиссия 100 ₽, остаток 4 000 ₽")
        )!!

        assertEquals(TBankNotificationParser.OperationType.CASH_WITHDRAWAL, event.operationType)
        assertEquals(500_000L, event.amountKopecks)
    }

    @Test fun notificationDeliveryKeyUsesPostTimeForReusedNotificationSlot() {
        val firstDelivery = TBankNotificationParser.notificationDeliveryKey(
            "bank|slot", 1_700_000_000_000L, 1_700_000_000_100L
        )
        val duplicateCallback = TBankNotificationParser.notificationDeliveryKey(
            "bank|slot", 1_700_000_000_000L, 1_700_000_000_100L
        )
        val updatedNotificationSameWhen = TBankNotificationParser.notificationDeliveryKey(
            "bank|slot", 1_700_000_000_000L, 1_700_000_000_500L
        )

        assertEquals(firstDelivery, duplicateCallback)
        assertNotEquals(firstDelivery, updatedNotificationSameWhen)
    }

    @Test fun outgoingTransferToAnotherPersonIsOtherExpense() {
        val event = TBankNotificationParser.parse(input("Перевод на 10 ₽, счет RUB...."))!!
        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals("Другое", event.category)
    }

    @Test fun ownAccountTransferDoesNotAffectIncomeOrExpense() {
        val event = TBankNotificationParser.parse(input("Перевод между своими счетами 10 000 ₽"))!!
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertTrue(event.requiresReview)
    }

    @Test fun refundRequiresLinkToOriginalExpense() {
        val event = TBankNotificationParser.parse(input("Возврат покупки Магнит 500 ₽"))!!
        assertEquals(TBankNotificationParser.OperationType.REFUND, event.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
        assertTrue(event.reviewReasons.contains(TBankNotificationParser.ReviewReason.REFUND_WITHOUT_ORIGINAL))
    }

    @Test fun reversalRequiresReview() {
        val event = TBankNotificationParser.parse(input("Операция отменена 500 ₽"))!!
        assertEquals(TBankNotificationParser.OperationType.REVERSAL, event.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
    }

    @Test fun cashWithdrawalIsOtherNotPurchaseCategory() {
        val event = TBankNotificationParser.parse(input("Снятие наличных 5 000 ₽"))!!
        assertEquals(TBankNotificationParser.OperationType.CASH_WITHDRAWAL, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals("Другое", event.category)
    }

    @Test fun cashbackAmountIsRecognizedButBalanceIsExcluded() {
        val event = TBankNotificationParser.parse(
            input("Кэшбэк 120 ₽, остаток 9 426,47 ₽")
        )!!

        assertEquals(TBankNotificationParser.OperationType.CASHBACK, event.operationType)
        assertEquals(12_000L, event.amountKopecks)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
    }

    @Test fun refundAmountIsRecognizedButStillRequiresManualLink() {
        val event = TBankNotificationParser.parse(
            input("Возврат покупки Магнит 500 ₽, баланс 9 426,47 ₽")
        )!!

        assertEquals(TBankNotificationParser.OperationType.REFUND, event.operationType)
        assertEquals(50_000L, event.amountKopecks)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
        assertTrue(event.reviewReasons.contains(TBankNotificationParser.ReviewReason.REFUND_WITHOUT_ORIGINAL))
    }

    @Test fun cashbackIsIncomeCandidate() {
        val event = TBankNotificationParser.parse(input("Кэшбэк 120 ₽"))!!
        assertEquals(TBankNotificationParser.OperationType.CASHBACK, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
    }

    @Test fun repeatedSameAmountMerchantRemainSeparateWithoutStableId() {
        val first = TBankNotificationParser.parse(input("Покупка КрасАвтоТранс 48 ₽"))!!
        val second = TBankNotificationParser.parse(input("Покупка КрасАвтоТранс 48 ₽"))!!
        assertEquals(first.amountKopecks, second.amountKopecks)
        assertNull(first.safeDeduplicationKey)
        assertNull(second.safeDeduplicationKey)
    }

    @Test fun expandedTitleIsKeptWhenCompactTitleIsTheBankName() {
        val title = TBankNotificationParser.combineNotificationTitles("Т-Банк", "Покупка Магнит")
        val event = TBankNotificationParser.parse(
            input("220 ₽", title = title ?: "Т-Банк")
        )!!

        assertEquals("Продукты", event.category)
        assertTrue(title!!.contains("Т-Банк"))
        assertTrue(title.contains("Покупка Магнит"))
    }

    @Test fun reusedNotificationSlotGetsDistinctDeliveryIdentityForDifferentPosts() {
        val first = TBankNotificationParser.notificationDeliveryKey("bank|notification-slot", 1000L)
        val sameDelivery = TBankNotificationParser.notificationDeliveryKey("bank|notification-slot", 1000L)
        val laterPost = TBankNotificationParser.notificationDeliveryKey("bank|notification-slot", 2000L)

        assertEquals(first, sameDelivery)
        assertNotEquals(first, laterPost)
        assertNull(TBankNotificationParser.notificationDeliveryKey(null, 1000L))
    }

    @Test
    fun explicitRussianOperationIdBecomesStableBankReference() {
        val event = TBankNotificationParser.parse(
            input(
                "Покупка Магнит 300 ₽; ID операции: VTB-20261211012345",
                title = "ВТБ",
                key = "notification-slot@1000"
            ).copy(packageName = "ru.vtb.android")
        )!!

        assertEquals("VTB-20261211012345", event.bankReferenceId)
        assertEquals("bank:ru.vtb.android:VTB-20261211012345", event.safeDeduplicationKey)
    }

    @Test
    fun labelledNumberOperationAndRrnFormatsAreExtracted() {
        val numberOperation = TBankNotificationParser.parse(
            input("Оплата 125 ₽; Номер операции: 123456789012")
                .copy(packageName = "ru.alfa.android")
        )!!
        val rrn = TBankNotificationParser.parse(
            input("Покупка Кафе 450 ₽; RRN: 987654321098")
                .copy(packageName = "ru.alfa.android")
        )!!

        assertEquals("123456789012", numberOperation.bankReferenceId)
        assertEquals("987654321098", rrn.bankReferenceId)
        assertEquals(numberOperation.safeDeduplicationKey!!.substringBeforeLast(":"),
            rrn.safeDeduplicationKey!!.substringBeforeLast(":"))
        assertNotEquals(numberOperation.safeDeduplicationKey, rrn.safeDeduplicationKey)
    }

    @Test
    fun explicitInputBankReferenceOverridesAnyReferenceFoundInText() {
        val event = TBankNotificationParser.parse(
            input("Покупка Магнит 300 ₽; ID операции: TEXT-123456")
                .copy(
                    packageName = "ru.vtb.android",
                    bankReferenceId = "API-987654"
                )
        )!!

        assertEquals("API-987654", event.bankReferenceId)
        assertEquals("bank:ru.vtb.android:API-987654", event.safeDeduplicationKey)
    }

    @Test
    fun authorizationCodesMaskedCardTailsAndUnlabelledNumbersAreNotBankReferences() {
        val event = TBankNotificationParser.parse(
            input("Покупка Магнит 300 ₽; код авторизации: 123456; карта **1234; баланс 22 288 ₽")
                .copy(packageName = "ru.vtb.android")
        )!!

        assertNull(event.bankReferenceId)
        assertNull(event.safeDeduplicationKey)
    }

    @Test fun stableNotificationKeyProducesDeduplicationKey() {
        val event = TBankNotificationParser.parse(input("Покупка Магнит 100 ₽", key = "notification-123"))!!
        assertEquals("tbank:${TBankNotificationParser.T_BANK_PACKAGE}:notification-123", event.safeDeduplicationKey)
    }

    @Test fun multipleAmountsAreNotGuessed() {
        val event = TBankNotificationParser.parse(input("Покупка 100 ₽. Оплата 2 000 ₽"))!!
        assertNull(event.amountKopecks)
        assertTrue(event.requiresReview)
    }

    @Test fun balanceNoticeDoesNotBecomeExpense() {
        val event = TBankNotificationParser.parse(input("Баланс карты 12 000 ₽"))!!
        assertEquals(TBankNotificationParser.OperationType.BALANCE_NOTICE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.NONE, event.flow)
    }

    @Test fun ignoresCashbackAmountWhenCashbackAppearsBeforePurchase() {
        val event = TBankNotificationParser.parse(
            input("Кэшбэк 11 ₽, покупка Магнит 220,96 ₽")
        )!!
        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(22096L, event.amountKopecks)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
    }

    @Test fun ignoresBalanceAmountWhenBalanceAppearsBeforePurchase() {
        val event = TBankNotificationParser.parse(
            input("Баланс карты 5 000 ₽. Покупка Магнит 220 ₽")
        )!!
        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(22000L, event.amountKopecks)
    }

    @Test fun parsesNonBreakingSpaceGroupedThousandsAndKopecks() {
        val event = TBankNotificationParser.parse(input("Покупка Магнит 12 345,67 ₽"))!!
        assertEquals(1_234_567L, event.amountKopecks)
    }

    @Test fun refusesToChooseBetweenTwoTransactionAmounts() {
        val event = TBankNotificationParser.parse(
            input("Покупка Магнит 100 ₽. Покупка Аптека 200 ₽")
        )!!
        assertNull(event.amountKopecks)
        assertTrue(event.requiresReview)
        assertTrue(event.reviewReasons.contains(TBankNotificationParser.ReviewReason.AMBIGUOUS_AMOUNT))
    }
    @Test fun decimalPunctuationDoesNotSplitTransactionAmount() {
        val comma = TBankNotificationParser.parse(input("Покупка Магнит 220,96 ₽"))!!
        val dot = TBankNotificationParser.parse(input("Покупка Магнит 220.96 ₽"))!!
        assertEquals(22096L, comma.amountKopecks)
        assertEquals(22096L, dot.amountKopecks)
    }

    @Test fun informationalAmountAndPurchaseAmountSeparatedBySentenceAreHandled() {
        val event = TBankNotificationParser.parse(input("Баланс карты 5 000 ₽. Покупка Магнит 220,96 ₽"))!!
        assertEquals(22096L, event.amountKopecks)
    }

    @Test fun ambiguousAmountsInsideSameClauseRequireReview() {
        val event = TBankNotificationParser.parse(input("Покупка Магнит 220 ₽ и списание 300 ₽"))!!
        assertNull(event.amountKopecks)
        assertTrue(event.requiresReview)
    }

    @Test fun explicitOutgoingTransferTitleSetsExpenseDirectionAndParsesSeparateAmountLine() {
        val event = TBankNotificationParser.parse(
            input("1 500 ₽", title = "Исходящий перевод")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(150_000L, event.amountKopecks)
        assertNull(event.merchant)
    }

    @Test fun explicitIncomingTransferTitleRemainsIncomeWhenAmountIsOnSeparateLine() {
        val event = TBankNotificationParser.parse(
            input("1 500 ₽", title = "Входящий перевод")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
        assertEquals(150_000L, event.amountKopecks)
    }

    @Test fun genericAlfaCompletedTransferToClientIsTransferOutNotPurchase() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевод 500.00 RUB клиенту проведен успешно ║ -500 ₽. Списание",
                title = "Альфа-Банк",
                key = "generic-alfa-completed-transfer"
            ).copy(packageName = "ru.example.alfa")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(50_000L, event.amountKopecks)
        assertEquals("Другое", event.category)
    }

    @Test fun genericRejectedTransferToClientIsNotImportedAsCompletedExpense() {
        assertNull(
            TBankNotificationParser.parse(
                input(
                    "Перевод 500.00 RUB клиенту отклонен. Операция отклонена",
                    title = "Альфа-Банк",
                    key = "generic-alfa-rejected-transfer"
                ).copy(packageName = "ru.example.alfa")
            )
        )
    }

    @Test fun genericTochkaTransferBetweenAccountsIsInternalNotIncomingIncome() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевод 580 000 RUB между счетами ИП Савчук Илья Сергеевич ║ Поступление платежа",
                title = "Точка"
            ).copy(packageName = "ru.tochka")
        )!!

        assertEquals(TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertEquals(58_000_000L, event.amountKopecks)
        assertTrue(event.requiresReview)
    }

    @Test fun genericTochkaTransferToSameNamedBusinessOwnerIsInternalNotExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "21.05.2018 11:15 (MSK) Перевод 1518 RUB со счёта Индивидуальный предприниматель Карпов Андрей Вадимович в пользу Карпов Андрей Вадимович. Остаток на счёте Индивидуальный предприниматель Карпов Андрей Вадимович: 96057.43 RUB.",
                title = "Точка"
            ).copy(packageName = "ru.tochka")
        )!!

        assertEquals(TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertEquals(151_800L, event.amountKopecks)
        assertNull(event.category)
        assertNull(event.merchant)
    }

    @Test fun genericTochkaTransferToDifferentBeneficiaryIsExpenseAndKeepsCounterparty() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевод 1518 RUB со счёта Индивидуальный предприниматель Карпов Андрей Вадимович в пользу Петрова Анна Сергеевна. Остаток 90 000 RUB.",
                title = "Точка"
            ).copy(packageName = "ru.tochka")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(151_800L, event.amountKopecks)
        assertEquals("Петрова Анна Сергеевна", event.merchant)
        assertEquals("Другое", event.category)
    }

    @Test fun genericQrPaymentVerbIsRecognizedAsCompletedPurchase() {
        val event = TBankNotificationParser.parse(
            input(
                "Вы заплатили по QR-коду в Ленте 780 RUB. Остаток 2 000 RUB",
                title = "Банк"
            ).copy(packageName = "com.example.genericbank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(78_000L, event.amountKopecks)
    }

    @Test fun genericOtpTransferConfirmationIsNotImportedAsTransaction() {
        val event = TBankNotificationParser.parse(
            input(
                "Подтвердите перевод 5 000 RUB. Код подтверждения 123456. Никому не сообщайте код.",
                title = "Банк"
            ).copy(packageName = "com.example.genericbank")
        )

        assertNull(event)
    }

    @Test fun genericScheduledPaymentReminderIsNotImportedAsCompletedExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "Будет выполнен платёж по расписанию 1 200 RUB завтра",
                title = "Банк"
            ).copy(packageName = "com.example.genericbank")
        )

        assertNull(event)
    }

    @Test fun genericTransferRequestInProcessingIsNotImportedAsCompletedTransfer() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевод на сумму 1 500 RUB со счёта принят в обработку",
                title = "Банк"
            ).copy(packageName = "com.example.genericbank")
        )

        assertNull(event)
    }

    @Test fun genericReservedCardPurchaseIsNotImportedAsCompletedExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "Покупка по карте 1 200 RUB в MARKET зарезервирована. Остаток 5 000 RUB",
                title = "Банк"
            ).copy(packageName = "com.example.genericbank")
        )

        assertNull(event)
    }

    @Test fun genericFailedPaymentWithInsufficientFundsIsNotImportedAsExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "Оплата 1 000 RUB в Магните не прошла: недостаточно средств",
                title = "Банк"
            ).copy(packageName = "com.example.genericbank")
        )

        assertNull(event)
    }


    @Test fun genericTransliteratedPrihodAndPrixodAreRecognizedAsIncoming() {
        listOf(
            "PRIXOD 8 507.00 RUR KAPTA *2362 09.10.25 15:01",
            "PRIHOD 2 860.23 RUR KAPTA *5977 11.04.26 12:47"
        ).forEachIndexed { index, message ->
            val event = TBankNotificationParser.parse(
                input(message, title = "Банк", key = "generic-prihod-$index")
                    .copy(packageName = "ru.example.unknownbank")
            )!!

            assertEquals(TBankNotificationParser.OperationType.TRANSFER_IN, event.operationType)
            assertEquals(TBankNotificationParser.Flow.INCOME, event.flow)
            assertTrue(event.amountKopecks in setOf(850_700L, 286_023L))
        }
    }

    @Test fun genericTransliteratedRacxodAtmUsesTransactionAmountNotOctatokBalance() {
        val event = TBankNotificationParser.parse(
            input(
                "RACXOD 300.00 RUB KAPTA *2362 22.10.25 11:46 B ATM4 MOLNIYA. OCTATOK 3 043.61 RUB",
                title = "Банк",
                key = "generic-racxod-atm"
            ).copy(packageName = "ru.example.unknownbank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.CASH_WITHDRAWAL, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(30_000L, event.amountKopecks)
    }

    @Test fun genericSbpTransferOnAmountToPhraseKeepsNamedRecipient() {
        val event = TBankNotificationParser.parse(
            input(
                "Perevod na summu 5 000.00 RUR cherez SBP ispolnen. Poluchatel - Valeriia Evgenevna B.",
                title = "Банк",
                key = "generic-sbp-summu-recipient"
            ).copy(packageName = "ru.example.unknownbank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(500_000L, event.amountKopecks)
        assertEquals("Valeriia Evgenevna B", event.merchant)
    }



    @Test fun genericVtbSbpRefundKeepsIncomingAmountSeparateFromBalanceAndRequiresReview() {
        val event = TBankNotificationParser.parse(
            input(
                "Возврат по СБП 21.20р Счет*3902 от АО НСПК_В2С Баланс 21.20р 02:31",
                title = "ВТБ",
                key = "generic-vtb-sbp-refund"
            ).copy(packageName = "ru.vtb.android")
        )!!

        assertEquals(TBankNotificationParser.OperationType.REFUND, event.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
        assertEquals(2_120L, event.amountKopecks)
        assertTrue(event.requiresReview)
        assertTrue(event.reviewReasons.contains(TBankNotificationParser.ReviewReason.REFUND_WITHOUT_ORIGINAL))
    }

    @Test fun genericVtbCompletedTransferBetweenOwnAccountsIsInternal() {
        val event = TBankNotificationParser.parse(
            input(
                "Перевод между своими счетами на сумму 30 000 ₽ исполнен.",
                title = "ВТБ Онлайн",
                key = "generic-vtb-own-transfer"
            ).copy(packageName = "ru.vtb.android")
        )!!

        assertEquals(TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER, event.operationType)
        assertEquals(TBankNotificationParser.Flow.INTERNAL, event.flow)
        assertEquals(3_000_000L, event.amountKopecks)
        assertTrue(event.requiresReview)
    }

    @Test fun genericSbpOutgoingTransferKeepsTransferAmountNotSeparateCommission() {
        val event = TBankNotificationParser.parse(
            input(
                "Быстрый перевод (СБП). Переведено 20 000.00 RUR, комиссия 350.00 RUR Получатель: Владислав Игоревич А",
                title = "ББР Банк",
                key = "generic-bbr-sbp-fee"
            ).copy(packageName = "ru.bbr.bank")
        )!!

        assertEquals(TBankNotificationParser.OperationType.TRANSFER_OUT, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(2_000_000L, event.amountKopecks)
        assertEquals("Владислав Игоревич А", event.merchant)
    }




    private fun expectedLocalTimestamp(
        year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0
    ): Long = LocalDateTime.of(year, month, day, hour, minute, second)
        .atZone(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()

    @Test
    fun genericBankLabeledIsoOperationDateOverridesNotificationTime() {
        val event = TBankNotificationParser.parse(
            input(
                "Дата операции: 2026-12-10 14:05:06; Оплата 1250 RUB в Магазине",
                title = "Банк",
                key = "labeled-iso-operation-date"
            ).copy(packageName = "ru.example.bank")
        )!!

        assertEquals(
            expectedLocalTimestamp(2026, 12, 10, 14, 5, 6),
            event.observedAtMillis
        )
    }

    @Test
    fun genericBankLabeledDayFirstDateWithTwoDigitYearIsParsed() {
        val event = TBankNotificationParser.parse(
            input(
                "Date: 11.12.26 09:14; Oplata 650 RUB; KAFE",
                title = "Bank",
                key = "labeled-day-first-date"
            ).copy(packageName = "ru.example.bank")
        )!!

        assertEquals(
            expectedLocalTimestamp(2026, 12, 11, 9, 14),
            event.observedAtMillis
        )
    }

    @Test
    fun bankOrangeTrailingIsoTimestampIsRecognizedOnlyForAuthTemplate() {
        val event = TBankNotificationParser.parse(
            input(
                "Auth: STREET BAR 586.00 RUR Card **2656 IVAN IVANOV BAL: 22 288.08 2014-11-09 19:53:56",
                title = "BankOrange",
                key = "bankorange-auth-date"
            ).copy(packageName = "ru.example.bankorange")
        )!!

        assertEquals(
            expectedLocalTimestamp(2014, 11, 9, 19, 53, 56),
            event.observedAtMillis
        )

        val unrelated = TBankNotificationParser.parse(
            input(
                "Оплата 1250 RUB в Магазине; дата окончания 2014-11-09 19:53:56",
                title = "Банк",
                key = "unrelated-trailing-date"
            ).copy(packageName = "ru.example.bank")
        )!!

        assertEquals(1_795_000_000_000L, unrelated.observedAtMillis)
    }

    @Test
    fun invalidLabeledOperationDateFallsBackToAndroidNotificationTime() {
        val event = TBankNotificationParser.parse(
            input(
                "Дата операции: 2026-02-31 09:14:00; Оплата 650 RUB в Кафе",
                title = "Банк",
                key = "invalid-operation-date"
            ).copy(packageName = "ru.example.bank")
        )!!

        assertEquals(1_795_000_000_000L, event.observedAtMillis)
    }

    @Test
    fun genericBankOrangeAuthCardTemplateUsesTransactionAmountAndMerchant() {
        val event = TBankNotificationParser.parse(
            input(
                "Auth: STREET BAR 586.00 RUR Card **2656 IVAN IVANOV BAL: 22 288.08 (Kredit: 10 000.00) 2014-11-09 19:53:56",
                title = "BankOrange",
                key = "bankorange-auth-card"
            ).copy(packageName = "ru.example.bankorange")
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event.operationType)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, event.flow)
        assertEquals(58_600L, event.amountKopecks)
        assertEquals("RUB", event.currency)
        assertEquals("STREET BAR", event.merchant)
    }

    @Test
    fun genericBankFailedAndUnlockTemplatesAreNotTransactions() {
        val messages = listOf(
            "Not enough money: RUZOVSKAYA,16,A 10 000.00 RUR Card **1057 2014-10-22 16:57:30",
            "Invalid PIN Code: RUZOVSKAYA,16,A 100.00 RUR Card **1057 2014-10-22 16:57:04",
            "Unlock amount: OOO FORTUNA 381.00 RUR Card **1057 IVAN IVANOV BAL: 5 484.27"
        )

        messages.forEachIndexed { index, message ->
            assertTrue(
                "Non-final bank status must be rejected: $message",
                TBankNotificationParser.isNonFinalNotice(message)
            )
            assertNull(
                TBankNotificationParser.parse(
                    input(message, title = "BankOrange", key = "bankorange-nonfinal-$index")
                        .copy(packageName = "ru.example.bankorange")
                )
            )
        }
    }

    @Test
    fun genericBankPurchaseCancellationRemainsReviewNotExpense() {
        val event = TBankNotificationParser.parse(
            input(
                "Otmena pokupki: OOO FORTUNA 381.00 RUR Card **1057 IVAN IVANOV BAL: 5 484.27 (Kredit: 10 000.00)",
                title = "BankOrange",
                key = "bankorange-purchase-cancelled"
            ).copy(packageName = "ru.example.bankorange")
        )!!

        assertEquals(TBankNotificationParser.OperationType.REVERSAL, event.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
        assertEquals(38_100L, event.amountKopecks)
        assertTrue(event.requiresReview)
    }

    @Test
    fun genericAuthWithoutMaskedCardAndBalanceFieldsIsNotACompletedPurchase() {
        assertNull(
            TBankNotificationParser.parse(
                input(
                    "Auth: операция 586.00 RUR",
                    title = "Bank",
                    key = "generic-auth-without-card-evidence"
                ).copy(packageName = "ru.example.bank")
            )
        )
    }


    @Test
    fun genericRecognizedOperationWithoutAmountIsRetainedForManualReview() {
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.vtb.android",
                title = "ВТБ",
                text = "Покупка Магнит",
                postTimeMillis = 1_795_200_000_000L,
                notificationKey = "vtb-purchase-amount-missing"
            )
        )

        assertNotNull(event)
        assertEquals(TBankNotificationParser.OperationType.PURCHASE, event!!.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, event.flow)
        assertNull(event.amountKopecks)
        assertTrue(event.reviewReasons.contains(TBankNotificationParser.ReviewReason.AMBIGUOUS_AMOUNT))
        assertTrue(event.requiresReview)
    }

    @Test
    fun genericBalanceNoticeWithoutTransactionAmountIsNotRetainedAsReviewCandidate() {
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.vtb.android",
                title = "ВТБ",
                text = "Остаток по карте 5 000 ₽",
                postTimeMillis = 1_795_200_000_000L,
                notificationKey = "vtb-balance-only"
            )
        )

        assertNull(event)
    }

}
