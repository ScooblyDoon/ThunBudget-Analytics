package ru.scooblydoon.thunbudget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local merchant rules used by the offline notification categorizer.
 *
 * Explicit user corrections and rules learned conservatively from confirmed
 * expense history are stored separately. Manual corrections always win.
 */
internal class MerchantCategoryRuleStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "thunbudget",
        Context.MODE_PRIVATE
    )

    private data class StoredRule(
        val merchant: String,
        val categoryName: String
    )

    @Synchronized
    fun load(): List<UserCategoryKeywordRule> {
        val manual = readRows(MANUAL_KEY)
        val manuallyConfiguredMerchants = manual
            .mapTo(mutableSetOf()) { ExpenseHistoryCategoryLearning.normalize(it.merchant) }
        val historical = readRows(HISTORY_KEY).filterNot {
            ExpenseHistoryCategoryLearning.normalize(it.merchant) in manuallyConfiguredMerchants
        }

        return (manual + historical).map { row ->
            UserCategoryKeywordRule(
                categoryName = row.categoryName,
                keywords = listOf(row.merchant),
                enabled = true,
                origin = if (row in manual) UserCategoryRuleOrigin.MANUAL else UserCategoryRuleOrigin.HISTORY
            )
        }
    }

    @Synchronized
    fun availableCategoryNames(defaults: Collection<String>): List<String> =
        (defaults + load().map { it.categoryName })
            .distinctBy(ExpenseHistoryCategoryLearning::normalize)

    /**
     * Persists an explicit correction. It replaces only the manual rule for
     * this normalized merchant; the historical rule remains as a lower layer.
     */
    @Synchronized
    fun save(merchant: String, categoryName: String) {
        val safeMerchant = ExpenseHistoryCategoryLearning.cleanMerchantName(merchant).take(100)
        val normalizedMerchant = ExpenseHistoryCategoryLearning.normalize(safeMerchant)
        val safeCategory = categoryName.trim().take(80)
        // Operation labels such as "Перевод" or "Комиссия" are not merchants
        // and must never become global manual rules for unrelated notifications.
        if (!ExpenseHistoryCategoryLearning.isTrainableMerchantName(safeMerchant)) return
        require(safeCategory.isNotBlank())

        val rows = readRows(MANUAL_KEY)
            .filterNot {
                ExpenseHistoryCategoryLearning.normalize(it.merchant) == normalizedMerchant
            }
            .toMutableList()
        rows += StoredRule(safeMerchant, safeCategory)
        persistRows(MANUAL_KEY, rows.takeLast(MAX_MANUAL_RULES))
    }

    /**
     * Rebuilds the derived layer from confirmed ledger entries.
     * A manual rule for the same merchant is preserved and takes precedence.
     */
    @Synchronized
    fun refreshFromExpenseHistory(expenses: Iterable<Expense>) {
        val manualMerchants = readRows(MANUAL_KEY)
            .mapTo(mutableSetOf()) { ExpenseHistoryCategoryLearning.normalize(it.merchant) }
        val derived = ExpenseHistoryCategoryLearning.deriveRules(expenses)
            .asSequence()
            .filterNot {
                ExpenseHistoryCategoryLearning.normalize(it.merchant) in manualMerchants
            }
            .take(MAX_HISTORY_RULES)
            .map { StoredRule(it.merchant, it.categoryName) }
            .toList()
        if (readRows(HISTORY_KEY) != derived) {
            persistRows(HISTORY_KEY, derived)
        }
    }

    private fun readRows(key: String): List<StoredRule> =
        runCatching {
            val root = JSONArray(preferences.getString(key, "[]"))
            (0 until root.length()).mapNotNull { index ->
                val row = root.optJSONObject(index) ?: return@mapNotNull null
                // Canonicalize legacy rules too: old corrections may contain an
                // operation prefix, amount/currency suffix or masked card tail.
                val merchant = ExpenseHistoryCategoryLearning.cleanMerchantName(row.optString("merchant")).take(100)
                val category = row.optString("category").trim()
                if (!ExpenseHistoryCategoryLearning.isTrainableMerchantName(merchant) || category.isBlank()) null
                else StoredRule(merchant, category)
            }
        }.getOrDefault(emptyList())
            .distinctBy { ExpenseHistoryCategoryLearning.normalize(it.merchant) }

    private fun persistRows(key: String, rows: List<StoredRule>) {
        val encoded = JSONArray().apply {
            rows.forEach { row ->
                put(
                    JSONObject()
                        .put("merchant", row.merchant)
                        .put("category", row.categoryName)
                )
            }
        }.toString()
        check(preferences.edit().putString(key, encoded).commit()) {
            "Не удалось сохранить правила категоризации магазинов."
        }
    }

    private companion object {
        const val MANUAL_KEY = "merchant_category_rules_v1"
        const val HISTORY_KEY = "merchant_category_history_rules_v1"
        const val MAX_MANUAL_RULES = 300
        const val MAX_HISTORY_RULES = 500
    }
}
