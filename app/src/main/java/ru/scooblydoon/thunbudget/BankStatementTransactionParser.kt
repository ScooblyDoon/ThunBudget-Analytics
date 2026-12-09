package ru.scooblydoon.thunbudget

import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

internal enum class BankStatementDirection {
    EXPENSE,
    INCOME,
    REVIEW
}

internal enum class BankStatementRowStatus {
    READY,
    NEEDS_REVIEW,
    INVALID
}

internal enum class BankStatementCategorySource {
    BANK_STATEMENT,
    USER_RULE,
    MERCHANT_CATALOG,
    BUILT_IN
}

internal enum class BankStatementDuplicateStatus {
    NEW,
    EXISTING,
    AMBIGUOUS
}

internal data class BankStatementParsedRow(
    val rowNumber: Int,
    val dateIso: String?,
    val description: String,
    /** Positive integer kopecks. Direction is stored separately. */
    val amountMinorUnits: Long?,
    /** Second populated amount column when debit and credit conflict; review only. */
    val secondaryAmountMinorUnits: Long? = null,
    val direction: BankStatementDirection,
    val currencyCode: String?,
    val categorySuggestion: String?,
    val categorySource: BankStatementCategorySource?,
    /** Dated one-off receipts never train the recurring-income forecast. */
    val isAdditionalIncome: Boolean = false,
    val status: BankStatementRowStatus,
    val reviewReasons: List<String> = emptyList(),
    val duplicateStatus: BankStatementDuplicateStatus? = null,
    val duplicateReason: String? = null
) {
    val canBeImported: Boolean
        get() = status != BankStatementRowStatus.INVALID &&
            status != BankStatementRowStatus.NEEDS_REVIEW &&
            direction != BankStatementDirection.REVIEW &&
            dateIso != null && amountMinorUnits != null
}

internal data class BankStatementParseResult(
    val rows: List<BankStatementParsedRow>,
    val ignoredEmptyRows: Int
) {
    val readyCount: Int get() = rows.count { it.status == BankStatementRowStatus.READY }
    val reviewCount: Int get() = rows.count { it.status == BankStatementRowStatus.NEEDS_REVIEW }
    val invalidCount: Int get() = rows.count { it.status == BankStatementRowStatus.INVALID }
}

internal data class BankStatementExistingOperation(
    val dateIso: String,
    val description: String,
    val amountMinorUnits: Long,
    val direction: BankStatementDirection
)

/**
 * Normalizes a bank statement table into reviewable local operations.
 *
 * It never writes to the financial ledger. All money is parsed into integer
 * kopecks, direction remains separate from amount, unsupported currencies are
 * rejected, and uncertain transfers/categories remain in the review state.
 */
internal object BankStatementTransactionParser {
    private data class ParsedMoney(
        val minorUnits: Long,
        val isNegative: Boolean,
        val secondaryMinorUnits: Long? = null
    )

    private data class DirectionResult(
        val direction: BankStatementDirection,
        val reasons: List<String> = emptyList()
    )

    private val dateFormatters = listOf(
        DateTimeFormatter.ofPattern("d.M.uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
        DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
        DateTimeFormatter.ofPattern("d-MM-uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
        DateTimeFormatter.ofPattern("dd-MM-uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    )

    private val transferCues = listOf(
        "перевод", "перевести", "сбп", "система быстрых платежей",
        "между счетами", "между своими", "на свою карту", "своему счету",
        "own account", "account transfer", "internal transfer"
    )

    fun parse(
        table: BankStatementCsvTable,
        mapping: BankStatementColumnMapping,
        availableCategories: Collection<String>,
        userRules: List<UserCategoryKeywordRule> = emptyList(),
        merchantEntries: List<OfflineMerchantCatalog.Entry> = OfflineMerchantCatalog.bundledEntries,
        assumeRubWhenMissing: Boolean = false
    ): BankStatementParseResult {
        require(mapping.hasRequiredFields) {
            "Не сопоставлены обязательные столбцы: дата, описание и сумма/списание/зачисление."
        }
        require(availableCategories.isNotEmpty()) {
            "В бюджете нет категорий для безопасного распределения расходов."
        }

        var ignoredEmptyRows = 0
        val parsed = table.rows.mapIndexedNotNull { index, cells ->
            if (cells.none(String::isNotBlank)) {
                ignoredEmptyRows++
                return@mapIndexedNotNull null
            }
            parseRow(
                rowNumber = index + 2,
                cells = cells,
                mapping = mapping,
                availableCategories = availableCategories,
                userRules = userRules,
                merchantEntries = merchantEntries,
                assumeRubWhenMissing = assumeRubWhenMissing
            )
        }
        return BankStatementParseResult(parsed, ignoredEmptyRows)
    }

    private fun parseRow(
        rowNumber: Int,
        cells: List<String>,
        mapping: BankStatementColumnMapping,
        availableCategories: Collection<String>,
        userRules: List<UserCategoryKeywordRule>,
        merchantEntries: List<OfflineMerchantCatalog.Entry>,
        assumeRubWhenMissing: Boolean
    ): BankStatementParsedRow {
        fun cell(index: Int?): String = index?.let { cells.getOrNull(it).orEmpty().trim() }.orEmpty()

        val dateRaw = cell(mapping.date)
        val description = cell(mapping.description)
        if (dateRaw.isBlank() || description.isBlank()) {
            return invalid(
                rowNumber,
                date = null,
                description = description,
                reason = "MISSING_DATE_OR_DESCRIPTION"
            )
        }

        val date = parseDate(dateRaw)
            ?: return invalid(rowNumber, null, description, "INVALID_DATE:$dateRaw")

        val currencyRaw = cell(mapping.currency)
        val currency = normalizeCurrency(currencyRaw)
        if (currencyRaw.isNotBlank() && currency == null) {
            return invalid(rowNumber, date, description, "UNSUPPORTED_CURRENCY:$currencyRaw")
        }

        val amountResult = parseAmountAndDirection(
            signedAmount = cell(mapping.signedAmount),
            debitAmount = cell(mapping.debitAmount),
            creditAmount = cell(mapping.creditAmount)
        ) ?: return invalid(rowNumber, date, description, "INVALID_OR_MISSING_AMOUNT")

        val reasons = mutableListOf<String>()
        if (currencyRaw.isBlank() && !assumeRubWhenMissing) reasons += "CURRENCY_ASSUMED_RUB"
        reasons += amountResult.second.reasons

        val typeText = cell(mapping.transactionType)
        val fullDescription = listOf(description, typeText).filter(String::isNotBlank).joinToString(" ")
        val normalizedTypeText = OfflineMerchantCatalog.normalize(typeText)
        val typeSaysExpense = listOf(
            "расход", "списание", "покупка", "оплата", "платеж", "снятие",
            "debit", "withdrawal", "purchase", "card payment"
        ).any { normalizedTypeText.contains(OfflineMerchantCatalog.normalize(it)) }
        val typeSaysIncome = listOf(
            "доход", "зачисление", "поступление", "пополнение", "возврат",
            "зарплата", "входящий", "кэшбэк", "кешбэк",
            "income", "deposit", "refund", "salary", "incoming", "cashback"
        ).any { normalizedTypeText.contains(OfflineMerchantCatalog.normalize(it)) }
        val explicitTypeDirection = when {
            typeSaysExpense && !typeSaysIncome -> BankStatementDirection.EXPENSE
            typeSaysIncome && !typeSaysExpense -> BankStatementDirection.INCOME
            else -> null
        }
        val signedAmountRaw = cell(mapping.signedAmount)
        val hasExplicitAmountSign = signedAmountRaw.trim().let { raw ->
            raw.startsWith("-") || raw.startsWith("+") ||
                raw.startsWith("−") || raw.startsWith("–") || raw.startsWith("—") ||
                (raw.startsWith("(") && raw.endsWith(")"))
        }
        val hasSeparateDebitOrCreditValue =
            cell(mapping.debitAmount).isNotBlank() || cell(mapping.creditAmount).isNotBlank()
        val typeIsAmbiguous = typeSaysExpense && typeSaysIncome
        val isAdditionalIncome = listOf(
            "кэшбэк", "кешбэк", "возврат", "проценты", "бонус", "компенсация",
            "возмещение", "cashback", "refund", "interest", "bonus", "reimbursement"
        ).any { cue ->
            normalizedTypeText.contains(OfflineMerchantCatalog.normalize(cue)) ||
                OfflineMerchantCatalog.normalize(fullDescription)
                    .contains(OfflineMerchantCatalog.normalize(cue))
        }
        val typeConflictsWithAmount =
            explicitTypeDirection != null &&
                amountResult.second.direction != explicitTypeDirection
        val direction = when {
            containsTransferCue(fullDescription) -> {
                reasons += "POSSIBLE_TRANSFER_REQUIRES_DIRECTION_REVIEW"
                BankStatementDirection.REVIEW
            }
            amountResult.second.direction == BankStatementDirection.REVIEW ->
                BankStatementDirection.REVIEW
            typeIsAmbiguous -> {
                reasons += "TRANSACTION_TYPE_DIRECTION_AMBIGUOUS"
                BankStatementDirection.REVIEW
            }
            typeConflictsWithAmount && (hasExplicitAmountSign || hasSeparateDebitOrCreditValue) -> {
                reasons += "TRANSACTION_TYPE_CONFLICTS_WITH_AMOUNT_DIRECTION"
                BankStatementDirection.REVIEW
            }
            typeConflictsWithAmount -> requireNotNull(explicitTypeDirection)
            else -> amountResult.second.direction
        }

        val category = if (direction == BankStatementDirection.EXPENSE) {
            suggestCategory(
                bankCategory = cell(mapping.category),
                description = description,
                availableCategories = availableCategories,
                userRules = userRules,
                merchantEntries = merchantEntries
            )
        } else {
            null
        }
        val categorySuggestion = category?.first
        val categorySource = category?.second

        if (direction == BankStatementDirection.EXPENSE && categorySuggestion == null) {
            reasons += "CATEGORY_NOT_RECOGNIZED"
        }

        val status = when {
            direction == BankStatementDirection.REVIEW -> BankStatementRowStatus.NEEDS_REVIEW
            reasons.isNotEmpty() -> BankStatementRowStatus.NEEDS_REVIEW
            direction == BankStatementDirection.EXPENSE && categorySuggestion == null ->
                BankStatementRowStatus.NEEDS_REVIEW
            else -> BankStatementRowStatus.READY
        }

        return BankStatementParsedRow(
            rowNumber = rowNumber,
            dateIso = date,
            description = description,
            amountMinorUnits = amountResult.first.minorUnits,
            secondaryAmountMinorUnits = amountResult.first.secondaryMinorUnits,
            direction = direction,
            currencyCode = currency ?: "RUB",
            categorySuggestion = categorySuggestion,
            categorySource = categorySource,
            isAdditionalIncome = direction == BankStatementDirection.INCOME && isAdditionalIncome,
            status = status,
            reviewReasons = reasons.distinct()
        )
    }

    private fun parseAmountAndDirection(
        signedAmount: String,
        debitAmount: String,
        creditAmount: String
    ): Pair<ParsedMoney, DirectionResult>? {
        val signed = signedAmount.takeIf(String::isNotBlank)?.let(::parseMoney)
        if (signedAmount.isNotBlank() && signed == null) return null

        val debit = debitAmount.takeIf(String::isNotBlank)?.let(::parseMoney)
        val credit = creditAmount.takeIf(String::isNotBlank)?.let(::parseMoney)
        if (debitAmount.isNotBlank() && debit == null) return null
        if (creditAmount.isNotBlank() && credit == null) return null

        val debitValue = debit?.minorUnits?.takeIf { it > 0L }
        val creditValue = credit?.minorUnits?.takeIf { it > 0L }
        if (debitValue != null && creditValue != null) {
            // Separate debit and credit columns are authoritative when both
            // are populated: this row is ambiguous even if a generic Amount
            // column is also present. Never collapse the two values into one.
            return ParsedMoney(
                minorUnits = debitValue,
                isNegative = false,
                secondaryMinorUnits = creditValue
            ) to DirectionResult(
                BankStatementDirection.REVIEW,
                listOf("BOTH_DEBIT_AND_CREDIT_PRESENT")
            )
        }
        if (debitValue != null) {
            val explicitPlus = signedAmount.trim().startsWith("+")
            val conflictsWithSignedAmount = signed != null &&
                (signed.minorUnits != debitValue || explicitPlus)
            if (conflictsWithSignedAmount) {
                return ParsedMoney(debitValue, false) to DirectionResult(
                    BankStatementDirection.REVIEW,
                    listOf("SIGNED_AMOUNT_CONFLICTS_WITH_DEBIT_CREDIT")
                )
            }
            val signConflict = debit?.isNegative == true
            return requireNotNull(debit) to DirectionResult(
                BankStatementDirection.EXPENSE,
                if (signConflict) listOf("DEBIT_COLUMN_HAS_NEGATIVE_SIGN") else emptyList()
            )
        }
        if (creditValue != null) {
            val conflictsWithSignedAmount = signed != null &&
                (signed.minorUnits != creditValue || signed.isNegative)
            if (conflictsWithSignedAmount) {
                return ParsedMoney(creditValue, false) to DirectionResult(
                    BankStatementDirection.REVIEW,
                    listOf("SIGNED_AMOUNT_CONFLICTS_WITH_DEBIT_CREDIT")
                )
            }
            val signConflict = credit?.isNegative == true
            return requireNotNull(credit) to DirectionResult(
                BankStatementDirection.INCOME,
                if (signConflict) listOf("CREDIT_COLUMN_HAS_NEGATIVE_SIGN") else emptyList()
            )
        }
        if (signed != null) {
            return signed to DirectionResult(
                if (signed.isNegative) BankStatementDirection.EXPENSE else BankStatementDirection.INCOME
            )
        }
        return null
    }

    private fun parseMoney(raw: String): ParsedMoney? = runCatching {
        var value = raw.trim()
        if (value.isBlank()) return null

        val parenthesizedNegative = value.startsWith("(") && value.endsWith(")")
        if (parenthesizedNegative) value = value.substring(1, value.length - 1)

        value = value
            .replace("−", "-")
            .replace("–", "-")
            .replace("—", "-")
            .replace("\u00A0", "")
            .replace("\u202F", "")
            .replace(Regex("[\\s'’]"), "")
            .replace("₽", "")
            .replace(Regex("(?i)руб(?:\\.|лей|ля)?"), "")
            .replace(Regex("(?i)RUB|RUR"), "")
            .trim()

        val negative = parenthesizedNegative || value.startsWith("-")
        value = value.removePrefix("-").removePrefix("+")
        require(value.isNotBlank() && value.matches(Regex("[0-9.,]+")))

        val commaCount = value.count { it == ',' }
        val dotCount = value.count { it == '.' }
        val decimalSeparator: Char?
        val groupingSeparator: Char?

        when {
            commaCount > 0 && dotCount > 0 -> {
                decimalSeparator = if (value.lastIndexOf(',') > value.lastIndexOf('.')) ',' else '.'
                groupingSeparator = if (decimalSeparator == ',') '.' else ','
            }
            commaCount > 0 -> {
                val parts = value.split(',')
                decimalSeparator = when {
                    commaCount == 1 && parts.last().length in 1..2 -> ','
                    commaCount > 1 && parts.drop(1).all { it.length == 3 } -> null
                    else -> throw IllegalArgumentException("Ambiguous comma amount")
                }
                groupingSeparator = if (decimalSeparator == null) ',' else null
            }
            dotCount > 0 -> {
                val parts = value.split('.')
                decimalSeparator = when {
                    dotCount == 1 && parts.last().length in 1..2 -> '.'
                    dotCount > 1 && parts.drop(1).all { it.length == 3 } -> null
                    else -> throw IllegalArgumentException("Ambiguous dot amount")
                }
                groupingSeparator = if (decimalSeparator == null) '.' else null
            }
            else -> {
                decimalSeparator = null
                groupingSeparator = null
            }
        }

        var normalized = if (groupingSeparator != null) {
            value.replace(groupingSeparator.toString(), "")
        } else {
            value
        }
        if (decimalSeparator != null) {
            normalized = normalized.replace(decimalSeparator, '.')
        }
        val decimal = BigDecimal(normalized)
        val minorUnits = decimal.movePointRight(2)
            .setScale(0, RoundingMode.UNNECESSARY)
            .longValueExact()
        require(minorUnits > 0L)
        ParsedMoney(minorUnits, negative)
    }.getOrNull()

    private fun parseDate(raw: String): String? {
        val value = raw.trim()
        runCatching { LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE) }
            .getOrNull()?.let { return it.toString() }

        runCatching { LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toLocalDate() }
            .getOrNull()?.let { return it.toString() }

        dateFormatters.forEach { formatter ->
            runCatching { LocalDate.parse(value, formatter) }
                .getOrNull()?.let { return it.toString() }
        }

        val serial = value.toBigDecimalOrNull()
        if (serial != null && serial >= BigDecimal.ONE && serial <= BigDecimal("2958465")) {
            return runCatching {
                LocalDate.of(1899, 12, 30).plusDays(serial.toLong())
            }.getOrNull()?.toString()
        }
        return null
    }

    private fun normalizeCurrency(raw: String): String? {
        if (raw.isBlank()) return "RUB"
        val normalized = raw.trim().uppercase(Locale.ROOT)
            .replace("₽", "RUB")
            .replace("РУБ", "RUB")
            .replace(Regex("[^A-Z]"), "")
        return normalized.takeIf { it == "RUB" || it == "RUR" }?.let { "RUB" }
    }

    private fun containsTransferCue(value: String): Boolean {
        val normalized = OfflineMerchantCatalog.normalize(value)
        return transferCues.any { cue ->
            normalized.contains(OfflineMerchantCatalog.normalize(cue))
        }
    }

    private fun suggestCategory(
        bankCategory: String,
        description: String,
        availableCategories: Collection<String>,
        userRules: List<UserCategoryKeywordRule>,
        merchantEntries: List<OfflineMerchantCatalog.Entry>
    ): Pair<String, BankStatementCategorySource>? {
        // User corrections and conservative history learning take precedence over
        // bank-provided labels, which can be broad or inconsistent for the same merchant.
        val userSuggestion = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = availableCategories,
            userRules = userRules
        )?.takeIf { it.source == CategorySuggestionSource.USER_RULE }
        if (userSuggestion != null) {
            return userSuggestion.categoryName to BankStatementCategorySource.USER_RULE
        }

        val bankCandidate = bankCategory.takeIf(String::isNotBlank)?.let { candidate ->
            availableCategories.firstOrNull { it.equals(candidate, ignoreCase = true) }
        }
        if (bankCandidate != null) {
            return bankCandidate to BankStatementCategorySource.BANK_STATEMENT
        }

        val catalogSuggestion = OfflineMerchantCatalog.findMatch(
            description = description,
            entries = merchantEntries
        )?.categoryName?.let { candidate ->
            availableCategories.firstOrNull { it.equals(candidate, ignoreCase = true) }
        }
        if (catalogSuggestion != null) {
            return catalogSuggestion to BankStatementCategorySource.MERCHANT_CATALOG
        }

        val builtIn = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = availableCategories
        )
        return builtIn?.categoryName?.let { it to BankStatementCategorySource.BUILT_IN }
    }

    private fun invalid(
        rowNumber: Int,
        date: String?,
        description: String,
        reason: String
    ) = BankStatementParsedRow(
        rowNumber = rowNumber,
        dateIso = date,
        description = description,
        amountMinorUnits = null,
        direction = BankStatementDirection.REVIEW,
        currencyCode = null,
        categorySuggestion = null,
        categorySource = null,
        status = BankStatementRowStatus.INVALID,
        reviewReasons = listOf(reason)
    )
}

/**
 * Category is deliberately excluded from the duplicate key: correcting a
 * category must not cause the same bank operation to be imported a second time.
 */
internal object BankStatementDuplicateDetector {
    private data class ExactOperationKey(
        val dateIso: String,
        val normalizedDescription: String,
        val amountMinorUnits: Long,
        val direction: BankStatementDirection
    )

    /**
     * This key intentionally keeps the stored date string untrimmed. The
     * historical ambiguity rule compared dates literally, unlike exact
     * duplicate fingerprints which trim date boundaries.
     */
    private data class DateAmountDirectionKey(
        val dateIso: String,
        val amountMinorUnits: Long,
        val direction: BankStatementDirection
    )

    fun fingerprint(
        dateIso: String,
        description: String,
        amountMinorUnits: Long,
        direction: BankStatementDirection
    ): String {
        require(amountMinorUnits > 0L)
        val canonical = listOf(
            dateIso.trim(),
            OfflineMerchantCatalog.normalize(description),
            amountMinorUnits.toString(),
            direction.name
        ).joinToString("|")
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun classify(
        importedRows: List<BankStatementParsedRow>,
        existingOperations: List<BankStatementExistingOperation>
    ): List<BankStatementParsedRow> {
        // Build two in-memory indexes once. The previous ambiguity check used
        // existingOperations.any { ... } for every imported row, which made a
        // large statement × long ledger comparison quadratic.
        val existingExact = existingOperations.asSequence()
            .filter { it.direction != BankStatementDirection.REVIEW }
            .mapTo(mutableSetOf()) { operation ->
                ExactOperationKey(
                    dateIso = operation.dateIso.trim(),
                    normalizedDescription = OfflineMerchantCatalog.normalize(operation.description),
                    amountMinorUnits = operation.amountMinorUnits,
                    direction = operation.direction
                )
            }
        val existingDateAmountDirection = existingOperations.mapTo(mutableSetOf()) { operation ->
            DateAmountDirectionKey(
                dateIso = operation.dateIso,
                amountMinorUnits = operation.amountMinorUnits,
                direction = operation.direction
            )
        }
        val seenInFile = mutableSetOf<ExactOperationKey>()

        return importedRows.map { row ->
            val date = row.dateIso
            val amount = row.amountMinorUnits
            val direction = row.direction
            if (row.status == BankStatementRowStatus.INVALID ||
                date == null || amount == null || direction == BankStatementDirection.REVIEW
            ) return@map row

            val key = ExactOperationKey(
                dateIso = date.trim(),
                normalizedDescription = OfflineMerchantCatalog.normalize(row.description),
                amountMinorUnits = amount,
                direction = direction
            )
            val dateAmountDirectionKey = DateAmountDirectionKey(
                dateIso = date,
                amountMinorUnits = amount,
                direction = direction
            )
            when {
                key in existingExact -> row.copy(
                    duplicateStatus = BankStatementDuplicateStatus.EXISTING,
                    duplicateReason = "EXACT_MATCH_IN_LEDGER"
                )
                !seenInFile.add(key) -> row.copy(
                    duplicateStatus = BankStatementDuplicateStatus.EXISTING,
                    duplicateReason = "DUPLICATE_IN_FILE"
                )
                dateAmountDirectionKey in existingDateAmountDirection -> row.copy(
                    duplicateStatus = BankStatementDuplicateStatus.AMBIGUOUS,
                    duplicateReason = "SAME_DATE_AMOUNT_AND_DIRECTION"
                )
                else -> row.copy(duplicateStatus = BankStatementDuplicateStatus.NEW)
            }
        }
    }
}
