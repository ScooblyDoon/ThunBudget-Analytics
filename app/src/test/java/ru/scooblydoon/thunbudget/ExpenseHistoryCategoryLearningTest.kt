package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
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
