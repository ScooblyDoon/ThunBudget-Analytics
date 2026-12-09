package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BankStatementTransactionParserTest {
    private val categories = listOf(
        "Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения",
        "Покупки", "Здоровье", "Накопления", "Прочее"
    )

    @Test
    fun parsesSignedDebitAndCreditIntoPositiveKopecksWithSeparateDirection() {
        val table = BankStatementCsvReader.parse(
            """Дата операции;Описание операции;Сумма операции;Валюта
05.12.2026;Магнит;−1 250,50;RUB
05.12.2026;Зарплата;+85 000,00;RUB"""
        )
        val mapping = BankStatementColumnDetector.detect(table.headers)
        val result = BankStatementTransactionParser.parse(table, mapping, categories)

        assertEquals(2, result.readyCount)
        assertEquals(12_505_0L, result.rows[0].amountMinorUnits)
        assertEquals(BankStatementDirection.EXPENSE, result.rows[0].direction)
        assertEquals("Продукты", result.rows[0].categorySuggestion)
        assertEquals(BankStatementDirection.INCOME, result.rows[1].direction)
        assertEquals(8_500_000L, result.rows[1].amountMinorUnits)
        assertTrue(result.rows[1].canBeImported)
    }

    @Test
    fun parsesDebitAndCreditColumnsAndFlagsRowsWhereBothAreFilled() {
        val table = BankStatementCsvReader.parse(
            """Дата;Описание;Списание;Зачисление;Валюта
05.12.2026;Покупка;125,50;;RUB
05.12.2026;Возврат;;125,50;RUB
05.12.2026;Неоднозначная операция;10,00;10,00;RUB"""
        )
        val result = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            categories
        )

        assertEquals(BankStatementDirection.EXPENSE, result.rows[0].direction)
        assertEquals(BankStatementDirection.INCOME, result.rows[1].direction)
        assertEquals(BankStatementDirection.REVIEW, result.rows[2].direction)
        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, result.rows[2].status)
        assertEquals(1_000L, result.rows[2].amountMinorUnits)
        assertEquals(1_000L, result.rows[2].secondaryAmountMinorUnits)
        assertTrue("BOTH_DEBIT_AND_CREDIT_PRESENT" in result.rows[2].reviewReasons)
        assertFalse(result.rows[2].canBeImported)
    }

    @Test
    fun separateDebitAndCreditColumnsAreNotOverriddenByGenericAmountColumn() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount;Debit;Credit;Currency
2026-12-05;Магнит;100.00;100.00;;RUB
2026-12-05;Зачисление;−50.00;;50.00;RUB
2026-12-05;Неоднозначно;20.00;10.00;10.00;RUB"""
        )
        val rows = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            categories
        ).rows

        assertEquals(BankStatementDirection.EXPENSE, rows[0].direction)
        assertEquals(BankStatementRowStatus.READY, rows[0].status)
        assertEquals(BankStatementDirection.REVIEW, rows[1].direction)
        assertTrue("SIGNED_AMOUNT_CONFLICTS_WITH_DEBIT_CREDIT" in rows[1].reviewReasons)
        assertEquals(BankStatementDirection.REVIEW, rows[2].direction)
        assertEquals(1_000L, rows[2].amountMinorUnits)
        assertEquals(1_000L, rows[2].secondaryAmountMinorUnits)
        assertTrue("BOTH_DEBIT_AND_CREDIT_PRESENT" in rows[2].reviewReasons)
    }

    @Test
    fun keepsHugeDebitAndCreditValuesSeparateWithoutOverflow() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Debit;Credit
2026-12-05;Ambiguous maximum;92233720368547758.07;92233720368547758.07"""
        )
        val row = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows.single()

        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, row.status)
        assertEquals(Long.MAX_VALUE, row.amountMinorUnits)
        assertEquals(Long.MAX_VALUE, row.secondaryAmountMinorUnits)
        assertFalse(row.canBeImported)
    }

    @Test
    fun transactionTypeResolvesUnsignedAbsoluteAmountsButConflictsWithExplicitSignRequireReview() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount;Type;Currency
2026-12-05;Магнит;100.00;Расход;RUB
2026-12-05;Зачисление от работодателя;100.00;Доход;RUB
2026-12-05;Магнит;+100.00;Расход;RUB"""
        )
        val parsed = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            categories
        ).rows

        assertEquals(BankStatementDirection.EXPENSE, parsed[0].direction)
        assertEquals(BankStatementRowStatus.READY, parsed[0].status)
        assertEquals(BankStatementDirection.INCOME, parsed[1].direction)
        assertEquals(BankStatementRowStatus.READY, parsed[1].status)
        assertEquals(BankStatementDirection.REVIEW, parsed[2].direction)
        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, parsed[2].status)
        assertTrue("TRANSACTION_TYPE_CONFLICTS_WITH_AMOUNT_DIRECTION" in parsed[2].reviewReasons)
    }

    @Test
    fun onlyExplicitOneOffIncomeTypesAreMarkedAdditional() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount;Type;Currency
2026-12-05;Заработная плата;1000.00;Доход;RUB
2026-12-05;Кэшбэк по карте;50.00;Кэшбэк;RUB"""
        )
        val rows = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            categories
        ).rows

        assertEquals(BankStatementRowStatus.READY, rows[0].status)
        assertEquals(false, rows[0].isAdditionalIncome)
        assertEquals(BankStatementRowStatus.READY, rows[1].status)
        assertEquals(true, rows[1].isAdditionalIncome)
    }

    @Test
    fun marksTransfersForManualReviewInsteadOfAssumingCashFlowDirection() {
        val table = BankStatementCsvReader.parse(
            """Дата;Описание;Сумма
05.12.2026;Перевод между своими счетами;−5 000,00"""
        )
        val result = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            categories
        )

        assertEquals(BankStatementDirection.REVIEW, result.rows.single().direction)
        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, result.rows.single().status)
        assertTrue(
            "POSSIBLE_TRANSFER_REQUIRES_DIRECTION_REVIEW" in result.rows.single().reviewReasons
        )
    }

    @Test
    fun flagsMissingCurrencyAndRejectsUnsupportedCurrency() {
        val missing = BankStatementCsvReader.parse(
            """Дата;Описание;Сумма
05.12.2026;Магнит;100,00"""
        )
        val missingResult = BankStatementTransactionParser.parse(
            missing, BankStatementColumnDetector.detect(missing.headers), categories
        ).rows.single()
        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, missingResult.status)
        assertTrue("CURRENCY_ASSUMED_RUB" in missingResult.reviewReasons)

        val explicitlyAssumedRub = BankStatementTransactionParser.parse(
            missing,
            BankStatementColumnDetector.detect(missing.headers),
            categories,
            assumeRubWhenMissing = true
        ).rows.single()
        assertEquals(BankStatementRowStatus.READY, explicitlyAssumedRub.status)
        assertFalse("CURRENCY_ASSUMED_RUB" in explicitlyAssumedRub.reviewReasons)

        val usd = BankStatementCsvReader.parse(
            """Date;Description;Amount;Currency
2026-12-05;Coffee;10.00;USD"""
        )
        val usdRow = BankStatementTransactionParser.parse(
            usd, BankStatementColumnDetector.detect(usd.headers), categories
        ).rows.single()
        assertEquals(BankStatementRowStatus.INVALID, usdRow.status)
        assertTrue(usdRow.reviewReasons.single().startsWith("UNSUPPORTED_CURRENCY"))
    }

    @Test
    fun supportsIsoAndExcelSerialDatesAndRejectsInvalidDates() {
        val iso = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Магнит;-10.00"""
        )
        assertEquals(
            "2026-12-05",
            BankStatementTransactionParser.parse(
                iso, BankStatementColumnDetector.detect(iso.headers), categories
            ).rows.single().dateIso
        )

        val serial = BankStatementCsvReader.parse(
            """Date;Description;Amount
46361;Магнит;-10.00"""
        )
        assertEquals(
            "2026-12-05",
            BankStatementTransactionParser.parse(
                serial, BankStatementColumnDetector.detect(serial.headers), categories
            ).rows.single().dateIso
        )

        val invalid = BankStatementCsvReader.parse(
            """Date;Description;Amount
31.02.2026;Магнит;-10.00"""
        )
        assertEquals(
            BankStatementRowStatus.INVALID,
            BankStatementTransactionParser.parse(
                invalid, BankStatementColumnDetector.detect(invalid.headers), categories
            ).rows.single().status
        )
    }

    @Test
    fun doesNotGuessAmbiguousMoneySeparatorsOrLoseMinorUnits() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Exact;0.10
2026-12-05;Ambiguous;1,234"""
        )
        val rows = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows
        assertEquals(10L, rows[0].amountMinorUnits)
        assertEquals(BankStatementRowStatus.INVALID, rows[1].status)
    }

    @Test
    fun userRuleOverridesMerchantAndBuiltInCategory() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Магнит;−100.00"""
        )
        val result = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            categories,
            userRules = listOf(
                UserCategoryKeywordRule(
                    categoryName = "Покупки",
                    keywords = listOf("магнит"),
                    origin = UserCategoryRuleOrigin.MANUAL
                )
            )
        ).rows.single()

        assertEquals("Покупки", result.categorySuggestion)
        assertEquals(BankStatementCategorySource.USER_RULE, result.categorySource)
    }

    @Test
    fun bankCategoryIsPreferredOnlyWhenItExactlyMatchesAnExistingBudgetCategory() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount;Category
2026-12-05;Магнит;−100.00;Продукты"""
        )
        val row = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows.single()
        assertEquals("Продукты", row.categorySuggestion)
        assertEquals(BankStatementCategorySource.BANK_STATEMENT, row.categorySource)
    }

    @Test
    fun previouslyCorrectedMerchantOverridesAValidButConflictingBankCategory() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount;Category;Currency
2026-12-05;Магнит;−100.00;Продукты;RUB"""
        )
        val row = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            categories,
            userRules = listOf(
                UserCategoryKeywordRule(
                    categoryName = "Покупки",
                    keywords = listOf("Магнит"),
                    origin = UserCategoryRuleOrigin.MANUAL
                )
            )
        ).rows.single()

        assertEquals("Покупки", row.categorySuggestion)
        assertEquals(BankStatementCategorySource.USER_RULE, row.categorySource)
        assertEquals(BankStatementRowStatus.READY, row.status)
    }

    @Test
    fun unknownExpenseCategoryStaysInReviewInsteadOfCreatingANewCategory() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Неизвестный получатель;−100.00"""
        )
        val row = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            availableCategories = listOf("Продукты", "Транспорт", "Прочее"),
            merchantEntries = emptyList()
        ).rows.single()
        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, row.status)
        assertNull(row.categorySuggestion)
        assertFalse(row.canBeImported)
    }

    @Test
    fun duplicateKeyExcludesCategoryAndRepeatFileRowsAreIdempotent() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Магнит;−100.00
2026-12-05;Магнит;−100.00"""
        )
        val rows = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows
        val existing = listOf(
            BankStatementExistingOperation(
                dateIso = "2026-12-05",
                description = "Магнит",
                amountMinorUnits = 10_000L,
                direction = BankStatementDirection.EXPENSE
            )
        )
        val classified = BankStatementDuplicateDetector.classify(rows, existing)
        assertTrue(classified.all { it.duplicateStatus == BankStatementDuplicateStatus.EXISTING })
        assertTrue(classified.all { it.duplicateReason == "EXACT_MATCH_IN_LEDGER" })
    }

    @Test
    fun sameDateAmountAndDirectionWithDifferentDescriptionIsAmbiguousNotExisting() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Магнит;−100.00"""
        )
        val rows = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows
        val existing = listOf(
            BankStatementExistingOperation(
                dateIso = "2026-12-05",
                description = "Покупка в магазине",
                amountMinorUnits = 10_000L,
                direction = BankStatementDirection.EXPENSE
            )
        )
        val result = BankStatementDuplicateDetector.classify(rows, existing).single()
        assertEquals(BankStatementDuplicateStatus.AMBIGUOUS, result.duplicateStatus)
    }

    @Test
    fun exactDuplicateUsesTheSameTrimmedAndNormalizedDescriptionAsFingerprint() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Магнит;−100.00"""
        )
        val rows = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows
        val existing = listOf(
            BankStatementExistingOperation(
                dateIso = "2026-12-05",
                description = "  МАГНИТ  ",
                amountMinorUnits = 10_000L,
                direction = BankStatementDirection.EXPENSE
            )
        )

        val result = BankStatementDuplicateDetector.classify(rows, existing).single()

        assertEquals(BankStatementDuplicateStatus.EXISTING, result.duplicateStatus)
        assertEquals("EXACT_MATCH_IN_LEDGER", result.duplicateReason)
    }

    @Test
    fun repeatRowsWithoutLedgerMatchAreClassifiedAsDuplicateInFile() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Магнит;−100.00
2026-12-05;Магнит;−100.00"""
        )
        val rows = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows

        val classified = BankStatementDuplicateDetector.classify(rows, emptyList())

        assertEquals(BankStatementDuplicateStatus.NEW, classified[0].duplicateStatus)
        assertEquals(BankStatementDuplicateStatus.EXISTING, classified[1].duplicateStatus)
        assertEquals("DUPLICATE_IN_FILE", classified[1].duplicateReason)
    }

    @Test
    fun sameDateAndDescriptionButDifferentAmountIsNew() {
        val table = BankStatementCsvReader.parse(
            """Date;Description;Amount
2026-12-05;Магнит;−101.00"""
        )
        val rows = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows
        val existing = listOf(
            BankStatementExistingOperation(
                dateIso = "2026-12-05",
                description = "Магнит",
                amountMinorUnits = 10_000L,
                direction = BankStatementDirection.EXPENSE
            )
        )
        val result = BankStatementDuplicateDetector.classify(rows, existing).single()
        assertEquals(BankStatementDuplicateStatus.NEW, result.duplicateStatus)
    }
}
