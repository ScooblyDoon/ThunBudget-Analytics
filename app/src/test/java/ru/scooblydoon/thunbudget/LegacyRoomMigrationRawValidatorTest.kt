package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyRoomMigrationRawValidatorTest {

    private fun incomeRow(
        id: String = "income-1",
        title: String = "Зарплата",
        amount: Any = 1_000.0,
        isLegacyAggregate: Any? = false,
        isCarryover: Any? = false,
        isAdditional: Any? = false,
        linkedExpenseId: Any? = null,
        includeFlags: Boolean = true
    ): Map<String, Any?> = buildMap {
        put("id", id)
        put("title", title)
        put("amount", amount)
        put("date", "2026-11-20")
        put("periodStart", "2026-11-09")
        put("periodEnd", "2026-11-23")
        if (includeFlags) {
            put("isLegacyAggregate", isLegacyAggregate)
            put("isCarryover", isCarryover)
            put("isAdditional", isAdditional)
        }
        if (linkedExpenseId != null) put("linkedExpenseId", linkedExpenseId)
    }


    private fun expenseRow(
        id: Any = 301L,
        amount: Any = 1_000.0
    ): Map<String, Any?> = mapOf(
        "id" to id,
        "title" to "Перенос средств",
        "category" to "Перенос средств",
        "amount" to amount,
        "date" to "2026-11-20"
    )

    private fun legacyPeriodRow(
        amount: Any = 1_000.0,
        earnedAmount: Any? = 800.0,
        carryoverAmount: Any? = 200.0,
        additionalAmount: Any? = 150.0,
        includeEarned: Boolean = true,
        includeCarryover: Boolean = true,
        includeAdditional: Boolean = true
    ): Map<String, Any?> = buildMap {
        put("start", "2026-11-09")
        put("end", "2026-11-23")
        put("amount", amount)
        if (includeEarned) put("earnedAmount", earnedAmount)
        if (includeCarryover) put("carryoverAmount", carryoverAmount)
        if (includeAdditional) put("additionalAmount", additionalAmount)
    }

    @Test
    fun acceptsOnlyCarryoverLinksThatResolveToTheSameExpenseAmount() {
        LegacyRoomMigrationRawValidator.validateCarryoverLinks(
            expenseRows = listOf(expenseRow()),
            incomeRows = listOf(incomeRow(isCarryover = true, linkedExpenseId = 301L))
        )
    }

    @Test
    fun rejectsCarryoverLinksWithMissingExpenseMismatchedAmountOrDuplicateTarget() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateCarryoverLinks(
                expenseRows = listOf(expenseRow()),
                incomeRows = listOf(incomeRow(isCarryover = true, linkedExpenseId = 999L))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateCarryoverLinks(
                expenseRows = listOf(expenseRow(amount = 1_000.01)),
                incomeRows = listOf(incomeRow(isCarryover = true, linkedExpenseId = 301L))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateCarryoverLinks(
                expenseRows = listOf(expenseRow()),
                incomeRows = listOf(
                    incomeRow(id = "one", isCarryover = true, linkedExpenseId = 301L),
                    incomeRow(id = "two", isCarryover = true, linkedExpenseId = 301L)
                )
            )
        }
    }

    @Test
    fun rejectsLinkedExpenseOnAnIncomeThatIsNotCarryover() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateCarryoverLinks(
                expenseRows = listOf(expenseRow()),
                incomeRows = listOf(incomeRow(linkedExpenseId = 301L))
            )
        }
    }

    @Test
    fun acceptsLegacyAdditionalIncomeAsSubsetOfEarnedIncome() {
        LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
            listOf(legacyPeriodRow())
        )
    }

    @Test
    fun acceptsOlderLegacySummaryWithoutAdditionalIncomeField() {
        LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
            listOf(
                legacyPeriodRow(
                    amount = 1000.0,
                    earnedAmount = null,
                    carryoverAmount = null,
                    additionalAmount = null,
                    includeEarned = false,
                    includeCarryover = false,
                    includeAdditional = false
                )
            )
        )
    }

    @Test
    fun rejectsAdditionalIncomeThatExceedsEarnedIncome() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
                listOf(legacyPeriodRow(additionalAmount = 800.01))
            )
        }
    }

    @Test
    fun rejectsStringOrNullAdditionalIncomeInsteadOfTreatingItAsZero() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
                listOf(legacyPeriodRow(additionalAmount = "150"))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
                listOf(legacyPeriodRow(additionalAmount = null))
            )
        }
    }

    @Test
    fun rejectsLegacyPeriodTotalThatDiffersFromEarnedPlusCarryover() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
                listOf(legacyPeriodRow(amount = 999.0))
            )
        }
    }

    @Test
    fun rejectsDuplicateLegacyPeriodSummaries() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
                listOf(legacyPeriodRow(), legacyPeriodRow())
            )
        }
    }

    private fun recurringRow(
        id: String = "payment-1",
        active: Any? = true,
        completedMonths: Any? = listOf("2026-10", "2026-11"),
        includeActive: Boolean = true,
        includeCompletedMonths: Boolean = true
    ): Map<String, Any?> = buildMap {
        put("id", id)
        put("title", "Аренда")
        put("category", "Жильё")
        put("amount", 25_000.0)
        put("dayOfMonth", 10)
        if (includeActive) put("active", active)
        if (includeCompletedMonths) put("completedMonths", completedMonths)
    }

    @Test
    fun acceptsValidIncomeRowsAndLegacyAdditionalIncomeFallback() {
        LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
            listOf(
                incomeRow(),
                incomeRow(
                    id = "voice-income",
                    title = "Голосовой доход",
                    includeFlags = false
                )
            )
        )
    }

    @Test
    fun rejectsStringAndNullInsteadOfBooleanForPersistedIncomeFlags() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(isCarryover = "true"))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(isLegacyAggregate = null))
            )
        }
    }

    @Test
    fun rejectsStringLinkedExpenseIdAndLinkOnNonCarryoverIncome() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(isCarryover = true, linkedExpenseId = "301"))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(linkedExpenseId = 301L))
            )
        }
    }

    @Test
    fun rejectsIncomeRowsWithConflictingFlagsDuplicateIdsOrOutsidePeriodDates() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(isCarryover = true, isAdditional = true))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(id = "same"), incomeRow(id = "same"))
            )
        }
        val invalidDate = incomeRow("date")
            .toMutableMap()
            .apply { put("date", "2026-11-24") }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(listOf(invalidDate))
        }
    }

    @Test
    fun rejectsInvalidIncomeAmountTypesAndSubKopeckValues() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(amount = "1000"))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(
                listOf(incomeRow(amount = 0.001))
            )
        }
    }

    @Test
    fun acceptsValidRecurringPaymentsWithMissingOptionalLegacyFields() {
        LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(
            listOf(recurringRow(includeActive = false, includeCompletedMonths = false))
        )
    }

    @Test
    fun rejectsRecurringActiveFlagAndCompletedMonthsFallbackTypes() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(
                listOf(recurringRow(active = "true"))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(
                listOf(recurringRow(completedMonths = "2026-11"))
            )
        }
    }

    @Test
    fun rejectsDuplicateOrInvalidCompletedMonthsAndDuplicatePaymentIds() {
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(
                listOf(recurringRow(completedMonths = listOf("2026-11", "2026-11")))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(
                listOf(recurringRow(completedMonths = listOf("November 2026")))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(
                listOf(recurringRow(id = "same"), recurringRow(id = "same"))
            )
        }
    }

    @Test
    fun validatesConfiguredReportingPeriodDaysWithoutClamping() {
        LegacyRoomMigrationRawValidator.validateReportingPeriodDays(9, 23)
        LegacyRoomMigrationRawValidator.validateReportingPeriodDays(1, 31)

        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateReportingPeriodDays(0, 23)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyRoomMigrationRawValidator.validateReportingPeriodDays(9, 8)
        }
    }
}
