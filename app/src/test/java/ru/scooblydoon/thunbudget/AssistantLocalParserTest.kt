package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class AssistantLocalParserTest {
    private val categories = listOf("Продукты", "Транспорт", "Жильё и ЖКХ")
    private val today = LocalDate.parse("2026-11-19")

    @Test fun parsesLargeSpokenAmountAndKeepsMerchantOutOfAmountText() {
        val command = AssistantLocalParser.parse(
            "Добавь расход пятьдесят четыре тысячи рублей в Пятёрочке на продукты",
            categories,
            today
        )
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals(54000.0, command?.amount)
        assertEquals("Продукты", command?.category)
        assertEquals("Пятерочке", command?.title)
    }

    @Test fun recoversMisheardAddCommandAndMagnetMerchant() {
        val command = AssistantLocalParser.parse(
            "Доброе расход 1.500 руб Клим магнит",
            categories,
            today
        )
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals(1500.0, command?.amount ?: 0.0, 0.001)
        assertEquals("Продукты", command?.category)
        assertEquals("Магнит", command?.title)
    }

    @Test fun merchantNameWithoutAmountDoesNotCreateAnExpense() {
        assertNull(AssistantLocalParser.parse("Клим магнит", categories, today))
    }

    @Test fun parsesRemainingQuery() {
        val command = AssistantLocalParser.parse("Сколько у меня осталось денег до зарплаты?", categories, today)
        assertEquals(AssistantIntent.QUERY_REMAINING, command?.intent)
    }

    @Test fun parsesCategorySpendingForCurrentMonth() {
        val command = AssistantLocalParser.parse("Сколько я потратил на продукты в этом месяце?", categories, today)
        assertEquals(AssistantIntent.QUERY_CATEGORY_SPENDING, command?.intent)
        assertEquals("Продукты", command?.category)
        assertEquals("2026-11-01", command?.periodStart)
        assertEquals("2026-11-19", command?.periodEnd)
    }

    @Test fun parsesYesterdayExpenseWithWordsAmount() {
        val command = AssistantLocalParser.parse("Вчера потратил две тысячи на продукты", categories, today)
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals(2000.0, command?.amount)
        assertEquals("Продукты", command?.category)
        assertEquals("2026-11-18", command?.date)
    }

    @Test fun parsesOverspendingQuery() {
        val command = AssistantLocalParser.parse("Покажи, где я превысил бюджет", categories, today)
        assertEquals(AssistantIntent.QUERY_OVERSPENDING, command?.intent)
    }

    @Test fun parsesDailyForecast() {
        val command = AssistantLocalParser.parse("Если буду тратить по тысяче рублей в день, сколько останется к зарплате?", categories, today)
        assertEquals(AssistantIntent.FORECAST, command?.intent)
        assertEquals(1000.0, command?.amount)
    }

    @Test fun parsesYesterdayCategoryQuery() {
        val command = AssistantLocalParser.parse("Сколько потратил на продукты вчера?", categories, today)
        assertEquals(AssistantIntent.QUERY_CATEGORY_SPENDING, command?.intent)
        assertEquals("2026-11-18", command?.periodStart)
        assertEquals("2026-11-18", command?.periodEnd)
    }

    @Test fun parsesGenericExpensesQuery() {
        val command = AssistantLocalParser.parse("Покажи все расходы за неделю", categories, today)
        assertEquals(AssistantIntent.QUERY_SPENDING, command?.intent)
        assertEquals("2026-11-13", command?.periodStart)
        assertEquals("2026-11-19", command?.periodEnd)
    }

    @Test fun parsesVoiceUpdateLastExpense() {
        val command = AssistantLocalParser.parse("Измени последний расход на 1500 рублей", categories, today)
        assertEquals(AssistantIntent.UPDATE_EXPENSE, command?.intent)
        assertEquals(1500.0, command?.amount)
        assertEquals("last_expense", command?.target)
    }

    @Test fun parsesVoiceUpdateIncomeAndRequiresExplicitReplacementAmount() {
        val command = AssistantLocalParser.parse(
            "Измени доход на 105 тысяч рублей",
            categories,
            today
        )
        assertEquals(AssistantIntent.UPDATE_INCOME, command?.intent)
        assertEquals(105000.0, command?.amount ?: 0.0, 0.001)
        assertEquals("current_period_income", command?.target)

        val missingAmount = AssistantLocalParser.parse("Измени доход", categories, today)
        assertEquals(AssistantIntent.UPDATE_INCOME, missingAmount?.intent)
        assertEquals(listOf("новая сумма дохода"), missingAmount?.missingFields)
    }

    @Test fun validatorRejectsIncomeUpdateWithoutExplicitTarget() {
        val result = AssistantCommandValidator.validate(
            AssistantCommand(
                intent = AssistantIntent.UPDATE_INCOME,
                amount = 105000.0,
                confidence = 0.9
            ),
            categories,
            today
        )
        assertTrue(result is AssistantCommandValidation.NeedsClarification)
    }

    @Test fun parsesVoiceUpdateLastExpenseWithSpokenThousandAmount() {
        val command = AssistantLocalParser.parse(
            "Измени последний расход на одну тысячу пятьсот рублей",
            categories,
            today
        )
        assertEquals(AssistantIntent.UPDATE_EXPENSE, command?.intent)
        assertEquals(1500.0, command?.amount ?: 0.0, 0.001)
        assertEquals("last_expense", command?.target)
    }

    @Test fun parsesVoiceUpdateLastExpenseWithDecimalThousandAmount() {
        val command = AssistantLocalParser.parse(
            "Поменяй последний расход на 1,5 тысячи рублей",
            categories,
            today
        )
        assertEquals(AssistantIntent.UPDATE_EXPENSE, command?.intent)
        assertEquals(1500.0, command?.amount ?: 0.0, 0.001)
        assertEquals("last_expense", command?.target)
    }

    @Test fun parsesVoiceDeleteLastExpense() {
        val command = AssistantLocalParser.parse("Удали последнюю операцию", categories, today)
        assertEquals(AssistantIntent.DELETE_EXPENSE, command?.intent)
        assertEquals("last_expense", command?.target)
    }

    @Test fun parsesExpenseWithExplicitDateAndImpreciseCategory() {
        val command = AssistantLocalParser.parse(
            "Добавь расход 1 250,50 рублей на продукт за 05.11.2026",
            categories,
            today
        )
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals("Продукты", command?.category)
        assertEquals(1250.50, command?.amount ?: 0.0, 0.001)
        assertEquals("2026-11-05", command?.date)
    }

    @Test fun parsesExpenseTitleAndCategorySeparately() {
        val command = AssistantLocalParser.parse("Введи расход автобус 100 рублей в транспорт", categories, today)
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals(100.0, command?.amount ?: 0.0, 0.001)
        assertEquals("Транспорт", command?.category)
        assertEquals("Автобус", command?.title)
    }
    @Test fun parsesNaturalExpenseWithInesiCategoryAndSpokenDate() {
        val command = AssistantLocalParser.parse(
            "Внеси 500 рублей в транспорт за 15 ноября",
            categories,
            today
        )
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals(500.0, command?.amount ?: 0.0, 0.001)
        assertEquals("Транспорт", command?.category)
        assertEquals("2026-11-15", command?.date)
    }

    @Test fun infersExpenseWhenSpeechRecognizerDropsCommandVerb() {
        val command = AssistantLocalParser.parse("500 руб продукты 17 ноября", categories, today)
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals(500.0, command?.amount ?: 0.0, 0.001)
        assertEquals("Продукты", command?.category)
        assertEquals("2026-11-17", command?.date)
    }

    @Test fun defaultsExpenseDateToTodayWhenNoDateIsSpoken() {
        val command = AssistantLocalParser.parse("Внеси 500 рублей в транспорт", categories, today)
        assertEquals(AssistantIntent.ADD_EXPENSE, command?.intent)
        assertEquals("2026-11-19", command?.date)
    }

    @Test fun parsesMostFrequentCategoryQuery() {
        val command = AssistantLocalParser.parse("Какая самая частая категория затрат за год?", categories, today)
        assertEquals(AssistantIntent.QUERY_TOP_CATEGORY_FREQUENCY, command?.intent)
        assertEquals("2026-01-01", command?.periodStart)
        assertEquals("2026-11-19", command?.periodEnd)
    }

    @Test fun parsesMostFrequentExpenseTitleQuery() {
        val command = AssistantLocalParser.parse("Какое название расхода встречается чаще всего?", categories, today)
        assertEquals(AssistantIntent.QUERY_TOP_TITLE_FREQUENCY, command?.intent)
    }

    @Test fun parsesLargestAndSmallestExpenseQueries() {
        assertEquals(AssistantIntent.QUERY_MAX_EXPENSE, AssistantLocalParser.parse("Покажи самый большой расход", categories, today)?.intent)
        assertEquals(AssistantIntent.QUERY_MIN_EXPENSE, AssistantLocalParser.parse("Найди самый маленький расход", categories, today)?.intent)
    }

    @Test fun parsesAverageCategorySpendForQuarter() {
        val command = AssistantLocalParser.parse("Покажи средний расход на продукты за квартал", categories, today)
        assertEquals(AssistantIntent.QUERY_AVERAGE_SPENDING, command?.intent)
        assertEquals("Продукты", command?.category)
        assertEquals("2026-10-01", command?.periodStart)
        assertEquals("2026-11-19", command?.periodEnd)
    }

    @Test fun parsesCategoryChartRequest() {
        val command = AssistantLocalParser.parse("Построй график расходов по продуктам за месяц", categories, today)
        assertEquals(AssistantIntent.QUERY_CHART, command?.intent)
        assertEquals("Продукты", command?.category)
    }


    private val customPeriods = listOf(
        FlexiblePeriodDefinition(
            "vacation",
            "Отпуск",
            LocalDate.parse("2026-07-01"),
            LocalDate.parse("2026-07-14")
        ),
        FlexiblePeriodDefinition(
            "home",
            "Дом",
            LocalDate.parse("2026-07-15"),
            LocalDate.parse("2026-07-31")
        )
    )

    @Test fun parsesFullReportForNamedFlexiblePeriod() {
        val command = AssistantLocalParser.parse(
            "Покажи полный отчёт за Отпуск",
            categories,
            today,
            availablePeriods = customPeriods
        )
        assertEquals(AssistantIntent.QUERY_FLEXIBLE_PERIOD_REPORT, command?.intent)
        assertEquals("Отпуск", command?.periodName)
        assertEquals("2026-07-01", command?.periodStart)
        assertEquals("2026-07-14", command?.periodEnd)
    }

    @Test fun parsesIncomeRecalculationForNamedFlexiblePeriod() {
        val command = AssistantLocalParser.parse(
            "Пересчитай доход за Отпуск",
            categories,
            today,
            availablePeriods = customPeriods
        )
        assertEquals(AssistantIntent.QUERY_FLEXIBLE_PERIOD_INCOME, command?.intent)
        assertEquals("Отпуск", command?.periodName)
    }

    @Test fun parsesChartForNamedFlexiblePeriod() {
        val command = AssistantLocalParser.parse(
            "Построй график по категориям за Отпуск",
            categories,
            today,
            availablePeriods = customPeriods
        )
        assertEquals(AssistantIntent.QUERY_FLEXIBLE_PERIOD_CHART, command?.intent)
        assertEquals("Отпуск", command?.periodName)
    }

    @Test fun parsesComparisonBetweenTwoNamedFlexiblePeriods() {
        val command = AssistantLocalParser.parse(
            "Сравни Отпуск и Дом",
            categories,
            today,
            availablePeriods = customPeriods
        )
        assertEquals(AssistantIntent.QUERY_FLEXIBLE_PERIOD_COMPARE, command?.intent)
        assertEquals("Отпуск", command?.periodName)
        assertEquals("Дом", command?.comparePeriodName)
    }

    @Test fun resolvesFollowUpIncomeQuestionFromLocalMemoryContext() {
        val command = AssistantLocalParser.parse(
            "А теперь только доход",
            categories,
            today,
            availablePeriods = customPeriods,
            memoryPeriodName = "Отпуск"
        )
        assertEquals(AssistantIntent.QUERY_FLEXIBLE_PERIOD_INCOME, command?.intent)
        assertEquals("Отпуск", command?.periodName)
        assertEquals("2026-07-01", command?.periodStart)
        assertEquals("2026-07-14", command?.periodEnd)
    }

    @Test fun resolvesCategoryFollowUpWithinRememberedFlexiblePeriod() {
        val command = AssistantLocalParser.parse(
            "А транспорт?",
            categories,
            today,
            availablePeriods = customPeriods,
            memoryPeriodName = "Отпуск"
        )
        assertEquals(AssistantIntent.QUERY_CATEGORY_SPENDING, command?.intent)
        assertEquals("Транспорт", command?.category)
        assertEquals("Отпуск", command?.periodName)
        assertEquals("2026-07-01", command?.periodStart)
    }

    @Test fun parsesListOfFlexiblePeriods() {
        val command = AssistantLocalParser.parse(
            "Покажи список периодов",
            categories,
            today,
            availablePeriods = customPeriods
        )
        assertEquals(AssistantIntent.QUERY_FLEXIBLE_PERIOD_LIST, command?.intent)
    }

    @Test fun unknownPhraseDoesNotProduceCommand() {
        assertNull(AssistantLocalParser.parse("Расскажи анекдот", categories, today))
    }
    @Test fun parsesHighestSpendingCalendarDayQuery() {
        val command = AssistantLocalParser.parse("Посчитай, в какой день было больше всего трат за месяц", categories, today)
        assertEquals(AssistantIntent.QUERY_TOP_SPENDING_DAY, command?.intent)
        assertEquals("2026-11-01", command?.periodStart)
        assertEquals("2026-11-19", command?.periodEnd)
    }

    @Test fun parsesHighestSpendingWeekdayQuery() {
        val command = AssistantLocalParser.parse("В какой день недели больше всего расходов за год?", categories, today)
        assertEquals(AssistantIntent.QUERY_TOP_SPENDING_DAY, command?.intent)
    }

    @Test fun parsesSavingRecommendationsQuery() {
        val command = AssistantLocalParser.parse("Что урезать, чтобы хватило до зарплаты?", categories, today)
        assertEquals(AssistantIntent.QUERY_SAVING_RECOMMENDATIONS, command?.intent)
    }

    @Test fun parsesTopSpendingCategoryByAmountQuery() {
        val command = AssistantLocalParser.parse("Какая категория съедает больше всего денег за месяц?", categories, today)
        assertEquals(AssistantIntent.QUERY_TOP_SPENDING_CATEGORY, command?.intent)
        assertEquals("2026-11-01", command?.periodStart)
    }

    @Test fun understandsCategoryAliasesInNaturalQueries() {
        val command = AssistantLocalParser.parse("Сколько ушло на автобус за неделю?", categories, today)
        assertEquals(AssistantIntent.QUERY_CATEGORY_SPENDING, command?.intent)
        assertEquals("Транспорт", command?.category)
        assertEquals("2026-11-13", command?.periodStart)
    }

}
