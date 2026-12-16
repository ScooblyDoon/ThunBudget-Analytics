package ru.scooblydoon.thunbudget

import java.time.LocalDate

/**
 * Rules for editing one canonical income-ledger row from voice confirmation.
 *
 * A transfer/carryover row is excluded because it is paired with an expense
 * in another period. Edits may change descriptive fields and transaction date,
 * but the date must remain inside the row's original reporting period.
 */
internal object VoiceIncomeEditRules {
    fun candidates(
        entries: List<IncomeEntry>,
        periodStart: String,
        periodEnd: String
    ): List<IncomeEntry> = entries
        .filter {
            it.periodStart == periodStart &&
                it.periodEnd == periodEnd &&
                !it.isCarryover
        }
        .sortedWith(
            compareByDescending<IncomeEntry> { it.date }
                .thenByDescending { it.id }
        )

    fun isDateWithinPeriod(entry: IncomeEntry, dateDigits: String): Boolean {
        if (entry.isCarryover) return false
        val date = parseUserDate(dateDigits) ?: return false
        val start = runCatching { LocalDate.parse(entry.periodStart) }.getOrNull() ?: return false
        val end = runCatching { LocalDate.parse(entry.periodEnd) }.getOrNull() ?: return false
        return !end.isBefore(start) && !date.isBefore(start) && !date.isAfter(end)
    }

    fun updateEntry(
        entry: IncomeEntry,
        title: String,
        amount: Double,
        dateDigits: String
    ): IncomeEntry? {
        val safeTitle = title.trim()
        if (entry.isCarryover || safeTitle.isBlank() || !amount.isFinite() || amount <= 0.0) {
            return null
        }
        val date = parseUserDate(dateDigits) ?: return null
        if (!isDateWithinPeriod(entry, dateDigits)) return null
        return entry.copy(
            title = safeTitle,
            amount = amount,
            date = date.toString()
        )
    }
}
