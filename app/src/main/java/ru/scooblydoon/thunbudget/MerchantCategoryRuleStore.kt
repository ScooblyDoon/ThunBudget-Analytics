package ru.scooblydoon.thunbudget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Local exact-merchant corrections learned from the user's manual category choices.
 * This is a lightweight rulebook layered above built-in merchant keywords.
 */
internal class MerchantCategoryRuleStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "thunbudget_bank_import",
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun load(): List<UserCategoryKeywordRule> =
        runCatching {
            val root = JSONArray(preferences.getString(KEY, "[]"))
            (0 until root.length()).mapNotNull { index ->
                val row = root.optJSONObject(index) ?: return@mapNotNull null
                val merchant = row.optString("merchant").trim()
                val category = row.optString("category").trim()
                if (merchant.isBlank() || category.isBlank()) null
                else UserCategoryKeywordRule(
                    categoryName = category,
                    keywords = listOf(merchant),
                    enabled = true
                )
            }
        }.getOrDefault(emptyList())

    @Synchronized
    fun availableCategoryNames(defaults: Collection<String>): List<String> =
        (defaults + load().map { it.categoryName }).distinctBy { normalize(it) }

    @Synchronized
    fun save(merchant: String, categoryName: String) {
        val normalizedMerchant = normalize(merchant)
        val safeMerchant = merchant.trim().take(100)
        val safeCategory = categoryName.trim().take(80)
        require(normalizedMerchant.isNotBlank() && safeCategory.isNotBlank())

        val rows = runCatching {
            val current = JSONArray(preferences.getString(KEY, "[]"))
            (0 until current.length()).mapNotNull { current.optJSONObject(it) }
                .filterNot { normalize(it.optString("merchant")) == normalizedMerchant }
                .toMutableList()
        }.getOrDefault(mutableListOf())

        rows += JSONObject()
            .put("merchant", safeMerchant)
            .put("category", safeCategory)

        // Keep the rulebook bounded; most recent explicit choices remain at the end.
        val retained = rows.takeLast(MAX_RULES)
        val encoded = JSONArray().apply { retained.forEach(::put) }.toString()
        check(preferences.edit().putString(KEY, encoded).commit()) {
            "Не удалось сохранить правило категоризации магазина."
        }
    }

    private fun normalize(value: String): String =
        value.trim()
            .lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    private companion object {
        const val KEY = "merchant_category_rules_v1"
        const val MAX_RULES = 300
    }
}
