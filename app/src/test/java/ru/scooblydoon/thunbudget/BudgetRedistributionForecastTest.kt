package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetRedistributionForecastTest {
    private val start = LocalDate.parse("2026-11-09")
    private val end = LocalDate.parse("2026-11-23")
    private val today = LocalDate.parse("2026-11-16")

    private fun category(
        name: String,
        protected: Boolean? = null,
        priority: Boolean = false,
        minimumRemainingPercent: Double = 20.0
    ) = BudgetCategory(
        name, 10.0, protected,
        priorityCategory = priority,
        minimumProtectedRemainingPercent = minimumRemainingPercent
    )

    private fun forecast(
        name: String,
        central: Double = 0.0,
        upper: Double = central,
        history: Boolean = true
    ) = CategoryForecast(
        category = name,
        averageMonthlySpend = 0.0,
        forecastForNextMonth = 0.0,
        forecastForPeriod = central,
        historyPeriods = if (history) 4 else 0,
        hasHistory = history,
        averagePeriodSpend = 0.0,
        forecastHighForPeriod = upper,
        positiveHistoryPeriods = if (history) 3 else 0
    )

    @Test
    fun actualAndFutureExpensesAreSeparatedAtTodayBoundary() {
        val expenses = listOf(
            Expense(1, "Покупка", "Продукты", 100.0, "2026-11-16"),
            Expense(2, "Будущее", "Продукты", 50.0, "2026-11-17"),
            Expense(3, "После периода", "Продукты", 99.0, "2026-11-24")
        )
        val input = BudgetRedistributionForecastAssembler.buildInputs(
            start, end, today, listOf(category("Продукты")), expenses, emptyList(),
            listOf(forecast("Продукты", 20.0, 30.0)), mapOf("Продукты" to 500.0)
        ).single()

        assertEquals(100.0, input.actualToDate, 0.001)
        assertEquals(50.0, input.knownFutureExpenses, 0.001)
        assertEquals(20.0, input.variableForecast, 0.001)
        assertEquals(30.0, input.variableForecastUpper, 0.001)
    }

    @Test
    fun futureExpenseMatchingRecurringCommitmentIsCountedOnlyOnce() {
        val payment = RecurringPayment(
            id = "rent", title = "Коммуналка", amount = 500.0,
            category = "Жильё", dayOfMonth = 20
        )
        val futureExpense = Expense(1, "Оплата ЖКХ", "жильё", 500.0, "2026-11-20")
        val unmatched = RecurringPayment(
            id = "insurance", title = "Страховка", amount = 200.0,
            category = "Жильё", dayOfMonth = 22
        )

        val commitments = RecurringPaymentForecastCalculator.unpaidCommitments(
            listOf(payment, unmatched), listOf(futureExpense), start, end, today
        )

        assertEquals(200.0, commitments["Жильё"]!!, 0.001)
    }

    @Test
    fun matchingIsOneToOneForDuplicateRecurringSchedules() {
        val payments = listOf(
            RecurringPayment(id = "p1", title = "Первый", amount = 500.0, category = "Жильё", dayOfMonth = 20),
            RecurringPayment(id = "p2", title = "Второй", amount = 500.0, category = "Жильё", dayOfMonth = 20)
        )
        val expenses = listOf(Expense(1, "Уже внесено", "Жильё", 500.0, "2026-11-20"))

        val commitments = RecurringPaymentForecastCalculator.unpaidCommitments(
            payments, expenses, start, end, today
        )

        assertEquals(500.0, commitments["Жильё"]!!, 0.001)
    }

    @Test
    fun completedAndInactivePaymentsAreExcluded() {
        val completed = RecurringPayment(
            id = "done", title = "Свет", amount = 100.0, category = "ЖКХ",
            dayOfMonth = 18, completedMonths = setOf("2026-11")
        )
        val inactive = RecurringPayment(
            id = "off", title = "Интернет", amount = 200.0, category = "ЖКХ",
            dayOfMonth = 19, active = false
        )
        val commitments = RecurringPaymentForecastCalculator.unpaidCommitments(
            listOf(completed, inactive), emptyList(), start, end, today
        )
        assertTrue(commitments.isEmpty())
    }

    @Test
    fun futureVariableForecastIsUsedForRecipientAndUpperForecastForDonor() {
        val inputs = BudgetRedistributionForecastAssembler.buildInputs(
            start, end, today, listOf(category("Продукты")),
            emptyList(), emptyList(), listOf(forecast("Продукты", 75.0, 120.0)),
            mapOf("Продукты" to 400.0)
        ).single()

        assertEquals(75.0, inputs.variableForecast, 0.001)
        assertEquals(120.0, inputs.variableForecastUpper, 0.001)
    }

    @Test
    fun redistributionCanIgnoreStatisticalForecastButKeepsActualAndKnownCommitments() {
        val payment = RecurringPayment(
            id = "insurance", title = "Страховка", amount = 200.0,
            category = "Здоровье", dayOfMonth = 22
        )
        val expenses = listOf(
            Expense(1, "Факт", "Продукты", 100.0, "2026-11-16"),
            Expense(2, "Запланировано", "Продукты", 50.0, "2026-11-17")
        )
        val input = BudgetRedistributionForecastAssembler.buildInputs(
            start, end, today,
            listOf(category("Продукты"), category("Здоровье")),
            expenses, listOf(payment),
            listOf(forecast("Продукты", 900.0, 1_200.0), forecast("Здоровье", 300.0, 500.0)),
            mapOf("Продукты" to 500.0, "Здоровье" to 700.0),
            includeStatisticalForecast = false
        )
        val products = input.first { it.name == "Продукты" }
        val health = input.first { it.name == "Здоровье" }

        assertEquals(100.0, products.actualToDate, 0.001)
        assertEquals(50.0, products.knownFutureExpenses, 0.001)
        assertEquals(0.0, products.variableForecast, 0.001)
        assertEquals(0.0, products.variableForecastUpper, 0.001)
        assertEquals(200.0, health.unpaidRecurringPayments, 0.001)
        assertEquals(0.0, health.variableForecast, 0.001)
    }

    @Test
    fun missingForecastHistoryDoesNotBecomeDonorEvidence() {
        val inputs = BudgetRedistributionForecastAssembler.buildInputs(
            start, end, today, listOf(category("Новая категория")),
            emptyList(), emptyList(), listOf(forecast("Новая категория", 0.0, history = false)),
            mapOf("Новая категория" to 1_000.0)
        ).single()

        assertFalse(inputs.hasEvidence)
    }



    @Test
    fun specialCarryoverTransferCategoryIsExcludedFromForecastInputs() {
        val inputs = BudgetRedistributionForecastAssembler.buildInputs(
            start, end, today,
            listOf(category("Продукты"), category("Перенос средств")),
            listOf(Expense(11, "Перенос", "Перенос средств", 2_000.0, "2026-11-12")),
            emptyList(), listOf(forecast("Продукты")),
            mapOf("Продукты" to 1_000.0)
        )
        assertEquals(listOf("Продукты"), inputs.map { it.name })
    }

    @Test
    fun assemblerPassesPriorityCategoryAndMinimumRemainingPercentToEngine() {
        val inputs = BudgetRedistributionForecastAssembler.buildInputs(
            start, end, today,
            listOf(
                category("Накопления"),
                category("Покупки", priority = true, minimumRemainingPercent = 35.0)
            ),
            emptyList(), emptyList(),
            listOf(forecast("Накопления"), forecast("Покупки")),
            mapOf("Накопления" to 100.0, "Покупки" to 200.0)
        )

        val priority = inputs.single { it.name == "Покупки" }
        assertTrue(priority.priorityCategory)
        assertEquals(35.0, priority.minimumProtectedRemainingPercent, 0.001)
        assertFalse(inputs.single { it.name == "Накопления" }.priorityCategory)
    }

    @Test
    fun housingWithCurrentActualAndDatedFutureBillCanDonateOnlyItsUncommittedBalance() {
        val periodStart = LocalDate.parse("2026-11-24")
        val periodEnd = LocalDate.parse("2026-12-08")
        val asOf = LocalDate.parse("2026-12-06")
        val expenses = listOf(
            Expense(1, "Коммунальный платёж", "Жильё и ЖКХ", 789.0, "2026-12-06"),
            Expense(2, "Будущий счёт", "Жильё и ЖКХ", 1_000.0, "2026-12-07")
        )
        val forecast = BudgetForecastCalculator.calculate(
            categories = listOf("Жильё и ЖКХ"),
            expenses = listOf(
                ForecastExpense("Жильё и ЖКХ", 789.0, asOf)
            ),
            asOf = asOf,
            firstStartDay = 9,
            firstEndDay = 23,
            monthsToAnalyze = 6,
            nextPeriodDays = 2,
            forecastStartDate = asOf.plusDays(1),
            forecastEndDate = periodEnd
        )
        val input = BudgetRedistributionForecastAssembler.buildInputs(
            periodStart = periodStart,
            periodEnd = periodEnd,
            today = asOf,
            categories = listOf(category("Жильё и ЖКХ", protected = null)),
            expenses = expenses,
            recurringPayments = emptyList(),
            forecasts = forecast.categories,
            plannedAmounts = mapOf("Жильё и ЖКХ" to 3_276.0),
            includeStatisticalForecast = false
        ).single()

        assertTrue("Current-period evidence should qualify after more than half the period elapsed", input.hasEvidence)
        assertEquals(789.0, input.actualToDate, 0.001)
        assertEquals(1_000.0, input.knownFutureExpenses, 0.001)
        assertEquals(1_487.0, input.plannedAmount - input.actualToDate - input.knownFutureExpenses, 0.001)
        assertEquals(false, input.protectedFromRedistribution)
    }

    @Test
    fun pixel8ScreenshotEndToEndAssemblerAndCalculatorCover316FromFiveSmallUnprotectedBalances() {
        val periodStart = LocalDate.parse("2026-11-24")
        val periodEnd = LocalDate.parse("2026-12-08")
        val today = periodEnd
        val categories = listOf(
            category("Продукты"),
            category("Транспорт"),
            category("Жильё и ЖКХ"),
            category("Кафе и развлечения"),
            category("Личные расходы"),
            category("Здоровье"),
            category("Непредвиденные расходы"),
            category("Резервные средства")
        )
        val planned = mapOf(
            "Продукты" to 11_548.0,
            "Транспорт" to 4_243.0,
            "Жильё и ЖКХ" to 1_808.0,
            "Кафе и развлечения" to 5_569.0,
            "Личные расходы" to 2_196.0,
            "Здоровье" to 4_022.0,
            "Непредвиденные расходы" to 4_500.0,
            "Резервные средства" to 3_009.0
        )
        val expenses = listOf(
            Expense(1, "Покупка", "Продукты", 11_164.0, "2026-12-08"),
            Expense(2, "Проезд", "Транспорт", 4_150.0, "2026-12-08"),
            Expense(3, "Коммуналка", "Жильё и ЖКХ", 1_789.0, "2026-12-08"),
            Expense(4, "Кафе", "Кафе и развлечения", 5_555.0, "2026-12-08"),
            Expense(5, "Покупка", "Личные расходы", 2_512.0, "2026-12-08"),
            Expense(6, "Аптека", "Здоровье", 3_989.0, "2026-12-08"),
            Expense(7, "Непредвиденное", "Непредвиденные расходы", 4_500.0, "2026-12-08")
        )

        val inputs = BudgetRedistributionForecastAssembler.buildInputs(
            periodStart = periodStart,
            periodEnd = periodEnd,
            today = today,
            categories = categories,
            expenses = expenses,
            recurringPayments = emptyList(),
            forecasts = emptyList(),
            plannedAmounts = planned,
            includeStatisticalForecast = false,
            unallocatedBufferAmount = 0.0
        )
        val proposal = BudgetRedistributionCalculator.calculate(
            periodStart = periodStart,
            periodEnd = periodEnd,
            periodIncome = 36_895.0,
            categories = inputs
        )

        assertEquals(316.0, proposal.deficits.single { it.category == "Личные расходы" }.amount, 0.001)
        assertEquals(543.0, proposal.transfers.sumOf { it.availableBeforeTransfer }, 0.001)
        assertEquals(316.0, proposal.totalTransferred, 0.001)
        assertEquals(0.0, proposal.totalUncovered, 0.001)
        val movedByCategory = proposal.transfers.associate { it.fromCategory to it.amount }
        assertEquals(223.47, movedByCategory["Продукты"]!!, 0.001)
        assertEquals(54.12, movedByCategory["Транспорт"]!!, 0.001)
        assertEquals(11.06, movedByCategory["Жильё и ЖКХ"]!!, 0.001)
        assertEquals(8.15, movedByCategory["Кафе и развлечения"]!!, 0.001)
        assertEquals(19.20, movedByCategory["Здоровье"]!!, 0.001)
        assertEquals(
            setOf("Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения", "Здоровье"),
            proposal.transfers.map { it.fromCategory }.toSet()
        )
        val diagnostics = proposal.donorDiagnostics.associateBy { it.category }
        listOf("Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения", "Здоровье")
            .forEach { name ->
                assertTrue("$name must be eligible from the real category inputs", diagnostics[name]!!.eligibleAsDonor)
                assertTrue(diagnostics[name]!!.transferableAmount > 0.0)
            }
        assertFalse(diagnostics["Личные расходы"]!!.eligibleAsDonor)
        assertFalse(diagnostics["Непредвиденные расходы"]!!.eligibleAsDonor)
        assertFalse(diagnostics["Резервные средства"]!!.eligibleAsDonor)
        assertTrue(diagnostics["Резервные средства"]!!.reason.contains("Ручной резерв"))
        assertEquals(227.0, 543.0 - proposal.totalTransferred, 0.001)
    }

    @Test
    fun scheduledBillIsIncludedAsAnUnpaidCommitmentForItsCurrentPeriod() {
        val payment = RecurringPayment(
            id = "rent", title = "Аренда", amount = 1_500.0,
            category = "Жильё и ЖКХ", dayOfMonth = 20
        )
        val inputs = BudgetRedistributionForecastAssembler.buildInputs(
            start, end, today,
            listOf(category("Транспорт"), category("Жильё и ЖКХ")),
            emptyList(), listOf(payment),
            listOf(forecast("Транспорт"), forecast("Жильё и ЖКХ")),
            mapOf("Транспорт" to 100.0, "Жильё и ЖКХ" to 2_000.0)
        )
        val rent = inputs.first { it.name == "Жильё и ЖКХ" }
        assertEquals(1_500.0, rent.unpaidRecurringPayments, 0.001)
        assertEquals(0.0, rent.actualToDate, 0.001)
    }

    @Test
    fun pastReportingPeriodHasNoFutureForecastWhenForecastRangeIsEmpty() {
        val pastEnd = LocalDate.parse("2026-11-08")
        val inputs = BudgetRedistributionForecastAssembler.buildInputs(
            start.minusDays(20), pastEnd, today, listOf(category("Продукты")),
            listOf(Expense(1, "Факт", "Продукты", 100.0, "2026-11-07")),
            emptyList(), listOf(forecast("Продукты", 50.0, 70.0)),
            mapOf("Продукты" to 300.0)
        ).single()

        assertEquals(100.0, inputs.actualToDate, 0.001)
        assertEquals(0.0, inputs.knownFutureExpenses, 0.001)
        assertEquals(0.0, inputs.variableForecast, 0.001)
        assertEquals(0.0, inputs.variableForecastUpper, 0.001)
    }
}
