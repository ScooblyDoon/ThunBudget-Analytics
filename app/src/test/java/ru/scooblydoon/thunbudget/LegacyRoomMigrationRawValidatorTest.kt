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
            isLegacyAggregate?.let { put("isLegacyAggregate", it) }
            isCarryover?.let { put("isCarryover", it) }
            isAdditional?.let { put("isAdditional", it) }
        }
        if (linkedExpenseId != null) put("linkedExpenseId", linkedExpenseId)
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
