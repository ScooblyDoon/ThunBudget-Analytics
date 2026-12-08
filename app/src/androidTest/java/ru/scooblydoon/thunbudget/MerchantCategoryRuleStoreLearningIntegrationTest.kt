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
            store.save("Покупка Новый кофейный бар 450 ₽", "Кафе и развлечения")
            val learnedRules = store.load()
            val nextOccurrence = ExpenseAutoCategorizer.suggest(
                description = "Оплата НОВЫЙ КОФЕЙНЫЙ БАР 520 ₽",
                availableCategories = categories,
                userRules = learnedRules
            )

            assertNotNull(nextOccurrence)
            assertEquals("Кафе и развлечения", nextOccurrence?.categoryName)

            // A later explicit correction replaces the old rule for the same normalized name.
            store.save("  ОПЛАТА НОВЫЙ   КОФЕЙНЫЙ БАР 520 ₽ ", "Покупки")
            val correctedOccurrence = ExpenseAutoCategorizer.suggest(
                description = "Покупка Новый кофейный бар 610 ₽",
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

    @Test
    fun learnsRepeatedConfirmedExpensesButManualCorrectionOverridesHistory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val originalManual = preferences.getString(KEY, null)
        val originalHistory = preferences.getString(HISTORY_KEY, null)

        try {
            preferences.edit().remove(KEY).remove(HISTORY_KEY).commit()
            val store = MerchantCategoryRuleStore(context)
            val categories = listOf("Продукты", "Кафе и развлечения", "Покупки", "Другое")

            store.refreshFromExpenseHistory(
                listOf(
                    Expense(101, "Кофейня Север", "Кафе и развлечения", 320.0, "2026-11-28"),
                    Expense(102, "Кофейня Север", "Кафе и развлечения", 410.0, "2026-12-01"),
                    Expense(103, "Киоск Смешанный", "Продукты", 150.0, "2026-12-01"),
                    Expense(104, "Киоск Смешанный", "Покупки", 180.0, "2026-12-02")
                )
            )

            val historySuggestion = ExpenseAutoCategorizer.suggest(
                description = "Покупка Кофейня Север 500 ₽",
                availableCategories = categories,
                userRules = store.load()
            )
            assertEquals("Кафе и развлечения", historySuggestion?.categoryName)
            assertEquals(1, store.load().size)

            store.save("Кофейня Север", "Покупки")
            // Refresh again from the persisted ledger snapshot: the manual correction must
            // remain above the derived history rule after every successful expense write.
            store.refreshFromExpenseHistory(
                listOf(
                    Expense(101, "Кофейня Север", "Кафе и развлечения", 320.0, "2026-11-28"),
                    Expense(102, "Кофейня Север", "Кафе и развлечения", 410.0, "2026-12-01")
                )
            )
            val manualSuggestion = ExpenseAutoCategorizer.suggest(
                description = "Оплата Кофейня Север 550 ₽",
                availableCategories = categories,
                userRules = store.load()
            )

            assertEquals("Покупки", manualSuggestion?.categoryName)
            assertEquals(1, store.load().size)
            assertEquals(UserCategoryRuleOrigin.MANUAL, store.load().single().origin)
        } finally {
            restore(preferences, KEY, originalManual)
            restore(preferences, HISTORY_KEY, originalHistory)
        }
    }

    @Test
    fun rebuildsDerivedRulesWhenTheCommittedExpenseHistoryChanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val originalManual = preferences.getString(KEY, null)
        val originalHistory = preferences.getString(HISTORY_KEY, null)

        try {
            preferences.edit().remove(KEY).remove(HISTORY_KEY).commit()
            val store = MerchantCategoryRuleStore(context)
            val categories = listOf("Продукты", "Кафе и развлечения", "Покупки")

            store.refreshFromExpenseHistory(
                listOf(
                    Expense(201, "Магазин Рассвет", "Продукты", 200.0, "2026-11-28"),
                    Expense(202, "Магазин Рассвет", "Продукты", 250.0, "2026-12-01")
                )
            )
            val firstSuggestion = ExpenseAutoCategorizer.suggest(
                description = "Покупка Магазин Рассвет 300 ₽",
                availableCategories = categories,
                userRules = store.load()
            )
            assertEquals("Продукты", firstSuggestion?.categoryName)

            // The committed ledger now contains corrected categories. A refresh must
            // replace the derived rule rather than keeping the obsolete suggestion.
            store.refreshFromExpenseHistory(
                listOf(
                    Expense(201, "Магазин Рассвет", "Покупки", 200.0, "2026-11-28"),
                    Expense(202, "Магазин Рассвет", "Покупки", 250.0, "2026-12-01")
                )
            )
            val correctedSuggestion = ExpenseAutoCategorizer.suggest(
                description = "Оплата Магазин Рассвет 350 ₽",
                availableCategories = categories,
                userRules = store.load()
            )

            assertEquals("Покупки", correctedSuggestion?.categoryName)
            assertEquals(1, store.load().size)
        } finally {
            restore(preferences, KEY, originalManual)
            restore(preferences, HISTORY_KEY, originalHistory)
        }
    }

    @Test
    fun genericBankOperationLabelsAreNotPersistedAsManualMerchantRules() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val originalManual = preferences.getString(KEY, null)
        val originalHistory = preferences.getString(HISTORY_KEY, null)

        try {
            preferences.edit().remove(KEY).remove(HISTORY_KEY).commit()
            val store = MerchantCategoryRuleStore(context)

            store.save("Перевод на карту 1234", "Покупки")
            store.save("Снятие наличных", "Транспорт")
            store.save("Комиссия за обслуживание", "Покупки")

            assertEquals(0, store.load().size)
        } finally {
            restore(preferences, KEY, originalManual)
            restore(preferences, HISTORY_KEY, originalHistory)
        }
    }

    private fun restore(
        preferences: android.content.SharedPreferences,
        key: String,
        value: String?
    ) {
        val editor = preferences.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.commit()
    }

    private companion object {
        const val KEY = "merchant_category_rules_v1"
        const val HISTORY_KEY = "merchant_category_history_rules_v1"
    }
}
