package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceIncomeEditRulesTest {
    private val start = "2026-12-09"
    private val end = "2026-12-23"

    private fun entry(
        id: String,
        title: String,
        date: String,
        isLegacyAggregate: Boolean = false,
        isCarryover: Boolean = false,
        isAdditional: Boolean = false
    ) = IncomeEntry(
        id = id,
        title = title,
        amount = 100000.0,
        date = date,
        periodStart = start,
        periodEnd = end,
        isLegacyAggregate = isLegacyAggregate,
        isCarryover = isCarryover,
        isAdditional = isAdditional
    )

    @Test fun candidatesShowOnlyRowsFromSelectedPeriodAndExcludeCarryovers() {
        val rows = listOf(
            entry("salary", "Зарплата", "2026-12-10"),
            entry("bonus", "Премия", "2026-12-18", isAdditional = true),
            entry("legacy", "Перенесённый доход", end, isLegacyAggregate = true),
            entry("carry", "Перенос средств", end, isCarryover = true),
            IncomeEntry(
                id = "other-period",
                title = "Другой период",
                amount = 1000.0,
                date = "2026-11-24",
                periodStart = "2026-11-09",
                periodEnd = "2026-11-23"
            )
        )

        val candidates = VoiceIncomeEditRules.candidates(rows, start, end)

        assertEquals(listOf("legacy", "bonus", "salary"), candidates.map { it.id })
        assertTrue(candidates.first().isLegacyAggregate)
        assertTrue(candidates[1].isAdditional)
        assertFalse(candidates.any { it.isCarryover })
    }

    @Test fun updateChangesTitleAmountAndDateButPreservesLedgerIdentityAndFlags() {
        val original = entry(
            id = "bonus-id",
            title = "Голосовой доход",
            date = "2026-12-15",
            isAdditional = true
        )

        val updated = VoiceIncomeEditRules.updateEntry(
            entry = original,
            title = "  Премия  ",
            amount = 125500.5,
            dateDigits = "20122026"
        )

        requireNotNull(updated)
        assertEquals("bonus-id", updated.id)
        assertEquals("Премия", updated.title)
        assertEquals(125500.5, updated.amount, 0.001)
        assertEquals("2026-12-20", updated.date)
        assertEquals(original.periodStart, updated.periodStart)
        assertEquals(original.periodEnd, updated.periodEnd)
        assertEquals(original.isAdditional, updated.isAdditional)
        assertEquals(original.isLegacyAggregate, updated.isLegacyAggregate)
        assertEquals(original.isCarryover, updated.isCarryover)
    }

    @Test fun rejectsDateOutsideOriginalReportingPeriod() {
        val original = entry("salary", "Зарплата", "2026-12-15")
        assertFalse(VoiceIncomeEditRules.isDateWithinPeriod(original, "08122026"))
        assertFalse(VoiceIncomeEditRules.isDateWithinPeriod(original, "24122026"))
        assertNull(
            VoiceIncomeEditRules.updateEntry(original, "Зарплата", 100000.0, "24122026")
        )
    }

    @Test fun rejectsEmptyTitleInvalidAmountAndCarryoverEdit() {
        val original = entry("salary", "Зарплата", "2026-12-15")
        assertNull(VoiceIncomeEditRules.updateEntry(original, " ", 100000.0, "15122026"))
        assertNull(VoiceIncomeEditRules.updateEntry(original, "Зарплата", 0.0, "15122026"))
        assertNull(VoiceIncomeEditRules.updateEntry(original, "Зарплата", Double.NaN, "15122026"))
        val transfer = entry("transfer", "Перенос средств", end, isCarryover = true)
        assertNull(VoiceIncomeEditRules.updateEntry(transfer, "Перенос", 100.0, "23122026"))
    }
}
