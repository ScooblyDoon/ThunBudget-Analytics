package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomeEntryEditRulesTest {
    private fun entry(
        isLegacyAggregate: Boolean = false,
        isCarryover: Boolean = false,
        isAdditional: Boolean = false,
        linkedExpenseId: Long? = null
    ) = IncomeEntry(
        id = "income-1",
        title = "Зарплата",
        amount = 100000.0,
        date = "2026-12-15",
        periodStart = "2026-12-09",
        periodEnd = "2026-12-23",
        isLegacyAggregate = isLegacyAggregate,
        isCarryover = isCarryover,
        linkedExpenseId = linkedExpenseId,
        isAdditional = isAdditional
    )

    @Test fun regularAndAdditionalEntriesAllowEditingTitleAndDate() {
        assertTrue(canEditIncomeEntryMetadata(entry()))
        assertTrue(canEditIncomeEntryMetadata(entry(isAdditional = true)))
    }

    @Test fun legacyAggregateAndCarryoverMetadataRemainProtected() {
        assertFalse(canEditIncomeEntryMetadata(entry(isLegacyAggregate = true)))
        assertFalse(canEditIncomeEntryMetadata(entry(isCarryover = true, linkedExpenseId = 42L)))
    }

    @Test fun regularEntryCanChangeTitleAmountAndDateWithinItsPeriod() {
        val updated = applyIncomeEntryEdits(
            entry(),
            title = "Аванс",
            amount = 45000.0,
            date = "2026-12-18"
        )
        assertEquals("Аванс", updated.title)
        assertEquals(45000.0, updated.amount, 0.001)
        assertEquals("2026-12-18", updated.date)
        assertEquals("2026-12-09", updated.periodStart)
        assertEquals("2026-12-23", updated.periodEnd)
    }

    @Test fun additionalIncomeKeepsItsAdditionalFlagWhenEdited() {
        val updated = applyIncomeEntryEdits(
            entry(isAdditional = true),
            title = "Премия",
            amount = 12000.0,
            date = "2026-12-20"
        )
        assertTrue(updated.isAdditional)
        assertEquals("Премия", updated.title)
        assertEquals("2026-12-20", updated.date)
    }

    @Test fun legacyAggregateKeepsTitleAndDateAndOnlyChangesAmount() {
        val updated = applyIncomeEntryEdits(
            entry(isLegacyAggregate = true),
            title = "Вымышленное название",
            amount = 90000.0,
            date = "2027-01-01"
        )
        assertEquals("Зарплата", updated.title)
        assertEquals("2026-12-15", updated.date)
        assertEquals(90000.0, updated.amount, 0.001)
        assertTrue(updated.isLegacyAggregate)
    }

    @Test fun carryoverKeepsLinkAndMetadataWhenAmountChanges() {
        val updated = applyIncomeEntryEdits(
            entry(isCarryover = true, linkedExpenseId = 42L),
            title = "Другое",
            amount = 5000.0,
            date = "2027-01-01"
        )
        assertEquals("Зарплата", updated.title)
        assertEquals("2026-12-15", updated.date)
        assertEquals(42L, updated.linkedExpenseId)
        assertTrue(updated.isCarryover)
    }

    @Test(expected = IllegalArgumentException::class)
    fun regularEntryCannotMoveOutsideItsOriginalReportingPeriod() {
        applyIncomeEntryEdits(
            entry(),
            title = "Зарплата",
            amount = 100000.0,
            date = "2026-12-24"
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankIncomeTitleIsRejected() {
        applyIncomeEntryEdits(
            entry(),
            title = "   ",
            amount = 100000.0,
            date = "2026-12-15"
        )
    }
}
