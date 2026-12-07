package ru.scooblydoon.thunbudget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth

/**
 * One suspend write contract for recurring-payment templates and occurrences.
 * A confirmed occurrence always returns the expense representing that payment,
 * whether it was just inserted or was already entered manually.
 */
internal data class RecurringPaymentWriteConfirmationResult(
    val createdExpense: Expense?,
    val recordedExpense: Expense,
    val payment: RecurringPayment,
    val backupWarning: String? = null
)

internal interface RecurringPaymentWriteDataSource {
    suspend fun saveTemplates(items: List<RecurringPayment>): List<RecurringPayment>

    suspend fun confirm(
        paymentId: String,
        month: YearMonth,
        expenseId: Long,
        today: LocalDate,
        allowEarly: Boolean = false
    ): RecurringPaymentWriteConfirmationResult?
}

/** Active implementation. SharedPreferences stores both keys in the same file. */
internal class SharedPreferencesRecurringPaymentWriteDataSource(
    private val store: BudgetStore
) : RecurringPaymentWriteDataSource {
    override suspend fun saveTemplates(items: List<RecurringPayment>): List<RecurringPayment> =
        withContext(Dispatchers.IO) {
            store.saveRecurringPayments(items)
            store.loadRecurringPayments()
        }

    override suspend fun confirm(
        paymentId: String,
        month: YearMonth,
        expenseId: Long,
        today: LocalDate,
        allowEarly: Boolean
    ): RecurringPaymentWriteConfirmationResult? = withContext(Dispatchers.IO) {
        store.confirmRecurringPaymentAtomically(paymentId, month, expenseId, today, allowEarly)
    }
}

/** Future Room implementation. All writes remain behind the verified migration gate. */
internal class RoomRecurringPaymentWriteDataSource(
    private val provider: RoomBudgetRepositoryProvider
) : RecurringPaymentWriteDataSource {
    override suspend fun saveTemplates(items: List<RecurringPayment>): List<RecurringPayment> =
        provider.withWriteRepository { repository ->
            repository.replaceRecurringPayments(items)
            repository.readDomainSnapshot().recurringPayments
        }

    override suspend fun confirm(
        paymentId: String,
        month: YearMonth,
        expenseId: Long,
        today: LocalDate,
        allowEarly: Boolean
    ): RecurringPaymentWriteConfirmationResult? =
        provider.withWriteRepository { repository ->
            repository.confirmRecurringPayment(paymentId, month, expenseId, today, allowEarly)?.let { result ->
                RecurringPaymentWriteConfirmationResult(
                    createdExpense = result.expense,
                    recordedExpense = result.recordedExpense,
                    payment = result.payment
                )
            }
        }
}
