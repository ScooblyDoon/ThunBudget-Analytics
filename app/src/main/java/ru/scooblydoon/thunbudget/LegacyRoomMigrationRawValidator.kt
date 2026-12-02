package ru.scooblydoon.thunbudget

import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

/**
 * Validates raw JSON values before invoking legacy model decoders that have
 * permissive optBoolean/optJSONArray fallbacks for UI compatibility.
 *
 * Migration must not interpret a malformed persisted value as a default and
 * silently lose a flag, recurring completion or linked income relationship.
 */
internal object LegacyRoomMigrationRawValidator {

    fun validateIncomeEntryRows(rows: List<Map<String, Any?>>) {
        val knownIds = mutableSetOf<String>()

        rows.forEachIndexed { index, row ->
            val prefix = "income_entries[$index]"
            val id = requiredString(row, "id", prefix)
            val title = requiredString(row, "title", prefix)
            require(id.isNotBlank() && knownIds.add(id)) {
                "$prefix содержит пустой или повторный ID."
            }
            require(title.isNotBlank()) { "$prefix содержит пустое описание." }
            requirePositiveAmount(row["amount"], "$prefix.amount")

            val date = requiredDate(row, "date", prefix)
            val start = requiredDate(row, "periodStart", prefix)
            val end = requiredDate(row, "periodEnd", prefix)
            require(!end.isBefore(start) && !date.isBefore(start) && !date.isAfter(end)) {
                "$prefix имеет некорректный диапазон отчётного периода."
            }

            val isLegacyAggregate = optionalBoolean(row, "isLegacyAggregate", false, prefix)
            val isCarryover = optionalBoolean(row, "isCarryover", false, prefix)
            val isAdditional = optionalBoolean(
                row,
                "isAdditional",
                title.equals("Голосовой доход", ignoreCase = true),
                prefix
            )
            require(!(isCarryover && isAdditional)) {
                "$prefix не может быть одновременно переносом и дополнительным доходом."
            }

            val linkedExpenseId = optionalPositiveLong(row, "linkedExpenseId", prefix)
            require(linkedExpenseId == null || isCarryover) {
                "$prefix содержит связь с расходом, но не отмечен как перенос."
            }
            // Keep the variable read so that the field is validated even when
            // the legacy aggregate flag itself has no extra semantic rule.
            @Suppress("UNUSED_VARIABLE")
            val validatedLegacyAggregateFlag = isLegacyAggregate
        }
    }

    /**
     * Validates the cross-table relationship between each explicitly linked
     * carryover income row and its transfer expense before accepting a legacy
     * backup or preparing an import.
     */
    fun validateCarryoverLinks(
        expenseRows: List<Map<String, Any?>>,
        incomeRows: List<Map<String, Any?>>
    ) {
        val expenseAmounts = mutableMapOf<Long, Long>()
        expenseRows.forEachIndexed { index, row ->
            val prefix = "expenses[$index]"
            val id = exactLong(row["id"], "$prefix.id")
            require(id > 0L && !expenseAmounts.containsKey(id)) {
                "$prefix содержит неположительный или повторный ID."
            }
            requirePositiveAmount(row["amount"], "$prefix.amount")
            expenseAmounts[id] = Money.fromLegacyRubles(
                decimal(row["amount"], "$prefix.amount").toDouble()
            ).minorUnits
        }

        val linkedExpenseIds = mutableSetOf<Long>()
        incomeRows.forEachIndexed { index, row ->
            val prefix = "income_entries[$index]"
            val linkedExpenseId = optionalPositiveLong(row, "linkedExpenseId", prefix)
                ?: return@forEachIndexed
            require(optionalBoolean(row, "isCarryover", false, prefix)) {
                "$prefix содержит ссылку на расход, но не отмечен как перенос."
            }
            require(linkedExpenseIds.add(linkedExpenseId)) {
                "Один расход не может быть связан с несколькими записями переноса."
            }
            requirePositiveAmount(row["amount"], "$prefix.amount")
            val incomeMinorUnits = Money.fromLegacyRubles(
                decimal(row["amount"], "$prefix.amount").toDouble()
            ).minorUnits
            val expenseMinorUnits = expenseAmounts[linkedExpenseId]
                ?: throw IllegalArgumentException(
                    "$prefix ссылается на отсутствующий расход #$linkedExpenseId."
                )
            require(incomeMinorUnits == expenseMinorUnits) {
                "$prefix не совпадает по сумме со связанным расходом #$linkedExpenseId."
            }
        }
    }

    /**
     * Validates the old period_incomes summary as a reconciliation source.
     * additionalAmount is a subset of earnedAmount; amount is earned plus
     * carryover. This summary is never imported as a second income ledger.
     */
    fun validateLegacyPeriodIncomeRows(rows: List<Map<String, Any?>>) {
        val knownPeriods = mutableSetOf<Pair<String, String>>()

        rows.forEachIndexed { index, row ->
            val prefix = "period_incomes[$index]"
            val start = requiredString(row, "start", prefix)
            val end = requiredString(row, "end", prefix)
            val startDate = try {
                LocalDate.parse(start)
            } catch (error: Exception) {
                throw IllegalArgumentException("$prefix.start содержит некорректную дату.", error)
            }
            val endDate = try {
                LocalDate.parse(end)
            } catch (error: Exception) {
                throw IllegalArgumentException("$prefix.end содержит некорректную дату.", error)
            }
            require(!endDate.isBefore(startDate)) {
                "$prefix содержит обратный диапазон отчётного периода."
            }
            require(knownPeriods.add(start to end)) {
                "$prefix содержит повторяющийся отчётный период."
            }

            val amount = nonNegativeMoney(row["amount"], "$prefix.amount")
            val earned = if (row.containsKey("earnedAmount")) {
                nonNegativeMoney(row["earnedAmount"], "$prefix.earnedAmount")
            } else {
                amount
            }
            val carryover = if (row.containsKey("carryoverAmount")) {
                nonNegativeMoney(row["carryoverAmount"], "$prefix.carryoverAmount")
            } else {
                0L
            }
            val additional = if (row.containsKey("additionalAmount")) {
                nonNegativeMoney(row["additionalAmount"], "$prefix.additionalAmount")
            } else {
                0L
            }

            require(amount == Math.addExact(earned, carryover)) {
                "$prefix.amount не совпадает с earnedAmount + carryoverAmount."
            }
            require(additional <= earned) {
                "$prefix.additionalAmount не может превышать earnedAmount."
            }
        }
    }

    private fun nonNegativeMoney(value: Any?, label: String): Long {
        val decimal = decimal(value, label)
        require(decimal.signum() >= 0) { "$label не может быть отрицательной суммой." }
        return Money.fromLegacyRubles(decimal.toDouble()).minorUnits
    }

    fun validateRecurringPaymentRows(rows: List<Map<String, Any?>>) {
        val knownIds = mutableSetOf<String>()

        rows.forEachIndexed { index, row ->
            val prefix = "recurring_payments_v1[$index]"
            val id = requiredString(row, "id", prefix)
            val title = requiredString(row, "title", prefix)
            val category = requiredString(row, "category", prefix)
            require(id.isNotBlank() && knownIds.add(id)) {
                "$prefix содержит пустой или повторный ID."
            }
            require(title.isNotBlank() && category.isNotBlank()) {
                "$prefix содержит пустое описание или категорию."
            }
            requirePositiveAmount(row["amount"], "$prefix.amount")
            val dayOfMonth = exactLong(row["dayOfMonth"], "$prefix.dayOfMonth")
            require(dayOfMonth in 1L..31L) {
                "$prefix.dayOfMonth должен находиться в диапазоне 1–31."
            }
            optionalBoolean(row, "active", true, prefix)

            val completedMonths: List<*> = if (!row.containsKey("completedMonths")) {
                emptyList<Any?>()
            } else {
                when (val rawMonths = row["completedMonths"]) {
                    null -> emptyList<Any?>()
                    is List<*> -> rawMonths
                    else -> throw IllegalArgumentException(
                        "$prefix.completedMonths должен быть JSON-массивом."
                    )
                }
            }
            val uniqueMonths = mutableSetOf<String>()
            completedMonths.forEach { rawMonth ->
                val month = rawMonth as? String
                    ?: throw IllegalArgumentException(
                        "$prefix.completedMonths содержит значение не строкового типа."
                    )
                require(uniqueMonths.add(month)) {
                    "$prefix.completedMonths содержит повторный месяц."
                }
                require(runCatching { YearMonth.parse(month) }.isSuccess) {
                    "$prefix.completedMonths содержит некорректный месяц."
                }
            }
        }
    }

    fun validateReportingPeriodDays(firstStartDay: Int, firstEndDay: Int) {
        require(firstStartDay in 1..31) {
            "Первый день отчётного периода должен находиться в диапазоне 1–31."
        }
        require(firstEndDay in firstStartDay..31) {
            "Последний день первой части отчётного периода не может быть раньше первого."
        }
    }

    private fun requiredString(
        row: Map<String, Any?>,
        key: String,
        prefix: String
    ): String = row[key] as? String
        ?: throw IllegalArgumentException("$prefix.$key должен быть строкой.")

    private fun requiredDate(
        row: Map<String, Any?>,
        key: String,
        prefix: String
    ): LocalDate {
        val raw = requiredString(row, key, prefix)
        return try {
            LocalDate.parse(raw)
        } catch (error: Exception) {
            throw IllegalArgumentException("$prefix.$key содержит некорректную дату.", error)
        }
    }

    private fun optionalBoolean(
        row: Map<String, Any?>,
        key: String,
        defaultValue: Boolean,
        prefix: String
    ): Boolean {
        if (!row.containsKey(key)) return defaultValue
        return row[key] as? Boolean
            ?: throw IllegalArgumentException("$prefix.$key должен быть логическим значением.")
    }

    private fun optionalPositiveLong(
        row: Map<String, Any?>,
        key: String,
        prefix: String
    ): Long? {
        if (!row.containsKey(key) || row[key] == null) return null
        val value = exactLong(row[key], "$prefix.$key")
        require(value > 0L) { "$prefix.$key должен быть положительным ID." }
        return value
    }

    private fun requirePositiveAmount(value: Any?, label: String) {
        val decimal = decimal(value, label)
        require(decimal.signum() > 0) { "$label должен быть положительной суммой." }
        // Conversion to Money is also a range/kopeck-rounding gate.
        val money = Money.fromLegacyRubles(decimal.toDouble())
        require(money.minorUnits > 0L) {
            "$label после округления до копеек не может быть нулём."
        }
    }

    private fun exactLong(value: Any?, label: String): Long = try {
        decimal(value, label).longValueExact()
    } catch (error: ArithmeticException) {
        throw IllegalArgumentException("$label должен быть целым числом.", error)
    }

    private fun decimal(value: Any?, label: String): BigDecimal {
        require(value is Number) { "$label должен быть числом." }
        return try {
            BigDecimal(value.toString())
        } catch (error: NumberFormatException) {
            throw IllegalArgumentException("$label содержит некорректное число.", error)
        }
    }
}
