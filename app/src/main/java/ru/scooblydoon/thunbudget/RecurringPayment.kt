package ru.scooblydoon.thunbudget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import java.util.Locale

data class RecurringPayment(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val amount: Double,
    val category: String,
    val dayOfMonth: Int,
    val active: Boolean = true,
    val completedMonths: Set<String> = emptySet()
) {
    init {
        require(title.isNotBlank())
        require(amount.isFinite() && amount > 0.0)
        require(category.isNotBlank())
        require(dayOfMonth in 1..31)
    }

    fun dueDate(month: YearMonth): LocalDate = month.atDay(dayOfMonth.coerceAtMost(month.lengthOfMonth()))
    fun isCompleted(month: YearMonth): Boolean = month.toString() in completedMonths

    fun canConfirm(month: YearMonth, today: LocalDate): Boolean =
        active && !dueDate(month).isAfter(today) && !isCompleted(month)
}

internal data class UnpaidRecurringPayment(
    val payment: RecurringPayment,
    val dueDate: LocalDate,
    val isOverdue: Boolean
)

internal data class CategoryCommitmentDetail(
    val title: String,
    val amount: Double,
    val dueDate: LocalDate,
    val sourceLabel: String
)

/**
 * Returns the same future commitments used by the category budget summary,
 * but keeps each title and expected debit date for the tap-to-inspect dialog.
 */
internal fun categoryCommitmentDetails(
    unpaidPayments: List<UnpaidRecurringPayment>,
    expenses: List<Expense>,
    category: String,
    periodStart: LocalDate,
    periodEnd: LocalDate,
    today: LocalDate
): List<CategoryCommitmentDetail> {
    if (
        category.isBlank() ||
        category.equals("Перенос средств", ignoreCase = true) ||
        periodEnd.isBefore(periodStart)
    ) return emptyList()

    val details = mutableListOf<CategoryCommitmentDetail>()
    unpaidPayments.forEach { unpaid ->
        if (
            unpaid.payment.category.equals(category, ignoreCase = true) &&
            !unpaid.dueDate.isBefore(today) &&
            !unpaid.dueDate.isBefore(periodStart) &&
            !unpaid.dueDate.isAfter(periodEnd)
        ) {
            details += CategoryCommitmentDetail(
                title = unpaid.payment.title,
                amount = unpaid.payment.amount.coerceAtLeast(0.0),
                dueDate = unpaid.dueDate,
                sourceLabel = "Регулярный платёж"
            )
        }
    }

    expenses.forEach { expense ->
        if (!expense.category.equals(category, ignoreCase = true)) return@forEach
        if (expense.category.equals("Перенос средств", ignoreCase = true)) return@forEach
        if (expense.amount <= 0.0 || !expense.amount.isFinite()) return@forEach
        val dueDate = runCatching { LocalDate.parse(expense.date) }.getOrNull() ?: return@forEach
        if (
            !dueDate.isAfter(today) ||
            dueDate.isBefore(periodStart) ||
            dueDate.isAfter(periodEnd)
        ) return@forEach

        details += CategoryCommitmentDetail(
            title = expense.title,
            amount = expense.amount,
            dueDate = dueDate,
            sourceLabel = "Запланированный расход"
        )
    }

    return details.sortedWith(compareBy<CategoryCommitmentDetail> { it.dueDate }.thenBy { it.title })
}

/**
 * The single source of truth for recurring commitments reserved from a reporting-period balance.
 * A manually entered expense that exactly matches the recurring payment is treated as already
 * accounted for, so it is never reserved twice.
 */
internal object RecurringPaymentCalculator {
    /**
     * Finds an already-recorded occurrence for this monthly payment.
     *
     * A payment can be made before its nominal due date. Match only a full
     * cycle (the day after the previous due date through this due date) and
     * require exact title, category and kopeck amount so unrelated purchases
     * cannot close a recurring obligation.
     */
    fun matchingExpenseForOccurrence(
        payment: RecurringPayment,
        month: YearMonth,
        expenses: List<Expense>
    ): Expense? {
        val dueDate = payment.dueDate(month)
        val cycleStart = payment.dueDate(month.minusMonths(1)).plusDays(1)
        val expectedAmountMinorUnits = runCatching {
            Money.fromLegacyRubles(payment.amount).minorUnits
        }.getOrNull() ?: return null

        return expenses.asSequence()
            .filter { expense ->
                val expenseDate = runCatching { LocalDate.parse(expense.date) }.getOrNull()
                    ?: return@filter false
                !expenseDate.isBefore(cycleStart) &&
                    !expenseDate.isAfter(dueDate) &&
                    expense.title.equals(payment.title, ignoreCase = true) &&
                    expense.category.equals(payment.category, ignoreCase = true) &&
                    runCatching { Money.fromLegacyRubles(expense.amount).minorUnits }
                        .getOrNull() == expectedAmountMinorUnits
            }
            .maxByOrNull { it.date }
    }

    fun unpaidInPeriod(
        payments: List<RecurringPayment>,
        expenses: List<Expense>,
        periodStart: LocalDate,
        periodEnd: LocalDate,
        today: LocalDate
    ): List<UnpaidRecurringPayment> {
        if (periodEnd.isBefore(periodStart)) return emptyList()
        val result = mutableListOf<UnpaidRecurringPayment>()
        var month = YearMonth.from(periodStart)
        val lastMonth = YearMonth.from(periodEnd)

        while (!month.isAfter(lastMonth)) {
            payments.asSequence()
                .filter { it.active && !it.isCompleted(month) }
                .forEach { payment ->
                    val dueDate = payment.dueDate(month)
                    if (dueDate.isBefore(periodStart) || dueDate.isAfter(periodEnd)) return@forEach

                    val alreadyRecorded = matchingExpenseForOccurrence(
                        payment = payment,
                        month = month,
                        expenses = expenses
                    ) != null
                    if (!alreadyRecorded) {
                        result += UnpaidRecurringPayment(
                            payment = payment,
                            dueDate = dueDate,
                            isOverdue = dueDate.isBefore(today)
                        )
                    }
                }
            month = month.plusMonths(1)
        }
        return result.sortedBy { it.dueDate }
    }

    /**
     * Sum unspent one-off expenses dated after today and unpaid recurring payments
     * due today or later in the selected reporting period. The unpaid list is
     * already reconciled against matching expense rows, preventing double counts.
     */
    fun futurePlannedAmountInCategory(
        unpaidPayments: List<UnpaidRecurringPayment>,
        expenses: List<Expense>,
        category: String,
        periodStart: LocalDate,
        periodEnd: LocalDate,
        today: LocalDate
    ): Double {
        if (category.isBlank() ||
            category.equals("Перенос средств", ignoreCase = true) ||
            periodEnd.isBefore(periodStart)
        ) return 0.0

        val enteredFutureExpenses = expenses.asSequence()
            .filter { expense ->
                expense.category.equals(category, ignoreCase = true) &&
                    !expense.category.equals("Перенос средств", ignoreCase = true) &&
                    expense.date > today.toString() &&
                    expense.date >= periodStart.toString() &&
                    expense.date <= periodEnd.toString()
            }
            .sumOf { it.amount.coerceAtLeast(0.0) }

        val upcomingRecurringPayments = unpaidPayments.asSequence()
            .filter { unpaid ->
                unpaid.payment.category.equals(category, ignoreCase = true) &&
                    !unpaid.dueDate.isBefore(today) &&
                    !unpaid.dueDate.isBefore(periodStart) &&
                    !unpaid.dueDate.isAfter(periodEnd)
            }
            .sumOf { it.payment.amount.coerceAtLeast(0.0) }

        return enteredFutureExpenses + upcomingRecurringPayments
    }
}

internal fun renameRecurringPaymentCategories(
    payments: List<RecurringPayment>,
    renameMap: Map<String, String>
): List<RecurringPayment> {
    val normalized = renameMap.entries.associate { it.key.trim().lowercase(Locale.ROOT) to it.value }
    return payments.map { payment ->
        val renamed = normalized[payment.category.trim().lowercase(Locale.ROOT)] ?: payment.category
        if (renamed == payment.category) payment else payment.copy(category = renamed)
    }
}

class RecurringPaymentStore(
    context: Context,
    preferencesFileName: String = "thunbudget"
) {
    companion object {
        const val KEY = "recurring_payments_v1"
    }

    private val prefs = context.applicationContext.getSharedPreferences(
        preferencesFileName,
        Context.MODE_PRIVATE
    )

    fun load(): List<RecurringPayment> = runCatching {
        val array = JSONArray(prefs.getString(KEY, "[]") ?: "[]")
        (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            val completed = row.optJSONArray("completedMonths") ?: JSONArray()
            RecurringPayment(
                id = row.getString("id"),
                title = row.getString("title"),
                amount = row.getDouble("amount"),
                category = row.getString("category"),
                dayOfMonth = row.getInt("dayOfMonth"),
                active = row.optBoolean("active", true),
                completedMonths = (0 until completed.length()).map { completed.getString(it) }.toSet()
            )
        }
    }.getOrDefault(emptyList())

    fun save(items: List<RecurringPayment>) {
        require(items.map { it.id }.distinct().size == items.size)
        val array = JSONArray()
        items.forEach { item ->
            val completed = JSONArray()
            item.completedMonths.sorted().forEach(completed::put)
            array.put(JSONObject()
                .put("id", item.id).put("title", item.title).put("amount", item.amount)
                .put("category", item.category).put("dayOfMonth", item.dayOfMonth)
                .put("active", item.active).put("completedMonths", completed))
        }
        check(prefs.edit().putString(KEY, array.toString()).commit()) { "Не удалось сохранить регулярные платежи." }
    }

    fun pendingFor(date: LocalDate): List<RecurringPayment> = load().filter {
        it.active && it.dueDate(YearMonth.from(date)) <= date && !it.isCompleted(YearMonth.from(date))
    }

    fun markCompleted(id: String, month: YearMonth): Boolean {
        val rows = load()
        val target = rows.firstOrNull { it.id == id } ?: return false
        save(rows.map { if (it.id == id) it.copy(completedMonths = it.completedMonths + month.toString()) else it })
        return true
    }
}

internal data class RecurringPaymentReminder(
    val payment: RecurringPayment,
    val dueDate: LocalDate,
    val isDayBefore: Boolean
)

/**
 * Returns only the two intended reminder moments: the calendar day before
 * a payment and the payment date itself. Overdue payments are deliberately excluded.
 */
internal fun recurringPaymentRemindersFor(
    payments: List<RecurringPayment>,
    today: LocalDate
): List<RecurringPaymentReminder> {
    val tomorrow = today.plusDays(1)
    return payments.asSequence()
        .filter { it.active }
        .flatMap { payment ->
            sequenceOf(today, tomorrow).mapNotNull { targetDate ->
                val month = YearMonth.from(targetDate)
                val dueDate = payment.dueDate(month)
                if (dueDate != targetDate || payment.isCompleted(month)) {
                    null
                } else {
                    RecurringPaymentReminder(payment, dueDate, isDayBefore = targetDate == tomorrow)
                }
            }
        }
        .sortedWith(compareBy<RecurringPaymentReminder> { it.dueDate }.thenBy { it.payment.title })
        .toList()
}