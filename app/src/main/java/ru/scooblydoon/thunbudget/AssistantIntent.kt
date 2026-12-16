package ru.scooblydoon.thunbudget

import java.time.LocalDate

/** A normalized command produced by the local parser or the remote language model. */
enum class AssistantIntent(val wireValue: String, val isMutation: Boolean = false) {
    ADD_EXPENSE("add_expense", true),
    ADD_INCOME("add_income", true),
    QUERY_REMAINING("query_remaining"),
    QUERY_SPENDING("query_spending"),
    QUERY_CATEGORY_SPENDING("query_category_spending"),
    QUERY_OVERSPENDING("query_overspending"),
    QUERY_TOP_CATEGORY_FREQUENCY("query_top_category_frequency"),
    QUERY_TOP_TITLE_FREQUENCY("query_top_title_frequency"),
    QUERY_TOP_SPENDING_DAY("query_top_spending_day"),
    QUERY_TOP_SPENDING_CATEGORY("query_top_spending_category"),
    QUERY_SAVING_RECOMMENDATIONS("query_saving_recommendations"),
    QUERY_MAX_EXPENSE("query_max_expense"),
    QUERY_MIN_EXPENSE("query_min_expense"),
    QUERY_AVERAGE_SPENDING("query_average_spending"),
    QUERY_CHART("query_chart"),
    QUERY_FLEXIBLE_PERIOD_LIST("query_flexible_period_list"),
    QUERY_FLEXIBLE_PERIOD_REPORT("query_flexible_period_report"),
    QUERY_FLEXIBLE_PERIOD_INCOME("query_flexible_period_income"),
    QUERY_FLEXIBLE_PERIOD_CHART("query_flexible_period_chart"),
    QUERY_FLEXIBLE_PERIOD_COMPARE("query_flexible_period_compare"),
    FORECAST("forecast"),
    UPDATE_EXPENSE("update_expense", true),
    UPDATE_INCOME("update_income", true),
    DELETE_EXPENSE("delete_expense", true),
    UNKNOWN("unknown");

    companion object {
        fun fromWireValue(value: String?): AssistantIntent =
            entries.firstOrNull { it.wireValue == value?.trim()?.lowercase() } ?: UNKNOWN
    }
}

data class AssistantCommand(
    val intent: AssistantIntent,
    val amount: Double? = null,
    val category: String? = null,
    val title: String? = null,
    val date: String? = null,
    val periodStart: String? = null,
    val periodEnd: String? = null,
    /** Human-readable selector only, e.g. "last_expense"; never a database ID from the model. */
    val target: String? = null,
    /** Saved human-readable period name; never an internal database ID from a model. */
    val periodName: String? = null,
    /** Optional second saved period name for explicit comparisons. */
    val comparePeriodName: String? = null,
    val confidence: Double = 0.0,
    val missingFields: List<String> = emptyList(),
    val requiresConfirmation: Boolean = intent.isMutation
)

sealed interface AssistantCommandValidation {
    data class Valid(val command: AssistantCommand) : AssistantCommandValidation
    data class NeedsClarification(val reason: String) : AssistantCommandValidation
    data class Rejected(val reason: String) : AssistantCommandValidation
}

object AssistantCommandValidator {
    private const val MIN_CONFIDENCE = 0.65
    private const val MAX_AMOUNT = 100_000_000.0
    private val datePattern = Regex("""\d{4}-\d{2}-\d{2}""")

    fun validate(
        input: AssistantCommand,
        availableCategories: List<String>,
        today: LocalDate = LocalDate.now(),
        availablePeriodNames: List<String> = emptyList()
    ): AssistantCommandValidation {
        if (!input.confidence.isFinite() || input.confidence !in 0.0..1.0) {
            return AssistantCommandValidation.Rejected("Некорректная уверенность интерпретации.")
        }
        if (input.intent == AssistantIntent.UNKNOWN) {
            return AssistantCommandValidation.NeedsClarification("Не удалось определить, что нужно сделать.")
        }
        if (input.confidence < MIN_CONFIDENCE) {
            return AssistantCommandValidation.NeedsClarification("Команда распознана неуверенно. Уточни формулировку.")
        }
        if (input.missingFields.isNotEmpty()) {
            return AssistantCommandValidation.NeedsClarification("Не хватает данных: ${input.missingFields.joinToString()}.")
        }

        val normalizedCategory = input.category?.trim()?.let { requested ->
            availableCategories.firstOrNull { it.equals(requested, ignoreCase = true) }
        }
        if (!input.category.isNullOrBlank() && normalizedCategory == null) {
            return AssistantCommandValidation.NeedsClarification("Категория «${input.category}» не найдена в бюджете.")
        }

        val amountRequired = input.intent in setOf(
            AssistantIntent.ADD_EXPENSE,
            AssistantIntent.ADD_INCOME,
            AssistantIntent.UPDATE_EXPENSE,
            AssistantIntent.UPDATE_INCOME
        )
        if (amountRequired) {
            val amount = input.amount
            if (amount == null || !amount.isFinite() || amount <= 0.0 || amount > MAX_AMOUNT) {
                return AssistantCommandValidation.NeedsClarification("Укажи корректную сумму больше нуля.")
            }
        } else if (input.amount != null && (!input.amount.isFinite() || input.amount < 0.0 || input.amount > MAX_AMOUNT)) {
            return AssistantCommandValidation.Rejected("Сумма выходит за допустимые пределы.")
        }

        if (input.intent == AssistantIntent.ADD_EXPENSE && normalizedCategory == null) {
            return AssistantCommandValidation.NeedsClarification("Уточни категорию расхода.")
        }
        if (input.intent == AssistantIntent.QUERY_CATEGORY_SPENDING && normalizedCategory == null) {
            return AssistantCommandValidation.NeedsClarification("Уточни категорию, расходы по которой нужно показать.")
        }
        if (input.intent in setOf(AssistantIntent.UPDATE_EXPENSE, AssistantIntent.DELETE_EXPENSE)) {
            if (input.target !in setOf("last_expense", "latest_expense")) {
                return AssistantCommandValidation.NeedsClarification("Нужно уточнить, какую именно операцию изменить или удалить.")
            }
        }
        if (input.intent == AssistantIntent.UPDATE_INCOME && input.target != "current_period_income") {
            return AssistantCommandValidation.NeedsClarification("Нужно уточнить, какую запись дохода изменить.")
        }

        val normalizedPeriodName = input.periodName?.trim()?.let { requested ->
            availablePeriodNames.firstOrNull { it.equals(requested, ignoreCase = true) }
        }
        if (input.periodName != null && normalizedPeriodName == null) {
            return AssistantCommandValidation.NeedsClarification("Свободный период «${input.periodName}» не найден.")
        }
        val normalizedComparePeriodName = input.comparePeriodName?.trim()?.let { requested ->
            availablePeriodNames.firstOrNull { it.equals(requested, ignoreCase = true) }
        }
        if (input.comparePeriodName != null && normalizedComparePeriodName == null) {
            return AssistantCommandValidation.NeedsClarification("Период для сравнения «${input.comparePeriodName}» не найден.")
        }

        val normalizedDate = input.date?.let { raw ->
            if (!datePattern.matches(raw)) return AssistantCommandValidation.Rejected("Дата должна быть в формате ГГГГ-ММ-ДД.")
            val parsed = runCatching { LocalDate.parse(raw) }.getOrNull()
                ?: return AssistantCommandValidation.Rejected("Указана несуществующая дата.")
            if (parsed.isAfter(today.plusDays(366))) {
                return AssistantCommandValidation.Rejected("Дата операции слишком далеко в будущем.")
            }
            parsed.toString()
        }

        val start = input.periodStart?.let { parseDate(it) }
        val end = input.periodEnd?.let { parseDate(it) }
        if ((input.periodStart != null && start == null) || (input.periodEnd != null && end == null)) {
            return AssistantCommandValidation.Rejected("Некорректные границы периода.")
        }
        if (start != null && end != null && end.isBefore(start)) {
            return AssistantCommandValidation.Rejected("Дата окончания периода раньше даты начала.")
        }
        if ((input.periodStart == null) != (input.periodEnd == null)) {
            return AssistantCommandValidation.NeedsClarification("Укажи обе границы периода.")
        }

        val safeTitle = input.title?.trim()?.take(80)?.takeIf { it.isNotBlank() }
        val safeTarget = input.target?.trim()?.take(40)
        val command = input.copy(
            category = normalizedCategory,
            title = safeTitle,
            date = normalizedDate,
            periodStart = start?.toString(),
            periodEnd = end?.toString(),
            target = safeTarget,
            periodName = normalizedPeriodName,
            comparePeriodName = normalizedComparePeriodName,
            requiresConfirmation = input.intent.isMutation
        )
        return AssistantCommandValidation.Valid(command)
    }

    private fun parseDate(value: String): LocalDate? {
        if (!datePattern.matches(value)) return null
        return runCatching { LocalDate.parse(value) }.getOrNull()
    }
}
