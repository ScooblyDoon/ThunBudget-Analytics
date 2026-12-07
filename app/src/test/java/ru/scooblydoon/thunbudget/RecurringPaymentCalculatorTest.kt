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
    fun futureDatedExpenseTotalIncludesOnlyNonTransferExpensesInsideTheSelectedPeriod() {
        val amount = RecurringPaymentCalculator.futureDatedExpensesAmount(
            expenses = listOf(
                Expense(1L, "Будущая покупка", "Жильё и ЖКХ", 1_000.0, "2026-12-08"),
                Expense(2L, "Уже потрачено", "Жильё и ЖКХ", 400.0, "2026-12-07"),
                Expense(3L, "Другой период", "Жильё и ЖКХ", 700.0, "2026-12-09"),
                Expense(4L, "Перенос остатка", "Перенос средств", 2_000.0, "2026-12-08")
            ),
            periodStart = LocalDate.parse("2026-11-24"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-12-07")
        )

        assertEquals(1_000.0, amount, 0.001)
    }

    @Test
    fun futureDatedExpenseTotalDoesNotAddAnExactlyMatchedRecurringBillTwice() {
        val payment = RecurringPayment(
            id = "internet", title = "Мобильный интернет", amount = 1_000.0,
            category = "Жильё и ЖКХ", dayOfMonth = 8
        )
        val matchingExpense = Expense(
            20L, "Мобильный интернет", "Жильё и ЖКХ", 1_000.0, "2026-12-08"
        )
        val unpaid = RecurringPaymentCalculator.unpaidInPeriod(
            payments = listOf(payment),
            expenses = listOf(matchingExpense),
            periodStart = LocalDate.parse("2026-11-24"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-12-07")
        )
        val futureExpenses = RecurringPaymentCalculator.futureDatedExpensesAmount(
            expenses = listOf(matchingExpense),
            periodStart = LocalDate.parse("2026-11-24"),
            periodEnd = LocalDate.parse("2026-12-08"),
            today = LocalDate.parse("2026-12-07")
        )
        val total = futureExpenses + unpaid.sumOf { it.payment.amount }

        assertTrue(unpaid.isEmpty())
        assertEquals(1_000.0, total, 0.001)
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
