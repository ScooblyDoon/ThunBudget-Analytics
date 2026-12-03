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
        userRules: List<UserCategoryKeywordRule>,
        categoryWasEdited: Boolean = false
    ): String? {
        val available = availableCategories.filter { it.isNotBlank() }
        if (available.isEmpty()) return null

        val description = listOfNotNull(merchant, sourcePayload).joinToString(" ")
        val validCandidate = categoryCandidate?.let { candidate ->
            available.firstOrNull { it.equals(candidate, ignoreCase = true) }
        }
        if (categoryWasEdited && validCandidate != null) return validCandidate

        val userSuggestion = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = available,
            userRules = userRules
        )?.takeIf { it.source == CategorySuggestionSource.USER_RULE }
        if (userSuggestion != null) return userSuggestion.categoryName

        // A concrete, already valid candidate must not be overwritten by a broad
        // catalogue match. Only a catch-all candidate is treated as unresolved.
        val candidateIsCatchAll = categoryCandidate?.let {
            it.equals("Другое", ignoreCase = true) ||
                it.equals("Прочее", ignoreCase = true) ||
                it.equals("Без категории", ignoreCase = true)
        } == true
        if (validCandidate != null && !candidateIsCatchAll) return validCandidate

        val catalogCategory = OfflineMerchantCatalog.findMatch(description, merchant)?.categoryName?.let { candidate ->
            available.firstOrNull { it.equals(candidate, ignoreCase = true) }
        }
        if (catalogCategory != null) return catalogCategory

        if (validCandidate != null) return validCandidate

        val builtInSuggestion = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = available
        )
        if (builtInSuggestion != null) return builtInSuggestion.categoryName

        return available.firstOrNull { it.equals("Другое", ignoreCase = true) }
            ?: available.firstOrNull { it.equals("Прочее", ignoreCase = true) }
    }
}


/** Infers only unambiguous directions from operation type when the parser held back because the amount was missing. */
internal object BankNotificationFlowResolver {
    fun resolve(item: NotificationQueueItem): TBankNotificationParser.Flow {
        val explicit = item.editedFlow ?: item.flow
        val parsed = runCatching { TBankNotificationParser.Flow.valueOf(explicit) }
            .getOrDefault(TBankNotificationParser.Flow.REVIEW)
        if (item.editedFlow != null || parsed != TBankNotificationParser.Flow.REVIEW) return parsed
        return when (item.operationType) {
            "PURCHASE", "TRANSFER_OUT", "CASH_WITHDRAWAL", "SUBSCRIPTION" ->
                TBankNotificationParser.Flow.EXPENSE
            "TRANSFER_IN", "CASH_DEPOSIT", "CASHBACK" ->
                TBankNotificationParser.Flow.INCOME
            "OWN_ACCOUNT_TRANSFER" -> TBankNotificationParser.Flow.INTERNAL
            else -> TBankNotificationParser.Flow.REVIEW
        }
    }
}
