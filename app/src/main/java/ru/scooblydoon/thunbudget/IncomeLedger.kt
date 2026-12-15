package ru.scooblydoon.thunbudget

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

/**
 * A single, dated income operation. Legacy rows are kept visible as one
 * explicitly-labelled aggregate because the old format did not store details.
 */
data class IncomeEntry(
    val id: String,
    val title: String,
    val amount: Double,
    val date: String,
    val periodStart: String,
    val periodEnd: String,
    val isLegacyAggregate: Boolean = false,
    val isCarryover: Boolean = false,
    val linkedExpenseId: Long? = null,
    val isAdditional: Boolean = false
)

internal fun canEditIncomeEntryMetadata(entry: IncomeEntry): Boolean =
    !entry.isLegacyAggregate && !entry.isCarryover

/**
 * Applies edits to one concrete income journal row.
 * Legacy aggregate rows and linked carryovers keep their descriptive fields;
 * only their amounts can be changed. The row stays attached to its original
 * reporting period, so a new date must remain inside that period.
 */
internal fun applyIncomeEntryEdits(
    entry: IncomeEntry,
    title: String,
    amount: Double,
    date: String
): IncomeEntry {
    require(amount.isFinite() && amount > 0.0) { "Сумма дохода должна быть больше нуля." }
    val canEditMetadata = canEditIncomeEntryMetadata(entry)
    val updatedTitle = if (canEditMetadata) title.trim() else entry.title
    val updatedDate = if (canEditMetadata) date else entry.date
    require(updatedTitle.isNotBlank()) { "Название дохода не может быть пустым." }

    val parsedDate = LocalDate.parse(updatedDate)
    val start = LocalDate.parse(entry.periodStart)
    val end = LocalDate.parse(entry.periodEnd)
    require(!end.isBefore(start) && !parsedDate.isBefore(start) && !parsedDate.isAfter(end)) {
        "Дата дохода должна находиться внутри исходного отчётного периода."
    }

    return entry.copy(
        title = updatedTitle,
        amount = amount,
        date = parsedDate.toString()
    )
}

/**
 * Replaces only the regular/base income for one reporting period.
 * Additional one-off receipts and explicitly linked carryover entries are
 * retained so editing the base amount cannot silently delete them.
 */
internal object IncomeLedgerRules {
    fun replacePrimaryIncome(
        entries: List<IncomeEntry>,
        start: String,
        end: String,
        amount: Double
    ): List<IncomeEntry> {
        require(amount.isFinite() && amount >= 0.0)
        val periodStart = LocalDate.parse(start)
        val periodEnd = LocalDate.parse(end)
        require(!periodEnd.isBefore(periodStart))
        val periodEntries = entries.filter { it.periodStart == start && it.periodEnd == end }
        val preserved = periodEntries.filter { it.isCarryover || it.isAdditional }
        val retained = entries.filterNot { it.periodStart == start && it.periodEnd == end }
        val primary = if (amount > 0.0) {
            listOf(
                IncomeEntry(
                    id = "manual-$start-$end",
                    title = "Доход за период",
                    amount = amount,
                    date = end,
                    periodStart = start,
                    periodEnd = end
                )
            )
        } else {
            emptyList()
        }
        return retained + preserved + primary
    }
}

data class LegacyPeriodIncome(
    val start: String,
    val end: String,
    val amount: Double,
    val earnedAmount: Double = amount,
    val carryoverAmount: Double = 0.0,
    /** Additional income is a subset of earnedAmount, not a second total. */
    val additionalAmount: Double = 0.0
)

/**
 * Exact legacy fallback for period summaries created before the explicit
 * additionalAmount mirror field existed. The canonical journal already knows
 * which rows are additional (including the old "Голосовой доход" title
 * fallback applied by IncomeLedgerRepository.decodeEntries()).
 */
internal fun additionalIncomeMinorUnitsForPeriod(
    entries: Iterable<IncomeEntry>,
    periodStart: String,
    periodEnd: String
): Long = entries.asSequence()
    .filter {
        it.periodStart == periodStart &&
            it.periodEnd == periodEnd &&
            it.isAdditional
    }
    .fold(0L) { total, entry ->
        Math.addExact(total, Money.fromLegacyRubles(entry.amount).minorUnits)
    }

object IncomeLedgerMigration {
    fun migrate(
        legacy: List<LegacyPeriodIncome>,
        existing: List<IncomeEntry> = emptyList()
    ): List<IncomeEntry> {
        require(existing.map { it.id }.distinct().size == existing.size) {
            "В каноническом журнале доходов повторяются идентификаторы."
        }

        val result = existing.toMutableList()
        val knownIds = result.mapTo(mutableSetOf()) { it.id }

        fun exactSum(rows: Iterable<IncomeEntry>): Long =
            rows.fold(0L) { total, row ->
                Math.addExact(total, Money.fromLegacyRubles(row.amount).minorUnits)
            }

        val earnedTotals = result.filterNot { it.isCarryover }
            .groupBy { it.periodStart to it.periodEnd }
            .mapValues { (_, rows) -> exactSum(rows) }
            .toMutableMap()
        val carryoverTotals = result.filter { it.isCarryover }
            .groupBy { it.periodStart to it.periodEnd }
            .mapValues { (_, rows) -> exactSum(rows) }
            .toMutableMap()
        val additionalTotals = result.filter { it.isAdditional }
            .groupBy { it.periodStart to it.periodEnd }
            .mapValues { (_, rows) -> exactSum(rows) }
            .toMutableMap()

        val knownPeriods = mutableSetOf<Pair<String, String>>()
        legacy.forEachIndexed { index, row ->
            val start = LocalDate.parse(row.start)
            val end = LocalDate.parse(row.end)
            require(!end.isBefore(start)) { "Некорректный отчётный период." }
            require(knownPeriods.add(row.start to row.end)) {
                "Сводка старых доходов содержит повторяющийся отчётный период."
            }

            val amount = toNonNegativeMinorUnits(row.amount, "Общий доход за период")
            val earned = toNonNegativeMinorUnits(row.earnedAmount, "Заработанный доход за период")
            val carryover = toNonNegativeMinorUnits(row.carryoverAmount, "Перенос средств")
            val additional = toNonNegativeMinorUnits(row.additionalAmount, "Дополнительный доход")

            require(amount == Math.addExact(earned, carryover)) {
                "Общий доход за период не совпадает с заработанным доходом и переносом."
            }
            require(additional <= earned) {
                "Дополнительный доход не может превышать заработанный доход."
            }

            val periodKey = row.start to row.end
            val currentEarned = earnedTotals[periodKey] ?: 0L
            val currentCarryover = carryoverTotals[periodKey] ?: 0L
            var currentAdditional = additionalTotals[periodKey] ?: 0L

            require(currentEarned <= earned) {
                "Канонический журнал содержит больше заработанного дохода, чем старая сводка."
            }
            require(currentCarryover <= carryover) {
                "Канонический журнал содержит больше переноса, чем старая сводка."
            }
            require(currentAdditional <= additional) {
                "Канонический журнал содержит больше дополнительного дохода, чем старая сводка."
            }

            val missingEarned = earned - currentEarned
            val missingCarryover = carryover - currentCarryover
            val missingAdditional = additional - currentAdditional

            // A pre-additional-income version may already have migrated the
            // entire earned total as one legacy aggregate. Reclassify only
            // that explicitly-marked aggregate; never infer that an ordinary
            // salary entry is an additional receipt.
            var reclassifyNeeded = (missingAdditional - missingEarned).coerceAtLeast(0L)
            if (reclassifyNeeded > 0L) {
                val candidates = result.indices
                    .filter { candidateIndex ->
                        val candidate = result[candidateIndex]
                        candidate.periodStart == row.start &&
                            candidate.periodEnd == row.end &&
                            candidate.isLegacyAggregate &&
                            !candidate.isCarryover &&
                            !candidate.isAdditional
                    }
                    .sortedBy { result[it].id }

                candidates.forEach { candidateIndex ->
                    if (reclassifyNeeded == 0L) return@forEach
                    val candidate = result[candidateIndex]
                    val candidateAmount = Money.fromLegacyRubles(candidate.amount).minorUnits
                    val take = minOf(candidateAmount, reclassifyNeeded)
                    if (take == candidateAmount) {
                        // Retain the old ID and all descriptive data.
                        result[candidateIndex] = candidate.copy(
                            title = "Дополнительные поступления старого периода",
                            isAdditional = true
                        )
                    } else {
                        // Keep the remaining base-income part under its old ID
                        // and represent the additional part as a new dated row.
                        result[candidateIndex] = candidate.copy(
                            amount = Money(candidateAmount - take).toLegacyRubles()
                        )
                        val reclassifiedId = "legacy-additional-reclassified-" +
                            UUID.nameUUIDFromBytes(candidate.id.toByteArray(Charsets.UTF_8)).toString()
                        require(knownIds.add(reclassifiedId)) {
                            "ID дополнительной legacy-записи уже занят."
                        }
                        result += IncomeEntry(
                            id = reclassifiedId,
                            title = "Дополнительные поступления старого периода",
                            amount = Money(take).toLegacyRubles(),
                            date = row.end,
                            periodStart = row.start,
                            periodEnd = row.end,
                            isLegacyAggregate = true,
                            isAdditional = true
                        )
                    }
                    currentAdditional = Math.addExact(currentAdditional, take)
                    reclassifyNeeded -= take
                }
                require(reclassifyNeeded == 0L) {
                    "Дополнительный доход не представлен в журнале и не может быть безопасно выделен из обычных записей."
                }
                additionalTotals[periodKey] = currentAdditional
            }

            val remainingAdditional = additional - currentAdditional
            require(remainingAdditional <= missingEarned) {
                "Нельзя выделить дополнительный доход из старой сводки без дублирования уже перенесённых сумм."
            }
            val missingPrimary = missingEarned - remainingAdditional

            if (missingPrimary > 0L) {
                val id = "legacy-${row.start}-${row.end}-$index"
                require(knownIds.add(id)) {
                    "Идентификатор старого основного дохода уже занят другой записью."
                }
                result += IncomeEntry(
                    id = id,
                    title = "Перенесённый доход за период",
                    amount = Money(missingPrimary).toLegacyRubles(),
                    date = row.end,
                    periodStart = row.start,
                    periodEnd = row.end,
                    isLegacyAggregate = true
                )
            }

            if (remainingAdditional > 0L) {
                val id = "legacy-additional-${row.start}-${row.end}-$index"
                require(knownIds.add(id)) {
                    "Идентификатор старого дополнительного дохода уже занят другой записью."
                }
                result += IncomeEntry(
                    id = id,
                    title = "Дополнительные поступления старого периода",
                    amount = Money(remainingAdditional).toLegacyRubles(),
                    date = row.end,
                    periodStart = row.start,
                    periodEnd = row.end,
                    isLegacyAggregate = true,
                    isAdditional = true
                )
            }

            if (missingCarryover > 0L) {
                val id = "legacy-carryover-${row.start}-${row.end}-$index"
                require(knownIds.add(id)) {
                    "Идентификатор старого переноса уже занят другой записью."
                }
                result += IncomeEntry(
                    id = id,
                    title = "Перенос средств за период",
                    amount = Money(missingCarryover).toLegacyRubles(),
                    date = row.end,
                    periodStart = row.start,
                    periodEnd = row.end,
                    isLegacyAggregate = true,
                    isCarryover = true
                )
            }

            require(Math.addExact(currentEarned, missingEarned) == earned) {
                "Не удалось полностью сверить заработанный доход за период."
            }
            require(Math.addExact(currentCarryover, missingCarryover) == carryover) {
                "Не удалось полностью сверить перенос за период."
            }
            require(Math.addExact(currentAdditional, remainingAdditional) == additional) {
                "Не удалось полностью сверить дополнительные поступления за период."
            }

            earnedTotals[periodKey] = earned
            carryoverTotals[periodKey] = carryover
            additionalTotals[periodKey] = additional
        }
        return result
    }

    private fun toNonNegativeMinorUnits(amount: Double, label: String): Long {
        require(amount.isFinite() && amount >= 0.0) { "Некорректная сумма: $label." }
        return Money.fromLegacyRubles(amount).minorUnits
    }
}
/**
 * SharedPreferences-backed ledger. Migration is validated before the single
 * commit; legacy keys are deliberately retained for rollback/old-version safety.
 */
class IncomeLedgerRepository(private val preferences: SharedPreferences) {
    companion object {
        const val ENTRIES_KEY = "income_entries"
        const val MIGRATION_KEY = "income_ledger_migration_v1"
        private const val LEGACY_KEY = "period_incomes"
    }

    fun load(): List<IncomeEntry> = decodeEntries(preferences.getString(ENTRIES_KEY, "[]") ?: "[]")

    private fun strictLegacyNumber(
        item: JSONObject,
        field: String,
        defaultValue: Double?
    ): Double {
        if (!item.has(field)) {
            return defaultValue
                ?: throw IllegalArgumentException("В старой сводке отсутствует сумма «$field».")
        }
        val raw = item.get(field)
        require(raw is Number) { "Поле старой сводки «$field» должно быть числом." }
        val value = raw.toDouble()
        require(value.isFinite()) { "Поле старой сводки «$field» должно быть конечным числом." }
        return value
    }

    fun migrateLegacyIfNeeded(): Boolean {
        if (preferences.getBoolean(MIGRATION_KEY, false)) return true
        return runCatching {
            // Decode the canonical journal first. Older period summaries may
            // predate the additionalAmount mirror field even though their
            // canonical rows already identify voice receipts as additional.
            val currentRaw = preferences.getString(ENTRIES_KEY, "[]") ?: "[]"
            val current = decodeEntries(currentRaw)
            val legacyRaw = preferences.getString(LEGACY_KEY, "[]") ?: "[]"
            val legacyJson = JSONArray(legacyRaw)
            val legacy = (0 until legacyJson.length()).map { index ->
                val item = legacyJson.getJSONObject(index)
                val start = item.getString("start")
                val end = item.getString("end")
                val amount = strictLegacyNumber(item, "amount", null)
                val additionalFallbackMinorUnits =
                    additionalIncomeMinorUnitsForPeriod(current, start, end)
                LegacyPeriodIncome(
                    start = start,
                    end = end,
                    amount = amount,
                    earnedAmount = strictLegacyNumber(item, "earnedAmount", amount),
                    carryoverAmount = strictLegacyNumber(item, "carryoverAmount", 0.0),
                    additionalAmount = strictLegacyNumber(
                        item,
                        "additionalAmount",
                        Money(additionalFallbackMinorUnits).toLegacyRubles()
                    )
                )
            }
            val migrated = IncomeLedgerMigration.migrate(legacy, current)
            val editor = preferences.edit()
                .putString(ENTRIES_KEY, encodeEntries(migrated))
                .putBoolean(MIGRATION_KEY, true)
            require(editor.commit()) { "Не удалось сохранить новый журнал доходов." }
            true
        }.getOrDefault(false)
    }

    fun save(entries: List<IncomeEntry>): Boolean = runCatching {
        validate(entries)
        preferences.edit().putString(ENTRIES_KEY, encodeEntries(entries)).commit()
    }.getOrDefault(false)

    fun add(
        title: String,
        amount: Double,
        date: LocalDate,
        periodStart: LocalDate,
        periodEnd: LocalDate,
        isCarryover: Boolean = false,
        linkedExpenseId: Long? = null,
        isAdditional: Boolean = false
    ): IncomeEntry {
        require(title.isNotBlank())
        require(amount.isFinite() && amount > 0.0)
        require(!periodEnd.isBefore(periodStart))
        // The transaction date is independent from the selected reporting-period association.
        val entry = IncomeEntry(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            amount = amount,
            date = date.toString(),
            periodStart = periodStart.toString(),
            periodEnd = periodEnd.toString(),
            isCarryover = isCarryover,
            linkedExpenseId = linkedExpenseId,
            isAdditional = isAdditional
        )
        check(save(load() + entry)) { "Не удалось сохранить доход." }
        return entry
    }

    fun update(entry: IncomeEntry): Boolean {
        val entries = load()
        if (entries.none { it.id == entry.id }) return false
        return save(entries.map { if (it.id == entry.id) entry else it })
    }

    fun delete(id: String): Boolean {
        val entries = load()
        if (entries.none { it.id == id }) return false
        return save(entries.filterNot { it.id == id })
    }

    fun totalForPeriod(start: String, end: String): Double =
        load().filter { it.periodStart == start && it.periodEnd == end }.sumOf { it.amount }

    private fun validate(entries: List<IncomeEntry>) {
        require(entries.map { it.id }.distinct().size == entries.size) { "Повторяется идентификатор дохода." }
        entries.forEach {
            require(it.id.isNotBlank() && it.title.isNotBlank())
            require(it.amount.isFinite() && it.amount > 0.0)
            require(it.linkedExpenseId == null || (it.isCarryover && it.linkedExpenseId > 0L))
            require(!it.isAdditional || !it.isCarryover) { "Дополнительный доход не может одновременно быть переносом." }
            val date = LocalDate.parse(it.date)
            val start = LocalDate.parse(it.periodStart)
            val end = LocalDate.parse(it.periodEnd)
            require(!end.isBefore(start) && !date.isBefore(start) && !date.isAfter(end))
        }
    }

    private fun decodeEntries(raw: String): List<IncomeEntry> {
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            IncomeEntry(
                id = item.getString("id"),
                title = item.getString("title"),
                amount = item.getDouble("amount"),
                date = item.getString("date"),
                periodStart = item.getString("periodStart"),
                periodEnd = item.getString("periodEnd"),
                isLegacyAggregate = item.optBoolean("isLegacyAggregate", false),
                isCarryover = item.optBoolean("isCarryover", false),
                linkedExpenseId = if (item.has("linkedExpenseId") && !item.isNull("linkedExpenseId")) item.optLong("linkedExpenseId").takeIf { it > 0L } else null,
                // Previous app versions stored one-off assistant receipts as "Голосовой доход"
                // before the explicit additional-income flag existed.
                isAdditional = item.optBoolean(
                    "isAdditional",
                    item.optString("title").equals("Голосовой доход", ignoreCase = true)
                )
            )
        }.also(::validate)
    }

    internal fun encodeForPersistence(entries: List<IncomeEntry>): String =
        encodeEntries(entries)

    private fun encodeEntries(entries: List<IncomeEntry>): String {
        validate(entries)
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject()
                .put("id", entry.id)
                .put("title", entry.title)
                .put("amount", entry.amount)
                .put("date", entry.date)
                .put("periodStart", entry.periodStart)
                .put("periodEnd", entry.periodEnd)
                .put("isLegacyAggregate", entry.isLegacyAggregate)
                .put("isCarryover", entry.isCarryover)
                .put("linkedExpenseId", entry.linkedExpenseId)
                .put("isAdditional", entry.isAdditional))
        }
        return array.toString()
    }
}
