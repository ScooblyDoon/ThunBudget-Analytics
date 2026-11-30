package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickEntryCommandInterpreterTest {
    private val today = LocalDate.parse("2026-11-30")
    private val categories = listOf("Продукты", "Транспорт", "Здоровье", "Кафе и развлечения")

    @Test
    fun parsesExpenseCommandIntoEditableDraft() {
        val result = QuickEntryCommandInterpreter.interpret(
            phrase = "Добавь расход 1500 рублей на продукты",
            availableCategories = categories,
            today = today
        )

        assertTrue(result is QuickEntryInterpretation.Ready)
        val draft = (result as QuickEntryInterpretation.Ready).draft
        assertEquals(QuickEntryKind.EXPENSE, draft.kind)
        assertEquals(1_500.0, draft.amount, 0.001)
        assertEquals("Продукты", draft.category)
        assertEquals(today, draft.date)
        assertFalse(draft.title.isBlank())
    }

    @Test
    fun parsesSpokenIncomeThousandsWithoutSavingImmediately() {
        val result = QuickEntryCommandInterpreter.interpret(
            phrase = "Добавь доход 54 тысячи рублей",
            availableCategories = categories,
            today = today
        )

        assertTrue(result is QuickEntryInterpretation.Ready)
        val draft = (result as QuickEntryInterpretation.Ready).draft
        assertEquals(QuickEntryKind.INCOME, draft.kind)
        assertEquals(54_000.0, draft.amount, 0.001)
        assertEquals("Дополнительный доход", draft.title)
        assertEquals(today, draft.date)
        assertEquals(null, draft.category)
    }

    @Test
    fun rejectsAnalyticalCommandsInQuickEntryWindow() {
        val result = QuickEntryCommandInterpreter.interpret(
            phrase = "Сколько осталось до зарплаты?",
            availableCategories = categories,
            today = today
        )

        assertTrue(result is QuickEntryInterpretation.NeedsClarification)
    }

    @Test
    fun asksForClarificationWhenExpenseCategoryIsMissing() {
        val result = QuickEntryCommandInterpreter.interpret(
            phrase = "Добавь расход 1500 рублей",
            availableCategories = categories,
            today = today
        )

        assertTrue(result is QuickEntryInterpretation.NeedsClarification)
    }

    @Test
    fun usesOnlyUserAliasesThatResolveToExistingCategories() {
        val result = QuickEntryCommandInterpreter.interpret(
            phrase = "Добавь расход 700 рублей в кофейне",
            availableCategories = categories,
            today = today,
            userCategoryAliases = mapOf("кофейня" to "Кафе и развлечения")
        )

        assertTrue(result is QuickEntryInterpretation.Ready)
        val draft = (result as QuickEntryInterpretation.Ready).draft
        assertEquals("Кафе и развлечения", draft.category)
        assertEquals(700.0, draft.amount, 0.001)
    }

    @Test
    fun preservesExplicitVoiceDate() {
        val result = QuickEntryCommandInterpreter.interpret(
            phrase = "Добавь расход 500 рублей на продукты вчера",
            availableCategories = categories,
            today = today
        )

        assertTrue(result is QuickEntryInterpretation.Ready)
        assertEquals(today.minusDays(1), (result as QuickEntryInterpretation.Ready).draft.date)
    }
}
