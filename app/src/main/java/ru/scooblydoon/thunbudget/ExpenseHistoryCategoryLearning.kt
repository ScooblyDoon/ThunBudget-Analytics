package ru.scooblydoon.thunbudget

import java.util.Locale

/**
 * Conservative training from already recorded expenses.
 *
 * A merchant is learned only after at least two matching entries and when one
 * non-catch-all category accounts for at least 80% of those entries. Ambiguous
 * history is deliberately left unresolved rather than teaching a wrong rule.
 */
internal data class ExpenseHistoryCategoryRule(
    val merchant: String,
    val categoryName: String,
    val sampleCount: Int
)

internal object ExpenseHistoryCategoryLearning {
    private const val MIN_OCCURRENCES = 2
    private const val MIN_CATEGORY_SHARE = 0.80

    private val ignoredMerchantNames = setOf(
        "покупка",
        "оплата",
        "расход",
        "перевод",
        "платеж",
        "снятие наличных",
        "комиссия",
        "продукты",
        "транспорт",
        "другое",
        "прочее",
        "без категории"
    )

    // These describe a class of bank operation, not a merchant. Never turn
    // them into a reusable category rule when a user edits one ledger entry.
    private val ignoredMerchantPrefixes = setOf(
        "перевод",
        "снятие наличных",
        "комиссия",
        "пополнение",
        "зачисление"
    )

    internal fun isTrainableMerchantName(value: String): Boolean {
        val normalized = normalize(cleanMerchantName(value))
        return normalized.length >= 3 &&
            normalized !in ignoredMerchantNames &&
            ignoredMerchantPrefixes.none { prefix ->
                normalized == prefix || normalized.startsWith("$prefix ")
            }
    }

    private fun isIgnoredMerchant(normalized: String): Boolean =
        normalized in ignoredMerchantNames ||
            ignoredMerchantPrefixes.any { prefix ->
                normalized == prefix || normalized.startsWith("$prefix ")
            }

    fun deriveRules(expenses: Iterable<Expense>): List<ExpenseHistoryCategoryRule> {
        val grouped = expenses.mapNotNull { expense ->
            val merchant = cleanMerchantName(expense.title)
            val normalizedMerchant = normalize(merchant)
            val category = expense.category.trim()
            if (
                normalizedMerchant.length < 3 ||
                isIgnoredMerchant(normalizedMerchant) ||
                category.isBlank() ||
                !expense.amount.isFinite() ||
                expense.amount <= 0.0
            ) {
                null
            } else {
                Triple(normalizedMerchant, merchant, category)
            }
        }.groupBy { it.first }

        return grouped.mapNotNull { (_, rows) ->
            if (rows.size < MIN_OCCURRENCES) return@mapNotNull null

            val categoryCounts = rows.groupingBy { normalize(it.third) }.eachCount()
            val winner = categoryCounts.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .firstOrNull() ?: return@mapNotNull null
            val runnerUpCount = categoryCounts.values
                .filter { it != winner.value }
                .maxOrNull() ?: 0

            if (
                winner.value < MIN_OCCURRENCES ||
                winner.value.toDouble() / rows.size < MIN_CATEGORY_SHARE ||
                runnerUpCount == winner.value
            ) {
                return@mapNotNull null
            }

            val categoryName = rows.firstOrNull { normalize(it.third) == winner.key }?.third
                ?: return@mapNotNull null
            if (isCatchAllCategory(categoryName)) return@mapNotNull null

            val merchant = rows.maxByOrNull { it.second.length }?.second
                ?: return@mapNotNull null

            ExpenseHistoryCategoryRule(
                merchant = merchant,
                categoryName = categoryName,
                sampleCount = winner.value
            )
        }.sortedWith(
            compareByDescending<ExpenseHistoryCategoryRule> { it.sampleCount }
                .thenBy { normalize(it.merchant) }
        )
    }

    internal fun normalize(value: String): String =
        value.trim()
            .lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    internal fun cleanMerchantName(value: String): String =
        value.trim()
            // Remove only the final amount token. A strict thousands-group
            // pattern prevents a preceding masked card tail (or merchant number)
            // from being swallowed together with the amount.
            .replace(
                Regex("""(?iu)(?<![\p{L}\p{N}])[-−]?(?:\d{1,3}(?:[ \u00A0]\d{3})+|\d+)(?:[.,]\d{1,2})?\s*(?:₽|руб(?:\.|лей|ля)?|RUB)\s*$"""),
                ""
            )
            // A masked card tail is not part of the merchant identity either.
            .replace(Regex("""(?iu)\s+(?:карта|картой)\s*\*?\s*\d{4}\s*$"""), "")
            .replace(
                Regex("""(?iu)^(?:покупка|оплата|оплачено|списание|расход|плат[её]ж)\s*(?:[:—-]\s*)?"""),
                ""
            )
            .replace(Regex("""(?iu)^(?:в|у|на)\s+"""), "")
            .trim(' ', '.', ',', ':', '—', '-', '·', '•', '"', '\'')
            .take(100)

    private fun isCatchAllCategory(value: String): Boolean =
        normalize(value) in setOf("другое", "прочее", "без категории", "не распределено", "нераспределено")
}
