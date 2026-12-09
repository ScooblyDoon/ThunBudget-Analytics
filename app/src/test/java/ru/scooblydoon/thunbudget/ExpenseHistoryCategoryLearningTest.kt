package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpenseHistoryCategoryLearningTest {

    @Test
    fun learnsRepeatedMerchantOnlyWhenOneCategoryIsConsistent() {
        val rules = ExpenseHistoryCategoryLearning.deriveRules(
            listOf(
                expense(1, "Покупка: Кофейня Ёлка 450 ₽", "Кафе и развлечения"),
                expense(2, "Кофейня Елка 520 руб.", "Кафе и развлечения"),
                expense(3, "Пекарня на углу", "Продукты"),
                expense(4, "Пекарня на углу", "Кафе и развлечения")
            )
        )

        assertEquals(1, rules.size)
        assertEquals("Кафе и развлечения", rules.single().categoryName)
        assertEquals(2, rules.single().sampleCount)
    }

    @Test
    fun rejectsWeakOrAmbiguousHistoryAndCatchAllCategories() {
        val rules = ExpenseHistoryCategoryLearning.deriveRules(
            listOf(
                expense(1, "Магазин Сосна", "Продукты"),
                expense(2, "Магазин Сосна", "Покупки"),
                expense(3, "Киоск Берег", "Продукты"),
                expense(4, "Киоск Берег", "Продукты"),
                expense(5, "Киоск Берег", "Покупки"),
                expense(6, "Киоск Берег", "Покупки"),
                expense(7, "Сервис без названия", "Другое"),
                expense(8, "Сервис без названия", "Другое")
            )
        )

        assertTrue(rules.isEmpty())
    }

    @Test
    fun acceptsExactlyEightyPercentButRejectsSeventyFivePercentHistory() {
        val exactlyEightyPercent = ExpenseHistoryCategoryLearning.deriveRules(
            listOf(
                expense(1, "Покупка: Супермаркет Лента 100 ₽", "Продукты"),
                expense(2, "Оплата Супермаркет Лента 200 руб.", "Продукты"),
                expense(3, "Супермаркет Лента 300 RUB", "Продукты"),
                expense(4, "Супермаркет Лента 400 ₽", "Продукты"),
                expense(5, "Супермаркет Лента 500 ₽", "Покупки")
            )
        )

        assertEquals(1, exactlyEightyPercent.size)
        assertEquals("Продукты", exactlyEightyPercent.single().categoryName)
        assertEquals(4, exactlyEightyPercent.single().sampleCount)

        val belowThreshold = ExpenseHistoryCategoryLearning.deriveRules(
            listOf(
                expense(6, "Супермаркет Лента 100 ₽", "Продукты"),
                expense(7, "Супермаркет Лента 200 ₽", "Продукты"),
                expense(8, "Супермаркет Лента 300 ₽", "Продукты"),
                expense(9, "Супермаркет Лента 400 ₽", "Покупки")
            )
        )

        assertTrue(belowThreshold.isEmpty())
    }

    @Test
    fun canonicalizesOperationPrefixesAmountsCurrencyAndMaskedCardSuffixes() {
        val fromBankNotification = ExpenseHistoryCategoryLearning.cleanMerchantName(
            "Списание: Магнит карта *1234 450 ₽"
        )
        val fromStatement = ExpenseHistoryCategoryLearning.cleanMerchantName(
            "Покупка МАГНИТ 520 руб."
        )
        val maskedCardWithoutAmount = ExpenseHistoryCategoryLearning.cleanMerchantName(
            "Списание: Магнит карта *1234"
        )
        val merchantWithNumberAndAmount = ExpenseHistoryCategoryLearning.cleanMerchantName(
            "Оплата Магазин 24 450 ₽"
        )
        val groupedAmount = ExpenseHistoryCategoryLearning.cleanMerchantName(
            "Покупка Кофейня Ёлка 1 250,50 ₽"
        )

        assertEquals("Магнит", fromBankNotification)
        assertEquals("Магнит", maskedCardWithoutAmount)
        assertEquals("Магазин 24", merchantWithNumberAndAmount)
        assertEquals("Кофейня Ёлка", groupedAmount)
        assertEquals(
            ExpenseHistoryCategoryLearning.normalize(fromBankNotification),
            ExpenseHistoryCategoryLearning.normalize(fromStatement)
        )
    }

    @Test
    fun genericBankOperationLabelsAreNotTrainableMerchants() {
        assertFalse(ExpenseHistoryCategoryLearning.isTrainableMerchantName("Перевод на карту 1234"))
        assertFalse(ExpenseHistoryCategoryLearning.isTrainableMerchantName("Снятие наличных"))
        assertFalse(ExpenseHistoryCategoryLearning.isTrainableMerchantName("Комиссия за обслуживание"))
        assertFalse(ExpenseHistoryCategoryLearning.isTrainableMerchantName("Пополнение вклада"))
        assertTrue(ExpenseHistoryCategoryLearning.isTrainableMerchantName("Кофейня Ёлка"))
    }

    @Test
    fun manualRuleOverridesMoreSpecificHistoryRule() {
        val suggestion = ExpenseAutoCategorizer.suggest(
            description = "Покупка Магнит у дома 450 ₽",
            availableCategories = listOf("Продукты", "Покупки"),
            userRules = listOf(
                UserCategoryKeywordRule(
                    categoryName = "Покупки",
                    keywords = listOf("Магнит"),
                    origin = UserCategoryRuleOrigin.MANUAL
                ),
                UserCategoryKeywordRule(
                    categoryName = "Продукты",
                    keywords = listOf("Магнит у дома"),
                    origin = UserCategoryRuleOrigin.HISTORY
                )
            )
        )

        assertEquals("Покупки", suggestion?.categoryName)
    }

    @Test
    fun ignoresGenericTitlesAndInvalidAmounts() {
        val rules = ExpenseHistoryCategoryLearning.deriveRules(
            listOf(
                expense(1, "Оплата", "Продукты"),
                expense(2, "Оплата", "Продукты"),
                expense(3, "Кофейня Рядом", "Кафе и развлечения", amount = 0.0),
                expense(4, "Кофейня Рядом", "Кафе и развлечения", amount = -10.0)
            )
        )

        assertTrue(rules.isEmpty())
    }

    private fun expense(
        id: Long,
        title: String,
        category: String,
        amount: Double = 250.0
    ) = Expense(
        id = id,
        title = title,
        category = category,
        amount = amount,
        date = "2026-12-01"
    )
}
