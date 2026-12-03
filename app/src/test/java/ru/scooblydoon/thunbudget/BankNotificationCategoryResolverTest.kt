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
