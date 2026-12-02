package ru.scooblydoon.thunbudget

import java.time.LocalDate

internal enum class QuickEntryKind { EXPENSE, INCOME }

internal data class QuickEntryDraft(
    val kind: QuickEntryKind,
    val title: String,
    val amount: Double,
    val category: String?,
    val date: LocalDate,
    val sourcePhrase: String
)

internal sealed interface QuickEntryInterpretation {
    data class Ready(val draft: QuickEntryDraft) : QuickEntryInterpretation
    data class NeedsClarification(val message: String) : QuickEntryInterpretation
}

/**
 * The widget quick-entry surface accepts only explicit expense/income creation.
 * Analytical or destructive assistant commands are deliberately not executed here.
 */
internal object QuickEntryCommandInterpreter {
    fun interpret(
        phrase: String,
        availableCategories: List<String>,
        today: LocalDate = LocalDate.now(),
        userCategoryAliases: Map<String, String> = emptyMap()
    ): QuickEntryInterpretation {
        if (phrase.isBlank()) {
            return QuickEntryInterpretation.NeedsClarification(
                "Скажи, например: «Добавь расход 1 500 рублей на продукты»."
            )
        }

        val parsed = AssistantLocalParser.parse(
            phrase = phrase,
            availableCategories = availableCategories,
            today = today,
            userCategoryAliases = userCategoryAliases
        ) ?: return QuickEntryInterpretation.NeedsClarification(
            "Не удалось понять команду. Укажи действие, сумму и назначение."
        )

        return when (val validation = AssistantCommandValidator.validate(
            parsed,
            availableCategories,
            today
        )) {
            is AssistantCommandValidation.NeedsClarification ->
                QuickEntryInterpretation.NeedsClarification(validation.reason)
            is AssistantCommandValidation.Rejected ->
                QuickEntryInterpretation.NeedsClarification(validation.reason)
            is AssistantCommandValidation.Valid -> {
                val command = validation.command
                val amount = command.amount
                    ?: return QuickEntryInterpretation.NeedsClarification("Не удалось определить сумму.")
                when (command.intent) {
                    AssistantIntent.ADD_EXPENSE -> {
                        val category = command.category
                            ?: return QuickEntryInterpretation.NeedsClarification("Уточни категорию расхода.")
                        QuickEntryInterpretation.Ready(
                            QuickEntryDraft(
                                kind = QuickEntryKind.EXPENSE,
                                title = command.title?.takeIf { it.isNotBlank() } ?: category,
                                amount = amount,
                                category = category,
                                date = command.date?.let(LocalDate::parse) ?: today,
                                sourcePhrase = phrase.trim()
                            )
                        )
                    }
                    AssistantIntent.ADD_INCOME -> QuickEntryInterpretation.Ready(
                        QuickEntryDraft(
                            kind = QuickEntryKind.INCOME,
                            title = command.title?.takeIf { it.isNotBlank() && it != "Голосовой доход" }
                                ?: "Дополнительный доход",
                            amount = amount,
                            category = null,
                            date = command.date?.let(LocalDate::parse) ?: today,
                            sourcePhrase = phrase.trim()
                        )
                    )
                    else -> QuickEntryInterpretation.NeedsClarification(
                        "В быстром окне можно добавлять расходы и доходы. Для других команд открой полный помощник в приложении."
                    )
                }
            }
        }
    }
}
