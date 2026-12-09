package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecurringPaymentCalculatorTest {
    @Test
    fun futurePlannedAmountCombinesFutureExpensesAndUpcomingRecurringPayments() {
        val today = LocalDate.parse("2026-12-03")
        val start = LocalDate.parse("2026-12-01")
        val end = LocalDate.parse("2026-12-31")
        val unpaid = listOf(
            UnpaidRecurringPayment(
                payment = RecurringPayment(
                    id = "rent", title = "Квартплата", amount = 4500.0,
                    category = "Жильё и ЖКХ", dayOfMonth = 15
                ),
                dueDate = LocalDate.parse("2026-12-15"),
                isOverdue = false
            ),
            UnpaidRecurringPayment(
                payment = RecurringPayment(
                    id = "overdue", title = "Старый долг", amount = 900.0,
                    category = "Жильё и ЖКХ", dayOfMonth = 1
                ),
                dueDate = LocalDate.parse("2026-12-01"),
                isOverdue = true
            ),
            UnpaidRecurringPayment(
                payment = RecurringPayment(
                    id = "food", title = "Продукты", amount = 5000.0,
                    category = "Продукты", dayOfMonth = 20
                ),
                dueDate = LocalDate.parse("2026-12-20"),
                isOverdue = false
            )
        )
        val expenses = listOf(
            Expense(1L, "Покупка к оплате позже", "Жильё и ЖКХ", 2000.0, "2026-12-20"),
            Expense(2L, "Уже оплачено", "Жильё и ЖКХ", 800.0, "2026-12-02"),
            Expense(3L, "Следующий период", "Жильё и ЖКХ", 700.0, "2027-01-03")
        )

        val amount = RecurringPaymentCalculator.futurePlannedAmountInCategory(
            unpaidPayments = unpaid,
            expenses = expenses,
            category = "Жильё и ЖКХ",
            periodStart = start,
            periodEnd = end,
            today = today
        )

        assertEquals(6500.0, amount, 0.001)
    }


    @Test
    fun categoryCommitmentDetailsIncludeUpcomingRecurringAndDatedExpensesInDueDateOrder() {
        val today = LocalDate.parse("2026-12-03")
        val start = LocalDate.parse("2026-11-24")
        val end = LocalDate.parse("2026-12-08")
        val unpaid = listOf(
            UnpaidRecurringPayment(
                payment = RecurringPayment(
                    id = "gym", title = "Спортзал", amount = 2_390.0,
                    category = "Здоровье", dayOfMonth = 7
                ),
                dueDate = LocalDate.parse("2026-12-07"),
                isOverdue = false
            ),
            UnpaidRecurringPayment(
                payment = RecurringPayment(
                    id = "late", title = "Просроченная оплата", amount = 900.0,
                    category = "Здоровье", dayOfMonth = 1
                ),
                dueDate = LocalDate.parse("2026-12-01"),
                isOverdue = true
            )
        )
        val expenses = listOf(
            Expense(1L, "Лекарства", "Здоровье", 350.0, "2026-12-05"),
            Expense(2L, "Уже куплено", "Здоровье", 120.0, "2026-12-02"),
            Expense(3L, "Следующий период", "Здоровье", 700.0, "2026-12-09")
        )

        val details = categoryCommitmentDetails(
            unpaidPayments = unpaid,
            expenses = expenses,
            category = "Здоровье",
            periodStart = start,
            periodEnd = end,
            today = today
        )

        assertEquals(2, details.size)
        val summarizedAmount = RecurringPaymentCalculator.futurePlannedAmountInCategory(
            unpaidPayments = unpaid,
            expenses = expenses,
            category = "Здоровье",
            periodStart = start,
            periodEnd = end,
            today = today
        )
        assertEquals(summarizedAmount, details.sumOf { it.amount }, 0.001)
        assertEquals("Лекарства", details[0].title)
        assertEquals(350.0, details[0].amount, 0.001)
        assertEquals(LocalDate.parse("2026-12-05"), details[0].dueDate)
        assertEquals("Запланированный расход", details[0].sourceLabel)
        assertEquals("Спортзал", details[1].title)
        assertEquals(2_390.0, details[1].amount, 0.001)
        assertEquals(LocalDate.parse("2026-12-07"), details[1].dueDate)
        assertEquals("Регулярный платёж", details[1].sourceLabel)
    }

    @Test
    fun categoryCommitmentDetailsDoNotIncludeOverdueOrOtherCategoryItems() {
        val today = LocalDate.parse("2026-12-10")
        val unpaid = listOf(
            UnpaidRecurringPayment(
                payment = RecurringPayment(
                    id = "overdue", title = "Просрочено", amount = 500.0,
                    category = "Здоровье", dayOfMonth = 1
                ),
                dueDate = LocalDate.parse("2026-12-01"),
                isOverdue = true
            ),
            UnpaidRecurringPayment(
                payment = RecurringPayment(
                    id = "other", title = "Интернет", amount = 800.0,
                    category = "Жильё и ЖКХ", dayOfMonth = 15
                ),
                dueDate = LocalDate.parse("2026-12-15"),
                isOverdue = false
            )
        )

        val details = categoryCommitmentDetails(
            unpaidPayments = unpaid,
            expenses = emptyList(),
            category = "Здоровье",
            periodStart = LocalDate.parse("2026-12-01"),
            periodEnd = LocalDate.parse("2026-12-31"),
            today = today
        )

        assertTrue(details.isEmpty())
    }

    @Test
    fun manuallyRecordedExpenseBeforeDueDateClosesTheMatchingRecurringPayment() {
        val today = LocalDate.parse("2026-12-07")
        val payment = RecurringPayment(
            id = "mobile-internet",
            title = "Мобильный интернет",
            amount = 1_000.0,
            category = "Жильё и ЖКХ",
            dayOfMonth = 8
        )
        val alreadyEnteredExpense = Expense(
            20L,
            "Мобильный интернет",
            "Жильё и ЖКХ",
            1_000.0,
            "2026-12-07"
        )

        val unpaid = RecurringPaymentCalculator.unpaidInPeriod(
            payments = listOf(payment),
            expenses = listOf(alreadyEnteredExpense),
            periodStart = LocalDate.parse("2026-11-24"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = today
        )

        assertTrue(unpaid.isEmpty())
    }

    @Test
    fun matchingEarlyPaymentRequiresTheSameTitleCategoryAndExactAmount() {
        val payment = RecurringPayment(
            id = "mobile-internet",
            title = "Мобильный интернет",
            amount = 1_000.0,
            category = "Жильё и ЖКХ",
            dayOfMonth = 8
        )
        val unrelatedExpense = Expense(
            21L,
            "Покупка в магазине",
            "Жильё и ЖКХ",
            1_000.0,
            "2026-12-07"
        )

        val unpaid = RecurringPaymentCalculator.unpaidInPeriod(
            payments = listOf(payment),
            expenses = listOf(unrelatedExpense),
            periodStart = LocalDate.parse("2026-11-24"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-12-07")
        )

        assertEquals(1, unpaid.size)
        assertEquals(payment.id, unpaid.single().payment.id)
    }

    @Test
    fun matchingFutureExpenseIsNotCountedTwiceWithItsRecurringTemplate() {
        val today = LocalDate.parse("2026-12-03")
        val start = LocalDate.parse("2026-12-01")
        val end = LocalDate.parse("2026-12-31")
        val payment = RecurringPayment(
            id = "rent", title = "Квартплата", amount = 4500.0,
            category = "Жильё и ЖКХ", dayOfMonth = 15
        )
        val matchingExpense = Expense(
            10L, "Квартплата", "Жильё и ЖКХ", 4500.0, "2026-12-15"
        )
        val unpaid = RecurringPaymentCalculator.unpaidInPeriod(
            payments = listOf(payment),
            expenses = listOf(matchingExpense),
            periodStart = start,
            periodEnd = end,
            today = today
        )

        val amount = RecurringPaymentCalculator.futurePlannedAmountInCategory(
            unpaidPayments = unpaid,
            expenses = listOf(matchingExpense),
            category = "Жильё и ЖКХ",
            periodStart = start,
            periodEnd = end,
            today = today
        )

        assertEquals(4500.0, amount, 0.001)
    }
}
