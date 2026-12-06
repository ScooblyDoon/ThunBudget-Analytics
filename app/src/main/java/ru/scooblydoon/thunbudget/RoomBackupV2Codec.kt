package ru.scooblydoon.thunbudget

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

/**
 * Versioned, portable representation of Room-owned budget data.
 *
 * This codec is deliberately separate from the active v1 SharedPreferences
 * backup path. It does not write to Room and does not change restore behavior.
 * The restore coordinator must validate the full document before opening a
 * write transaction, then create a fresh local migration marker rather than
 * treating the source device's marker as proof of this device's migration.
 */
internal data class RoomBackupV2Payload(
    val snapshot: RoomBudgetSnapshot,
    val retainedPreferences: Map<String, Any>,
    val createdAt: String
)

internal object RoomBackupV2Codec {
    const val SCHEMA_VERSION = 2
    const val ROOM_SCHEMA_VERSION = 1

    private const val APP_ID = "ThunBudget"
    private const val MIGRATION_KEY = "shared_preferences_to_room_v1"
    private val sha256Pattern = Regex("^[0-9a-f]{64}$")

    /**
     * Only portable, non-financial preferences remain outside Room.
     * Android permission state, backup folder grants, worker state, and
     * migration/safety snapshots are intentionally never copied.
     */
    private val stringPreferenceKeys = setOf(
        "dashboard_order",
        "navigation_order",
        "assistant_memory_v1",
        "assistant_recognition_aliases_v1",
        "merchant_category_rules_v1"
    )
    private val booleanPreferenceKeys = setOf("dark_theme", "widget_hide_amounts")

    fun encode(
        snapshot: RoomBudgetSnapshot,
        retainedPreferences: Map<String, Any>,
        createdAt: Instant = Instant.now()
    ): String {
        validate(snapshot, retainedPreferences)
        val data = JSONObject()
            .put("expenses", JSONArray().also { array -> snapshot.expenses.forEach { array.put(it.toJson()) } })
            .put("incomeEntries", JSONArray().also { array -> snapshot.incomeEntries.forEach { array.put(it.toJson()) } })
            .put("categories", JSONArray().also { array -> snapshot.categories.forEach { array.put(it.toJson()) } })
            .put("periodCategoryPlans", JSONArray().also { array -> snapshot.periodCategoryPlans.forEach { array.put(it.toJson()) } })
            .put("recurringPayments", JSONArray().also { array -> snapshot.recurringPayments.forEach { array.put(it.toJson()) } })
            .put("recurringPaymentCompletions", JSONArray().also { array -> snapshot.recurringPaymentCompletions.forEach { array.put(it.toJson()) } })
            .put("flexiblePeriods", JSONArray().also { array -> snapshot.flexiblePeriods.forEach { array.put(it.toJson()) } })
            .put("manualCategoryAllocations", JSONArray().also { array -> snapshot.manualCategoryAllocations.forEach { array.put(it.toJson()) } })
            .put("budgetRedistributionTransfers", JSONArray().also { array -> snapshot.budgetRedistributionTransfers.forEach { array.put(it.toJson()) } })
            .put("budgetSettings", snapshot.budgetSettings?.toJson() ?: JSONObject.NULL)
            .put("migrationMarkers", JSONArray().also { array -> snapshot.migrationMarkers.forEach { array.put(it.toJson()) } })
            .put("devicePreferences", JSONObject().also { preferences ->
                retainedPreferences.toSortedMap().forEach { (key, value) -> preferences.put(key, value) }
            })

        val root = JSONObject()
            .put("app", APP_ID)
            .put("schemaVersion", SCHEMA_VERSION)
            .put("roomSchemaVersion", ROOM_SCHEMA_VERSION)
            .put("createdAt", createdAt.toString())
            .put("dataSha256", sha256(canonicalJson(data)))
            .put("data", data)
        return root.toString(2)
    }

    fun decode(json: String): RoomBackupV2Payload {
        require(json.isNotBlank()) { "Резервная копия пуста." }
        val root = JSONObject(json)
        requireKeys(
            root,
            setOf("app", "schemaVersion", "roomSchemaVersion", "createdAt", "dataSha256", "data"),
            "заголовок резервной копии"
        )
        require(string(root, "app") == APP_ID) { "Это не резервная копия ThunBudget." }
        require(integer(root, "schemaVersion") == SCHEMA_VERSION) {
            "Версия резервной копии не поддерживается."
        }
        require(integer(root, "roomSchemaVersion") == ROOM_SCHEMA_VERSION) {
            "Версия структуры Room в резервной копии не поддерживается."
        }
        val createdAt = string(root, "createdAt")
        Instant.parse(createdAt)

        val data = root.getJSONObject("data")
        requireKeys(
            data,
            setOf(
                "expenses",
                "incomeEntries",
                "categories",
                "periodCategoryPlans",
                "recurringPayments",
                "recurringPaymentCompletions",
                "flexiblePeriods",
                "manualCategoryAllocations",
                "budgetRedistributionTransfers",
                "budgetSettings",
                "migrationMarkers",
                "devicePreferences"
            ),
            "данные резервной копии"
        )
        val expectedDigest = string(root, "dataSha256")
        require(sha256Pattern.matches(expectedDigest) && sha256(canonicalJson(data)) == expectedDigest) {
            "Контрольная сумма резервной копии не совпадает."
        }

        val preferencesObject = data.getJSONObject("devicePreferences")
        val preferences = buildMap {
            val keys = preferencesObject.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = preferencesObject.get(key)
                require(isSupportedPreference(key, value)) {
                    "В резервной копии обнаружена неподдерживаемая настройка устройства."
                }
                put(key, value as Any)
            }
        }

        val settingsValue = data.get("budgetSettings")
        val snapshot = RoomBudgetSnapshot(
            expenses = rows(data, "expenses", ::decodeExpense),
            incomeEntries = rows(data, "incomeEntries", ::decodeIncomeEntry),
            categories = rows(data, "categories", ::decodeCategory),
            periodCategoryPlans = rows(data, "periodCategoryPlans", ::decodePeriodCategoryPlan),
            recurringPayments = rows(data, "recurringPayments", ::decodeRecurringPayment),
            recurringPaymentCompletions = rows(data, "recurringPaymentCompletions", ::decodeRecurringPaymentCompletion),
            flexiblePeriods = rows(data, "flexiblePeriods", ::decodeFlexiblePeriod),
            manualCategoryAllocations = rows(data, "manualCategoryAllocations", ::decodeManualCategoryAllocation),
            budgetRedistributionTransfers = rows(data, "budgetRedistributionTransfers", ::decodeBudgetRedistributionTransfer),
            budgetSettings = if (settingsValue === JSONObject.NULL) null else
                decodeBudgetSettings(settingsValue as? JSONObject
                    ?: throw IllegalArgumentException("Настройки бюджета имеют некорректный формат.")),
            migrationMarkers = rows(data, "migrationMarkers", ::decodeMigrationMarker)
        )
        validate(snapshot, preferences)
        return RoomBackupV2Payload(snapshot, preferences, createdAt)
    }

    private fun validate(snapshot: RoomBudgetSnapshot, preferences: Map<String, Any>) {
        require(snapshot.migrationMarkers.size == 1) {
            "Room не содержит единственный подтверждённый маркер миграции."
        }
        val marker = snapshot.migrationMarkers.single()
        require(
            marker.migrationKey == MIGRATION_KEY &&
                sha256Pattern.matches(marker.sourceFingerprint) &&
                marker.completedAtEpochMillis >= 0L
        ) { "Маркер завершённой миграции отсутствует или повреждён." }

        requireUnique(snapshot.expenses.map { it.id }, "расходах")
        snapshot.expenses.forEach {
            require(it.title.isNotBlank() && it.categoryName.isNotBlank() && it.amountMinorUnits > 0L)
            LocalDate.parse(it.dateIso)
        }

        requireUnique(snapshot.incomeEntries.map { it.id }, "доходах")
        snapshot.incomeEntries.forEach {
            require(it.title.isNotBlank() && it.amountMinorUnits > 0L)
            val date = LocalDate.parse(it.dateIso)
            val start = LocalDate.parse(it.periodStartIso)
            val end = LocalDate.parse(it.periodEndIso)
            require(!end.isBefore(start) && !date.isBefore(start) && !date.isAfter(end)) {
                "Дата дохода выходит за границы отчётного периода."
            }
            require(it.linkedExpenseId == null || (it.isCarryover && it.linkedExpenseId > 0L)) {
                "Некорректная связь переноса дохода с расходом."
            }
            require(!(it.isCarryover && it.isAdditional)) {
                "Перенос средств не может одновременно быть дополнительным доходом."
            }
        }
        val expensesById = snapshot.expenses.associateBy { it.id }
        val linkedExpenseIds = mutableSetOf<Long>()
        snapshot.incomeEntries.forEach { income ->
            val linkedExpenseId = income.linkedExpenseId ?: return@forEach
            require(linkedExpenseIds.add(linkedExpenseId)) {
                "Один расход не может быть связан с несколькими записями переноса."
            }
            val expense = expensesById[linkedExpenseId]
                ?: throw IllegalArgumentException(
                    "Для записи переноса «" + income.title + "» не найден связанный расход."
                )
            require(expense.amountMinorUnits == income.amountMinorUnits) {
                "Сумма переноса не совпадает со связанным расходом."
            }
        }

        requireUnique(
            snapshot.categories.map { it.name.trim().lowercase(Locale.ROOT) },
            "категориях"
        )
        require(snapshot.categories.isNotEmpty()) { "В резервной копии отсутствуют категории." }
        snapshot.categories.forEach {
            require(it.name.isNotBlank() && it.percent.isFinite() && it.percent in 0.0..100.0)
            require(it.minimumProtectedRemainingPercent.isFinite() &&
                it.minimumProtectedRemainingPercent in 0.0..95.0)
        }
        require(snapshot.categories.sumOf { it.percent } <= 100.0000001) {
            "Сумма долей категорий в резервной копии превышает 100%."
        }

        val periodPlanKeys = snapshot.periodCategoryPlans.map {
            Triple(
                it.periodStartIso,
                it.periodEndIso,
                it.categoryName.trim().lowercase(Locale.ROOT)
            )
        }
        requireUnique(periodPlanKeys, "планах категорий")
        snapshot.periodCategoryPlans.forEach {
            requireDateRange(it.periodStartIso, it.periodEndIso)
            require(it.categoryName.isNotBlank() && it.percent.isFinite() && it.percent in 0.0..100.0)
        }
        snapshot.periodCategoryPlans
            .groupBy { it.periodStartIso to it.periodEndIso }
            .values
            .forEach { rows ->
                require(rows.sumOf { it.percent } <= 100.0001) {
                    "Исторический план категорий превышает 100%."
                }
            }

        requireUnique(snapshot.recurringPayments.map { it.id }, "регулярных платежах")
        val paymentIds = snapshot.recurringPayments.map { it.id }.toSet()
        snapshot.recurringPayments.forEach {
            require(it.id.isNotBlank() && it.title.isNotBlank() && it.categoryName.isNotBlank())
            require(it.amountMinorUnits > 0L && it.dayOfMonth in 1..31)
        }
        val completionKeys = snapshot.recurringPaymentCompletions.map { it.paymentId to it.yearMonth }
        requireUnique(completionKeys, "подтверждениях регулярных платежей")
        snapshot.recurringPaymentCompletions.forEach {
            require(it.paymentId in paymentIds) { "Подтверждение ссылается на отсутствующий регулярный платёж." }
            YearMonth.parse(it.yearMonth)
        }

        requireUnique(snapshot.flexiblePeriods.map { it.id }, "гибких периодах")
        snapshot.flexiblePeriods.forEach {
            require(it.id.isNotBlank() && it.name.isNotBlank())
            requireDateRange(it.startDateIso, it.endDateIso)
        }
        FlexiblePeriodRules.validateSequence(snapshot.flexiblePeriods.map {
            FlexiblePeriodDefinition(
                id = it.id,
                name = it.name,
                start = LocalDate.parse(it.startDateIso),
                end = LocalDate.parse(it.endDateIso)
            )
        })

        requireUnique(
            snapshot.manualCategoryAllocations.map { it.categoryName.trim().lowercase(Locale.ROOT) },
            "ручных долях категорий"
        )
        snapshot.manualCategoryAllocations.forEach {
            require(it.categoryName.isNotBlank() && it.percent.isFinite() && it.percent in 0.0..100.0)
            require(it.minimumProtectedRemainingPercent.isFinite() &&
                it.minimumProtectedRemainingPercent in 0.0..95.0)
        }
        if (snapshot.budgetSettings?.manualCategoryAllocationSnapshotPresent == false) {
            require(snapshot.manualCategoryAllocations.isEmpty()) {
                "Снимок ручных долей противоречит настройкам бюджета."
            }
        }

        requireUnique(snapshot.budgetRedistributionTransfers.map { it.id }, "перераспределениях бюджета")
        snapshot.budgetRedistributionTransfers.forEach {
            require(it.id.isNotBlank() && it.fromCategoryName.isNotBlank() && it.toCategoryName.isNotBlank())
            require(it.fromCategoryName != it.toCategoryName && it.amountMinorUnits > 0L)
            requireDateRange(it.periodStartIso, it.periodEndIso)
            require(sha256Pattern.matches(it.proposalFingerprint))
            Instant.parse(it.appliedAtIso)
        }

        require(snapshot.budgetSettings != null) {
            "В резервной копии отсутствуют обязательные настройки бюджета."
        }
        validateSettings(snapshot.budgetSettings)
        preferences.forEach { (key, value) ->
            require(isSupportedPreference(key, value)) {
                "Резервная копия содержит неподдерживаемую настройку устройства."
            }
        }
    }

    private fun validateSettings(settings: BudgetSettingsEntity) {
        require(settings.settingsId == BudgetSettingsEntity.SINGLETON_ID)
        settings.baseIncomeMinorUnits?.let { require(it > 0L) }
        settings.savingsGoalPercent?.let { require(it.isFinite() && it in 0.0..100.0) }
        val startDay = settings.reportingFirstStartDay
        val endDay = settings.reportingFirstEndDay
        require((startDay == null && endDay == null) ||
            (startDay != null && endDay != null && startDay in 1..31 && endDay in startDay..31))
        val periodStart = settings.currentPeriodStartIso
        val periodEnd = settings.currentPeriodEndIso
        require((periodStart == null && periodEnd == null) || (periodStart != null && periodEnd != null))
        if (periodStart != null && periodEnd != null) requireDateRange(periodStart, periodEnd)
        settings.selectedReportingPeriod?.let { require(it in -1..1) }
    }

    internal fun capturePortablePreferences(source: Map<String, *>): Map<String, Any> =
        buildMap {
            val portableKeys = portablePreferenceKeys()
            source.forEach { (key, value) ->
                if (key in portableKeys) {
                    require(isSupportedPreference(key, value)) {
                        "Настройка «$key» имеет неподдерживаемый тип. Создание резервной копии остановлено."
                    }
                    put(key, requireNotNull(value))
                }
            }
        }

    internal fun portablePreferenceKeys(): Set<String> =
        stringPreferenceKeys + booleanPreferenceKeys

    internal fun isSupportedPortablePreference(key: String, value: Any?): Boolean =
        isSupportedPreference(key, value)

    private fun isSupportedPreference(key: String, value: Any?): Boolean = when {
        key in stringPreferenceKeys -> value is String
        key in booleanPreferenceKeys -> value is Boolean
        else -> false
    }

    private fun requireDateRange(start: String, end: String) {
        val startDate = LocalDate.parse(start)
        val endDate = LocalDate.parse(end)
        require(!endDate.isBefore(startDate)) { "В резервной копии обнаружен некорректный диапазон дат." }
    }

    private fun <T> requireUnique(values: List<T>, label: String) {
        require(values.distinct().size == values.size) { "В резервной копии есть повторяющиеся записи в $label." }
    }

    private fun <T> rows(
        data: JSONObject,
        key: String,
        decode: (JSONObject) -> T
    ): List<T> {
        val array = data.getJSONArray(key)
        return (0 until array.length()).map { index ->
            decode(array.get(index) as? JSONObject
                ?: throw IllegalArgumentException("Строка «$key» имеет некорректный формат."))
        }
    }

    private fun requireKeys(value: JSONObject, expected: Set<String>, label: String) {
        val actual = mutableSetOf<String>()
        val keys = value.keys()
        while (keys.hasNext()) actual += keys.next()
        require(actual == expected) { "Структура $label не поддерживается или повреждена." }
    }

    private fun string(value: JSONObject, key: String): String =
        value.get(key) as? String
            ?: throw IllegalArgumentException("Поле «$key» должно быть строкой.")

    private fun integer(value: JSONObject, key: String): Int {
        val raw = value.get(key)
        require(raw is Number)
        return try {
            java.math.BigDecimal(raw.toString()).intValueExact()
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException("Поле «$key» должно быть целым числом.", error)
        }
    }

    private fun long(value: JSONObject, key: String): Long {
        val raw = value.get(key)
        require(raw is Number)
        return try { java.math.BigDecimal(raw.toString()).longValueExact() } catch (error: ArithmeticException) {
            throw IllegalArgumentException("Поле «$key» должно быть целым числом.", error)
        }
    }

    private fun double(value: JSONObject, key: String): Double {
        val raw = value.get(key)
        require(raw is Number)
        return raw.toDouble().also { require(it.isFinite()) }
    }

    private fun boolean(value: JSONObject, key: String): Boolean =
        value.get(key) as? Boolean
            ?: throw IllegalArgumentException("Поле «$key» должно быть логическим.")

    private fun nullableLong(value: JSONObject, key: String): Long? =
        if (value.get(key) === JSONObject.NULL) null else long(value, key)

    private fun nullableDouble(value: JSONObject, key: String): Double? =
        if (value.get(key) === JSONObject.NULL) null else double(value, key)

    private fun nullableInt(value: JSONObject, key: String): Int? =
        if (value.get(key) === JSONObject.NULL) null else integer(value, key)

    private fun nullableString(value: JSONObject, key: String): String? =
        if (value.get(key) === JSONObject.NULL) null else string(value, key)

    private fun ExpenseEntity.toJson() = JSONObject()
        .put("id", id).put("title", title).put("categoryName", categoryName)
        .put("amountMinorUnits", amountMinorUnits).put("dateIso", dateIso)

    private fun IncomeEntryEntity.toJson() = JSONObject()
        .put("id", id).put("title", title).put("amountMinorUnits", amountMinorUnits)
        .put("dateIso", dateIso).put("periodStartIso", periodStartIso)
        .put("periodEndIso", periodEndIso).put("isLegacyAggregate", isLegacyAggregate)
        .put("isCarryover", isCarryover).put("isAdditional", isAdditional)
        .put("linkedExpenseId", linkedExpenseId ?: JSONObject.NULL)

    private fun CategoryEntity.toJson() = JSONObject()
        .put("name", name).put("percent", percent)
        .put("protectedFromRedistribution", protectedFromRedistribution ?: JSONObject.NULL)
        .put("priorityCategory", priorityCategory)
        .put("minimumProtectedRemainingPercent", minimumProtectedRemainingPercent)

    private fun PeriodCategoryPlanEntity.toJson() = JSONObject()
        .put("periodStartIso", periodStartIso).put("periodEndIso", periodEndIso)
        .put("categoryName", categoryName).put("percent", percent)

    private fun RecurringPaymentEntity.toJson() = JSONObject()
        .put("id", id).put("title", title).put("amountMinorUnits", amountMinorUnits)
        .put("categoryName", categoryName).put("dayOfMonth", dayOfMonth).put("active", active)

    private fun RecurringPaymentCompletionEntity.toJson() = JSONObject()
        .put("paymentId", paymentId).put("yearMonth", yearMonth)

    private fun FlexiblePeriodEntity.toJson() = JSONObject()
        .put("id", id).put("name", name).put("startDateIso", startDateIso).put("endDateIso", endDateIso)

    private fun ManualCategoryAllocationEntity.toJson() = JSONObject()
        .put("categoryName", categoryName).put("percent", percent)
        .put("protectedFromRedistribution", protectedFromRedistribution ?: JSONObject.NULL)
        .put("priorityCategory", priorityCategory)
        .put("minimumProtectedRemainingPercent", minimumProtectedRemainingPercent)

    private fun BudgetRedistributionTransferEntity.toJson() = JSONObject()
        .put("id", id).put("periodStartIso", periodStartIso).put("periodEndIso", periodEndIso)
        .put("fromCategoryName", fromCategoryName).put("toCategoryName", toCategoryName)
        .put("amountMinorUnits", amountMinorUnits).put("proposalFingerprint", proposalFingerprint)
        .put("appliedAtIso", appliedAtIso)

    private fun BudgetSettingsEntity.toJson() = JSONObject()
        .put("settingsId", settingsId)
        .put("baseIncomeMinorUnits", baseIncomeMinorUnits ?: JSONObject.NULL)
        .put("savingsGoalPercent", savingsGoalPercent ?: JSONObject.NULL)
        .put("reportingFirstStartDay", reportingFirstStartDay ?: JSONObject.NULL)
        .put("reportingFirstEndDay", reportingFirstEndDay ?: JSONObject.NULL)
        .put("currentPeriodStartIso", currentPeriodStartIso ?: JSONObject.NULL)
        .put("currentPeriodEndIso", currentPeriodEndIso ?: JSONObject.NULL)
        .put("selectedReportingPeriod", selectedReportingPeriod ?: JSONObject.NULL)
        .put("autoRedistributionEnabled", autoRedistributionEnabled ?: JSONObject.NULL)
        .put("analyticsAutoAllocationEnabled", analyticsAutoAllocationEnabled ?: JSONObject.NULL)
        .put("manualCategoryAllocationSnapshotPresent", manualCategoryAllocationSnapshotPresent)

    private fun LegacyMigrationMarkerEntity.toJson() = JSONObject()
        .put("migrationKey", migrationKey).put("sourceFingerprint", sourceFingerprint)
        .put("completedAtEpochMillis", completedAtEpochMillis)

    private fun decodeExpense(value: JSONObject): ExpenseEntity {
        requireKeys(value, setOf("id", "title", "categoryName", "amountMinorUnits", "dateIso"), "расхода")
        return ExpenseEntity(long(value, "id"), string(value, "title"), string(value, "categoryName"),
            long(value, "amountMinorUnits"), string(value, "dateIso"))
    }

    private fun decodeIncomeEntry(value: JSONObject): IncomeEntryEntity {
        requireKeys(value, setOf("id", "title", "amountMinorUnits", "dateIso", "periodStartIso", "periodEndIso",
            "isLegacyAggregate", "isCarryover", "isAdditional", "linkedExpenseId"), "дохода")
        return IncomeEntryEntity(string(value, "id"), string(value, "title"), long(value, "amountMinorUnits"),
            string(value, "dateIso"), string(value, "periodStartIso"), string(value, "periodEndIso"),
            boolean(value, "isLegacyAggregate"), boolean(value, "isCarryover"), boolean(value, "isAdditional"),
            nullableLong(value, "linkedExpenseId"))
    }

    private fun decodeCategory(value: JSONObject): CategoryEntity {
        val legacyKeys = setOf("name", "percent", "protectedFromRedistribution")
        val extendedKeys = legacyKeys + setOf("priorityCategory", "minimumProtectedRemainingPercent")
        val actualKeys = value.keys().asSequence().toSet()
        require(actualKeys == legacyKeys || actualKeys == extendedKeys) {
            "Структура категории не поддерживается или повреждена."
        }
        val protected = value.get("protectedFromRedistribution")
        require(protected === JSONObject.NULL || protected is Boolean)
        val priority = if (value.has("priorityCategory")) boolean(value, "priorityCategory") else false
        val minimum = if (value.has("minimumProtectedRemainingPercent"))
            double(value, "minimumProtectedRemainingPercent") else 20.0
        return CategoryEntity(
            string(value, "name"), double(value, "percent"),
            if (protected === JSONObject.NULL) null else protected as Boolean,
            priorityCategory = priority,
            minimumProtectedRemainingPercent = minimum
        )
    }

    private fun decodePeriodCategoryPlan(value: JSONObject): PeriodCategoryPlanEntity {
        requireKeys(value, setOf("periodStartIso", "periodEndIso", "categoryName", "percent"), "плана категорий")
        return PeriodCategoryPlanEntity(string(value, "periodStartIso"), string(value, "periodEndIso"),
            string(value, "categoryName"), double(value, "percent"))
    }

    private fun decodeRecurringPayment(value: JSONObject): RecurringPaymentEntity {
        requireKeys(value, setOf("id", "title", "amountMinorUnits", "categoryName", "dayOfMonth", "active"),
            "регулярного платежа")
        return RecurringPaymentEntity(string(value, "id"), string(value, "title"),
            long(value, "amountMinorUnits"), string(value, "categoryName"), integer(value, "dayOfMonth"),
            boolean(value, "active"))
    }

    private fun decodeRecurringPaymentCompletion(value: JSONObject): RecurringPaymentCompletionEntity {
        requireKeys(value, setOf("paymentId", "yearMonth"), "подтверждения регулярного платежа")
        return RecurringPaymentCompletionEntity(string(value, "paymentId"), string(value, "yearMonth"))
    }

    private fun decodeFlexiblePeriod(value: JSONObject): FlexiblePeriodEntity {
        requireKeys(value, setOf("id", "name", "startDateIso", "endDateIso"), "гибкого периода")
        return FlexiblePeriodEntity(string(value, "id"), string(value, "name"),
            string(value, "startDateIso"), string(value, "endDateIso"))
    }

    private fun decodeManualCategoryAllocation(value: JSONObject): ManualCategoryAllocationEntity {
        val legacyKeys = setOf("categoryName", "percent", "protectedFromRedistribution")
        val extendedKeys = legacyKeys + setOf("priorityCategory", "minimumProtectedRemainingPercent")
        val actualKeys = value.keys().asSequence().toSet()
        require(actualKeys == legacyKeys || actualKeys == extendedKeys) {
            "Структура ручной доли не поддерживается или повреждена."
        }
        val protected = value.get("protectedFromRedistribution")
        require(protected === JSONObject.NULL || protected is Boolean)
        val priority = if (value.has("priorityCategory")) boolean(value, "priorityCategory") else false
        val minimum = if (value.has("minimumProtectedRemainingPercent"))
            double(value, "minimumProtectedRemainingPercent") else 20.0
        return ManualCategoryAllocationEntity(
            string(value, "categoryName"), double(value, "percent"),
            if (protected === JSONObject.NULL) null else protected as Boolean,
            priorityCategory = priority,
            minimumProtectedRemainingPercent = minimum
        )
    }

    private fun decodeBudgetRedistributionTransfer(value: JSONObject): BudgetRedistributionTransferEntity {
        requireKeys(value, setOf("id", "periodStartIso", "periodEndIso", "fromCategoryName", "toCategoryName",
            "amountMinorUnits", "proposalFingerprint", "appliedAtIso"), "перераспределения бюджета")
        return BudgetRedistributionTransferEntity(string(value, "id"), string(value, "periodStartIso"),
            string(value, "periodEndIso"), string(value, "fromCategoryName"), string(value, "toCategoryName"),
            long(value, "amountMinorUnits"), string(value, "proposalFingerprint"), string(value, "appliedAtIso"))
    }

    private fun decodeBudgetSettings(value: JSONObject): BudgetSettingsEntity {
        requireKeys(value, setOf("settingsId", "baseIncomeMinorUnits", "savingsGoalPercent",
            "reportingFirstStartDay", "reportingFirstEndDay", "currentPeriodStartIso", "currentPeriodEndIso",
            "selectedReportingPeriod", "autoRedistributionEnabled", "analyticsAutoAllocationEnabled",
            "manualCategoryAllocationSnapshotPresent"), "настроек бюджета")
        val auto = value.get("autoRedistributionEnabled")
        val analytics = value.get("analyticsAutoAllocationEnabled")
        require(auto === JSONObject.NULL || auto is Boolean)
        require(analytics === JSONObject.NULL || analytics is Boolean)
        return BudgetSettingsEntity(
            settingsId = integer(value, "settingsId"),
            baseIncomeMinorUnits = nullableLong(value, "baseIncomeMinorUnits"),
            savingsGoalPercent = nullableDouble(value, "savingsGoalPercent"),
            reportingFirstStartDay = nullableInt(value, "reportingFirstStartDay"),
            reportingFirstEndDay = nullableInt(value, "reportingFirstEndDay"),
            currentPeriodStartIso = nullableString(value, "currentPeriodStartIso"),
            currentPeriodEndIso = nullableString(value, "currentPeriodEndIso"),
            selectedReportingPeriod = nullableInt(value, "selectedReportingPeriod"),
            autoRedistributionEnabled = if (auto === JSONObject.NULL) null else auto as Boolean,
            analyticsAutoAllocationEnabled = if (analytics === JSONObject.NULL) null else analytics as Boolean,
            manualCategoryAllocationSnapshotPresent = boolean(value, "manualCategoryAllocationSnapshotPresent")
        )
    }

    private fun decodeMigrationMarker(value: JSONObject): LegacyMigrationMarkerEntity {
        requireKeys(value, setOf("migrationKey", "sourceFingerprint", "completedAtEpochMillis"), "маркера миграции")
        return LegacyMigrationMarkerEntity(string(value, "migrationKey"), string(value, "sourceFingerprint"),
            long(value, "completedAtEpochMillis"))
    }

    private fun canonicalJson(value: Any?): String = when {
        value == null || value === JSONObject.NULL -> "null"
        value is JSONObject -> {
            val keys = mutableListOf<String>()
            val iterator = value.keys()
            while (iterator.hasNext()) keys += iterator.next()
            keys.sorted().joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
                JSONObject.quote(key) + ":" + canonicalJson(value.get(key))
            }
        }
        value is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]", separator = ",") {
            canonicalJson(value.get(it))
        }
        value is String -> JSONObject.quote(value)
        value is Boolean -> value.toString()
        // JSONObject's writer can serialize 60.0 as 60. Normalize both
        // in-memory and parsed numeric types through decimal text so a
        // valid encode/decode round trip produces the same digest.
        value is Number -> java.math.BigDecimal(value.toString())
            .stripTrailingZeros()
            .toPlainString()
        else -> throw IllegalArgumentException("Неподдерживаемое значение резервной копии.")
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}
