package ru.scooblydoon.thunbudget

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MerchantCategoryRuleStoreLearningIntegrationTest {

    @Test
    fun savedManualCorrectionIsAppliedToTheNextOccurrenceOfTheMerchant() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val originalValue = preferences.getString(KEY, null)

        try {
            preferences.edit().remove(KEY).commit()
            val store = MerchantCategoryRuleStore(context)
            val categories = listOf("Продукты", "Транспорт", "Кафе и развлечения", "Покупки", "Здоровье", "Прочее")

            // Simulate the user's first manual correction for a previously unknown merchant.
            store.save("Новый кофейный бар", "Кафе и развлечения")
            val learnedRules = store.load()
            val nextOccurrence = ExpenseAutoCategorizer.suggest(
                description = "Покупка НОВЫЙ КОФЕЙНЫЙ БАР 450 ₽",
                availableCategories = categories,
                userRules = learnedRules
            )

            assertNotNull(nextOccurrence)
            assertEquals("Кафе и развлечения", nextOccurrence?.categoryName)

            // A later explicit correction replaces the old rule for the same normalized name.
            store.save("  НОВЫЙ   КОФЕЙНЫЙ БАР ", "Покупки")
            val correctedOccurrence = ExpenseAutoCategorizer.suggest(
                description = "Оплата Новый кофейный бар 520 ₽",
                availableCategories = categories,
                userRules = store.load()
            )

            assertEquals("Покупки", correctedOccurrence?.categoryName)
            assertEquals(1, store.load().size)
        } finally {
            if (originalValue == null) {
                preferences.edit().remove(KEY).commit()
            } else {
                preferences.edit().putString(KEY, originalValue).commit()
            }
        }
    }

    private companion object {
        const val KEY = "merchant_category_rules_v1"
    }
}
