package ru.scooblydoon.thunbudget

/**
 * Resolves a bank expense to a category that actually exists in the user's budget.
 * Priority: explicit user rule, already valid category, built-in merchant dictionary,
 * then the user's existing catch-all category. Never creates categories silently.
 */
internal object BankNotificationCategoryResolver {
    fun resolve(
        categoryCandidate: String?,
        merchant: String?,
        sourcePayload: String,
        availableCategories: Collection<String>,
        userRules: List<UserCategoryKeywordRule>
    ): String? {
        val available = availableCategories.filter { it.isNotBlank() }
        if (available.isEmpty()) return null

        val description = listOfNotNull(merchant, sourcePayload).joinToString(" ")
        val userSuggestion = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = available,
            userRules = userRules
        )?.takeIf { it.source == CategorySuggestionSource.USER_RULE }
        if (userSuggestion != null) return userSuggestion.categoryName

        categoryCandidate?.let { candidate ->
            available.firstOrNull { it.equals(candidate, ignoreCase = true) }?.let { return it }
        }

        val builtInSuggestion = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = available
        )
        if (builtInSuggestion != null) return builtInSuggestion.categoryName

        return available.firstOrNull { it.equals("Прочее", ignoreCase = true) }
            ?: available.firstOrNull { it.equals("Другое", ignoreCase = true) }
            ?: available.firstOrNull()
    }
}
