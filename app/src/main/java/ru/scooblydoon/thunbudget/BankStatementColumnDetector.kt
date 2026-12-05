package ru.scooblydoon.thunbudget

data class BankStatementColumnMapping(
    val date: Int?,
    val description: Int?,
    val signedAmount: Int?,
    val debitAmount: Int?,
    val creditAmount: Int?,
    val category: Int?,
    val transactionType: Int?,
    val currency: Int?
) {
    val hasRequiredFields: Boolean
        get() = date != null && description != null &&
            (signedAmount != null || debitAmount != null || creditAmount != null)
}

object BankStatementColumnDetector {
    fun detect(headers: List<String>): BankStatementColumnMapping {
        val normalized = headers.map(::normalizeHeader)
        fun find(vararg aliases: String): Int? {
            val candidates = aliases.map(::normalizeHeader).filter { it.isNotBlank() }
            candidates.firstOrNull()?.let { exact ->
                normalized.indexOf(exact).takeIf { it >= 0 }?.let { return it }
            }
            for (candidate in candidates.drop(1)) {
                normalized.indexOf(candidate).takeIf { it >= 0 }?.let { return it }
            }
            return null
        }

        val signedAmount = find(
            "сумма операции в валюте счета",
            "сумма в валюте счета",
            "сумма платежа",
            "сумма операции",
            "сумма в рублях",
            "сумма",
            "transaction amount",
            "amount in account currency",
            "amount",
            "сумма операции в валюте карты"
        )
        return BankStatementColumnMapping(
            date = find(
                "дата операции", "дата платежа", "дата проводки", "дата транзакции",
                "operation date", "transaction date", "posting date", "date", "дата"
            ),
            description = find(
                "описание операции", "назначение платежа", "детали операции",
                "наименование операции", "торговая точка", "получатель отправитель",
                "описание", "операция", "merchant", "description", "transaction details", "details"
            ),
            signedAmount = signedAmount,
            debitAmount = find("списание", "расход", "дебет", "debit", "withdrawal"),
            creditAmount = find("зачисление", "поступление", "доход", "кредит", "credit", "deposit"),
            category = find("категория операции", "категория", "category", "mcc category"),
            transactionType = find("тип операции", "тип транзакции", "transaction type", "operation type", "direction", "type"),
            currency = find("валюта операции", "валюта счета", "валюта", "currency")
        )
    }

    private fun normalizeHeader(value: String): String =
        value.trim()
            .lowercase(java.util.Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
}
