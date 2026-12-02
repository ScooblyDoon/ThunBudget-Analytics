package ru.scooblydoon.thunbudget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.res.ColorStateList
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.widget.RemoteViews
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

open class BaseBudgetWidgetProvider : AppWidgetProvider() {
    protected open val widgetAxis: BudgetWidgetAxis = BudgetWidgetAxis.HORIZONTAL

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pendingResult = goAsync()
        BudgetWidgetRenderer.update(context, manager, ids, widgetAxis) {
            pendingResult.finish()
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val pendingResult = goAsync()
        BudgetWidgetRenderer.update(
            context, appWidgetManager, intArrayOf(appWidgetId), widgetAxis, newOptions
        ) {
            pendingResult.finish()
        }
    }
}

/** Horizontal compact variant: minimum 2x1 cells. */
class BudgetWidgetProvider : BaseBudgetWidgetProvider() {
    companion object {
        fun refreshAll(context: Context) = BudgetWidgetRenderer.refreshAll(context)
    }
}

/** Vertical compact variant: minimum 1x2 cells. Both variants share the same data and renderer. */
class BudgetWidgetVerticalProvider : BaseBudgetWidgetProvider() {
    override val widgetAxis: BudgetWidgetAxis = BudgetWidgetAxis.VERTICAL
}

internal object BudgetWidgetRenderer {
    private const val ACTION_TOGGLE_PRIVACY = "ru.scooblydoon.thunbudget.WIDGET_TOGGLE_PRIVACY"
    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updateMutex = Mutex()

    fun refreshAll(context: Context) {
        updateScope.launch {
            updateMutex.withLock {
                val manager = AppWidgetManager.getInstance(context)
                val summary = loadSummary(context)
                refreshProvider(context, manager, BudgetWidgetProvider::class.java, BudgetWidgetAxis.HORIZONTAL, summary)
                refreshProvider(context, manager, BudgetWidgetVerticalProvider::class.java, BudgetWidgetAxis.VERTICAL, summary)
            }
        }
    }

    private fun refreshProvider(
        context: Context,
        manager: AppWidgetManager,
        provider: Class<out AppWidgetProvider>,
        axis: BudgetWidgetAxis,
        summary: BudgetWidgetSummary?
    ) {
        val component = ComponentName(context, provider)
        manager.getAppWidgetIds(component).forEach { widgetId ->
            publishUpdate(context, manager, widgetId, axis, manager.getAppWidgetOptions(widgetId), summary)
        }
    }

    fun update(
        context: Context,
        manager: AppWidgetManager,
        widgetIds: IntArray,
        axis: BudgetWidgetAxis,
        suppliedOptions: Bundle? = null,
        onComplete: () -> Unit = {}
    ) {
        updateScope.launch {
            try {
                updateMutex.withLock {
                    val summary = loadSummary(context)
                    widgetIds.forEach { widgetId ->
                        val options = if (widgetIds.size == 1 && suppliedOptions != null) {
                            suppliedOptions
                        } else {
                            manager.getAppWidgetOptions(widgetId)
                        }
                        publishUpdate(context, manager, widgetId, axis, options, summary)
                    }
                }
            } finally {
                onComplete()
            }
        }
    }

    private suspend fun loadSummary(context: Context): BudgetWidgetSummary? =
        try {
            BudgetWidgetSummaryFactory.create(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    private fun publishUpdate(
        context: Context,
        manager: AppWidgetManager,
        widgetId: Int,
        axis: BudgetWidgetAxis,
        options: Bundle,
        summary: BudgetWidgetSummary?
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sizes = options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            if (!sizes.isNullOrEmpty()) {
                val mapped = sizes.associateWith { size ->
                    val mode = BudgetWidgetLayoutSelector.select(axis, size.width, size.height)
                    createViews(context, summary, mode, widgetId)
                }
                manager.updateAppWidget(widgetId, RemoteViews(mapped))
                return
            }
        }

        val size = legacySize(context, options)
        val mode = BudgetWidgetLayoutSelector.select(axis, size.first, size.second)
        manager.updateAppWidget(widgetId, createViews(context, summary, mode, widgetId))
    }

    private fun legacySize(context: Context, options: Bundle): Pair<Float, Float> {
        val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).toFloat()
        val maxWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH).toFloat()
        val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).toFloat()
        val maxHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).toFloat()
        return if (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            (maxWidth.takeIf { it > 0f } ?: minWidth) to
                (minHeight.takeIf { it > 0f } ?: maxHeight)
        } else {
            (minWidth.takeIf { it > 0f } ?: maxWidth) to
                (maxHeight.takeIf { it > 0f } ?: minHeight)
        }
    }

    private fun createViews(
        context: Context,
        summary: BudgetWidgetSummary?,
        mode: BudgetWidgetLayout,
        widgetId: Int
    ): RemoteViews {
        val layout = when (mode) {
            BudgetWidgetLayout.COMPACT_HORIZONTAL -> R.layout.widget_budget
            BudgetWidgetLayout.COMPACT_VERTICAL -> R.layout.widget_budget_vertical
            BudgetWidgetLayout.COMPACT_DETAILS -> R.layout.widget_budget_details
            BudgetWidgetLayout.VERTICAL_TALL -> R.layout.widget_budget_vertical_tall
            BudgetWidgetLayout.MEDIUM -> R.layout.widget_budget_medium
            BudgetWidgetLayout.TALL -> R.layout.widget_budget_tall
            BudgetWidgetLayout.LARGE -> R.layout.widget_budget_large
        }
        val views = RemoteViews(context.packageName, layout)
        val dark = summary?.isDarkTheme
            ?: context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE).getBoolean("dark_theme", false)
        val hideAmounts = summary?.hideAmounts
            ?: context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE).getBoolean("widget_hide_amounts", false)

        views.setInt(
            R.id.widget_root,
            "setBackgroundResource",
            if (dark) R.drawable.widget_budget_background_dark else R.drawable.widget_budget_background
        )
        applyData(views, summary, mode, hideAmounts)
        applyProgressTheme(views, mode, dark)
        if (mode in setOf(
            BudgetWidgetLayout.COMPACT_DETAILS,
            BudgetWidgetLayout.MEDIUM,
            BudgetWidgetLayout.TALL,
            BudgetWidgetLayout.LARGE
        )) {
            applyActionTheme(views, dark)
        }
        applyAssistantTheme(views, dark)
        attachRootAction(context, views, widgetId)
        attachAssistantAction(context, views, widgetId)
        if (mode in setOf(
            BudgetWidgetLayout.COMPACT_DETAILS,
            BudgetWidgetLayout.MEDIUM,
            BudgetWidgetLayout.TALL,
            BudgetWidgetLayout.LARGE
        )) {
            attachQuickActions(context, views, widgetId)
            attachPrivacyToggle(context, views, widgetId, hideAmounts)
        }
        return views
    }

    private fun applyProgressTheme(views: RemoteViews, mode: BudgetWidgetLayout, dark: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            mode == BudgetWidgetLayout.COMPACT_VERTICAL ||
            mode == BudgetWidgetLayout.VERTICAL_TALL
        ) return
        val progressColor = if (dark) 0xFF55466D.toInt() else 0xFFEEF2F7.toInt()
        val trackColor = if (dark) 0xFF9A84D4.toInt() else 0xFF718399.toInt()
        views.setColorStateList(
            R.id.widget_progress,
            "setProgressTintList",
            ColorStateList.valueOf(progressColor)
        )
        views.setColorStateList(
            R.id.widget_progress,
            "setProgressBackgroundTintList",
            ColorStateList.valueOf(trackColor)
        )
    }

    private fun applyAssistantTheme(views: RemoteViews, dark: Boolean) {
        val tint = if (dark) 0xFF302443.toInt() else 0xFFEEF2F7.toInt()
        val background = if (dark) {
            R.drawable.widget_budget_action_background_dark
        } else {
            R.drawable.widget_budget_action_background
        }
        views.setInt(R.id.widget_assistant, "setBackgroundResource", background)
        views.setInt(R.id.widget_assistant, "setColorFilter", tint)
    }

    private fun applyActionTheme(views: RemoteViews, dark: Boolean) {
        val textColor = if (dark) 0xFF302443.toInt() else 0xFFEEF2F7.toInt()
        val background = if (dark) {
            R.drawable.widget_budget_action_background_dark
        } else {
            R.drawable.widget_budget_action_background
        }
        listOf(R.id.widget_add_expense, R.id.widget_add_income).forEach { id ->
            views.setTextColor(id, textColor)
            views.setInt(id, "setBackgroundResource", background)
        }
        views.setTextColor(
            R.id.widget_privacy,
            if (dark) 0xFF302443.toInt() else 0xFFEEF2F7.toInt()
        )
    }

    private fun applyData(
        views: RemoteViews,
        summary: BudgetWidgetSummary?,
        mode: BudgetWidgetLayout,
        hideAmounts: Boolean
    ) {
        val dark = summary?.isDarkTheme ?: false
        val content = if (dark) 0xFF302443.toInt() else 0xFFEEF2F7.toInt()
        val secondary = if (dark) 0xFF473454.toInt() else 0xFFC6D0DC.toInt()

        fun text(id: Int, value: String, color: Int = content) {
            views.setTextViewText(id, value)
            views.setTextColor(id, color)
        }
        fun money(value: Double): String =
            if (hideAmounts) "••••" else BudgetWidgetSummaryFactory.formatMoney(value)
        fun compactMoney(value: Double): String =
            if (hideAmounts) "••••" else BudgetWidgetSummaryFactory.formatCompactMoney(value)
        fun periodLabel(data: BudgetWidgetSummary): String =
            "${data.periodStart.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM"))}–${data.periodEnd.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM"))}"
        fun safeDailyLabel(data: BudgetWidgetSummary): String =
            if (data.remaining < 0.0) "ДЕФИЦИТ" else "МОЖНО В ДЕНЬ"

        if (summary == null) {
            when (mode) {
                BudgetWidgetLayout.COMPACT_HORIZONTAL -> {
                    text(R.id.widget_brand, "ThunBudget")
                    text(R.id.widget_period, "Откройте приложение", secondary)
                    text(R.id.widget_daily_label, "ДОСТУПНО В ДЕНЬ", secondary)
                    text(R.id.widget_daily, "—")
                    text(R.id.widget_remaining_label, "ОСТАТОК", secondary)
                    text(R.id.widget_remaining, "—")
                    views.setProgressBar(R.id.widget_progress, 100, 0, false)
                }
                BudgetWidgetLayout.COMPACT_VERTICAL,
                BudgetWidgetLayout.VERTICAL_TALL -> {
                    text(R.id.widget_daily_label, "В ДЕНЬ", secondary)
                    text(R.id.widget_daily, "—")
                    text(R.id.widget_remaining_label, "ОСТАТОК", secondary)
                    text(R.id.widget_remaining, "—")
                    text(R.id.widget_period, "Откройте приложение", secondary)
                }
                else -> {
                    text(R.id.widget_brand, "ThunBudget")
                    text(R.id.widget_period, "Откройте приложение", secondary)
                    text(R.id.widget_daily_label, "ДОСТУПНО В ДЕНЬ", secondary)
                    text(R.id.widget_daily, "—")
                    text(R.id.widget_remaining_label, "ОСТАТОК БЮДЖЕТА", secondary)
                    text(R.id.widget_remaining, "—")
                    text(R.id.widget_spent_label, "Учтено", secondary)
                    text(R.id.widget_spent, "—")
                    text(R.id.widget_income_label, "Доход периода", secondary)
                    text(R.id.widget_income, "—")
                    text(R.id.widget_days, "")
                    views.setProgressBar(R.id.widget_progress, 100, 0, false)
                    text(R.id.widget_progress_text, "Данные пока недоступны", secondary)
                }
            }
            return
        }

        val dailyLabel = safeDailyLabel(summary)
        val dailyText = money(summary.dailyAvailableAmount)
        when (mode) {
            BudgetWidgetLayout.COMPACT_HORIZONTAL -> {
                text(R.id.widget_brand, "ThunBudget")
                text(R.id.widget_period, periodLabel(summary), secondary)
                text(R.id.widget_daily_label, dailyLabel, secondary)
                text(R.id.widget_daily, compactMoney(summary.dailyAvailableAmount))
                text(R.id.widget_remaining_label, "ОСТАТОК", secondary)
                text(R.id.widget_remaining, compactMoney(summary.remaining))
                views.setProgressBar(R.id.widget_progress, 100, summary.progressPercent, false)
            }
            BudgetWidgetLayout.COMPACT_VERTICAL,
            BudgetWidgetLayout.VERTICAL_TALL -> {
                text(R.id.widget_daily_label, if (summary.remaining < 0.0) "ДЕФИЦИТ" else "В ДЕНЬ", secondary)
                text(R.id.widget_daily, compactMoney(summary.dailyAvailableAmount))
                text(R.id.widget_remaining_label, "ОСТАТОК", secondary)
                text(R.id.widget_remaining, compactMoney(summary.remaining))
                text(R.id.widget_period, periodLabel(summary), secondary)
            }
            BudgetWidgetLayout.COMPACT_DETAILS -> {
                applyCommonMetrics(views, summary, ::compactMoney, ::text, ::periodLabel, ::safeDailyLabel)
                applyForecastMetrics(views, summary, ::compactMoney, ::compactMoney, ::text, compact = true)
                text(R.id.widget_days, "${summary.daysRemaining} дн. осталось", secondary)
            }
            BudgetWidgetLayout.VERTICAL_TALL -> {
                text(R.id.widget_daily_label, if (summary.remaining < 0.0) "ДЕФИЦИТ" else "В ДЕНЬ", secondary)
                text(R.id.widget_daily, compactMoney(summary.dailyAvailableAmount))
                text(R.id.widget_period, periodLabel(summary), secondary)
                text(R.id.widget_remaining_label, "ОСТАТОК", secondary)
                text(R.id.widget_remaining, compactMoney(summary.remaining))
            }
            BudgetWidgetLayout.MEDIUM -> {
                applyCommonMetrics(views, summary, ::money, ::text, ::periodLabel, ::safeDailyLabel)
                applyForecastMetrics(views, summary, ::money, ::compactMoney, ::text, compact = false)
                text(R.id.widget_days, "${summary.daysRemaining} дн. осталось", secondary)
            }
            BudgetWidgetLayout.TALL -> {
                applyCommonMetrics(views, summary, ::money, ::text, ::periodLabel, ::safeDailyLabel)
                applyForecastMetrics(views, summary, ::money, ::compactMoney, ::text, compact = false)
                text(R.id.widget_days, "${summary.daysRemaining} дн. осталось", secondary)
                val next = summary.upcomingPayments.firstOrNull()
                text(
                    R.id.widget_payment_1_label,
                    next?.let { if (it.isOverdue) "Просроченный платёж" else "Следующий платёж" } ?: "Предстоящие платежи",
                    secondary
                )
                text(
                    R.id.widget_payment_1_value,
                    next?.let { "${it.title} · ${it.dueDate.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM"))} · ${money(it.amount)}" }
                        ?: "Нет платежей до конца периода"
                )
            }
            BudgetWidgetLayout.LARGE -> {
                applyCommonMetrics(views, summary, ::money, ::text, ::periodLabel, ::safeDailyLabel)
                applyForecastMetrics(views, summary, ::money, ::compactMoney, ::text, compact = false)
                text(R.id.widget_days, "${summary.daysRemaining} дн. осталось", secondary)
                text(R.id.widget_category_heading, "Категории, требующие внимания", content)
                text(R.id.widget_payment_heading, "Предстоящие платежи", content)
                applyCategoryRiskRows(views, summary, ::money, ::text, secondary)
                applyPaymentRows(views, summary, ::money, ::text, secondary)
                text(R.id.widget_updated, "Обновлено ${java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))}", secondary)
            }
        }
    }

    private fun applyForecastMetrics(
        views: RemoteViews,
        summary: BudgetWidgetSummary,
        money: (Double) -> String,
        compactMoney: (Double) -> String,
        text: (Int, String, Int) -> Unit,
        compact: Boolean
    ) {
        val content = if (summary.isDarkTheme) 0xFF302443.toInt() else 0xFFEEF2F7.toInt()
        val secondary = if (summary.isDarkTheme) 0xFF473454.toInt() else 0xFFC6D0DC.toInt()
        text(R.id.widget_spent_label, "РАСХОДЫ", secondary)
        text(R.id.widget_spent, money(summary.actualSpent), content)
        text(R.id.widget_income_label, "ПРЕДСТОЯЩИЕ ПЛАТЕЖИ", secondary)
        text(R.id.widget_income, money(summary.upcomingPaymentsAmount), content)

        val forecastHint = summary.forecastRemaining?.let { remaining ->
            val label = if (remaining < 0.0) "дефицит по прогнозу" else "остаток по прогнозу"
            "$label ${compactMoney(kotlin.math.abs(remaining))}"
        } ?: "прогноз появится после первых расходов"
        val progressLabel = if (compact) {
            "${summary.progressPercent}% факт · $forecastHint"
        } else {
            "${summary.progressPercent}% по факту · $forecastHint"
        }
        text(R.id.widget_progress_text, progressLabel, secondary)
    }

    private fun applyCommonMetrics(
        views: RemoteViews,
        summary: BudgetWidgetSummary,
        money: (Double) -> String,
        text: (Int, String, Int) -> Unit,
        periodLabel: (BudgetWidgetSummary) -> String,
        dailyLabel: (BudgetWidgetSummary) -> String
    ) {
        val content = if (summary.isDarkTheme) 0xFF302443.toInt() else 0xFFEEF2F7.toInt()
        val secondary = if (summary.isDarkTheme) 0xFF473454.toInt() else 0xFFC6D0DC.toInt()
        text(R.id.widget_brand, "ThunBudget", content)
        text(R.id.widget_period, periodLabel(summary), secondary)
        text(R.id.widget_daily_label, dailyLabel(summary), secondary)
        text(R.id.widget_daily, money(summary.dailyAvailableAmount), content)
        text(R.id.widget_remaining_label, "ОСТАТОК БЮДЖЕТА", secondary)
        text(R.id.widget_remaining, money(summary.remaining), content)
        text(R.id.widget_spent_label, "Факт сейчас", secondary)
        text(R.id.widget_spent, money(summary.actualSpent), content)
        text(R.id.widget_income_label, "Доход периода", secondary)
        text(R.id.widget_income, money(summary.periodIncome), content)
        views.setProgressBar(R.id.widget_progress, 100, summary.progressPercent, false)
    }

    private fun applyCategoryRiskRows(
        views: RemoteViews,
        summary: BudgetWidgetSummary,
        money: (Double) -> String,
        text: (Int, String, Int) -> Unit,
        secondary: Int
    ) {
        val risks = summary.categoryRisks
        if (risks.isEmpty()) {
            text(R.id.widget_category_1_name, "Категории в норме", secondary)
            text(R.id.widget_category_1_value, "Нет риска превышения", secondary)
            views.setViewVisibility(R.id.widget_category_2_row, android.view.View.GONE)
            views.setViewVisibility(R.id.widget_category_3_row, android.view.View.GONE)
            return
        }
        val ids = listOf(
            Triple(R.id.widget_category_1_row, R.id.widget_category_1_name, R.id.widget_category_1_value),
            Triple(R.id.widget_category_2_row, R.id.widget_category_2_name, R.id.widget_category_2_value),
            Triple(R.id.widget_category_3_row, R.id.widget_category_3_name, R.id.widget_category_3_value)
        )
        ids.forEachIndexed { index, (row, name, value) ->
            val risk = risks.getOrNull(index)
            if (risk == null) {
                views.setViewVisibility(row, android.view.View.GONE)
            } else {
                views.setViewVisibility(row, android.view.View.VISIBLE)
                text(name, risk.name, secondary)
                val remaining = String.format(Locale("ru", "RU"), "%.0f%% осталось", risk.remainingPercent)
                text(value, "${money(risk.spent)} · $remaining", secondary)
            }
        }
    }

    private fun applyPaymentRows(
        views: RemoteViews,
        summary: BudgetWidgetSummary,
        money: (Double) -> String,
        text: (Int, String, Int) -> Unit,
        secondary: Int
    ) {
        val payments = summary.upcomingPayments
        val first = payments.getOrNull(0)
        text(
            R.id.widget_payment_1_label,
            first?.let { if (it.isOverdue) "Просрочен" else "Следующий платёж" } ?: "Платежи",
            secondary
        )
        text(
            R.id.widget_payment_1_value,
            first?.let {
                "${it.title} · ${it.dueDate.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM"))} · ${money(it.amount)}"
            } ?: "Нет неоплаченных платежей",
            secondary
        )
        val second = payments.getOrNull(1)
        if (second == null) {
            views.setViewVisibility(R.id.widget_payment_2_row, android.view.View.GONE)
        } else {
            views.setViewVisibility(R.id.widget_payment_2_row, android.view.View.VISIBLE)
            text(
                R.id.widget_payment_2_label,
                if (second.isOverdue) "Просрочен" else "Далее",
                secondary
            )
            text(
                R.id.widget_payment_2_value,
                "${second.title} · ${second.dueDate.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM"))} · ${money(second.amount)}",
                secondary
            )
        }
    }

    private fun attachRootAction(context: Context, views: RemoteViews, widgetId: Int) {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            context,
            widgetId * 100,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, pending)
    }

    private fun attachAssistantAction(context: Context, views: RemoteViews, widgetId: Int) {
        val intent = Intent(context, WidgetQuickEntryActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pending = PendingIntent.getActivity(
            context,
            widgetId * 100 + 4,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_assistant, pending)
    }

    private fun attachQuickActions(context: Context, views: RemoteViews, widgetId: Int) {
        val expenseIntent = Intent(context, MainActivity::class.java).apply {
            putExtra("widget_open_add_expense", true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val incomeIntent = Intent(context, MainActivity::class.java).apply {
            putExtra("widget_open_add_income", true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        views.setOnClickPendingIntent(
            R.id.widget_add_expense,
            PendingIntent.getActivity(
                context, widgetId * 100 + 1, expenseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        views.setOnClickPendingIntent(
            R.id.widget_add_income,
            PendingIntent.getActivity(
                context, widgetId * 100 + 2, incomeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    private fun attachPrivacyToggle(
        context: Context,
        views: RemoteViews,
        widgetId: Int,
        hidden: Boolean
    ) {
        views.setTextViewText(R.id.widget_privacy, if (hidden) "Показать суммы" else "Скрыть суммы")
        val intent = Intent(context, BudgetWidgetPrivacyReceiver::class.java).apply {
            action = ACTION_TOGGLE_PRIVACY
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        }
        val pending = PendingIntent.getBroadcast(
            context,
            widgetId * 100 + 3,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_privacy, pending)
    }
}

class BudgetWidgetPrivacyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != "ru.scooblydoon.thunbudget.WIDGET_TOGGLE_PRIVACY") return
        val prefs = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val hidden = prefs.getBoolean("widget_hide_amounts", false)
        prefs.edit().putBoolean("widget_hide_amounts", !hidden).apply()
        BudgetWidgetProvider.refreshAll(context)
    }
}
