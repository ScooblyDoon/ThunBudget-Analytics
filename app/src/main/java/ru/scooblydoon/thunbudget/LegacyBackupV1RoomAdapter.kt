package ru.scooblydoon.thunbudget

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.Locale

/**
 * Converts a portable v1 SharedPreferences backup into the same validated
 * migration batch used for the initial Room import.
 *
 * The adapter is pure: it never writes SharedPreferences, opens Room, creates
 * migration markers, or applies device permissions. Old period_incomes rows are
 * reconciled against income_entries through IncomeLedgerMigration; they are
 * never imported as a second income ledger.
 */
internal data class LegacyBackupV1RoomPayload(
    val batch: LegacyRoomMigrationBatch,
    val retainedPreferences: Map<String, Any>
)

internal object LegacyBackupV1RoomAdapter {
    private const val APP_ID = "ThunBudget"

    private val retainedPreferenceKeys = setOf(
        "dark_theme",
        "widget_hide_amounts",
        "dashboard_order",
        "navigation_order",
        "assistant_memory_v1",
        "assistant_recognition_aliases_v1"
    )

    fun decode(json: String): LegacyBackupV1RoomPayload {
        require(json.isNotBlank()) { "Резервная копия пуста." }
        val root = JSONObject(json)
        require(string(root, "app") == APP_ID) { "Это не резервная копия ThunBudget." }
        require(exactInt(root.get("schemaVersion"), "schemaVersion") == 1) {
            "Поддерживается только резервная копия ThunBudget v1."
        }
        val data = root.get("data") as? JSONObject
            ?: throw IllegalArgumentException("В резервной копии отсутствуют данные.")

        validateBackupKeys(data)
        require(data.has("expenses") && data.has("categories") &&
            data.has("income") && data.has("savings")) {
            "В резервной копии отсутствуют обязательные данные."
        }

        val expenses = decodeExpenses(requiredString(data, "expenses"))
        val categories = decodeCategories(requiredString(data, "categories"), "категорий")
        val existingIncomeEntries = decodeIncomeEntries(
            optionalString(data, "income_entries") ?: "[]"
        )
        val legacyPeriodIncomes = decodeLegacyPeriodIncomes(
            optionalString(data, "period_incomes") ?: "[]",
            existingIncomeEntries
        )
        val canonicalIncomeEntries = IncomeLedgerMigration.migrate(
            legacy = legacyPeriodIncomes,
            existing = existingIncomeEntries
        )

        val recurringPayments = decodeRecurringPayments(
            optionalString(data, "recurring_payments_v1") ?: "[]"
        )
        val flexiblePeriods = decodeFlexiblePeriods(
            optionalString(data, FlexiblePeriodRepository.KEY) ?: "[]"
        )
        val categoryPlans = decodePeriodCategoryPlans(
            optionalString(data, "reporting_period_category_plans_v1") ?: "[]"
        )
        val manualAllocations = if (data.has("analytics_manual_allocation_snapshot")) {
            decodeCategories(
                requiredString(data, "analytics_manual_allocation_snapshot"),
                "ручного снимка распределения"
            )
        } else {
            null
        }
        val redistributionLedger = BudgetRedistributionLedgerCodec.decode(
            optionalString(data, BudgetStore.REDISTRIBUTION_LEDGER_KEY)
                ?: BudgetRedistributionLedgerCodec.encode(emptyList())
        )

        val monthlyIncome = parseFiniteDouble(
            requiredString(data, "income"),
            "Месячный базовый доход"
        )
        val savingsGoal = parseFiniteDouble(
            requiredString(data, "savings"),
            "Процент цели накоплений"
        )
        require(monthlyIncome > 0.0) { "Месячный базовый доход должен быть положительным." }
        require(savingsGoal in 0.0..100.0) { "Процент накоплений должен быть в диапазоне 0–100." }

        val firstStartDay = parseIntString(
            optionalString(data, "reporting_first_start_day") ?: "9",
            "Первый день отчётного периода"
        )
        val firstEndDay = parseIntString(
            optionalString(data, "reporting_first_end_day") ?: "23",
            "Последний день первой части отчётного периода"
        )
        LegacyRoomMigrationRawValidator.validateReportingPeriodDays(firstStartDay, firstEndDay)

        val settings = LegacyRoomMigrationSettings(
            monthlyIncomeRubles = monthlyIncome,
            savingsGoalPercent = savingsGoal,
            reportingFirstStartDay = firstStartDay,
            reportingFirstEndDay = firstEndDay,
            currentPeriodStartIso = optionalString(data, "period_start"),
            currentPeriodEndIso = optionalString(data, "period_end"),
            selectedReportingPeriod = optionalInt(data, "selected_reporting_period"),
            autoRedistributionEnabled = optionalBoolean(
                data, BudgetStore.AUTO_REDISTRIBUTION_ENABLED_KEY, false
            ),
            analyticsAutoAllocationEnabled = optionalBoolean(data, "analytics_auto_allocation", false),
            // The legacy income mirror has been reconciled in-memory above.
            // No SharedPreferences migration flag is changed by this adapter.
            incomeLedgerMigrationCompleted = true
        )

        val snapshot = LegacyRoomMigrationSnapshot(
            expenses = expenses,
            incomeEntries = canonicalIncomeEntries,
            categories = categories,
            reportingPeriodCategoryPlans = categoryPlans,
            recurringPayments = recurringPayments,
            flexiblePeriods = flexiblePeriods,
            manualCategoryAllocations = manualAllocations,
            budgetRedistributionTransfers = redistributionLedger,
            settings = settings
        )

        return LegacyBackupV1RoomPayload(
            batch = LegacyRoomMigrationMapper.map(snapshot),
            retainedPreferences = retainedPreferences(data)
        )
    }

    /**
     * Converts a validated portable v1 archive into the complete v2 Room
     * document. A local marker is generated for the converted batch; the v2
     * restore repository will replace it with a fresh installation-local marker.
     */
    fun convertToRoomBackupV2(
        json: String,
        createdAt: Instant = Instant.now()
    ): String = encodeToRoomBackupV2(decode(json), createdAt)

    internal fun encodeToRoomBackupV2(
        payload: LegacyBackupV1RoomPayload,
        createdAt: Instant
    ): String {
        val completedAt = createdAt.toEpochMilli()
        require(completedAt >= 0L) { "Время преобразования резервной копии не может быть отрицательным." }
        val batch = payload.batch
        val snapshot = RoomBudgetSnapshot(
            expenses = batch.expenses,
            incomeEntries = batch.incomeEntries,
            categories = batch.categories,
            periodCategoryPlans = batch.periodCategoryPlans,
            recurringPayments = batch.recurringPayments,
            recurringPaymentCompletions = batch.recurringPaymentCompletions,
            flexiblePeriods = batch.flexiblePeriods,
            manualCategoryAllocations = batch.manualCategoryAllocations,
            budgetRedistributionTransfers = batch.budgetRedistributionTransfers,
            budgetSettings = batch.budgetSettings,
            migrationMarkers = listOf(batch.migrationMarker(completedAt))
        )
        return RoomBackupV2Codec.encode(
            snapshot = snapshot,
            retainedPreferences = payload.retainedPreferences,
            createdAt = createdAt
        )
    }

    private fun validateBackupKeys(data: JSONObject) {
        val keys = data.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = data.get(key)
            // This old device-only flag may be present in archives, but it is
            // deliberately ignored and never copied to another installation.
            require(
                BackupKeyPolicy.isSupported(key, value) ||
                    BackupKeyPolicy.isLegacyDeviceOnlyKey(key, value)
            ) {
                "В резервной копии обнаружено неизвестное поле или неподдерживаемый тип: $key."
            }
        }
    }

    private fun retainedPreferences(data: JSONObject): Map<String, Any> = buildMap {
        retainedPreferenceKeys.forEach { key ->
            if (!data.has(key)) return@forEach
            val value = data.get(key)
            when {
                key in setOf("dark_theme", "widget_hide_amounts") -> {
                    put(key, value as? Boolean
                        ?: throw IllegalArgumentException("Настройка «$key» должна быть логической."))
                }
                else -> put(key, value as? String
                    ?: throw IllegalArgumentException("Настройка «$key» должна быть строкой."))
            }
        }
    }

    private fun decodeExpenses(raw: String): List<Expense> {
        val array = JSONArray(raw)
        val ids = mutableSetOf<Long>()
        return (0 until array.length()).map { index ->
            val row = objectRow(array, index, "расхода")
            val id = exactLong(row.get("id"), "expenses[$index].id")
            require(id > 0L && ids.add(id)) {
                "Расход содержит неположительный или повторяющийся идентификатор."
            }
            val title = string(row, "title")
            val category = string(row, "category")
            val amount = number(row, "amount")
            val date = string(row, "date")
            require(title.isNotBlank() && category.isNotBlank())
            require(amount.isFinite() && amount > 0.0)
            LocalDate.parse(date)
            Expense(id, title, category, amount, date)
        }
    }

    private fun decodeIncomeEntries(raw: String): List<IncomeEntry> {
        val rows = objectRows(raw, "income_entries")
        LegacyRoomMigrationRawValidator.validateIncomeEntryRows(rows)
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val row = objectRow(array, index, "дохода")
            val title = string(row, "title")
            IncomeEntry(
                id = string(row, "id"),
                title = title,
                amount = number(row, "amount"),
                date = string(row, "date"),
                periodStart = string(row, "periodStart"),
                periodEnd = string(row, "periodEnd"),
                isLegacyAggregate = optionalBoolean(row, "isLegacyAggregate", false),
                isCarryover = optionalBoolean(row, "isCarryover", false),
                linkedExpenseId = optionalPositiveLong(row, "linkedExpenseId"),
                // Match the established legacy decoder: older voice receipts
                // predate the explicit isAdditional field.
                isAdditional = optionalBoolean(
                    row, "isAdditional",
                    title.equals("Голосовой доход", ignoreCase = true)
                )
            )
        }
    }

    private fun decodeLegacyPeriodIncomes(
        raw: String,
        existingEntries: List<IncomeEntry>
    ): List<LegacyPeriodIncome> {
        val validatedRows = objectRows(raw, "period_incomes")
        LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(validatedRows)
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val row = objectRow(array, index, "сводки доходов")
            val start = string(row, "start")
            val end = string(row, "end")
            val amount = number(row, "amount")
            val additionalFallback = additionalIncomeMinorUnitsForPeriod(existingEntries, start, end)
            LegacyPeriodIncome(
                start = start,
                end = end,
                amount = amount,
                earnedAmount = if (row.has("earnedAmount")) number(row, "earnedAmount") else amount,
                carryoverAmount = if (row.has("carryoverAmount")) number(row, "carryoverAmount") else 0.0,
                additionalAmount = if (row.has("additionalAmount")) {
                    number(row, "additionalAmount")
                } else {
                    Money(additionalFallback).toLegacyRubles()
                }
            )
        }
    }

    private fun decodeCategories(raw: String, label: String): List<BudgetCategory> {
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val row = objectRow(array, index, label)
            BudgetCategory(
                name = string(row, "name"),
                percent = number(row, "percent"),
                protectedFromRedistribution = nullableBoolean(row, "protectedFromRedistribution"),
                priorityCategory = optionalBoolean(row, "priorityCategory", false),
                minimumProtectedRemainingPercent =
                    if (row.has("minimumProtectedRemainingPercent") && !row.isNull("minimumProtectedRemainingPercent"))
                        number(row, "minimumProtectedRemainingPercent")
                    else 20.0
            ).also {
                require(it.minimumProtectedRemainingPercent.isFinite() &&
                    it.minimumProtectedRemainingPercent in 0.0..95.0) {
                    "Защищённый остаток категории в резервной копии должен находиться в диапазоне 0–95%."
                }
            }
        }
    }

    private fun decodeRecurringPayments(raw: String): List<RecurringPayment> {
        val rows = objectRows(raw, "recurring_payments_v1")
        LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(rows)
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val row = objectRow(array, index, "регулярного платежа")
            val completed = if (!row.has("completedMonths") || row.isNull("completedMonths")) {
                JSONArray()
            } else {
                row.get("completedMonths") as? JSONArray
                    ?: throw IllegalArgumentException("completedMonths должен быть массивом.")
            }
            RecurringPayment(
                id = string(row, "id"),
                title = string(row, "title"),
                amount = number(row, "amount"),
                category = string(row, "category"),
                dayOfMonth = exactInt(row.get("dayOfMonth"), "dayOfMonth"),
                active = optionalBoolean(row, "active", true),
                completedMonths = (0 until completed.length()).map { monthIndex ->
                    completed.get(monthIndex) as? String
                        ?: throw IllegalArgumentException("Месяц завершения платежа должен быть строкой.")
                }.toSet()
            )
        }
    }

    private fun decodeFlexiblePeriods(raw: String): List<FlexiblePeriodDefinition> {
        val array = JSONArray(raw)
        val result = (0 until array.length()).map { index ->
            val row = objectRow(array, index, "гибкого периода")
            FlexiblePeriodDefinition(
                id = string(row, "id"),
                name = string(row, "name"),
                start = LocalDate.parse(string(row, "start")),
                end = LocalDate.parse(string(row, "end"))
            )
        }
        return FlexiblePeriodRules.validateSequence(result)
    }

    private fun decodePeriodCategoryPlans(
        raw: String
    ): Map<Pair<String, String>, Map<String, Double>> {
        val array = JSONArray(raw)
        val result = linkedMapOf<Pair<String, String>, Map<String, Double>>()
        for (index in 0 until array.length()) {
            val row = objectRow(array, index, "исторического плана категорий")
            val start = LocalDate.parse(string(row, "start")).toString()
            val end = LocalDate.parse(string(row, "end")).toString()
            require(!LocalDate.parse(end).isBefore(LocalDate.parse(start))) {
                "Исторический план имеет обратный диапазон дат."
            }
            val range = start to end
            require(!result.containsKey(range)) { "Исторический план периода повторяется." }
            val shares = row.get("shares") as? JSONArray
                ?: throw IllegalArgumentException("shares должен быть массивом.")
            val periodShares = linkedMapOf<String, Double>()
            val normalizedNames = mutableSetOf<String>()
            var total = 0.0
            for (shareIndex in 0 until shares.length()) {
                val share = objectRow(shares, shareIndex, "доли исторического плана")
                val name = string(share, "name")
                val percent = number(share, "percent")
                require(name.isNotBlank() &&
                    normalizedNames.add(name.trim().lowercase(Locale.ROOT))) {
                    "Исторический план содержит пустую или повторяющуюся категорию."
                }
                require(percent.isFinite() && percent in 0.0..100.0)
                total += percent
                periodShares[name] = percent
            }
            require(periodShares.isNotEmpty() && total.isFinite() && total <= 100.0001) {
                "Исторический план содержит некорректную сумму долей."
            }
            result[range] = periodShares
        }
        return result
    }

    private fun objectRows(raw: String, label: String): List<Map<String, Any?>> {
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val row = objectRow(array, index, label)
            buildMap {
                val keys = row.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = row.get(key)
                    put(key, jsonValue(value))
                }
            }
        }
    }

    private fun jsonValue(value: Any?): Any? = when {
        value == null || value === JSONObject.NULL -> null
        value is JSONArray -> (0 until value.length()).map { index -> jsonValue(value.get(index)) }
        value is JSONObject -> buildMap<String, Any?> {
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, jsonValue(value.get(key)))
            }
        }
        else -> value
    }

    private fun objectRow(array: JSONArray, index: Int, label: String): JSONObject =
        array.get(index) as? JSONObject
            ?: throw IllegalArgumentException("Строка $label имеет некорректный формат.")

    private fun string(row: JSONObject, key: String): String =
        row.get(key) as? String
            ?: throw IllegalArgumentException("Поле «$key» должно быть строкой.")

    private fun number(row: JSONObject, key: String): Double =
        number(row.get(key), key)

    private fun number(value: Any?, label: String): Double {
        require(value is Number) { "Поле «$label» должно быть числом." }
        return value.toDouble().also {
            require(it.isFinite()) { "Поле «$label» должно быть конечным числом." }
        }
    }

    private fun exactInt(value: Any?, label: String): Int = try {
        BigDecimal((value as? Number)?.toString()
            ?: throw IllegalArgumentException("Поле «$label» должно быть числом."))
            .intValueExact()
    } catch (error: ArithmeticException) {
        throw IllegalArgumentException("Поле «$label» должно быть целым числом.", error)
    }

    private fun exactLong(value: Any?, label: String): Long = try {
        BigDecimal((value as? Number)?.toString()
            ?: throw IllegalArgumentException("Поле «$label» должно быть числом."))
            .longValueExact()
    } catch (error: ArithmeticException) {
        throw IllegalArgumentException("Поле «$label» должно быть целым числом.", error)
    }

    private fun optionalInt(data: JSONObject, key: String): Int? =
        if (!data.has(key)) null else exactInt(data.get(key), key)

    private fun parseIntString(value: String, label: String): Int =
        value.toIntOrNull() ?: throw IllegalArgumentException("$label должен быть целым числом.")

    private fun parseFiniteDouble(value: String, label: String): Double =
        value.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: throw IllegalArgumentException("$label содержит некорректное число.")

    private fun optionalString(data: JSONObject, key: String): String? =
        if (!data.has(key)) null else data.get(key) as? String
            ?: throw IllegalArgumentException("Поле «$key» должно быть строкой.")

    private fun requiredString(data: JSONObject, key: String): String =
        optionalString(data, key)
            ?: throw IllegalArgumentException("В резервной копии отсутствует поле «$key».")

    private fun optionalBoolean(data: JSONObject, key: String, default: Boolean): Boolean =
        if (!data.has(key)) default else data.get(key) as? Boolean
            ?: throw IllegalArgumentException("Поле «$key» должно быть логическим значением.")

    private fun nullableBoolean(row: JSONObject, key: String): Boolean? =
        if (!row.has(key) || row.isNull(key)) null else row.get(key) as? Boolean
            ?: throw IllegalArgumentException("Поле «$key» должно быть логическим значением.")

    private fun optionalPositiveLong(row: JSONObject, key: String): Long? =
        if (!row.has(key) || row.isNull(key)) null else exactLong(row.get(key), key)
            .also { require(it > 0L) { "Поле «$key» должно быть положительным ID." } }
}
