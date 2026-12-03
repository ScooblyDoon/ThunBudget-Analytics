package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BankNotificationCategoryResolverTest {
    private val categories = listOf(
        "Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения",
        "Покупки", "Здоровье", "Накопления", "Прочее"
    )

    @Test
    fun builtInMerchantDictionaryResolvesPurchaseWithoutBankCategory() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = null,
            merchant = "Магнит",
            sourcePayload = "Покупка Магнит 350 ₽",
            availableCategories = categories,
            userRules = emptyList()
        )

        assertEquals("Продукты", result)
    }

    @Test
    fun recognizesMerchantsFromTheUsersExistingHistoryAsGroceries() {
        listOf("Разгуляйка", "ИМПЕРИЯ").forEach { merchant ->
            val category = BankNotificationCategoryResolver.resolve(
                categoryCandidate = null,
                merchant = merchant,
                sourcePayload = "Покупка $merchant 350 ₽",
                availableCategories = categories,
                userRules = emptyList()
            )
            assertEquals("Продукты", category)
        }
    }

    @Test
    fun userRuleOverridesOlderOrBuiltInCategoryCandidate() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = "Продукты",
            merchant = "Магнит",
            sourcePayload = "Покупка Магнит 350 ₽",
            availableCategories = categories,
            userRules = listOf(UserCategoryKeywordRule("Здоровье", listOf("Магнит")))
        )

        assertEquals("Здоровье", result)
    }

    @Test
    fun invalidLegacyCategoryFallsBackToExistingCatchAll() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = "Другое",
            merchant = "Неизвестный магазин",
            sourcePayload = "Покупка Неизвестный магазин 350 ₽",
            availableCategories = categories,
            userRules = emptyList()
        )

        assertEquals("Прочее", result)
    }

    @Test
    fun validEditedCategoryIsPreservedWithoutAConflictingUserRule() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = "Покупки",
            merchant = "Магнит",
            sourcePayload = "Покупка Магнит 350 ₽",
            availableCategories = categories,
            userRules = emptyList()
        )

        assertEquals("Покупки", result)
    }

    @Test
    fun infersUnambiguousTransferDirectionForLegacyAmbiguousAmount() {
        val outgoing = NotificationQueueItem(
            id = "out", sourcePackage = TBankNotificationParser.T_BANK_PACKAGE,
            notificationKey = null, bankReferenceId = null, operationType = "TRANSFER_OUT",
            flow = "REVIEW", amountKopecks = null, currency = "RUB", merchant = null,
            category = "Другое", observedAtMillis = 1L, confidence = 0.45,
            reviewReasons = listOf("AMBIGUOUS_AMOUNT"), sourcePayload = "Перевод на 10 ₽"
        )
        val incoming = outgoing.copy(id = "in", operationType = "TRANSFER_IN")

        assertEquals(TBankNotificationParser.Flow.EXPENSE, BankNotificationFlowResolver.resolve(outgoing))
        assertEquals(TBankNotificationParser.Flow.INCOME, BankNotificationFlowResolver.resolve(incoming))
    }

    @Test
    fun routesOwnAccountTransferToInternalDirection() {
        val own = NotificationQueueItem(
            id = "own", sourcePackage = TBankNotificationParser.T_BANK_PACKAGE,
            notificationKey = null, bankReferenceId = null, operationType = "OWN_ACCOUNT_TRANSFER",
            flow = "INTERNAL", amountKopecks = 150_000L, currency = "RUB", merchant = null,
            category = null, observedAtMillis = 1L, confidence = 0.92,
            reviewReasons = emptyList(), sourcePayload = "Перевод между своими счетами 1 500 ₽"
        )
        assertEquals(TBankNotificationParser.Flow.INTERNAL, BankNotificationFlowResolver.resolve(own))
    }

    @Test
    fun keepsRefundAndOwnAccountTransferInReviewAndRespectsExplicitReview() {
        val base = NotificationQueueItem(
            id = "review", sourcePackage = TBankNotificationParser.T_BANK_PACKAGE,
            notificationKey = null, bankReferenceId = null, operationType = "REFUND",
            flow = "REVIEW", amountKopecks = null, currency = "RUB", merchant = null,
            category = null, observedAtMillis = 1L, confidence = 0.45,
            reviewReasons = listOf("REFUND_WITHOUT_ORIGINAL"), sourcePayload = "Возврат 100 ₽"
        )
        assertEquals(TBankNotificationParser.Flow.REVIEW, BankNotificationFlowResolver.resolve(base))
        assertEquals(
            TBankNotificationParser.Flow.REVIEW,
            BankNotificationFlowResolver.resolve(base.copy(operationType = "TRANSFER_OUT", editedFlow = "REVIEW"))
        )
    }

    @Test
    fun explicitlyEditedCategoryOverridesPreviouslyLearnedMerchantRule() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = "Покупки",
            merchant = "Магнит",
            sourcePayload = "Покупка Магнит 350 ₽",
            availableCategories = categories,
            userRules = listOf(UserCategoryKeywordRule("Здоровье", listOf("Магнит"))),
            categoryWasEdited = true
        )
        assertEquals("Покупки", result)
    }

    @Test
    fun catalogueCanReplaceOnlyTheCatchAllCandidate() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = "Другое",
            merchant = "Магнит",
            sourcePayload = "Покупка Магнит 350 ₽",
            availableCategories = categories,
            userRules = emptyList()
        )
        assertEquals("Продукты", result)
    }

    @Test
    fun unknownMerchantDoesNotFallIntoFirstUnrelatedCategoryWhenNoCatchAllExists() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = null,
            merchant = "Незнакомый магазин",
            sourcePayload = "Покупка Незнакомый магазин 350 ₽",
            availableCategories = listOf("Продукты", "Транспорт", "Здоровье"),
            userRules = emptyList()
        )

        assertNull(result)
    }

    @Test
    fun transferWithNoCatchAllRequiresManualCategoryInsteadOfProducts() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = "Прочее",
            merchant = null,
            sourcePayload = "Перевод на 10 ₽, Марк П.",
            availableCategories = listOf("Продукты", "Транспорт", "Здоровье"),
            userRules = emptyList()
        )

        assertNull(result)
    }

    @Test
    fun returnsNullRatherThanInventingCategoryWhenUserHasNoCategories() {
        val result = BankNotificationCategoryResolver.resolve(
            categoryCandidate = null,
            merchant = "Магнит",
            sourcePayload = "Покупка Магнит 350 ₽",
            availableCategories = emptyList(),
            userRules = emptyList()
        )

        assertNull(result)
    }
}
