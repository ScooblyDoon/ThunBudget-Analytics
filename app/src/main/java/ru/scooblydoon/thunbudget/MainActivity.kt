package ru.scooblydoon.thunbudget

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Toast
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.core.view.WindowCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal data class PeriodIncome(
    val start: String,
    val end: String,
    val amount: Double,
    val earnedAmount: Double = amount,
    val carryoverAmount: Double = 0.0,
    val additionalAmount: Double = 0.0
)

internal class BudgetStore(
    context: Context,
    private val preferencesFileName: String = "thunbudget"
) {
    companion object {
        const val AUTO_REDISTRIBUTION_ENABLED_KEY = "budget_auto_redistribution_enabled"
        const val REDISTRIBUTION_LEDGER_KEY = "budget_redistribution_ledger_v1"
        private val LEGACY_FINANCIAL_MUTATION_LOCK = Any()
    }
    private val appContext = context.applicationContext
    private val prefs = context.getSharedPreferences(preferencesFileName, Context.MODE_PRIVATE)
    private val incomeLedger = IncomeLedgerRepository(prefs)
    private val flexiblePeriodRepository = FlexiblePeriodRepository(prefs)

    init {
        // Once Room is selected, this object is retained only for device-local
        // preferences. Before Room cutover, legacy normalization is allowed only
        // while no migration lock exists. A concurrent widget/worker constructor
        // must never migrate or restore SharedPreferences during the Room preflight.
        if (!prefs.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
            BudgetStorageBackendSelection.runLegacyStoreInitializationIfAllowed(prefs) {
                initializeLegacyFinancialStoreBestEffort()
            }
        }
    }

    private fun initializeLegacyFinancialStoreBestEffort() {
        incomeLedger.migrateLegacyIfNeeded()
        // Never replace the last good backup with data that fails integrity checks.
        if (!isCurrentDataValid() && hasAutomaticBackup()) restoreAutomaticBackup()
    }

    /**
     * MainActivity invokes this only after installing the durable migration lock
     * and acquiring the shared financial-write gate. It preserves the legacy
     * startup repair behavior, but now fails explicitly if the income ledger
     * cannot be normalized before the source snapshot is fingerprinted.
     */
    fun prepareLegacyFinancialStoreForRoomMigration() {
        BudgetStorageBackendSelection.withLockedLegacyStoreInitialization(prefs) {
            var migrationCompleted = incomeLedger.migrateLegacyIfNeeded()
            if (!isCurrentDataValid() && hasAutomaticBackup()) {
                check(restoreAutomaticBackup()) {
                    "Не удалось восстановить проверенную резервную копию исходного бюджета."
                }
                migrationCompleted = incomeLedger.migrateLegacyIfNeeded()
            }
            check(migrationCompleted && prefs.getBoolean(IncomeLedgerRepository.MIGRATION_KEY, false)) {
                "Не удалось безопасно завершить перенос старого журнала доходов перед миграцией Room."
            }
        }
    }

    fun externalBackupFolder(): String? = prefs.getString(ExternalBackupSettings.URI_KEY, null)
    fun externalBackupLastSuccess(): String? = prefs.getString(ExternalBackupSettings.LAST_SUCCESS_KEY, null)
    fun externalBackupLastError(): String? = prefs.getString(ExternalBackupSettings.LAST_ERROR_KEY, null)

    fun setExternalBackupFolder(uri: String?) {
        val editor = prefs.edit()
        if (uri.isNullOrBlank()) editor.remove(ExternalBackupSettings.URI_KEY).remove(ExternalBackupSettings.LAST_SUCCESS_KEY).remove(ExternalBackupSettings.LAST_ERROR_KEY)
        else editor.putString(ExternalBackupSettings.URI_KEY, uri).remove(ExternalBackupSettings.LAST_SUCCESS_KEY).remove(ExternalBackupSettings.LAST_ERROR_KEY)
        check(editor.commit()) { "Не удалось сохранить настройки внешнего резервирования." }
        if (!uri.isNullOrBlank()) ExternalBackupSettings.schedule(appContext)
    }

    fun validatedBackupSnapshot(): String? = exportBackup().takeIf(::isBackupSnapshotValid)

    fun loadDarkTheme(): Boolean = prefs.getBoolean("dark_theme", false)
    fun saveDarkTheme(enabled: Boolean) {
        prefs.edit().putBoolean("dark_theme", enabled).apply()
        BudgetWidgetProvider.refreshAll(appContext)
    }
    fun loadDashboardOrder(): List<String> {
        val defaults = listOf("period", "budget", "income", "categories")
        val saved = runCatching {
            val array = JSONArray(prefs.getString("dashboard_order", "[]") ?: "[]")
            (0 until array.length()).map { array.getString(it) }.filter { it in defaults }.distinct()
        }.getOrDefault(emptyList())
        return saved + defaults.filterNot { it in saved }
    }
    fun saveDashboardOrder(order: List<String>) {
        val allowed = setOf("period", "budget", "income", "categories")
        require(order.size == allowed.size && order.toSet() == allowed)
        val array = JSONArray()
        order.forEach { array.put(it) }
        check(prefs.edit().putString("dashboard_order", array.toString()).commit())
        saveAutomaticBackup()
    }
    fun loadNavigationOrder(): List<Int> {
        val defaults = (0..5).toList()
        val saved = runCatching {
            val array = JSONArray(prefs.getString("navigation_order", "[]") ?: "[]")
            (0 until array.length()).map { array.getInt(it) }.filter { it in defaults }.distinct()
        }.getOrDefault(emptyList())
        return saved + defaults.filterNot { it in saved }
    }
    fun saveNavigationOrder(order: List<Int>) {
        require(order.size == 6 && order.toSet() == (0..5).toSet())
        val array = JSONArray()
        order.forEach { array.put(it) }
        check(prefs.edit().putString("navigation_order", array.toString()).commit())
        saveAutomaticBackup()
    }

    fun loadIncomeEntries(): List<IncomeEntry> = runCatching { incomeLedger.load() }.getOrDefault(emptyList())

    fun loadPeriodIncomes(): List<PeriodIncome> {
        // This is a read path used by widgets and reminders as well as the main UI.
        // Never allow an incidental read to migrate the canonical journal while
        // Room preflight owns the source snapshot. The dedicated startup migration
        // step is the only path allowed to normalize data under that lock.
        var migrationCompleted = false
        if (!prefs.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
            BudgetStorageBackendSelection.runLegacyStoreInitializationIfAllowed(prefs) {
                migrationCompleted = incomeLedger.migrateLegacyIfNeeded()
            }
        }
        if (migrationCompleted) {
            val entries = runCatching { incomeLedger.load() }.getOrNull()
            if (entries != null) return entries.groupBy { it.periodStart to it.periodEnd }
                .map { (period, rows) ->
                    PeriodIncome(
                        start = period.first,
                        end = period.second,
                        amount = rows.sumOf { it.amount },
                        earnedAmount = rows.filterNot { it.isCarryover }.sumOf { it.amount },
                        carryoverAmount = rows.filter { it.isCarryover }.sumOf { it.amount },
                        additionalAmount = rows.filter { it.isAdditional }.sumOf { it.amount }
                    )
                }
                .sortedBy { it.start }
        }
        // While locked (or after Room cutover), return only the legacy mirror.
        // Reading it is harmless; no SharedPreferences key is changed.
        return runCatching {
            val a = JSONArray(prefs.getString("period_incomes", "[]") ?: "[]")
            (0 until a.length()).map { val o=a.getJSONObject(it); val amount=o.getDouble("amount"); PeriodIncome(o.getString("start"),o.getString("end"),amount,o.optDouble("earnedAmount",amount),o.optDouble("carryoverAmount",0.0),o.optDouble("additionalAmount",0.0)) }
        }.getOrDefault(emptyList())
    }

    private fun writeLegacyIncomeMirror() {
        val a = JSONArray()
        loadPeriodIncomes().forEach { a.put(JSONObject().put("start",it.start).put("end",it.end).put("amount",it.amount).put("earnedAmount",it.earnedAmount).put("carryoverAmount",it.carryoverAmount).put("additionalAmount",it.additionalAmount)) }
        prefs.edit().putString("period_incomes",a.toString()).commit()
    }

    private fun requireCanonicalIncomeJournal() {
        check(incomeLedger.migrateLegacyIfNeeded()) {
            "Не удалось безопасно завершить перенос старого журнала доходов. Запись отменена."
        }
    }

    /**
     * Writes the canonical journal, its compatibility period summary and
     * optionally the expense ledger in one SharedPreferences commit.
     * Callers hold LEGACY_FINANCIAL_MUTATION_LOCK.
     */
    private fun commitIncomeState(
        entries: List<IncomeEntry>,
        expenses: List<Expense>? = null,
        recurringPaymentsJson: String? = null
    ): String? {
        // Every legacy financial commit must preserve the same relationship
        // invariant as Room: a linked carryover income row points to exactly one
        // existing transfer expense and both values represent the same kopecks.
        requireUniqueCarryoverExpenseLinks(entries)
        val persistedExpenses = expenses ?: loadExpenses()
        val expensesById = persistedExpenses.associateBy { it.id }
        entries.forEach { entry ->
            val linkedExpenseId = entry.linkedExpenseId ?: return@forEach
            val linkedExpense = expensesById[linkedExpenseId]
                ?: throw IllegalArgumentException(
                    "Для записи переноса «" + entry.title + "» не найден расход #" + linkedExpenseId + "."
                )
            require(
                Money.fromLegacyRubles(linkedExpense.amount).minorUnits ==
                    Money.fromLegacyRubles(entry.amount).minorUnits
            ) {
                "Сумма переноса «" + entry.title + "» не совпадает со связанным расходом #" + linkedExpenseId + "."
            }
        }
        val incomeJson = incomeLedger.encodeForPersistence(entries)
        val periodRows = entries.groupBy { it.periodStart to it.periodEnd }
            .map { (period, rows) ->
                PeriodIncome(
                    start = period.first,
                    end = period.second,
                    amount = rows.sumOf { it.amount },
                    earnedAmount = rows.filterNot { it.isCarryover }.sumOf { it.amount },
                    carryoverAmount = rows.filter { it.isCarryover }.sumOf { it.amount },
                    additionalAmount = rows.filter { it.isAdditional }.sumOf { it.amount }
                )
            }
            .sortedBy { it.start }
        val periodJson = JSONArray().apply {
            periodRows.forEach { row ->
                put(
                    JSONObject()
                        .put("start", row.start)
                        .put("end", row.end)
                        .put("amount", row.amount)
                        .put("earnedAmount", row.earnedAmount)
                        .put("carryoverAmount", row.carryoverAmount)
                        .put("additionalAmount", row.additionalAmount)
                )
            }
        }.toString()

        val editor = prefs.edit()
            .putString(IncomeLedgerRepository.ENTRIES_KEY, incomeJson)
            .putBoolean(IncomeLedgerRepository.MIGRATION_KEY, true)
            .putString("period_incomes", periodJson)
        expenses?.let { editor.putString("expenses", encodeExpensesForPersistence(it)) }
        recurringPaymentsJson?.let { editor.putString(RecurringPaymentStore.KEY, it) }
        check(editor.commit()) { "Не удалось атомарно сохранить журнал доходов и связанные данные." }
        return runCatching { saveAutomaticBackup() }.exceptionOrNull()?.message
    }

    fun addIncomeEntryAtomically(
        title: String,
        amount: Double,
        date: String,
        start: String,
        end: String,
        isCarryover: Boolean = false,
        linkedExpenseId: Long? = null,
        isAdditional: Boolean = false,
        entryId: String? = null
    ): String? = synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
        requireCanonicalIncomeJournal()
        require(title.isNotBlank() && amount.isFinite() && amount > 0.0)
        val parsedDate = LocalDate.parse(date)
        val parsedStart = LocalDate.parse(start)
        val parsedEnd = LocalDate.parse(end)
        require(!parsedEnd.isBefore(parsedStart) && parsedDate >= parsedStart && parsedDate <= parsedEnd)
        val entry = IncomeEntry(
            id = entryId?.takeIf(String::isNotBlank) ?: java.util.UUID.randomUUID().toString(),
            title = title.trim(),
            amount = amount,
            date = parsedDate.toString(),
            periodStart = parsedStart.toString(),
            periodEnd = parsedEnd.toString(),
            isCarryover = isCarryover,
            linkedExpenseId = linkedExpenseId,
            isAdditional = isAdditional
        )
        val current = incomeLedger.load()
        require(current.none { it.id == entry.id })
        var updatedExpenses: List<Expense>? = null
        if (linkedExpenseId != null) {
            require(isCarryover && !isAdditional) {
                "Связанный расход может быть указан только для переноса."
            }
            require(current.none { it.linkedExpenseId == linkedExpenseId }) {
                "Расход уже связан с другой записью переноса."
            }
            val currentExpenses = loadExpenses()
            require(currentExpenses.any { it.id == linkedExpenseId }) {
                "Связанный расход для переноса не найден."
            }
            updatedExpenses = currentExpenses.map {
                if (it.id == linkedExpenseId) it.copy(amount = amount) else it
            }
        }
        prepareUndoSnapshot()
        commitIncomeState(current + entry, updatedExpenses)
    }

    private fun requireUniqueCarryoverExpenseLinks(entries: List<IncomeEntry>) {
        val linkedIds = entries.mapNotNull { it.linkedExpenseId }
        require(linkedIds.distinct().size == linkedIds.size) {
            "Один расход не может быть связан с несколькими записями переноса."
        }
    }

    fun addCarryoverAtomically(
        expense: Expense,
        entry: IncomeEntry
    ): String? = synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
        requireCanonicalIncomeJournal()
        require(entry.isCarryover && !entry.isAdditional && entry.linkedExpenseId == expense.id) {
            "Перенос должен быть связан с расходом того же идентификатора."
        }
        require(Money.fromLegacyRubles(entry.amount).minorUnits == Money.fromLegacyRubles(expense.amount).minorUnits) {
            "Сумма расхода переноса и доходной записи должна совпадать."
        }
        val currentEntries = incomeLedger.load()
        require(currentEntries.none { it.id == entry.id }) { "Запись переноса уже существует." }
        require(currentEntries.none { it.linkedExpenseId == expense.id }) { "Расход уже связан с другим переносом." }
        val currentExpenses = loadExpenses()
        require(currentExpenses.none { it.id == expense.id }) { "Идентификатор расхода уже используется." }
        prepareUndoSnapshot()
        commitIncomeState(
            currentEntries + entry,
            (currentExpenses + expense).sortedByDescending { it.date }
        )
    }

    fun updateIncomeEntryAtomically(entry: IncomeEntry): String? =
        synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
            requireCanonicalIncomeJournal()
            val currentEntries = incomeLedger.load()
            require(currentEntries.any { it.id == entry.id }) { "Запись дохода не найдена." }
            val original = currentEntries.single { it.id == entry.id }
            val updatedEntries = currentEntries.map { if (it.id == entry.id) entry else it }
            requireUniqueCarryoverExpenseLinks(updatedEntries)
            val originalExpenses = loadExpenses()
            var currentExpenses = originalExpenses
            val oldLinkedId = original.linkedExpenseId
            val newLinkedId = entry.linkedExpenseId

            if (oldLinkedId != null && oldLinkedId != newLinkedId &&
                updatedEntries.none { it.linkedExpenseId == oldLinkedId }
            ) {
                currentExpenses = currentExpenses.filterNot { it.id == oldLinkedId }
            }
            if (newLinkedId != null) {
                require(entry.isCarryover && !entry.isAdditional) {
                    "Связанный расход может быть указан только для переноса."
                }
                require(currentExpenses.any { it.id == newLinkedId }) {
                    "Связанный расход переноса не найден."
                }
                currentExpenses = currentExpenses.map {
                    if (it.id == newLinkedId) it.copy(amount = entry.amount) else it
                }
            }
            val updatedExpenses = currentExpenses.takeIf { it != originalExpenses }
            prepareUndoSnapshot()
            commitIncomeState(updatedEntries, updatedExpenses)
        }

    fun deleteIncomeEntryAtomically(id: String): String? =
        synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
            requireCanonicalIncomeJournal()
            val currentEntries = incomeLedger.load()
            val target = currentEntries.firstOrNull { it.id == id }
                ?: error("Запись дохода не найдена.")
            val updatedEntries = currentEntries.filterNot { it.id == id }
            val linkedId = target.linkedExpenseId
            val updatedExpenses = if (linkedId != null && updatedEntries.none { it.linkedExpenseId == linkedId }) {
                loadExpenses().filterNot { it.id == linkedId }
            } else null
            prepareUndoSnapshot()
            commitIncomeState(updatedEntries, updatedExpenses)
        }

    fun setPeriodIncomeTotalAtomically(start: String, end: String, amount: Double): String? =
        synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
            requireCanonicalIncomeJournal()
            val updatedEntries = IncomeLedgerRules.replacePrimaryIncome(
                incomeLedger.load(), start, end, amount
            )
            prepareUndoSnapshot()
            commitIncomeState(updatedEntries)
        }

    fun addIncomeEntry(
        title: String,
        amount: Double,
        date: String,
        start: String,
        end: String,
        isCarryover: Boolean = false,
        linkedExpenseId: Long? = null,
        isAdditional: Boolean = false
    ) {
        val backupWarning = addIncomeEntryAtomically(
            title, amount, date, start, end,
            isCarryover, linkedExpenseId, isAdditional
        )
        check(backupWarning == null) {
            backupWarning ?: "Не удалось сохранить автоматическую резервную копию."
        }
    }

    fun setPeriodIncomeTotal(start: String, end: String, amount: Double) {
        val backupWarning = setPeriodIncomeTotalAtomically(start, end, amount)
        check(backupWarning == null) {
            backupWarning ?: "Не удалось сохранить автоматическую резервную копию."
        }
    }

    fun updateIncomeEntry(entry: IncomeEntry) {
        val backupWarning = updateIncomeEntryAtomically(entry)
        check(backupWarning == null) {
            backupWarning ?: "Не удалось сохранить автоматическую резервную копию."
        }
    }

    fun deleteIncomeEntry(id: String) {
        val backupWarning = deleteIncomeEntryAtomically(id)
        check(backupWarning == null) {
            backupWarning ?: "Не удалось сохранить автоматическую резервную копию."
        }
    }

    fun savePeriodIncomes(items: List<PeriodIncome>) {
        val a=JSONArray(); items.forEach { a.put(JSONObject().put("start",it.start).put("end",it.end).put("amount",it.amount).put("earnedAmount",it.earnedAmount).put("carryoverAmount",it.carryoverAmount).put("additionalAmount",it.additionalAmount)) }
        prefs.edit().putString("period_incomes",a.toString()).commit()
        saveAutomaticBackup()
    }
    fun loadIncome() = prefs.getString("income", "100000")!!.toDoubleOrNull() ?: 100000.0
    fun saveIncome(value: Double) { prefs.edit().putString("income", value.toString()).commit(); saveAutomaticBackup() }
    fun loadSavingsGoal() = prefs.getString("savings", "10")!!.toDoubleOrNull() ?: 10.0
    fun saveSavingsGoal(value: Double) { prefs.edit().putString("savings", value.toString()).commit(); saveAutomaticBackup() }
    fun loadPeriodStart() = prefs.getString("period_start", null)
    fun loadPeriodEnd() = prefs.getString("period_end", null)
    fun loadSelectedPeriod(): Int? = prefs.getInt("selected_reporting_period", -2).takeIf { it in -1..1 }
    fun saveSelectedPeriod(period: Int) {
        require(period in -1..1)
        check(prefs.edit().putInt("selected_reporting_period", period).commit())
    }
    fun savePeriodSelection(selectedPeriod: Int, start: String, end: String) {
        require(selectedPeriod in -1..1)
        val parsedStart = LocalDate.parse(start)
        val parsedEnd = LocalDate.parse(end)
        require(!parsedEnd.isBefore(parsedStart)) {
            "Окончание отчётного периода раньше его начала."
        }
        check(
            prefs.edit()
                .putInt("selected_reporting_period", selectedPeriod)
                .putString("period_start", parsedStart.toString())
                .putString("period_end", parsedEnd.toString())
                .commit()
        ) { "Не удалось сохранить выбранный отчётный период." }
        saveAutomaticBackup()
        BudgetWidgetProvider.refreshAll(appContext)
    }
    fun savePeriod(start:String,end:String) { prefs.edit().putString("period_start",start).putString("period_end",end).commit(); saveAutomaticBackup() }
    fun loadFirstPeriodStartDay(): Int = (prefs.getString("reporting_first_start_day", "9")?.toIntOrNull() ?: 9).coerceIn(1, 31)
    fun loadFirstPeriodEndDay(): Int = (prefs.getString("reporting_first_end_day", "23")?.toIntOrNull() ?: 23).coerceIn(1, 31)
    fun saveReportingPeriodDays(startDay: Int, endDay: Int) {
        require(startDay in 1..31 && endDay in startDay..31)
        check(prefs.edit().putString("reporting_first_start_day", startDay.toString()).putString("reporting_first_end_day", endDay.toString()).commit())
        saveAutomaticBackup()
    }
    fun loadCategories(): List<BudgetCategory> {
        val raw = prefs.getString("categories", null) ?: return listOf(
            BudgetCategory("Продукты", 25.0), BudgetCategory("Транспорт", 10.0),
            BudgetCategory("Жильё и ЖКХ", 20.0), BudgetCategory("Кафе и развлечения", 10.0),
            BudgetCategory("Покупки", 10.0), BudgetCategory("Здоровье", 5.0),
            BudgetCategory("Накопления", 10.0), BudgetCategory("Другое", 10.0, protectedFromRedistribution = false),
            BudgetCategory(BudgetAllocationCalculator.RESERVE_CATEGORY, 0.0)
        )
        return runCatching {
            val a = JSONArray(raw); (0 until a.length()).map { val o=a.getJSONObject(it)
                BudgetCategory(
                    o.getString("name"), o.getDouble("percent"),
                    if (o.has("protectedFromRedistribution") && !o.isNull("protectedFromRedistribution"))
                        o.getBoolean("protectedFromRedistribution") else null,
                    priorityCategory = o.optBoolean("priorityCategory", false),
                    minimumProtectedRemainingPercent = o.optDouble("minimumProtectedRemainingPercent", 20.0)
                )
            }
        }.getOrDefault(emptyList())
    }
    fun loadAutoAllocationEnabled(): Boolean = prefs.getBoolean("analytics_auto_allocation", false)
    fun saveAutoAllocationEnabled(enabled: Boolean) { prefs.edit().putBoolean("analytics_auto_allocation", enabled).commit() }
    fun loadAutoRedistributionEnabled(): Boolean = prefs.getBoolean(AUTO_REDISTRIBUTION_ENABLED_KEY, false)
    fun saveAutoRedistributionEnabled(enabled: Boolean) {
        check(prefs.edit().putBoolean(AUTO_REDISTRIBUTION_ENABLED_KEY, enabled).commit()) {
            "Не удалось сохранить настройку автоматического перераспределения."
        }
        saveAutomaticBackup()
    }
    fun loadBudgetRedistributionLedger(): List<AppliedBudgetRedistributionTransfer> =
        BudgetRedistributionLedgerCodec.decode(
            prefs.getString(REDISTRIBUTION_LEDGER_KEY, null)
                ?: BudgetRedistributionLedgerCodec.encode(emptyList())
        )
    fun removeBudgetRedistributionProposal(fingerprint: String): List<AppliedBudgetRedistributionTransfer> {
        require(fingerprint.matches(Regex("[0-9a-f]{64}"))) { "Некорректный идентификатор переноса." }
        val previous = loadBudgetRedistributionLedger()
        val updated = previous.filterNot { it.proposalFingerprint == fingerprint }
        check(updated.size < previous.size) { "Перенос уже отменён или не найден." }
        val encoded = BudgetRedistributionLedgerCodec.encode(updated)
        check(prefs.edit().putString(REDISTRIBUTION_LEDGER_KEY, encoded).commit()) {
            "Не удалось отменить перенос бюджета."
        }
        saveAutomaticBackup()
        return updated
    }

    fun removeBudgetRedistributionForPeriod(
        start: LocalDate,
        end: LocalDate
    ): List<AppliedBudgetRedistributionTransfer> {
        require(!end.isBefore(start)) { "Некорректные даты периода для отмены перераспределения." }
        val previous = loadBudgetRedistributionLedger()
        val updated = previous.filterNot { it.periodStart == start && it.periodEnd == end }
        check(updated.size < previous.size) { "За выбранный период нет применённых переносов." }
        check(
            prefs.edit()
                .putString(REDISTRIBUTION_LEDGER_KEY, BudgetRedistributionLedgerCodec.encode(updated))
                .putBoolean(AUTO_REDISTRIBUTION_ENABLED_KEY, false)
                .commit()
        ) { "Не удалось отменить перераспределение выбранного периода." }
        saveAutomaticBackup()
        return updated
    }

    fun renameBudgetRedistributionCategories(renameMap: Map<String, String>) {
        if (renameMap.isEmpty()) return
        val updated = loadBudgetRedistributionLedger().map { row ->
            row.copy(
                fromCategory = renameMap[row.fromCategory] ?: row.fromCategory,
                toCategory = renameMap[row.toCategory] ?: row.toCategory
            )
        }
        if (updated == loadBudgetRedistributionLedger()) return
        val encoded = BudgetRedistributionLedgerCodec.encode(updated)
        check(prefs.edit().putString(REDISTRIBUTION_LEDGER_KEY, encoded).commit()) {
            "Не удалось обновить журнал переносов после переименования категории."
        }
        saveAutomaticBackup()
    }

    fun applyBudgetRedistribution(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): List<AppliedBudgetRedistributionTransfer> {
        val updated = BudgetRedistributionCalculator.appendAppliedTransfers(
            proposal, loadBudgetRedistributionLedger(), appliedAt
        )
        val encoded = BudgetRedistributionLedgerCodec.encode(updated)
        check(prefs.edit().putString(REDISTRIBUTION_LEDGER_KEY, encoded).commit()) {
            "Не удалось сохранить переводы между категориями."
        }
        saveAutomaticBackup()
        return updated
    }
    fun loadManualAllocationSnapshot(): List<BudgetCategory>? = runCatching {
        val raw = prefs.getString("analytics_manual_allocation_snapshot", null) ?: return null
        val array = JSONArray(raw)
        (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            BudgetCategory(
                row.getString("name"), row.getDouble("percent"),
                if (row.has("protectedFromRedistribution") && !row.isNull("protectedFromRedistribution"))
                    row.getBoolean("protectedFromRedistribution") else null,
                priorityCategory = row.optBoolean("priorityCategory", false),
                minimumProtectedRemainingPercent = row.optDouble("minimumProtectedRemainingPercent", 20.0)
            )
        }
    }.getOrNull()
    fun saveManualAllocationSnapshot(items: List<BudgetCategory>) {
        val array = JSONArray()
        items.forEach { item ->
            val row = JSONObject().put("name", item.name).put("percent", item.percent)
            item.protectedFromRedistribution?.let { row.put("protectedFromRedistribution", it) }
            row.put("priorityCategory", item.priorityCategory)
                .put("minimumProtectedRemainingPercent", item.minimumProtectedRemainingPercent)
            array.put(row)
        }
        check(prefs.edit().putString("analytics_manual_allocation_snapshot", array.toString()).commit())
    }
    fun loadReportingPeriodCategoryPlans(): Map<Pair<String, String>, Map<String, Double>> = runCatching {
        val raw = prefs.getString("reporting_period_category_plans_v1", "[]") ?: "[]"
        val array = JSONArray(raw)
        buildMap {
            for (i in 0 until array.length()) {
                val row = array.getJSONObject(i)
                val start = row.getString("start")
                val end = row.getString("end")
                LocalDate.parse(start); LocalDate.parse(end)
                require(!LocalDate.parse(end).isBefore(LocalDate.parse(start)))
                val sharesArray = row.getJSONArray("shares")
                val shares = buildMap {
                    for (j in 0 until sharesArray.length()) {
                        val share = sharesArray.getJSONObject(j)
                        val name = share.getString("name")
                        val percent = share.getDouble("percent")
                        require(name.isNotBlank() && percent.isFinite() && percent in 0.0..100.0)
                        put(name, percent)
                    }
                }
                put(start to end, shares)
            }
        }
    }.getOrDefault(emptyMap())

    /**
     * Strict migration reader. The regular UI reader tolerates malformed or
     * duplicate JSON by returning a reduced map; migration must fail instead
     * of silently dropping a period or category share.
     */
    private fun loadReportingPeriodCategoryPlansForMigration(): Map<Pair<String, String>, Map<String, Double>> {
        val raw = prefs.getString("reporting_period_category_plans_v1", "[]") ?: "[]"
        val array = JSONArray(raw)
        val result = linkedMapOf<Pair<String, String>, Map<String, Double>>()

        for (i in 0 until array.length()) {
            val row = array.getJSONObject(i)
            val start = LocalDate.parse(row.getString("start"))
            val end = LocalDate.parse(row.getString("end"))
            require(!end.isBefore(start)) { "Исторический план имеет обратный диапазон дат." }
            val range = start.toString() to end.toString()
            require(!result.containsKey(range)) { "Исторический план периода повторяется." }

            val sharesArray = row.getJSONArray("shares")
            val shares = linkedMapOf<String, Double>()
            val normalizedNames = mutableSetOf<String>()
            var totalPercent = 0.0
            for (j in 0 until sharesArray.length()) {
                val share = sharesArray.getJSONObject(j)
                val name = share.getString("name")
                val percent = share.getDouble("percent")
                require(name.isNotBlank() && normalizedNames.add(name.trim().lowercase(Locale.ROOT))) {
                    "Исторический план содержит пустую или повторяющуюся категорию."
                }
                require(percent.isFinite() && percent in 0.0..100.0) {
                    "Исторический план содержит долю вне диапазона 0–100."
                }
                totalPercent += percent
                shares[name] = percent
            }
            require(totalPercent.isFinite() && totalPercent <= 100.0001) {
                "Сумма долей исторического плана превышает 100%."
            }
            result[range] = shares
        }
        return result
    }

    private fun saveReportingPeriodCategoryPlan(start: String, end: String, items: List<BudgetCategory>) {
        val from = LocalDate.parse(start)
        val to = LocalDate.parse(end)
        require(!to.isBefore(from))
        val plans = loadReportingPeriodCategoryPlans().toMutableMap()
        plans[start to end] = items.associate { it.name to it.percent }
        val array = JSONArray()
        plans.entries.sortedBy { it.key.first }.forEach { (range, shares) ->
            val shareArray = JSONArray()
            shares.forEach { (name, percent) ->
                shareArray.put(JSONObject().put("name", name).put("percent", percent))
            }
            array.put(JSONObject().put("start", range.first).put("end", range.second).put("shares", shareArray))
        }
        check(prefs.edit().putString("reporting_period_category_plans_v1", array.toString()).commit()) {
            "Не удалось сохранить план категорий за отчётный период."
        }
        saveAutomaticBackup()
    }

    fun saveCategories(items: List<BudgetCategory>, planStart: String? = null, planEnd: String? = null) {
        val previous = loadCategories()
        val normalizedPairs = BudgetAllocationCalculator.withReserve(items.map { it.name to it.percent })
        val normalized = normalizedPairs.map { pair ->
            val source = items.firstOrNull { it.name.trim().equals(pair.first.trim(), ignoreCase = true) }
            BudgetCategory(
                pair.first, pair.second, source?.protectedFromRedistribution,
                source?.priorityCategory ?: false,
                source?.minimumProtectedRemainingPercent ?: 20.0
            )
        }
        fun planShares(categories: List<BudgetCategory>) = categories
            .filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
            .associate { it.name.lowercase(Locale.ROOT) to it.percent }
        val previousPlan = planShares(previous)
        val nextPlan = planShares(normalized)
        val planActuallyChanged =
            previousPlan.any { (name, previousPercent) ->
                val nextPercent = nextPlan[name]
                nextPercent == null || kotlin.math.abs(nextPercent - previousPercent) > 0.0001
            } || nextPlan.any { (name, nextPercent) ->
                name !in previousPlan && nextPercent > 0.0001
            }
        persistCategories(normalized)
        // Routine persistence (for example, adding the zero-percent transfer
        // category) must not rewrite the reporting-period plan with auto-derived
        // live shares. Save a period snapshot only when the budget itself changed.
        if (planStart != null && planEnd != null && planActuallyChanged) {
            saveReportingPeriodCategoryPlan(planStart, planEnd, normalized)
        }
    }

    /**
     * Saves the active category configuration and all data references changed
     * by explicit renames with one SharedPreferences commit.
     *
     * Historical period plans remain untouched. Only the current plan is
     * refreshed when the category allocation itself changes.
     */
    fun saveCategoryConfigurationAtomically(
        items: List<BudgetCategory>,
        renamedNames: Map<String, String> = emptyMap(),
        planStart: String? = null,
        planEnd: String? = null,
        manualAllocationSnapshot: List<BudgetCategory>? = null,
        budgetSettings: BudgetSettingsMutation? = null,
        preserveExactShares: Boolean = false,
        expensesOverride: List<Expense>? = null
    ): String? = synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
        require((planStart == null) == (planEnd == null)) {
            "Для обновления плана нужно передать обе границы отчётного периода."
        }
        budgetSettings?.validate()
        val previousCategories = loadCategories()
        val normalized = if (preserveExactShares) {
            require(items.map { it.name.trim().lowercase(Locale.ROOT) }.distinct().size == items.size) {
                "В конфигурации категорий повторяются названия."
            }
            require(items.all {
                it.name.isNotBlank() && it.percent.isFinite() && it.percent in 0.0..100.0
            }) {
                "Конфигурация категорий содержит некорректные доли."
            }
            items.toList()
        } else {
            val normalizedPairs = BudgetAllocationCalculator.withReserve(items.map { it.name to it.percent })
            normalizedPairs.map { pair ->
                val source = items.firstOrNull {
                    it.name.trim().equals(pair.first.trim(), ignoreCase = true)
                }
                BudgetCategory(
                pair.first, pair.second, source?.protectedFromRedistribution,
                source?.priorityCategory ?: false,
                source?.minimumProtectedRemainingPercent ?: 20.0
            )
            }
        }

        val renameByOldName = linkedMapOf<String, String>()
        val requestedSources = mutableSetOf<String>()
        renamedNames.forEach { (rawOldName, rawNewName) ->
            val oldKey = rawOldName.trim().lowercase(Locale.ROOT)
            val newName = rawNewName.trim()
            require(oldKey.isNotEmpty() && newName.isNotEmpty()) {
                "Переименование содержит пустое название категории."
            }
            require(requestedSources.add(oldKey)) {
                "Одна категория указана для переименования несколько раз."
            }
            val existing = previousCategories.firstOrNull {
                it.name.trim().equals(rawOldName.trim(), ignoreCase = true)
            } ?: error("Категория для переименования не найдена.")
            val target = normalized.firstOrNull {
                it.name.trim().equals(newName, ignoreCase = true)
            } ?: error("Новое название отсутствует в обновлённом списке категорий.")
            renameByOldName[existing.name] = target.name
        }

        val sourceKeys = renameByOldName.keys.map { it.trim().lowercase(Locale.ROOT) }.toSet()
        val destinationKeys = renameByOldName.values.map { it.trim().lowercase(Locale.ROOT) }
        require(destinationKeys.distinct().size == destinationKeys.size) {
            "Несколько категорий нельзя переименовать в одно название."
        }
        renameByOldName.values.forEach { targetName ->
            val conflictingCategory = previousCategories.firstOrNull {
                it.name.equals(targetName, ignoreCase = true) &&
                    it.name.trim().lowercase(Locale.ROOT) !in sourceKeys
            }
            require(conflictingCategory == null) {
                "Категория с таким названием уже существует. Объединение категорий не выполняется автоматически."
            }
        }

        fun renamedCategoryName(value: String): String =
            renameByOldName.entries.firstOrNull { it.key.equals(value, ignoreCase = true) }?.value ?: value

        fun encodeCategories(values: List<BudgetCategory>): String {
            val array = JSONArray()
            values.forEach { category ->
                require(category.name.isNotBlank() && category.percent.isFinite() && category.percent >= 0.0)
                val row = JSONObject().put("name", category.name).put("percent", category.percent)
                category.protectedFromRedistribution?.let { row.put("protectedFromRedistribution", it) }
                row.put("priorityCategory", category.priorityCategory)
                    .put("minimumProtectedRemainingPercent", category.minimumProtectedRemainingPercent)
                array.put(row)
            }
            return array.toString()
        }

        fun encodeRecurringPayments(values: List<RecurringPayment>): String {
            require(values.map { it.id }.distinct().size == values.size)
            val array = JSONArray()
            values.forEach { payment ->
                val completed = JSONArray()
                payment.completedMonths.sorted().forEach(completed::put)
                array.put(
                    JSONObject()
                        .put("id", payment.id)
                        .put("title", payment.title)
                        .put("amount", payment.amount)
                        .put("category", payment.category)
                        .put("dayOfMonth", payment.dayOfMonth)
                        .put("active", payment.active)
                        .put("completedMonths", completed)
                )
            }
            return array.toString()
        }

        fun encodePeriodPlans(values: Map<Pair<String, String>, Map<String, Double>>): String {
            val array = JSONArray()
            values.entries.sortedBy { it.key.first }.forEach { (range, shares) ->
                val shareArray = JSONArray()
                shares.forEach { (name, percent) ->
                    shareArray.put(JSONObject().put("name", name).put("percent", percent))
                }
                array.put(
                    JSONObject()
                        .put("start", range.first)
                        .put("end", range.second)
                        .put("shares", shareArray)
                )
            }
            return array.toString()
        }

        val renameRequested = renameByOldName.isNotEmpty()
        val expenseBase = expensesOverride ?: if (renameRequested) loadExpenses() else null
        val updatedExpenses = expenseBase?.map { expense ->
            val category = renamedCategoryName(expense.category)
            if (category == expense.category) expense else expense.copy(category = category)
        }

        val updatedRecurring = if (renameRequested) loadRecurringPayments().map { payment ->
            val category = renamedCategoryName(payment.category)
            if (category == payment.category) payment else payment.copy(category = category)
        } else null

        val manualRaw = prefs.getString("analytics_manual_allocation_snapshot", null)
        val updatedManual = if (manualAllocationSnapshot != null) {
            manualAllocationSnapshot.map { category ->
                val name = renamedCategoryName(category.name)
                if (name == category.name) category else category.copy(name = name)
            }
        } else if (renameRequested && manualRaw != null) {
            val manual = loadManualAllocationSnapshot()
                ?: error("Сохранённый ручной снимок категорий повреждён; переименование отменено.")
            manual.map { category ->
                val name = renamedCategoryName(category.name)
                if (name == category.name) category else category.copy(name = name)
            }
        } else null

        val updatedTransfers = if (renameRequested) {
            loadBudgetRedistributionLedger().map { transfer ->
                transfer.copy(
                    fromCategory = renamedCategoryName(transfer.fromCategory),
                    toCategory = renamedCategoryName(transfer.toCategory)
                )
            }
        } else null
        require(updatedTransfers.orEmpty().none {
            it.fromCategory.equals(it.toCategory, ignoreCase = true)
        }) {
            "Переименование превратило бы исторический перенос в перевод категории самой в себя."
        }

        fun planShares(values: List<BudgetCategory>) = values
            .filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
            .associate { it.name.lowercase(Locale.ROOT) to it.percent }
        val previousPlan = planShares(previousCategories)
        val nextPlan = planShares(normalized)
        val planActuallyChanged =
            previousPlan.any { (name, previousPercent) ->
                val nextPercent = nextPlan[name]
                nextPercent == null || kotlin.math.abs(nextPercent - previousPercent) > 0.0001
            } || nextPlan.any { (name, nextPercent) ->
                name !in previousPlan && nextPercent > 0.0001
            }

        val updatedPlans = if ((planActuallyChanged || preserveExactShares) && planStart != null && planEnd != null) {
            val start = LocalDate.parse(planStart)
            val end = LocalDate.parse(planEnd)
            require(!end.isBefore(start)) { "Границы текущего отчётного периода заданы неверно." }
            loadReportingPeriodCategoryPlans().toMutableMap().apply {
                put(start.toString() to end.toString(), normalized.associate { it.name to it.percent })
            }
        } else null

        prepareUndoSnapshot()
        val editor = prefs.edit().putString("categories", encodeCategories(normalized))
        updatedExpenses?.let { editor.putString("expenses", encodeExpensesForPersistence(it)) }
        updatedRecurring?.let { editor.putString(RecurringPaymentStore.KEY, encodeRecurringPayments(it)) }
        updatedManual?.let { editor.putString("analytics_manual_allocation_snapshot", encodeCategories(it)) }
        updatedTransfers?.let { editor.putString(REDISTRIBUTION_LEDGER_KEY, BudgetRedistributionLedgerCodec.encode(it)) }
        updatedPlans?.let { editor.putString("reporting_period_category_plans_v1", encodePeriodPlans(it)) }
        budgetSettings?.let { settings ->
            editor.putString("income", settings.monthlyIncome.toString())
                .putString("savings", settings.savingsGoalPercent.toString())
                .putString("reporting_first_start_day", settings.reportingFirstStartDay.toString())
                .putString("reporting_first_end_day", settings.reportingFirstEndDay.toString())
                .putBoolean(AUTO_REDISTRIBUTION_ENABLED_KEY, settings.autoRedistributionEnabled)
                .putBoolean("analytics_auto_allocation", settings.analyticsAutoAllocationEnabled)
            if (settings.currentPeriodStart == null) editor.remove("period_start")
            else editor.putString("period_start", settings.currentPeriodStart)
            if (settings.currentPeriodEnd == null) editor.remove("period_end")
            else editor.putString("period_end", settings.currentPeriodEnd)
            if (settings.selectedReportingPeriod == null) editor.remove("selected_reporting_period")
            else editor.putInt("selected_reporting_period", settings.selectedReportingPeriod)
        }
        check(editor.commit()) { "Не удалось атомарно сохранить настройки категорий и бюджета." }
        runCatching { saveAutomaticBackup() }.exceptionOrNull()?.message
    }

    /**
     * Restores a previously saved manual allocation verbatim. Unlike saveCategories(),
     * this must not recalculate the reserve: the snapshot is the source of truth.
     */
    fun restoreCategoriesExactly(items: List<BudgetCategory>, planStart: String? = null, planEnd: String? = null) {
        require(items.map { it.name.lowercase(Locale.ROOT) }.distinct().size == items.size) {
            "В снимке ручных долей есть повторяющиеся категории."
        }
        require(items.all { it.name.isNotBlank() && it.percent.isFinite() && it.percent >= 0.0 }) {
            "Снимок ручных долей содержит некорректные значения."
        }
        persistCategories(items)
        if (planStart != null && planEnd != null) saveReportingPeriodCategoryPlan(planStart, planEnd, items)
    }

    /**
     * Converts the old read-only remainder category to the new virtual pool.
     * Financial preferences are transformed in one commit. The completion
     * marker is written only after the updated automatic backup is created,
     * so a failed backup safely retries this idempotent conversion.
     */
    fun migrateLegacyAutomaticReserveToVirtualBuffer(): Boolean =
        synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
            val marker = BudgetAllocationModelMigration.PREFERENCE_KEY
            if (prefs.getBoolean(marker, false)) return@synchronized false

            val categoriesRaw = prefs.getString("categories", null)
            val categories = loadCategories()
            if (categoriesRaw != null) {
                val rawCount = JSONArray(categoriesRaw).length()
                require(categories.size == rawCount) {
                    "Сохранённые категории повреждены. Миграция долей остановлена без изменения данных."
                }
                BudgetAllocationModelMigration.requireNoVirtualCategoryCollision(categories)
            }

            val manualRaw = prefs.getString("analytics_manual_allocation_snapshot", null)
            val manualSnapshot = if (manualRaw != null) {
                loadManualAllocationSnapshot() ?: throw IllegalStateException(
                    "Ручной снимок распределения повреждён. Миграция остановлена без изменения данных."
                )
            } else null
            BudgetAllocationModelMigration.requireNoVirtualCategoryCollision(manualSnapshot.orEmpty())

            val plansRaw = prefs.getString("reporting_period_category_plans_v1", null)
            val plans = if (plansRaw != null) loadReportingPeriodCategoryPlansForMigration() else emptyMap()
            val ledgerRaw = prefs.getString(REDISTRIBUTION_LEDGER_KEY, null)
            val ledger = if (ledgerRaw != null) BudgetRedistributionLedgerCodec.decode(ledgerRaw) else emptyList()

            fun encodeCategories(items: List<BudgetCategory>): String = JSONArray().apply {
                items.forEach { item ->
                    val row = JSONObject().put("name", item.name).put("percent", item.percent)
                    item.protectedFromRedistribution?.let { row.put("protectedFromRedistribution", it) }
                    row.put("priorityCategory", item.priorityCategory)
                        .put("minimumProtectedRemainingPercent", item.minimumProtectedRemainingPercent)
                    put(row)
                }
            }.toString()

            fun encodePlans(values: Map<Pair<String, String>, Map<String, Double>>): String =
                JSONArray().apply {
                    values.entries.sortedBy { it.key.first }.forEach { (range, shares) ->
                        val shareArray = JSONArray()
                        shares.forEach { (name, percent) ->
                            shareArray.put(JSONObject().put("name", name).put("percent", percent))
                        }
                        put(
                            JSONObject()
                                .put("start", range.first)
                                .put("end", range.second)
                                .put("shares", shareArray)
                        )
                    }
                }.toString()

            val migratedCategories = BudgetAllocationModelMigration.migrateCategories(categories)
            val migratedManual = BudgetAllocationModelMigration.migrateManualAllocationSnapshot(manualSnapshot)
            val migratedPlans = BudgetAllocationModelMigration.migratePeriodPlans(plans)
            val migratedLedger = BudgetAllocationModelMigration.migrateTransfers(ledger)
            BudgetRedistributionLedgerCodec.validate(migratedLedger)

            val editor = prefs.edit()
            if (categoriesRaw != null) editor.putString("categories", encodeCategories(migratedCategories))
            if (manualRaw != null && migratedManual != null) {
                editor.putString("analytics_manual_allocation_snapshot", encodeCategories(migratedManual))
            }
            if (plansRaw != null) {
                editor.putString("reporting_period_category_plans_v1", encodePlans(migratedPlans))
            }
            if (ledgerRaw != null) {
                editor.putString(REDISTRIBUTION_LEDGER_KEY, BudgetRedistributionLedgerCodec.encode(migratedLedger))
            }
            check(editor.commit()) {
                "Не удалось атомарно преобразовать старые доли резерва. Исходные данные сохранены."
            }

            // If backup creation fails, leave the marker absent so that the
            // next launch retries the idempotent update and backup creation.
            saveAutomaticBackup()
            check(prefs.edit().putBoolean(marker, true).commit()) {
                "Данные преобразованы, но не удалось зафиксировать маркер миграции."
            }
            true
        }

    private fun persistCategories(items: List<BudgetCategory>) {
        val a = JSONArray()
        items.forEach { item ->
            val row = JSONObject().put("name", item.name).put("percent", item.percent)
            item.protectedFromRedistribution?.let { row.put("protectedFromRedistribution", it) }
            row.put("priorityCategory", item.priorityCategory)
                .put("minimumProtectedRemainingPercent", item.minimumProtectedRemainingPercent)
            a.put(row)
        }
        check(prefs.edit().putString("categories", a.toString()).commit()) {
            "Не удалось сохранить доли категорий."
        }
        saveAutomaticBackup()
    }
    fun loadRecurringPayments(): List<RecurringPayment> = RecurringPaymentStore(appContext, preferencesFileName).load()
    fun saveRecurringPayments(items: List<RecurringPayment>) {
        RecurringPaymentStore(appContext, preferencesFileName).save(items)
        saveAutomaticBackup()
    }

    /**
     * Legacy equivalent of the Room confirmation transaction. Expenses and the
     * recurring-payment completion state share one SharedPreferences file, so a
     * single Editor commit makes both keys visible together.
     */
    fun confirmRecurringPaymentAtomically(
        paymentId: String,
        month: YearMonth,
        expenseId: Long,
        today: LocalDate,
        allowEarly: Boolean = false
    ): RecurringPaymentWriteConfirmationResult? =
        synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
            requireCanonicalIncomeJournal()
            val currentPayments = loadRecurringPayments()
            val payment = currentPayments.firstOrNull { it.id == paymentId }
                ?: return@synchronized null
            val dueDate = payment.dueDate(month)
            val canConfirmEarly = allowEarly &&
                payment.active &&
                !payment.isCompleted(month) &&
                today.isBefore(dueDate)
            if (!payment.canConfirm(month, today) && !canConfirmEarly) {
                return@synchronized null
            }

            val currentExpenses = loadExpenses()
            val matchingExpense = RecurringPaymentCalculator.matchingExpenseForOccurrence(
                payment = payment,
                month = month,
                expenses = currentExpenses
            )
            val createdExpense = if (matchingExpense == null) {
                check(currentExpenses.none { it.id == expenseId }) {
                    "Идентификатор нового расхода уже используется."
                }
                Expense(
                    id = expenseId,
                    title = payment.title,
                    category = payment.category,
                    amount = payment.amount,
                    date = if (allowEarly && today.isBefore(dueDate)) today.toString() else dueDate.toString()
                )
            } else {
                null
            }
            val recordedExpense = matchingExpense ?: requireNotNull(createdExpense)
            val updatedPayments = currentPayments.map { item ->
                if (item.id == paymentId) {
                    item.copy(completedMonths = item.completedMonths + month.toString())
                } else {
                    item
                }
            }
            val updatedPayment = updatedPayments.single { it.id == paymentId }
            val updatedExpenses = if (createdExpense == null) currentExpenses
                else (currentExpenses + createdExpense).sortedByDescending { it.date }

            val expensesJson = JSONArray().apply {
                updatedExpenses.forEach { expense ->
                    put(
                        JSONObject()
                            .put("id", expense.id)
                            .put("title", expense.title)
                            .put("category", expense.category)
                            .put("amount", expense.amount)
                            .put("date", expense.date)
                    )
                }
            }
            val paymentsJson = JSONArray().apply {
                updatedPayments.forEach { item ->
                    val completed = JSONArray()
                    item.completedMonths.sorted().forEach(completed::put)
                    put(
                        JSONObject()
                            .put("id", item.id)
                            .put("title", item.title)
                            .put("amount", item.amount)
                            .put("category", item.category)
                            .put("dayOfMonth", item.dayOfMonth)
                            .put("active", item.active)
                            .put("completedMonths", completed)
                    )
                }
            }

            // Reconcile any carryover rows against the expense collection after
            // recurring confirmation. Usually this is a no-op, but a manually
            // recorded transfer can match a recurring template by title/category/date.
            val updatedIncomeEntries = incomeLedger.load().mapNotNull { entry ->
                val linkedExpenseId = entry.linkedExpenseId ?: return@mapNotNull entry
                val linkedExpense = updatedExpenses.firstOrNull { it.id == linkedExpenseId }
                    ?: return@mapNotNull null
                entry.copy(amount = linkedExpense.amount)
            }

            // Keep the existing undo semantics, then commit expenses, the canonical
            // income journal, its period mirror and recurring-payment completion in
            // one SharedPreferences transaction.
            prepareUndoSnapshot()
            val backupWarning = commitIncomeState(
                entries = updatedIncomeEntries,
                expenses = updatedExpenses,
                recurringPaymentsJson = paymentsJson.toString()
            )
            RecurringPaymentWriteConfirmationResult(
                createdExpense = createdExpense,
                recordedExpense = recordedExpense,
                payment = updatedPayment,
                backupWarning = backupWarning
            )
        }

    fun loadFlexiblePeriods(): List<FlexiblePeriodDefinition> = flexiblePeriodRepository.load()
    fun saveFlexiblePeriods(items: List<FlexiblePeriodDefinition>) {
        flexiblePeriodRepository.save(items)
        saveAutomaticBackup()
    }


    private fun migrationJsonValue(value: Any?): Any? = when {
        value === JSONObject.NULL -> null
        value is JSONArray -> (0 until value.length()).map { index ->
            migrationJsonValue(value.get(index))
        }
        else -> value
    }

    private fun migrationJsonObjectRows(raw: String, key: String): List<Map<String, Any?>> {
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            buildMap {
                val keys = row.keys()
                while (keys.hasNext()) {
                    val field = keys.next()
                    put(field, migrationJsonValue(row.get(field)))
                }
            }
        }
    }

    private fun migrationLegacyPeriodIncomes(
        rows: List<Map<String, Any?>>,
        existingIncomeEntries: List<IncomeEntry>
    ): List<LegacyPeriodIncome> = rows.map { row ->
        val start = row["start"] as String
        val end = row["end"] as String
        val amount = (row["amount"] as Number).toDouble()
        val additionalFallbackMinorUnits =
            additionalIncomeMinorUnitsForPeriod(existingIncomeEntries, start, end)
        LegacyPeriodIncome(
            start = start,
            end = end,
            amount = amount,
            earnedAmount = if (row.containsKey("earnedAmount")) {
                (row["earnedAmount"] as Number).toDouble()
            } else {
                amount
            },
            carryoverAmount = if (row.containsKey("carryoverAmount")) {
                (row["carryoverAmount"] as Number).toDouble()
            } else {
                0.0
            },
            additionalAmount = if (row.containsKey("additionalAmount")) {
                (row["additionalAmount"] as Number).toDouble()
            } else {
                Money(additionalFallbackMinorUnits).toLegacyRubles()
            }
        )
    }

    private fun migrationReportingDay(
        sourcePreferences: Map<String, *>,
        key: String,
        defaultValue: Int
    ): Int {
        if (!sourcePreferences.containsKey(key)) return defaultValue
        val raw = sourcePreferences[key] as? String
            ?: throw IllegalArgumentException("Поле «$key» должно быть строкой.")
        return raw.toIntOrNull()
            ?: throw IllegalArgumentException("Поле «$key» должно содержать целое число.")
    }

    /**
     * Creates a verified, read-only migration preflight from one stable view of
     * the existing preferences. This method never opens Room or writes to the
     * active financial store; it only creates an app-private safety snapshot.
     */
    suspend fun prepareRoomMigrationPreflight(): LegacyRoomMigrationPreflightResult =
        withContext(Dispatchers.IO) {
            val sourcePreferences = prefs.all
            sourcePreferences.forEach { (key, value) ->
                if (BackupKeyPolicy.isKnownKey(key)) {
                    require(
                        BackupKeyPolicy.isSupported(key, value) ||
                            BackupKeyPolicy.isLegacyDeviceOnlyKey(key, value)
                    ) {
                        "Поле «$key» имеет неподдерживаемый тип. Перенос остановлен без изменения данных."
                    }
                }
            }

            val sourcePreferencesFingerprint =
                LegacyRoomMigrationPreflightFingerprint.calculate(sourcePreferences)

            val backupJson = exportBackup()
            require(isBackupSnapshotValid(backupJson)) {
                "Текущая резервная копия не прошла проверку целостности. Перенос остановлен."
            }
            require(
                LegacyRoomMigrationPreflightFingerprint.calculate(prefs.all) ==
                    sourcePreferencesFingerprint
            ) {
                "Данные бюджета изменились при создании резервной копии. Повторите preflight."
            }

            // Persist and verify the exact JSON backup before decoding any
            // source models. This is the rollback point for the later Room write.
            val safetyStore = LegacyRoomMigrationSafetySnapshotStore(
                directory = File(appContext.filesDir, "migration-safety"),
                isValidBackupSnapshot = ::isBackupSnapshotValid
            )
            val safetySnapshot = safetyStore.save(
                backupJson = backupJson,
                sourceFingerprint = sourcePreferencesFingerprint,
                createdAtEpochMillis = System.currentTimeMillis()
            )

            val migrationCompleted =
                sourcePreferences[IncomeLedgerRepository.MIGRATION_KEY] as? Boolean ?: false

            // Persist the validated backup above before parsing legacy JSON
            // that may contain malformed optional flags or completion arrays.
            val incomeEntriesRaw = sourcePreferences[IncomeLedgerRepository.ENTRIES_KEY] as? String
                ?: throw IllegalArgumentException("Канонический журнал доходов отсутствует.")
            val canonicalIncomeRows = migrationJsonObjectRows(
                incomeEntriesRaw,
                IncomeLedgerRepository.ENTRIES_KEY
            )
            LegacyRoomMigrationRawValidator.validateIncomeEntryRows(canonicalIncomeRows)
            val expenseRows = migrationJsonObjectRows(
                sourcePreferences["expenses"] as? String ?: "[]",
                "expenses"
            )
            LegacyRoomMigrationRawValidator.validateCarryoverLinks(
                expenseRows = expenseRows,
                incomeRows = canonicalIncomeRows
            )
            val legacyPeriodIncomesRaw =
                sourcePreferences["period_incomes"] as? String ?: "[]"
            val legacyPeriodIncomeRows =
                migrationJsonObjectRows(legacyPeriodIncomesRaw, "period_incomes")
            LegacyRoomMigrationRawValidator.validateLegacyPeriodIncomeRows(
                legacyPeriodIncomeRows
            )
            val canonicalIncomeEntries = incomeLedger.load()
            val legacyPeriodIncomes = migrationLegacyPeriodIncomes(
                rows = legacyPeriodIncomeRows,
                existingIncomeEntries = canonicalIncomeEntries
            )
            val normalizedIncomeEntries = IncomeLedgerMigration.migrate(
                legacy = legacyPeriodIncomes,
                existing = canonicalIncomeEntries
            )
            val recurringPaymentsRaw = sourcePreferences["recurring_payments_v1"] as? String ?: "[]"
            LegacyRoomMigrationRawValidator.validateRecurringPaymentRows(
                migrationJsonObjectRows(recurringPaymentsRaw, "recurring_payments_v1")
            )
            val reportingFirstStartDay = migrationReportingDay(
                sourcePreferences, "reporting_first_start_day", 9
            )
            val reportingFirstEndDay = migrationReportingDay(
                sourcePreferences, "reporting_first_end_day", 23
            )
            LegacyRoomMigrationRawValidator.validateReportingPeriodDays(
                reportingFirstStartDay, reportingFirstEndDay
            )

            require(migrationCompleted) {
                "Сначала необходимо завершить существующий перенос legacy-журнала доходов."
            }
            require(sourcePreferences[IncomeLedgerRepository.ENTRIES_KEY] is String) {
                "Канонический журнал доходов отсутствует. Room-перенос остановлен, чтобы не потерять поступления."
            }

            val manualSnapshotRaw = sourcePreferences["analytics_manual_allocation_snapshot"] as? String
            val manualAllocation = if (manualSnapshotRaw == null) {
                null
            } else {
                loadManualAllocationSnapshot()
                    ?: throw IllegalArgumentException(
                        "Ручной снимок распределения повреждён. Перенос остановлен без изменения данных."
                    )
            }

            // Read the canonical journal strictly. Unlike the UI helper, this
            // preflight does not replace parse failures with an empty list.
            val source = LegacyRoomMigrationSnapshot(
                expenses = loadExpenses(),
                incomeEntries = normalizedIncomeEntries,
                categories = loadCategories(),
                reportingPeriodCategoryPlans = loadReportingPeriodCategoryPlansForMigration(),
                recurringPayments = loadRecurringPayments(),
                flexiblePeriods = loadFlexiblePeriods(),
                manualCategoryAllocations = manualAllocation,
                budgetRedistributionTransfers = loadBudgetRedistributionLedger(),
                settings = LegacyRoomMigrationSettings(
                    monthlyIncomeRubles = (
                        sourcePreferences["income"] as? String ?: "100000"
                    ).toDoubleOrNull() ?: throw IllegalArgumentException("Некорректный базовый доход."),
                    savingsGoalPercent = (
                        sourcePreferences["savings"] as? String ?: "10"
                    ).toDoubleOrNull() ?: throw IllegalArgumentException("Некорректный процент накоплений."),
                    reportingFirstStartDay = reportingFirstStartDay,
                    reportingFirstEndDay = reportingFirstEndDay,
                    currentPeriodStartIso = sourcePreferences["period_start"] as? String,
                    currentPeriodEndIso = sourcePreferences["period_end"] as? String,
                    selectedReportingPeriod = sourcePreferences["selected_reporting_period"] as? Int,
                    autoRedistributionEnabled = sourcePreferences[AUTO_REDISTRIBUTION_ENABLED_KEY] as? Boolean ?: false,
                    analyticsAutoAllocationEnabled = sourcePreferences["analytics_auto_allocation"] as? Boolean ?: false,
                    incomeLedgerMigrationCompleted = migrationCompleted
                )
            )
            val batch = LegacyRoomMigrationMapper.map(source)

            // Refuse a mixed snapshot if SharedPreferences changed while the
            // source models were being decoded.
            require(
                LegacyRoomMigrationPreflightFingerprint.calculate(prefs.all) ==
                    sourcePreferencesFingerprint
            ) {
                "Данные бюджета изменились во время проверки. Повторите preflight."
            }
            require(safetyStore.read(safetySnapshot) == backupJson) {
                "Не удалось подтвердить защитную копию перед Room-переносом."
            }

            LegacyRoomMigrationPreflightResult(
                safetySnapshot = safetySnapshot,
                sourcePreferencesFingerprint = sourcePreferencesFingerprint,
                batch = batch
            )
        }

    fun loadExpenses(): List<Expense> {
        val raw=prefs.getString("expenses","[]") ?: "[]"
        return runCatching {
            val a=JSONArray(raw); (0 until a.length()).map { val o=a.getJSONObject(it); Expense(o.getLong("id"),o.getString("title"),o.getString("category"),o.getDouble("amount"),o.getString("date")) }.sortedByDescending { it.date }
        }.getOrDefault(emptyList())
    }
    private fun encodeExpensesForPersistence(items: List<Expense>): String {
        require(items.map { it.id }.distinct().size == items.size) { "Повторяется идентификатор расхода." }
        require(items.all { it.title.isNotBlank() && it.category.isNotBlank() && it.amount.isFinite() && it.amount > 0.0 && runCatching { LocalDate.parse(it.date) }.isSuccess }) {
            "Обнаружены некорректные данные расхода."
        }
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("id",it.id).put("title",it.title).put("category",it.category).put("amount",it.amount).put("date",it.date)) }
        return a.toString()
    }

    fun saveExpenses(items: List<Expense>) =
        synchronized(LEGACY_FINANCIAL_MUTATION_LOCK) {
            requireCanonicalIncomeJournal()
            // Keep the legacy store's linked carryover semantics identical to
            // RoomBudgetRepository.replaceExpenses(): an edited transfer expense
            // updates its income mirror; removing that expense removes its linked
            // carryover row. Both ledgers and the period summary commit atomically.
            val expensesById = items.associateBy { it.id }
            val reconciledIncome = incomeLedger.load().mapNotNull { entry ->
                val linkedExpenseId = entry.linkedExpenseId ?: return@mapNotNull entry
                val linkedExpense = expensesById[linkedExpenseId] ?: return@mapNotNull null
                entry.copy(amount = linkedExpense.amount)
            }
            val backupWarning = commitIncomeState(reconciledIncome, items)
            check(backupWarning == null) {
                backupWarning ?: "Не удалось сохранить автоматическую резервную копию."
            }
        }

    fun prepareUndoSnapshot() {
        val stringKeys = listOf(
            "expenses", "categories", "period_incomes", "income_entries", "income", "savings",
            "period_start", "period_end", "recurring_payments_v1", FlexiblePeriodRepository.KEY,
            "reporting_period_category_plans_v1", REDISTRIBUTION_LEDGER_KEY,
            "analytics_manual_allocation_snapshot", "reporting_first_start_day", "reporting_first_end_day"
        )
        val snapshot = JSONObject()
        stringKeys.forEach { key ->
            val value = prefs.getString(key, null)
            if (value != null) snapshot.put(key, value)
            else snapshot.put(key, JSONObject.NULL)
        }
        listOf("selected_reporting_period").forEach { key ->
            if (prefs.contains(key)) snapshot.put(key, prefs.getInt(key, -2))
            else snapshot.put(key, JSONObject.NULL)
        }
        listOf(AUTO_REDISTRIBUTION_ENABLED_KEY, "analytics_auto_allocation").forEach { key ->
            if (prefs.contains(key)) snapshot.put(key, prefs.getBoolean(key, false))
            else snapshot.put(key, JSONObject.NULL)
        }
        check(prefs.edit().putString("_undo_snapshot", snapshot.toString()).commit()) {
            "Не удалось сохранить снимок для отмены."
        }
    }

    fun hasUndoSnapshot(): Boolean = !prefs.getString("_undo_snapshot", null).isNullOrBlank()

    fun restoreUndoSnapshot(): Boolean = runCatching {
        val raw = prefs.getString("_undo_snapshot", null) ?: return false
        val snapshot = JSONObject(raw)
        val editor = prefs.edit()
        val keys = snapshot.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = snapshot.get(key)
            when {
                value == JSONObject.NULL -> editor.remove(key)
                value is String -> editor.putString(key, value)
                value is Boolean -> editor.putBoolean(key, value)
                value is Number -> editor.putInt(key, value.toInt())
                else -> error("Некорректная запись отмены.")
            }
        }
        editor.remove("_undo_snapshot")
        require(editor.commit()) { "Не удалось восстановить предыдущее состояние." }
        saveAutomaticBackup()
        true
    }.getOrDefault(false)

    fun resetAllData(): Boolean = runCatching {
        check(!BudgetStorageBackendSelection.isMigrationLocked(prefs)) {
            "Сброс временно недоступен во время переноса данных."
        }
        check(!prefs.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
            "Сброс legacy-хранилища запрещён после переключения на Room."
        }
        val rawFolder = prefs.getString(ExternalBackupSettings.URI_KEY, null)
        if (!rawFolder.isNullOrBlank()) {
            runCatching {
                appContext.contentResolver.releasePersistableUriPermission(
                    Uri.parse(rawFolder),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        val clearEditor = BudgetStorageBackendSelection.preserveBackendSelection(
            prefs,
            prefs.edit().clear()
        )
        check(clearEditor.commit()) { "Не удалось полностью очистить локальные данные." }
        saveAutomaticBackup()
        BudgetWidgetProvider.refreshAll(appContext)
        true
    }.getOrDefault(false)

    fun exportBackup(): String {
        val data = JSONObject()
        prefs.all.forEach { (key, value) ->
            if (BackupKeyPolicy.isSupported(key, value)) data.put(key, value)
        }
        if (!data.has("expenses")) data.put("expenses", "[]")
        if (!data.has("income")) data.put("income", "100000")
        if (!data.has("savings")) data.put("savings", "10")
        if (!data.has("period_incomes")) data.put("period_incomes", "[]")
        if (!data.has("categories")) {
            val defaults = JSONArray()
            loadCategories().forEach { defaults.put(JSONObject().put("name", it.name).put("percent", it.percent).apply {
                it.protectedFromRedistribution?.let { protected -> put("protectedFromRedistribution", protected) }
                put("priorityCategory", it.priorityCategory)
                put("minimumProtectedRemainingPercent", it.minimumProtectedRemainingPercent)
            }) }
            data.put("categories", defaults.toString())
        }
        return JSONObject()
            .put("app", "ThunBudget")
            .put("schemaVersion", 1)
            .put("createdAt", java.time.Instant.now().toString())
            .put("data", data)
            .toString(2)
    }

    fun restoreBackup(json: String): Boolean = runCatching {
        val root = JSONObject(json)
        require(root.getString("app") == "ThunBudget") { "Это не резервная копия ThunBudget." }
        require(root.getInt("schemaVersion") == 1) { "Версия резервной копии не поддерживается." }
        val data = root.getJSONObject("data")
        require(isBackupSnapshotValid(JSONObject().put("app", "ThunBudget").put("schemaVersion", 1).put("data", data).toString())) {
            "В резервной копии обнаружены некорректные или противоречивые данные."
        }
        require(data.has("expenses") && data.has("categories") && data.has("income") && data.has("savings")) {
            "В резервной копии отсутствуют обязательные данные."
        }
        val expenseArray = JSONArray(data.getString("expenses"))
        for (i in 0 until expenseArray.length()) {
            val item = expenseArray.getJSONObject(i)
            require(item.getString("title").isNotBlank() && item.getString("category").isNotBlank())
            require(item.getDouble("amount").isFinite() && item.getDouble("amount") > 0.0)
            LocalDate.parse(item.getString("date"))
        }
        val categoryArray = JSONArray(data.getString("categories"))
        require(categoryArray.length() > 0) { "В резервной копии нет категорий." }
        for (i in 0 until categoryArray.length()) {
            val item = categoryArray.getJSONObject(i)
            require(item.getString("name").isNotBlank())
            require(item.getDouble("percent").isFinite() && item.getDouble("percent") >= 0.0)
        }
        val incomeArray = JSONArray(data.optString("period_incomes", "[]"))
        for (i in 0 until incomeArray.length()) {
            val item = incomeArray.getJSONObject(i)
            val start = LocalDate.parse(item.getString("start"))
            val end = LocalDate.parse(item.getString("end"))
            require(!end.isBefore(start) && item.getDouble("amount").isFinite() && item.getDouble("amount") >= 0.0)
        }
        val income = data.getString("income").toDoubleOrNull()
        val savings = data.getString("savings").toDoubleOrNull()
        require(income != null && income.isFinite() && income > 0.0 && savings != null && savings.isFinite() && savings in 0.0..100.0) {
            "В резервной копии обнаружены некорректные настройки бюджета."
        }
        // Снимок текущих данных сохраняется до замены, чтобы можно было отменить ошибочное восстановление.
        val safetyBackup = exportBackup()
        val retainedAutoBackups = prefs.all
            .filterKeys { it == "_auto_backup" || Regex("""^_auto_backup_[1-5]$""").matches(it) }
            .mapNotNull { (key, value) -> (value as? String)?.let { key to it } }
        val externalFolder = prefs.getString(ExternalBackupSettings.URI_KEY, null)
        val externalLastSuccess = prefs.getString(ExternalBackupSettings.LAST_SUCCESS_KEY, null)
        val externalLastError = prefs.getString(ExternalBackupSettings.LAST_ERROR_KEY, null)
        val permissionRequestedOnThisDevice = prefs.getBoolean("payment_notification_permission_requested", false)
        check(!prefs.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
            "Восстановление legacy-копии запрещено после переключения на Room."
        }
        // Keep both installation-local migration flags even though the archive
        // itself replaces every financial preference. This is essential when
        // the preflight explicitly restores an older verified backup.
        val editor = BudgetStorageBackendSelection.preserveBackendSelection(
            prefs,
            prefs.edit().clear()
        )
            .putString("_pre_restore_backup", safetyBackup)
            .putBoolean("payment_notification_permission_requested", permissionRequestedOnThisDevice)
        retainedAutoBackups.forEach { (key, value) -> editor.putString(key, value) }
        if (!externalFolder.isNullOrBlank()) editor.putString(ExternalBackupSettings.URI_KEY, externalFolder)
        if (!externalLastSuccess.isNullOrBlank()) editor.putString(ExternalBackupSettings.LAST_SUCCESS_KEY, externalLastSuccess)
        if (!externalLastError.isNullOrBlank()) editor.putString(ExternalBackupSettings.LAST_ERROR_KEY, externalLastError)
        val keys = data.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = data.get(key)
            // Backups created by older builds may contain this device-specific flag.
            // Ignore the old archived value and preserve the current device state above.
            if (BackupKeyPolicy.isLegacyDeviceOnlyKey(key, value)) continue
            require(BackupKeyPolicy.isSupported(key, value)) {
                "В резервной копии обнаружено неизвестное поле или неподдерживаемый тип данных."
            }
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                else -> error("Некорректный формат данных резервной копии.")
            }
        }
        require(editor.commit()) { "Не удалось записать восстановленные данные." }
        saveAutomaticBackup()
        true
    }.getOrDefault(false)

    private fun isBackupSnapshotValid(snapshot: String?): Boolean = runCatching {
        require(!snapshot.isNullOrBlank())
        val root = JSONObject(snapshot)
        require(root.optString("app") == "ThunBudget" && root.optInt("schemaVersion") == 1)
        val data = root.getJSONObject("data")
        val expenses = JSONArray(data.getString("expenses"))
        val expenseIds = mutableSetOf<Long>()
        for (i in 0 until expenses.length()) {
            val row = expenses.getJSONObject(i)
            require(expenseIds.add(row.getLong("id"))) { "Повторяется идентификатор расхода." }
            require(row.getString("title").isNotBlank() && row.getString("category").isNotBlank())
            require(row.getDouble("amount").isFinite() && row.getDouble("amount") > 0.0)
            LocalDate.parse(row.getString("date"))
        }
        val categories = JSONArray(data.getString("categories"))
        require(categories.length() > 0)
        val categoryNames = mutableSetOf<String>()
        var categoryPercentTotal = 0.0
        for (i in 0 until categories.length()) {
            val row = categories.getJSONObject(i)
            require(row.getString("name").isNotBlank() && categoryNames.add(row.getString("name").trim().lowercase()))
            val percent = row.getDouble("percent")
            require(percent.isFinite() && percent >= 0.0)
            if (row.has("protectedFromRedistribution") && !row.isNull("protectedFromRedistribution")) {
                require(row.get("protectedFromRedistribution") is Boolean)
            }
            if (row.has("priorityCategory")) require(row.get("priorityCategory") is Boolean)
            val minimumRemaining = row.optDouble("minimumProtectedRemainingPercent", 20.0)
            require(minimumRemaining.isFinite() && minimumRemaining in 0.0..95.0)
            categoryPercentTotal += percent
        }
        require(categoryPercentTotal <= 100.0)
        val ledgerRaw = data.optString(
            BudgetStore.REDISTRIBUTION_LEDGER_KEY,
            BudgetRedistributionLedgerCodec.encode(emptyList())
        )
        BudgetRedistributionLedgerCodec.decode(ledgerRaw)
        if (data.has(BudgetStore.AUTO_REDISTRIBUTION_ENABLED_KEY)) {
            require(data.get(BudgetStore.AUTO_REDISTRIBUTION_ENABLED_KEY) is Boolean)
        }
        val recurringPayments = JSONArray(data.optString("recurring_payments_v1", "[]"))
        val recurringIds = mutableSetOf<String>()
        for (i in 0 until recurringPayments.length()) {
            val row = recurringPayments.getJSONObject(i)
            require(row.getString("id").isNotBlank() && recurringIds.add(row.getString("id")))
            require(row.getString("title").isNotBlank() && row.getString("category").isNotBlank())
            require(row.getDouble("amount").isFinite() && row.getDouble("amount") > 0.0)
            require(row.getInt("dayOfMonth") in 1..31)
            val completed = row.optJSONArray("completedMonths") ?: JSONArray()
            for (j in 0 until completed.length()) require(runCatching { YearMonth.parse(completed.getString(j)) }.isSuccess)
        }
        val periodIncomes = JSONArray(data.optString("period_incomes", "[]"))
        for (i in 0 until periodIncomes.length()) {
            val row = periodIncomes.getJSONObject(i)
            val start = LocalDate.parse(row.getString("start"))
            val end = LocalDate.parse(row.getString("end"))
            require(!end.isBefore(start) && row.getDouble("amount").isFinite() && row.getDouble("amount") >= 0.0)
        }
        val incomeEntries = JSONArray(data.optString("income_entries", "[]"))
        val incomeIds = mutableSetOf<String>()
        for (i in 0 until incomeEntries.length()) {
            val row = incomeEntries.getJSONObject(i)
            require(row.getString("id").isNotBlank() && incomeIds.add(row.getString("id")))
            require(row.getString("title").isNotBlank())
            require(row.getDouble("amount").isFinite() && row.getDouble("amount") > 0.0)
            val date = LocalDate.parse(row.getString("date"))
            val start = LocalDate.parse(row.getString("periodStart"))
            val end = LocalDate.parse(row.getString("periodEnd"))
            require(!end.isBefore(start) && !date.isBefore(start) && !date.isAfter(end))
        }
        val categoryPlans = JSONArray(data.optString("reporting_period_category_plans_v1", "[]"))
        for (i in 0 until categoryPlans.length()) {
            val row = categoryPlans.getJSONObject(i)
            val start = LocalDate.parse(row.getString("start"))
            val end = LocalDate.parse(row.getString("end"))
            require(!end.isBefore(start))
            val shares = row.getJSONArray("shares")
            val names = mutableSetOf<String>()
            var totalShare = 0.0
            for (j in 0 until shares.length()) {
                val share = shares.getJSONObject(j)
                val name = share.getString("name")
                val percent = share.getDouble("percent")
                require(name.isNotBlank() && names.add(name.trim().lowercase(Locale.ROOT)))
                require(percent.isFinite() && percent in 0.0..100.0)
                totalShare += percent
            }
            require(totalShare <= 100.0001)
        }
        val flexiblePeriods = JSONArray(data.optString(FlexiblePeriodRepository.KEY, "[]"))
        val flexiblePeriodRows = (0 until flexiblePeriods.length()).map { index ->
            val row = flexiblePeriods.getJSONObject(index)
            FlexiblePeriodDefinition(
                id = row.getString("id"),
                name = row.getString("name"),
                start = LocalDate.parse(row.getString("start")),
                end = LocalDate.parse(row.getString("end"))
            )
        }
        FlexiblePeriodRules.validateSequence(flexiblePeriodRows)
        val monthlyIncome = data.getString("income").toDoubleOrNull()
        val savings = data.getString("savings").toDoubleOrNull()
        require(monthlyIncome != null && monthlyIncome.isFinite() && monthlyIncome > 0.0)
        require(savings != null && savings.isFinite() && savings in 0.0..100.0)
        val configuredStart = data.optString("period_start")
        val configuredEnd = data.optString("period_end")
        if (configuredStart.isNotBlank() || configuredEnd.isNotBlank()) {
            val start = LocalDate.parse(configuredStart)
            val end = LocalDate.parse(configuredEnd)
            require(!end.isBefore(start))
        }
        true
    }.getOrDefault(false)

    private fun isCurrentDataValid(): Boolean = isBackupSnapshotValid(exportBackup())

    fun saveAutomaticBackup(scheduleExternal: Boolean = true) {
        // Room is the only financial source after cutover. Local UI preference
        // changes must never rotate a stale legacy financial backup.
        if (prefs.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) return
        val snapshot = exportBackup()
        if (!isBackupSnapshotValid(snapshot)) return
        val previous = prefs.getString("_auto_backup", null)
        val editor = prefs.edit()
        for (slot in 5 downTo 1) {
            val candidate = if (slot == 1) previous else prefs.getString("_auto_backup_${slot - 1}", null)
            if (isBackupSnapshotValid(candidate)) editor.putString("_auto_backup_${slot}", candidate)
        }
        editor.putString("_auto_backup", snapshot)
            .putString("_auto_backup_date", LocalDate.now().toString())
        val internalSaved = editor.commit()
        // External backup is scheduled independently so an internal storage failure
        // does not suppress the second protection layer.
        if (scheduleExternal && !externalBackupFolder().isNullOrBlank()) runCatching { ExternalBackupSettings.schedule(appContext) }
        check(internalSaved) { "Не удалось сохранить автоматическую резервную копию." }
        BudgetWidgetProvider.refreshAll(appContext)
    }

    fun automaticBackupCount(): Int =
        (listOf("_auto_backup") + (1..5).map { "_auto_backup_${it}" })
            .count { isBackupSnapshotValid(prefs.getString(it, null)) }

    fun hasAutomaticBackup(): Boolean = automaticBackupCount() > 0

    fun restoreAutomaticBackup(): Boolean {
        val snapshot = (listOf("_auto_backup") + (1..5).map { "_auto_backup_${it}" })
            .asSequence()
            .mapNotNull { prefs.getString(it, null) }
            .firstOrNull { isBackupSnapshotValid(it) } ?: return false
        return restoreBackup(snapshot)
    }

    fun hasPreviousRestoreBackup(): Boolean = !prefs.getString("_pre_restore_backup", null).isNullOrBlank()

    fun restorePreviousBackup(): Boolean {
        val previous = prefs.getString("_pre_restore_backup", null) ?: return false
        return restoreBackup(previous)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val budgetPreferences = getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        if (!BudgetStorageBackendSelection.beginMigrationBeforeUi(budgetPreferences)) {
            android.util.Log.e("ThunBudget", "Не удалось установить блокировку финансовых операций перед миграцией Room.")
            finish()
            return
        }
        RecurringPaymentNotifications.schedule(applicationContext)
        setContent { ThunBudgetApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThunBudgetApp() {
    val context = LocalContext.current
    val paymentNotificationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
            .edit().putBoolean("payment_notification_permission_requested", true).apply()
        if (granted) {
            (context as? ComponentActivity)?.lifecycleScope?.launch {
                RecurringPaymentNotifications.checkAndReschedule(context)
            }
        }
    }
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    // Compact spacing is selected from the available window constraints.
    // Quick actions use the same bottom dock on every phone size.
    val compactLayout = configuration.screenWidthDp < 400 ||
        configuration.screenHeightDp < 700 || density.fontScale >= 1.12f
    val store= remember { BudgetStore(context) }
    val assistantMemoryRepository = remember(context) {
        AssistantMemoryRepository(context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE))
    }
    val assistantRecognitionRepository = remember(context) {
        AssistantRecognitionRepository(context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE))
    }
    var assistantMemory by remember { mutableStateOf(assistantMemoryRepository.load()) }
    // Financial state starts empty and is populated by the asynchronous snapshot below.
    // The blocking loading surface prevents these placeholders from being mistaken for user data.
    var income by remember { mutableDoubleStateOf(0.0) }
    var savingsGoal by remember { mutableDoubleStateOf(0.0) }
    var categories by remember { mutableStateOf(emptyList<BudgetCategory>()) }
    var expenses by remember { mutableStateOf(emptyList<Expense>()) }
    var canUndo by remember { mutableStateOf(false) }
    var recurringPayments by remember { mutableStateOf(emptyList<RecurringPayment>()) }
    var periodIncomes by remember { mutableStateOf(emptyList<PeriodIncome>()) }
    var incomeEntries by remember { mutableStateOf(emptyList<IncomeEntry>()) }
    var bankStatementImportTable by remember { mutableStateOf<BankStatementCsvTable?>(null) }
    var bankStatementCategoryRules by remember { mutableStateOf(emptyList<UserCategoryKeywordRule>()) }
    val bankStatementExistingOperations = remember(expenses, incomeEntries) {
        buildList {
            expenses.forEach { expense ->
                add(
                    BankStatementExistingOperation(
                        dateIso = expense.date,
                        description = expense.title,
                        amountMinorUnits = Money.fromLegacyRubles(expense.amount).minorUnits,
                        direction = BankStatementDirection.EXPENSE
                    )
                )
            }
            incomeEntries.filterNot { it.isLegacyAggregate || it.isCarryover }.forEach { entry ->
                add(
                    BankStatementExistingOperation(
                        dateIso = entry.date,
                        description = entry.title,
                        amountMinorUnits = Money.fromLegacyRubles(entry.amount).minorUnits,
                        direction = BankStatementDirection.INCOME
                    )
                )
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val storagePreferences = remember(context) {
        context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
    }

    val notificationQueueRepository = remember(context) {
        NotificationReviewQueueRepositoryProvider.get(context)
    }
    var bankQueueItems by remember { mutableStateOf(notificationQueueRepository.loadAll()) }
    var bankImportingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var bankReparsing by remember { mutableStateOf(false) }
    var catchAllCategoryBootstrapStarted by remember { mutableStateOf(false) }
    var bankListenerDiagnostics by remember {
        mutableStateOf(NotificationListenerDiagnosticsStore.read(context))
    }
    var bankNotificationAccessEnabled by remember {
        mutableStateOf(NotificationListenerDiagnosticsStore.isAccessEnabled(context))
    }

    fun refreshBankImportStatus() {
        bankQueueItems = notificationQueueRepository.loadAll()
        bankListenerDiagnostics = NotificationListenerDiagnosticsStore.read(context)
        bankNotificationAccessEnabled = NotificationListenerDiagnosticsStore.isAccessEnabled(context)
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshBankImportStatus()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var activeBackend by remember(store) {
        mutableStateOf(
            BudgetStorageBackendSelection.resolve(
                storagePreferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)
            )
        )
    }
    var roomMigrationReady by remember(store) {
        mutableStateOf(activeBackend == BudgetStorageBackendSelection.Backend.ROOM)
    }
    var roomMigrationError by remember { mutableStateOf<String?>(null) }
    var roomMigrationRetryNonce by remember { mutableStateOf(0) }
    // One backend decision feeds every primary financial read/write adapter.
    // The first launch remains covered by the blocking migration surface until
    // the verified importer commits the Room selector.
    val mainDataSources = remember(context, store, activeBackend) {
        BudgetMainDataSourceSetFactory.create(context, store, backendOverride = activeBackend)
    }
    val screenDataSource = mainDataSources.screen
    val bankStatementImportWriteDataSource = remember(mainDataSources.roomProvider) {
        mainDataSources.roomProvider?.let { provider ->
            RoomBankStatementImportWriteDataSource(provider)
        }
    }
    val budgetBackupDataSource = mainDataSources.backup
    val automaticBackupDataSource = mainDataSources.automaticBackup
    val budgetResetDataSource = mainDataSources.reset
    val periodSettingsDataSource = mainDataSources.periodSettings
    val actionUndoDataSource = mainDataSources.actionUndo
    val flexiblePeriodWriteDataSource = mainDataSources.flexiblePeriods
    val flexiblePeriodWriteMutex = remember { Mutex() }
    var flexiblePeriodWriteVersion by remember { mutableStateOf(0L) }
    val recurringPaymentWriteDataSource = mainDataSources.recurringPayments
    // All operations below may touch the shared expenses/income ledgers.
    // One lock prevents carryover writes racing ordinary expenses or recurring payments.
    val financialWriteMutex = remember { Mutex() }
    val recurringPaymentWriteMutex = financialWriteMutex
    var recurringPaymentWriteVersion by remember { mutableStateOf(0L) }
    val expenseWriteDataSource = mainDataSources.expenses
    val expenseWriteMutex = financialWriteMutex
    var expenseWriteVersion by remember { mutableStateOf(0L) }
    // Automatic redistribution must react only after an expense write has committed.
    // The optimistic Compose list changes before persistence and must never trigger a transfer.
    var successfulExpenseWriteRevision by remember { mutableStateOf(0L) }
    val incomeWriteDataSource = mainDataSources.income
    val incomeWriteMutex = financialWriteMutex
    var incomeWriteVersion by remember { mutableStateOf(0L) }
    val categoryWriteDataSource = mainDataSources.categories
    var categoryWriteVersion by remember { mutableStateOf(0L) }
    val budgetRedistributionWriteDataSource = mainDataSources.redistribution
    // Financial writes and lifecycle refreshes must outlive transient Compose
    // recompositions. A composition-owned scope can already be cancelled when
    // ON_RESUME or a delayed UI callback tries to launch a persistence operation.
    val screenDataScope = lifecycleOwner.lifecycleScope
    var screenDataRefreshJob by remember { mutableStateOf<Job?>(null) }
    var screenDataRefreshing by remember { mutableStateOf(true) }
    var screenDataReady by remember { mutableStateOf(false) }
    var screenDataError by remember { mutableStateOf<String?>(null) }
    var startupBackupDone by remember { mutableStateOf(false) }
    LaunchedEffect(store, activeBackend, roomMigrationRetryNonce) {
        if (activeBackend == BudgetStorageBackendSelection.Backend.ROOM) {
            roomMigrationReady = true
            roomMigrationError = null
            return@LaunchedEffect
        }

        roomMigrationReady = false
        screenDataRefreshing = true
        roomMigrationError = null
        try {
            BudgetStorageBackendSelection.withFinancialStoreWriteGate {
                check(BudgetStorageBackendSelection.isMigrationLocked(storagePreferences)) {
                    "Не установлена блокировка финансовых операций. Перезапусти приложение и повтори перенос."
                }
                // BudgetStore normally performs this legacy normalization in its constructor.
                // MainActivity set the durable lock before Compose, so run it explicitly here,
                // under the shared write gate and before the migration fingerprint is captured.
                store.prepareLegacyFinancialStoreForRoomMigration()

                // The runner creates and verifies a rollback snapshot before opening Room,
                // then imports and reconciles every persisted table and the source fingerprint.
                val migrationOutcome =
                    createLegacyRoomMigrationRunner(context.applicationContext, store).migrate()

                // Exercise the same production provider used by every Room screen/write adapter
                // before changing the authoritative-store selector. This forces Room marker,
                // settings and full domain-mapping validation while legacy remains authoritative.
                val verifiedRoomProvider =
                    RoomBudgetRepositoryProvider.forContext(context.applicationContext)
                val verifiedRoomSnapshot = verifiedRoomProvider
                    .withReadyRepository { repository -> repository.readSnapshot() }

                val migrationSummary = migrationOutcome.summary
                fun exactMinorUnits(values: Iterable<Long>): Long =
                    values.fold(0L) { total, value -> Math.addExact(total, value) }

                check(verifiedRoomSnapshot.migrationMarkers.singleOrNull {
                    it.migrationKey == LegacyRoomMigrationMapper.MIGRATION_KEY
                }?.sourceFingerprint == migrationOutcome.targetDataFingerprint) {
                    "Маркер Room не совпадает с отпечатком нормализованных целевых данных."
                }
                check(verifiedRoomSnapshot.budgetSettings != null) {
                    "В рабочем репозитории Room отсутствуют настройки бюджета."
                }
                check(verifiedRoomSnapshot.expenses.size == migrationSummary.expenseCount &&
                    exactMinorUnits(verifiedRoomSnapshot.expenses.map { it.amountMinorUnits }) ==
                    migrationSummary.expenseTotalMinorUnits &&
                    verifiedRoomSnapshot.expenses.groupBy { it.categoryName }
                        .mapValues { (_, rows) -> exactMinorUnits(rows.map { it.amountMinorUnits }) } ==
                    migrationSummary.expenseTotalsByCategoryMinorUnits) {
                    "Проверка расходов через рабочий репозиторий Room не совпала с исходным снимком."
                }
                check(verifiedRoomSnapshot.incomeEntries.size == migrationSummary.incomeEntryCount &&
                    exactMinorUnits(verifiedRoomSnapshot.incomeEntries.map { it.amountMinorUnits }) ==
                    migrationSummary.incomeTotalMinorUnits &&
                    verifiedRoomSnapshot.incomeEntries.groupBy { it.periodStartIso to it.periodEndIso }
                        .mapValues { (_, rows) -> exactMinorUnits(rows.map { it.amountMinorUnits }) } ==
                    migrationSummary.incomeTotalsByPeriodMinorUnits) {
                    "Проверка доходов через рабочий репозиторий Room не совпала с исходным снимком."
                }
                check(
                    verifiedRoomSnapshot.categories.size == migrationSummary.categoryCount &&
                    verifiedRoomSnapshot.periodCategoryPlans.size == migrationSummary.periodCategoryPlanCount &&
                    verifiedRoomSnapshot.recurringPayments.size == migrationSummary.recurringPaymentCount &&
                    verifiedRoomSnapshot.recurringPaymentCompletions.size == migrationSummary.recurringPaymentCompletionCount &&
                    verifiedRoomSnapshot.flexiblePeriods.size == migrationSummary.flexiblePeriodCount &&
                    verifiedRoomSnapshot.manualCategoryAllocations.size == migrationSummary.manualCategoryAllocationCount &&
                    verifiedRoomSnapshot.budgetRedistributionTransfers.size == migrationSummary.budgetRedistributionTransferCount &&
                    exactMinorUnits(verifiedRoomSnapshot.budgetRedistributionTransfers.map { it.amountMinorUnits }) ==
                    migrationSummary.budgetRedistributionTotalMinorUnits
                ) {
                    "Сверка дополнительных таблиц Room не совпала с исходным снимком."
                }

                // Establish the first recoverable Room v2 snapshot before switching
                // the authoritative-store selector. If this fails, legacy remains
                // authoritative and the startup migration can safely be retried.
                verifiedRoomProvider.withReadyRepository { repository ->
                    RoomAutomaticBackupWriter(context.applicationContext).save(
                        repository = repository,
                        scheduleExternal = false
                    )
                }

                // Only now is Room proven readable through the production path;
                // a failure above leaves the selector on SharedPreferences and the lock in place.
                check(BudgetStorageBackendSelection.markRoomSelected(storagePreferences)) {
                    "Данные перенесены и проверены, но не удалось зафиксировать переключение на Room. Повтори проверку."
                }
            }
            activeBackend = BudgetStorageBackendSelection.Backend.ROOM
            roomMigrationReady = true
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            roomMigrationError = error.message ?: "Не удалось безопасно перенести данные в Room."
            screenDataRefreshing = false
            android.util.Log.e("ThunBudget", "Room migration stopped; legacy data was kept intact and cutover was not released.", error)
        }
    }
    LaunchedEffect(roomMigrationReady) {
        if (!roomMigrationReady) return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val notificationPrefs = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
            if (!notificationPrefs.getBoolean("payment_notification_permission_requested", false)) {
                paymentNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            RecurringPaymentNotifications.checkAndReschedule(context)
        }
    }
    LaunchedEffect(screenDataReady, automaticBackupDataSource) {
        if (screenDataReady && !startupBackupDone) {
            try {
                automaticBackupDataSource.saveAutomaticBackup(scheduleExternal = false)
                startupBackupDone = true
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                android.util.Log.w("ThunBudget", "Не удалось обновить автоматическую копию после загрузки данных.", error)
            }
        }
    }
    var flexiblePeriods by remember { mutableStateOf(emptyList<FlexiblePeriodDefinition>()) }
    var selectedIncomeEntry by remember { mutableStateOf<IncomeEntry?>(null) }
    val widgetActivity = context as? Activity
    val widgetOpenAddExpense = widgetActivity?.intent?.getBooleanExtra("widget_open_add_expense", false) == true
    val widgetOpenAddIncome = widgetActivity?.intent?.getBooleanExtra("widget_open_add_income", false) == true
    val widgetOpenAssistant = widgetActivity?.intent?.getBooleanExtra("widget_open_assistant", false) == true
    if (widgetOpenAddExpense) widgetActivity?.intent?.removeExtra("widget_open_add_expense")
    if (widgetOpenAddIncome) widgetActivity?.intent?.removeExtra("widget_open_add_income")
    if (widgetOpenAssistant) widgetActivity?.intent?.removeExtra("widget_open_assistant")
    var showAdd by remember { mutableStateOf(widgetOpenAddExpense) }
    var voiceDraft by remember { mutableStateOf<VoiceExpenseDraft?>(null) }
    var voiceAmount by remember { mutableStateOf("") }
    var voiceMessage by remember { mutableStateOf<String?>(null) }
    var showAssistantDialog by remember { mutableStateOf(widgetOpenAssistant) }
    var assistantTextInput by remember { mutableStateOf("") }
    var assistantChartData by remember { mutableStateOf<List<Pair<String, Double>>>(emptyList()) }
    var assistantChartTitle by remember { mutableStateOf("Аналитика расходов") }
    var voiceEditCandidates by remember { mutableStateOf<List<Expense>>(emptyList()) }
    var voiceSelectedExpenseId by remember { mutableStateOf<Long?>(null) }
    var voiceEditExpanded by remember { mutableStateOf(false) }
    var voiceIncomeEditCandidates by remember { mutableStateOf<List<IncomeEntry>>(emptyList()) }
    var voiceSelectedIncomeEntryId by remember { mutableStateOf<String?>(null) }
    var voiceIncomeEditExpanded by remember { mutableStateOf(false) }
    var isListening by remember { mutableStateOf(false) }
    var offlineRussianDownloadAvailable by remember { mutableStateOf(false) }
    val offlineSpeechRecognizer = remember(context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        else null
    }
    DisposableEffect(offlineSpeechRecognizer) {
        onDispose { offlineSpeechRecognizer?.destroy() }
    }
    var ttsReady by remember { mutableStateOf(false) }
    val speechOutput = remember(context) {
        TextToSpeech(context) { status -> ttsReady = status == TextToSpeech.SUCCESS }
    }
    LaunchedEffect(ttsReady) {
        if (ttsReady) speechOutput.language = Locale("ru", "RU")
    }
    LaunchedEffect(voiceMessage, ttsReady) {
        val response = voiceMessage
        if (ttsReady && !response.isNullOrBlank()) {
            speechOutput.speak(assistantSpeechText(response), TextToSpeech.QUEUE_FLUSH, null, "thunbudget_assistant_response")
        }
    }
    DisposableEffect(speechOutput) {
        onDispose { speechOutput.stop(); speechOutput.shutdown() }
    }
    var showUndoConfirmation by remember { mutableStateOf(false) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showManualReserveTransferDialog by remember { mutableStateOf(false) }
    var manualReserveTransferInProgress by remember { mutableStateOf(false) }
    var showBudgetRedistributionDiagnostics by remember { mutableStateOf(false) }
    var lastBudgetRedistributionError by remember { mutableStateOf<String?>(null) }
    var hasAutomaticBackup by remember { mutableStateOf(false) }
    var hasPreviousRestoreBackup by remember { mutableStateOf(false) }
    LaunchedEffect(showSettings, automaticBackupDataSource) {
        if (showSettings) {
            runCatching { automaticBackupDataSource.hasAutomaticBackup() }
                .onSuccess { hasAutomaticBackup = it }
            runCatching { automaticBackupDataSource.hasPreviousRestoreBackup() }
                .onSuccess { hasPreviousRestoreBackup = it }
        }
    }
    var darkTheme by remember { mutableStateOf(store.loadDarkTheme()) }
    SideEffect {
        (context as? Activity)?.window?.let { window ->
            val navigationColor = if (darkTheme) android.graphics.Color.rgb(41, 43, 67)
                else android.graphics.Color.rgb(255, 254, 255)
            window.navigationBarColor = navigationColor
            window.statusBarColor = if (darkTheme) android.graphics.Color.rgb(17, 19, 33)
                else android.graphics.Color.rgb(246, 245, 252)
            if (Build.VERSION.SDK_INT >= 29) {
                window.isNavigationBarContrastEnforced = false
                window.isStatusBarContrastEnforced = false
            }
            WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = !darkTheme
            WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !darkTheme
        }
    }
    var showPeriodEditor by remember { mutableStateOf(false) }
    var showPeriodIncomeEditor by remember { mutableStateOf(false) }
    var showAdditionalIncomeEditor by remember { mutableStateOf(widgetOpenAddIncome) }
    var showCarryoverConfirmation by remember { mutableStateOf(false) }
    var carryoverAmount by remember { mutableDoubleStateOf(0.0) }
    var showCategoryManager by remember { mutableStateOf(false) }
    var showOverviewSharePlanDialog by remember { mutableStateOf(false) }
    var showDynamicAllocationDialog by remember { mutableStateOf(false) }
    var showExpenseForecast by rememberSaveable { mutableStateOf(false) }
    var analyticsIncomeMode by rememberUiInt(context, "analytics_income_source_mode_v2", 0)
    var showIncomePeriodBreakdown by rememberUiExpanded(context, "analytics_income_period_breakdown", false)
    var showCalendarIncomeBreakdown by rememberUiExpanded(context, "analytics_calendar_income_breakdown", false)
    var autoAllocationEnabled by remember { mutableStateOf(false) }
    var autoRedistributionEnabled by remember { mutableStateOf(false) }
    var redistributionLedger by remember { mutableStateOf(emptyList<AppliedBudgetRedistributionTransfer>()) }
    var manualAllocationSnapshot by remember { mutableStateOf(emptyList<BudgetCategory>()) }
    var periodHistoryPlanGenerationInProgressFor by remember { mutableStateOf<Pair<String, String>?>(null) }
    var periodHistoryPlanGenerationFailedFor by remember { mutableStateOf<Pair<String, String>?>(null) }
    var editingCategory by remember { mutableStateOf<BudgetCategory?>(null) }
    var editingOverviewCategory by remember { mutableStateOf<Pair<String, Double>?>(null) }
    var selectedCommitmentCategory by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableIntStateOf(if ((context as? Activity)?.intent?.getBooleanExtra("open_recurring_payments", false) == true) 5 else 0) }
    var navigationOrder by remember { mutableStateOf(store.loadNavigationOrder()) }
    var dashboardOrder by remember { mutableStateOf(store.loadDashboardOrder()) }
    var overviewCategoryOrder by remember {
        mutableStateOf(loadUiStringList(context, "overview_category_order_v1"))
    }
    var overviewCategorySortModeKey by rememberSaveable {
        mutableStateOf(
            loadUiStringList(context, "overview_category_sort_mode_v1").firstOrNull()
                ?: OverviewCategorySortMode.MANUAL.preferenceValue
        )
    }
    val overviewCategorySortMode = OverviewCategorySortMode.fromPreference(overviewCategorySortModeKey)
    val overviewCategoryBounds = remember { mutableStateMapOf<String, Rect>() }
    var showOverviewCategorySortDialog by rememberSaveable { mutableStateOf(false) }
    var showOverviewCategories by rememberUiExpanded(context, "overview_categories", true)
    var showPeriodDetails by rememberUiExpanded(context, "overview_period_details", true)
    var showDashboardArrangeDialog by remember { mutableStateOf(false) }
    var firstPeriodStartDay by remember { mutableIntStateOf(9) }
    var firstPeriodEndDay by remember { mutableIntStateOf(23) }
    var showIncomeEntries by rememberUiExpanded(context, "income_entries", true)
    var showAnalyticsDistributionSettings by rememberUiExpanded(context, "analytics_distribution_settings", true)
    var showMonthCategories by rememberUiExpanded(context, "month_categories")
    var showPeriodCategories by rememberUiExpanded(context, "period_categories")
    var showYearCategories by rememberUiExpanded(context, "year_categories")
    var showAdvice by rememberUiExpanded(context, "analytics_advice")
    var showSavingsInfo by rememberUiExpanded(context, "savings_info")
    var showPlanChart by rememberUiExpanded(context, "chart_plan")
    var showPieChart by rememberUiExpanded(context, "chart_pie")
    var showAnnualCategoryCharts by rememberUiExpanded(context, "annual_category_charts")
    var chartsPeriodType by rememberSaveable {
        mutableIntStateOf(if (LocalDate.now().dayOfMonth in firstPeriodStartDay..firstPeriodEndDay) 0 else 1)
    }
    var selectedPeriodBreakdownCategoryNames by rememberSaveable { mutableStateOf("") }
    var selectedMonthBreakdownCategoryNames by rememberSaveable { mutableStateOf("") }
    var selectedAnnualBreakdownCategoryNames by rememberSaveable { mutableStateOf("") }
    var showPeriodBreakdown by rememberUiExpanded(context, "chart_period_breakdown", true)
    var showPeriodBreakdownPicker by rememberUiExpanded(context, "chart_period_breakdown_picker", true)
    var showMonthBreakdownPicker by rememberUiExpanded(context, "chart_month_breakdown_picker", true)
    var showAnnualBreakdown by rememberUiExpanded(context, "chart_annual_breakdown", true)
    var showAnnualBreakdownPicker by rememberUiExpanded(context, "chart_annual_breakdown_picker", true)

    var showHistoryFilters by rememberUiExpanded(context, "history_filters")
    var showHistoryBankImports by rememberUiExpanded(context, "history_bank_imports", true)
    var quickActionsExpanded by rememberUiExpanded(context, "quick_actions_panel", true)
    LaunchedEffect(categories) {
        if (categories.isNotEmpty()) {
            val normalizedOrder = CategoryDisplayOrder.merge(
                overviewCategoryOrder,
                categories.map { it.name }
            )
            if (normalizedOrder != overviewCategoryOrder) {
                overviewCategoryOrder = normalizedOrder
                persistUiStringList(context, "overview_category_order_v1", normalizedOrder)
            }
        }
    }
    val orderedOverviewCategories = remember(categories, overviewCategoryOrder) {
        val normalizedOrder = CategoryDisplayOrder.merge(
            overviewCategoryOrder,
            categories.map { it.name }
        )
        val byName = categories.associateBy { it.name }
        normalizedOrder.mapNotNull(byName::get)
    }
    val today = LocalDate.now()
    val baseMonth = YearMonth.from(if (today.dayOfMonth < firstPeriodStartDay) today.minusMonths(1) else today)
    val firstPeriodStart = baseMonth.atDay(firstPeriodStartDay.coerceAtMost(baseMonth.lengthOfMonth()))
    val firstPeriodEnd = baseMonth.atDay(firstPeriodEndDay.coerceAtMost(baseMonth.lengthOfMonth()))
    val secondPeriodStart = firstPeriodEnd.plusDays(1)
    val nextFirstMonth = baseMonth.plusMonths(1)
    val secondPeriodEnd = nextFirstMonth.atDay(firstPeriodStartDay.coerceAtMost(nextFirstMonth.lengthOfMonth())).minusDays(1)
    val isSecondPeriodToday = today.dayOfMonth < firstPeriodStartDay || today.dayOfMonth > firstPeriodEndDay
    var savedPeriodStart by remember { mutableStateOf<String?>(null) }
    var savedPeriodEnd by remember { mutableStateOf<String?>(null) }
    val inferredSelectedPeriod = when {
        savedPeriodStart == firstPeriodStart.toString() && savedPeriodEnd == firstPeriodEnd.toString() -> 0
        savedPeriodStart == secondPeriodStart.toString() && savedPeriodEnd == secondPeriodEnd.toString() -> 1
        savedPeriodStart != null && savedPeriodEnd != null -> -1
        else -> if (isSecondPeriodToday) 1 else 0
    }
    var selectedPeriod by remember { mutableIntStateOf(inferredSelectedPeriod) }
    var periodStart by remember {
        mutableStateOf(
            when (selectedPeriod) {
                0 -> firstPeriodStart.toString()
                1 -> secondPeriodStart.toString()
                else -> savedPeriodStart ?: (if (isSecondPeriodToday) secondPeriodStart else firstPeriodStart).toString()
            }
        )
    }
    var periodEnd by remember {
        mutableStateOf(
            when (selectedPeriod) {
                0 -> firstPeriodEnd.toString()
                1 -> secondPeriodEnd.toString()
                else -> savedPeriodEnd ?: (if (isSecondPeriodToday) secondPeriodEnd else firstPeriodEnd).toString()
            }
        )
    }
    var selectedExpense by remember { mutableStateOf<Expense?>(null) }
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    var selectedCategoryDialogRange by remember { mutableStateOf<Pair<String, String>?>(null) }
    var selectedCategoryDialogBudget by remember { mutableDoubleStateOf(Double.NaN) }
    var addFromCategory by remember { mutableStateOf<String?>(null) }
    var historySort by remember { mutableStateOf("Дата") }
    var historyAscending by remember { mutableStateOf(false) }
    var historyQuery by remember { mutableStateOf("") }
    var historyCategoryFilter by remember { mutableStateOf("Все категории") }
    var historyYearFilter by remember { mutableStateOf("Все годы") }
    var historyMonthNumberFilter by remember { mutableStateOf("Все месяцы") }
    var historyDayFilter by remember { mutableStateOf("Все числа") }
    var historyFromDate by remember { mutableStateOf("") }
    var historyToDate by remember { mutableStateOf("") }
    var amountLimit by remember { mutableFloatStateOf(100000f) }
    val historyYears = remember(expenses) {
        val historyDates = expenses.mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }
        (historyDates.map { it.year }.distinct().sortedDescending().map { it.toString() } +
            LocalDate.now().year.toString()).distinct()
    }
    val historySelection = remember(
        expenses, historyQuery, historyCategoryFilter, historyYearFilter,
        historyMonthNumberFilter, historyDayFilter, historyFromDate, historyToDate,
        amountLimit, historySort, historyAscending
    ) {
        ExpenseHistorySelector.select(
            expenses = expenses,
            amountLimit = amountLimit.toDouble(),
            query = historyQuery,
            categoryFilter = historyCategoryFilter,
            yearFilter = historyYearFilter,
            monthFilter = historyMonthNumberFilter,
            dayFilter = historyDayFilter,
            fromDate = parseUserDate(historyFromDate)?.toString(),
            toDate = parseUserDate(historyToDate)?.toString(),
            sort = historySort,
            ascending = historyAscending
        )
    }
    val filteredExpenses = historySelection.filteredExpenses
    val sortedExpenses = historySelection.sortedExpenses
    // Income and expense analysis months are separate navigation states.
    var analyticsMonth by remember { mutableStateOf(YearMonth.now()) }
    var analyticsIncomeMonth by remember { mutableStateOf(YearMonth.now()) }
    var annualChartYear by rememberSaveable { mutableIntStateOf(LocalDate.now().year) }
    var selectedAnnualChartCategoryNames by rememberSaveable { mutableStateOf("") }
    var analyticsPeriodMonth by remember { mutableStateOf(if (today.dayOfMonth < firstPeriodStartDay) YearMonth.now().minusMonths(1) else YearMonth.now()) }
    var analyticsPeriodType by remember { mutableIntStateOf(if (today.dayOfMonth in firstPeriodStartDay..firstPeriodEndDay) 0 else 1) }
    val formatter= remember { DateTimeFormatter.ofPattern("dd.MM.yyyy") }
    val periodIncomeRow = periodIncomes.firstOrNull { it.start==periodStart && it.end==periodEnd }
    val periodIncome = periodIncomeRow?.amount ?: 0.0
    val periodEarnedIncome = periodIncomeRow?.let { (it.earnedAmount - it.additionalAmount).coerceAtLeast(0.0) } ?: periodIncome
    val carryoverIncome = AnalyticsBudgetCalculator.carryoverBefore(periodStart, periodIncomes, expenses, firstPeriodStartDay, firstPeriodEndDay)
    val effectivePeriodIncome = periodIncome + carryoverIncome
    val analyticsCycleIncome = AnalyticsBudgetCalculator.reportingCycleIncome(
        periodIncomes, analyticsIncomeMonth, firstPeriodStartDay, firstPeriodEndDay
    )
    // Reporting-month income is the sum of the two complete reporting periods.
    val calculatedMonthlyIncome = analyticsCycleIncome.totalIncome.takeIf { it > 0.0 } ?: income
    // Calendar-month income must be allocated by the overlap of each reporting
    // period with the 1st..last day of the selected calendar month. Do not use
    // the fixed monthly setting here when reporting-period income history exists.
    val calendarMonthIncomeEstimate = AnalyticsBudgetCalculator.calendarMonthIncome(
        periodIncomes = periodIncomes,
        month = analyticsIncomeMonth,
        asOf = today,
        firstStartDay = firstPeriodStartDay,
        firstEndDay = firstPeriodEndDay,
        incomeEntries = incomeEntries
    )
    // The expense-analysis month keeps its own calendar-month income basis for
    // the category plan shown alongside expenses in that selected month.
    val expenseCalendarMonthIncomeEstimate = AnalyticsBudgetCalculator.calendarMonthIncome(
        periodIncomes = periodIncomes,
        month = analyticsMonth,
        asOf = today,
        firstStartDay = firstPeriodStartDay,
        firstEndDay = firstPeriodEndDay,
        incomeEntries = incomeEntries
    )
    val hasIncomeHistory = periodIncomes.isNotEmpty() || incomeEntries.any { !it.isCarryover }
    val calculatedCalendarMonthIncome = if (hasIncomeHistory) {
        calendarMonthIncomeEstimate.totalIncome
    } else {
        income.coerceAtLeast(0.0)
    }
    val analyticsIncomeForBudget = AnalyticsBudgetCalculator.analyticsBudgetIncome(
        monthlyIncome = calculatedCalendarMonthIncome,
        twoPeriodIncome = calculatedMonthlyIncome,
        useTwoPeriods = analyticsIncomeMode == 1
    )
    val displayedMonthlyIncome = calculatedMonthlyIncome
    val analyticsCycleExpenseRange = AnalyticsBudgetCalculator.reportingCycleExpenseRange(
        analyticsMonth, today, firstPeriodStartDay, firstPeriodEndDay
    )
    // When auto-allocation has rewritten the live category shares, the
    // manual snapshot remains the plan baseline for periods without their own
    // historical snapshot. Exact per-period plans always take precedence.
    val currentCategoryShares = categories.map { category ->
        val manualShare = manualAllocationSnapshot.firstOrNull {
            it.name.equals(category.name, ignoreCase = true)
        }?.percent
        category.name to if (autoAllocationEnabled && manualShare != null) manualShare else category.percent
    }
    var reportingPeriodCategoryPlans by remember { mutableStateOf(emptyMap<Pair<String, String>, Map<String, Double>>()) }

    fun applyScreenDataSnapshot(snapshot: BudgetScreenDataSnapshot, restorePeriodSelection: Boolean = false) {
        income = snapshot.monthlyIncome
        savingsGoal = snapshot.savingsGoalPercent
        categories = snapshot.categories
        expenses = snapshot.expenses
        recurringPayments = snapshot.recurringPayments
        periodIncomes = snapshot.periodIncomes
        incomeEntries = snapshot.incomeEntries
        flexiblePeriods = snapshot.flexiblePeriods
        reportingPeriodCategoryPlans = snapshot.reportingPeriodCategoryPlans
        redistributionLedger = snapshot.budgetRedistributionTransfers
        autoRedistributionEnabled = snapshot.autoRedistributionEnabled
        autoAllocationEnabled = snapshot.analyticsAutoAllocationEnabled
        manualAllocationSnapshot = snapshot.manualCategoryAllocations ?: snapshot.categories
        firstPeriodStartDay = snapshot.reportingFirstStartDay
        firstPeriodEndDay = snapshot.reportingFirstEndDay
        savedPeriodStart = snapshot.currentPeriodStart
        savedPeriodEnd = snapshot.currentPeriodEnd
        if (restorePeriodSelection) {
            snapshot.selectedReportingPeriod?.let { selectedPeriod = it }
            snapshot.currentPeriodStart?.let { periodStart = it }
            snapshot.currentPeriodEnd?.let { periodEnd = it }
        }
    }

    fun prepareLegacyUndoSnapshotIfNeeded() {
        if (mainDataSources.backend == BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES) {
            store.prepareUndoSnapshot()
        }
    }

    val refreshScreenData = remember(screenDataSource, store, actionUndoDataSource) {
        {
            if (screenDataRefreshJob?.isActive != true) {
                screenDataRefreshing = true
                screenDataError = null
                screenDataReady = false
                screenDataRefreshJob = screenDataScope.launch {
                    try {
                        // One IO-bound load hydrates all financial state on both the first launch
                        // and subsequent returns to the foreground.
                        financialWriteMutex.withLock {
                            categoryWriteDataSource.migrateLegacyAutomaticReserveToVirtualBuffer()
                        }
                        val snapshot = screenDataSource.load()
                        applyScreenDataSnapshot(snapshot)
                        canUndo = actionUndoDataSource.hasUndo()

                        val refreshToday = LocalDate.now()
                        val baseMonth = YearMonth.from(
                            if (refreshToday.dayOfMonth < firstPeriodStartDay) refreshToday.minusMonths(1) else refreshToday
                        )
                        val firstStart = baseMonth.atDay(firstPeriodStartDay.coerceAtMost(baseMonth.lengthOfMonth()))
                        val firstEnd = baseMonth.atDay(firstPeriodEndDay.coerceAtMost(baseMonth.lengthOfMonth()))
                        val secondStart = firstEnd.plusDays(1)
                        val nextFirstMonth = baseMonth.plusMonths(1)
                        val secondEnd = nextFirstMonth.atDay(
                            firstPeriodStartDay.coerceAtMost(nextFirstMonth.lengthOfMonth())
                        ).minusDays(1)
                        val isSecondPeriod = refreshToday.dayOfMonth < firstPeriodStartDay ||
                            refreshToday.dayOfMonth > firstPeriodEndDay
                        val inferredPeriod = when {
                            savedPeriodStart == firstStart.toString() &&
                                savedPeriodEnd == firstEnd.toString() -> 0
                            savedPeriodStart == secondStart.toString() &&
                                savedPeriodEnd == secondEnd.toString() -> 1
                            savedPeriodStart != null && savedPeriodEnd != null -> -1
                            else -> if (isSecondPeriod) 1 else 0
                        }
                        val refreshedSelection = snapshot.selectedReportingPeriod ?: inferredPeriod
                        selectedPeriod = refreshedSelection
                        periodStart = when (refreshedSelection) {
                            0 -> firstStart.toString()
                            1 -> secondStart.toString()
                            else -> savedPeriodStart ?: (if (isSecondPeriod) secondStart else firstStart).toString()
                        }
                        periodEnd = when (refreshedSelection) {
                            0 -> firstEnd.toString()
                            1 -> secondEnd.toString()
                            else -> savedPeriodEnd ?: (if (isSecondPeriod) secondEnd else firstEnd).toString()
                        }
                        screenDataReady = true
                        // The Android widget's periodic update is only a fallback.
                        // Refresh it immediately after the authoritative Room/legacy
                        // snapshot is loaded (including app resume and undo refreshes).
                        BudgetWidgetProvider.refreshAll(context.applicationContext)
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        screenDataError = error.message ?: "Не удалось загрузить данные бюджета."
                    } finally {
                        screenDataRefreshing = false
                        screenDataRefreshJob = null
                    }
                }
            }
        }
    }
    LaunchedEffect(screenDataSource, roomMigrationReady) {
        // Do not expose financial state until the migration/selection gate has completed.
        // This also covers a process restart after an interrupted first-start import.
        if (roomMigrationReady) refreshScreenData()
    }
    DisposableEffect(lifecycleOwner, screenDataSource, roomMigrationReady) {
        val observer = LifecycleEventObserver { _, event ->
            if (roomMigrationReady && event == Lifecycle.Event.ON_RESUME) refreshScreenData()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun saveRecurringPaymentTemplates(updated: List<RecurringPayment>) {
        recurringPayments = updated
        val writeVersion = ++recurringPaymentWriteVersion
        screenDataScope.launch {
            recurringPaymentWriteMutex.withLock {
                runCatching {
                    recurringPaymentWriteDataSource.saveTemplates(updated)
                }.onSuccess { persisted ->
                    if (writeVersion == recurringPaymentWriteVersion) {
                        recurringPayments = persisted
                    }
                    BudgetWidgetProvider.refreshAll(context.applicationContext)
                }.onFailure { error ->
                    if (writeVersion == recurringPaymentWriteVersion) {
                        recurringPayments = withContext(Dispatchers.IO) {
                            screenDataSource.load().recurringPayments
                        }
                    }
                    Toast.makeText(
                        context,
                        error.message ?: "Не удалось сохранить регулярные платежи.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Saves categories and all references changed by explicit renames as one
     * financial operation. The response is reconciled as a complete snapshot.
     */
    fun currentBudgetSettingsMutation(
        monthlyIncome: Double = income,
        savingsGoalPercent: Double = savingsGoal,
        reportingFirstStartDay: Int = firstPeriodStartDay,
        reportingFirstEndDay: Int = firstPeriodEndDay,
        currentPeriodStart: String? = periodStart,
        currentPeriodEnd: String? = periodEnd,
        selectedReportingPeriod: Int? = selectedPeriod,
        autoRedistribution: Boolean = autoRedistributionEnabled,
        analyticsAutoAllocation: Boolean = autoAllocationEnabled
    ) = BudgetSettingsMutation(
        monthlyIncome = monthlyIncome,
        savingsGoalPercent = savingsGoalPercent,
        reportingFirstStartDay = reportingFirstStartDay,
        reportingFirstEndDay = reportingFirstEndDay,
        currentPeriodStart = currentPeriodStart,
        currentPeriodEnd = currentPeriodEnd,
        selectedReportingPeriod = selectedReportingPeriod,
        autoRedistributionEnabled = autoRedistribution,
        analyticsAutoAllocationEnabled = analyticsAutoAllocation
    )

    fun launchCategoryWrite(
        updated: List<BudgetCategory>,
        renamedNames: Map<String, String> = emptyMap(),
        currentPeriodStart: String? = periodStart,
        currentPeriodEnd: String? = periodEnd,
        manualAllocationBaseline: List<BudgetCategory>? = null,
        budgetSettings: BudgetSettingsMutation? = null,
        preserveExactShares: Boolean = false,
        expenseCollectionOverride: List<Expense>? = null,
        onSuccess: (CategoryWriteResult) -> Unit = {},
        onFailure: (Throwable) -> Unit = {}
    ) {
        categories = updated
        val writeVersion = ++categoryWriteVersion
        screenDataScope.launch {
            financialWriteMutex.withLock {
                runCatching {
                    categoryWriteDataSource.save(
                        categories = updated,
                        renamedNames = renamedNames,
                        currentPeriodStart = currentPeriodStart,
                        currentPeriodEnd = currentPeriodEnd,
                        manualAllocationSnapshot = manualAllocationBaseline,
                        budgetSettings = budgetSettings,
                        preserveExactShares = preserveExactShares,
                        expenseCollectionOverride = expenseCollectionOverride
                    )
                }.onSuccess { result ->
                    if (writeVersion == categoryWriteVersion) {
                        if (renamedNames.isNotEmpty()) {
                            val renamedOrder = overviewCategoryOrder.map { renamedNames[it] ?: it }
                            overviewCategoryOrder = CategoryDisplayOrder.merge(
                                renamedOrder,
                                result.snapshot.categories.map { it.name }
                            )
                            persistUiStringList(context, "overview_category_order_v1", overviewCategoryOrder)
                        }
                        categories = result.snapshot.categories
                        expenses = result.snapshot.expenses
                        recurringPayments = result.snapshot.recurringPayments
                        manualAllocationSnapshot =
                            result.snapshot.manualCategoryAllocations ?: result.snapshot.categories
                        redistributionLedger = result.snapshot.budgetRedistributionTransfers
                        reportingPeriodCategoryPlans = result.snapshot.reportingPeriodCategoryPlans
                        income = result.snapshot.monthlyIncome
                        savingsGoal = result.snapshot.savingsGoalPercent
                        firstPeriodStartDay = result.snapshot.reportingFirstStartDay
                        firstPeriodEndDay = result.snapshot.reportingFirstEndDay
                        savedPeriodStart = result.snapshot.currentPeriodStart
                        savedPeriodEnd = result.snapshot.currentPeriodEnd
                        result.snapshot.currentPeriodStart?.let { periodStart = it }
                        result.snapshot.currentPeriodEnd?.let { periodEnd = it }
                        selectedPeriod = result.snapshot.selectedReportingPeriod ?: selectedPeriod
                        autoRedistributionEnabled = result.snapshot.autoRedistributionEnabled
                        autoAllocationEnabled = result.snapshot.analyticsAutoAllocationEnabled
                        onSuccess(result)
                        result.backupWarning?.let { warning ->
                            Toast.makeText(
                                context,
                                "Категории сохранены, но резервная копия не обновлена: $warning",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        canUndo = actionUndoDataSource.hasUndo()
                    }
                }.onFailure { error ->
                    if (writeVersion == categoryWriteVersion) {
                        val snapshot = withContext(Dispatchers.IO) { screenDataSource.load() }
                        categories = snapshot.categories
                        expenses = snapshot.expenses
                        recurringPayments = snapshot.recurringPayments
                        manualAllocationSnapshot =
                            snapshot.manualCategoryAllocations ?: snapshot.categories
                        redistributionLedger = snapshot.budgetRedistributionTransfers
                        reportingPeriodCategoryPlans = snapshot.reportingPeriodCategoryPlans
                        income = snapshot.monthlyIncome
                        savingsGoal = snapshot.savingsGoalPercent
                        firstPeriodStartDay = snapshot.reportingFirstStartDay
                        firstPeriodEndDay = snapshot.reportingFirstEndDay
                        savedPeriodStart = snapshot.currentPeriodStart
                        savedPeriodEnd = snapshot.currentPeriodEnd
                        snapshot.currentPeriodStart?.let { periodStart = it }
                        snapshot.currentPeriodEnd?.let { periodEnd = it }
                        selectedPeriod = snapshot.selectedReportingPeriod ?: selectedPeriod
                        autoRedistributionEnabled = snapshot.autoRedistributionEnabled
                        autoAllocationEnabled = snapshot.analyticsAutoAllocationEnabled
                    }
                    Toast.makeText(
                        context,
                        error.message ?: "Не удалось сохранить категории.",
                        Toast.LENGTH_LONG
                    ).show()
                    onFailure(error)
                }
            }
        }
    }

    // One-time compatibility migration for the legacy catch-all category.
    // The marker is persistent: renamed or deleted categories must not be recreated
    // on a later process start. Existing "Другое" loses only the old forced
    // protection; the user can explicitly enable it again like any other category.
    LaunchedEffect(screenDataReady) {
        if (!screenDataReady || catchAllCategoryBootstrapStarted) return@LaunchedEffect
        catchAllCategoryBootstrapStarted = true
        val migrationPreferences = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val marker = BudgetAllocationModelMigration.CATCH_ALL_PROTECTION_MIGRATION_KEY
        if (migrationPreferences.getBoolean(marker, false)) return@LaunchedEffect

        val migration = BudgetAllocationModelMigration.migrateLegacyCatchAllCategoryProtection(
            categories = categories,
            manualCategoryAllocations = manualAllocationSnapshot
        )
        if (!migration.changed) {
            check(migrationPreferences.edit().putBoolean(marker, true).commit()) {
                "Не удалось сохранить маркер исправления категории «Другое»."
            }
            return@LaunchedEffect
        }

        launchCategoryWrite(
            updated = migration.categories,
            renamedNames = migration.renamedNames,
            manualAllocationBaseline = migration.manualCategoryAllocations,
            preserveExactShares = true,
            onSuccess = {
                check(migrationPreferences.edit().putBoolean(marker, true).commit()) {
                    "Категория исправлена, но не удалось сохранить маркер однократной миграции."
                }
            }
        )
    }

    /**
     * Serializes every income mutation with the expense writers, then applies
     * the returned snapshot as one UI update. The version guard prevents a late
     * completion from overwriting a newer operation.
     */
    fun launchIncomeWrite(
        operation: suspend (IncomeWriteDataSource) -> IncomeWriteResult,
        onSuccess: (IncomeWriteResult) -> Unit = {},
        onFailure: (Throwable) -> Unit = {}
    ) {
        val writeVersion = ++incomeWriteVersion
        screenDataScope.launch {
            incomeWriteMutex.withLock {
                runCatching { operation(incomeWriteDataSource) }
                    .onSuccess { result ->
                        // Room writes do not pass through BudgetStore's legacy
                        // backup hook, so refresh the home widget at this common
                        // successful-income-write boundary.
                        BudgetWidgetProvider.refreshAll(context.applicationContext)
                        if (writeVersion == incomeWriteVersion) {
                            expenses = result.snapshot.expenses
                            incomeEntries = result.snapshot.incomeEntries
                            periodIncomes = result.snapshot.periodIncomes
                            result.backupWarning?.let { warning ->
                                Toast.makeText(
                                    context,
                                    "Данные сохранены, но резервная копия не обновлена: $warning",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            canUndo = actionUndoDataSource.hasUndo()
                        }
                        onSuccess(result)
                    }
                    .onFailure { error ->
                        if (writeVersion == incomeWriteVersion) {
                            runCatching { withContext(Dispatchers.IO) { screenDataSource.load() } }
                                .onSuccess { snapshot ->
                                    expenses = snapshot.expenses
                                    incomeEntries = snapshot.incomeEntries
                                    periodIncomes = snapshot.periodIncomes
                                }
                        }
                        Toast.makeText(
                            context,
                            error.message ?: "Не удалось сохранить доход.",
                            Toast.LENGTH_LONG
                        ).show()
                        onFailure(error)
                    }
            }
        }
    }

    fun saveExpenseCollection(
        updated: List<Expense>,
        onSuccess: () -> Unit = {},
        onFailure: (Throwable) -> Unit = {}
    ) {
        expenses = updated
        val writeVersion = ++expenseWriteVersion
        screenDataScope.launch {
            expenseWriteMutex.withLock {
                runCatching {
                    expenseWriteDataSource.save(updated)
                }.onSuccess { snapshot ->
                    // Learn only from the persisted expense snapshot, never from an optimistic UI update.
                    // A local-rule refresh failure must not roll back a successful ledger write.
                    runCatching {
                        withContext(Dispatchers.IO) {
                            MerchantCategoryRuleRefreshCoordinator.withLock {
                                MerchantCategoryRuleStore(context).refreshFromExpenseHistory(snapshot.expenses)
                            }
                        }
                    }
                    // This common path covers manual edits, bank imports, recurring
                    // payment confirmations, and undoable expense-ledger writes.
                    BudgetWidgetProvider.refreshAll(context.applicationContext)
                    if (writeVersion == expenseWriteVersion) {
                        expenses = snapshot.expenses
                        incomeEntries = snapshot.incomeEntries
                        periodIncomes = snapshot.periodIncomes
                        canUndo = actionUndoDataSource.hasUndo()
                        successfulExpenseWriteRevision += 1L
                    }
                    onSuccess()
                }.onFailure { error ->
                    if (writeVersion == expenseWriteVersion) {
                        runCatching { withContext(Dispatchers.IO) { screenDataSource.load() } }
                            .onSuccess { legacySnapshot ->
                                expenses = legacySnapshot.expenses
                                incomeEntries = legacySnapshot.incomeEntries
                                periodIncomes = legacySnapshot.periodIncomes
                            }
                    }
                    Toast.makeText(
                        context,
                        error.message ?: "Не удалось сохранить расход.",
                        Toast.LENGTH_LONG
                    ).show()
                    onFailure(error)
                }
            }
        }
    }

    fun reparseLegacyBankNotifications(scanActiveNotifications: Boolean = true) {
        if (bankReparsing) return
        if (scanActiveNotifications) {
            val scanRequested = TBankNotificationListenerService.requestActiveNotificationScan {
                refreshBankImportStatus()
                reparseLegacyBankNotifications(scanActiveNotifications = false)
            }
            if (scanRequested) return
        }
        val candidates = notificationQueueRepository.loadActionable().filter { item ->
            val amountNeedsRecognition =
                item.effectiveAmountKopecks == null && !item.amountWasCleared &&
                    item.editedAmountKopecks == null
            val flowNeedsRecognition =
                item.flow == TBankNotificationParser.Flow.REVIEW.name && item.editedFlow == null
            val merchantNeedsCleanup =
                item.operationType in setOf("TRANSFER_IN", "TRANSFER_OUT", "OWN_ACCOUNT_TRANSFER") &&
                    item.editedMerchant == null &&
                    item.effectiveMerchant?.let {
                        it.contains("₽") || it.contains("счет", ignoreCase = true) ||
                            it.contains("счёт", ignoreCase = true) || it.contains("RUB", ignoreCase = true)
                    } == true
            val categoryNeedsRecognition =
                item.effectiveFlow == TBankNotificationParser.Flow.EXPENSE.name &&
                    item.editedCategory == null &&
                    (item.effectiveCategory.isNullOrBlank() ||
                        item.effectiveCategory.equals("Другое", ignoreCase = true) ||
                        item.effectiveCategory.equals("Прочее", ignoreCase = true))
            amountNeedsRecognition || flowNeedsRecognition || merchantNeedsCleanup || categoryNeedsRecognition
        }
        if (candidates.isEmpty()) {
            refreshBankImportStatus()
            Toast.makeText(context, "Нет старых уведомлений, требующих повторного распознавания.", Toast.LENGTH_SHORT).show()
            return
        }

        bankReparsing = true
        screenDataScope.launch {
            try {
                val reparsedCount = withContext(Dispatchers.IO) {
                    val defaultCategories = listOf(
                        "Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения",
                        "Покупки", "Здоровье", "Накопления", "Другое"
                    )
                    val availableCategoryNames = categories.map { it.name }.ifEmpty { defaultCategories }
                    val merchantRules = MerchantCategoryRuleStore(context)
                    val rules = merchantRules.load()
                    TBankNotificationParser.installMerchantCatalog(OfflineMerchantCatalog.load(context))
                    candidates.count { item ->
                        val event = TBankNotificationParser.parse(
                            TBankNotificationParser.Input(
                                packageName = item.sourcePackage,
                                title = item.effectiveMerchant,
                                text = item.sourcePayload,
                                postTimeMillis = item.observedAtMillis,
                                notificationKey = item.notificationKey,
                                bankReferenceId = item.bankReferenceId,
                                availableCategories = availableCategoryNames,
                                userCategoryRules = rules
                            )
                        )
                        event != null && notificationQueueRepository.reconcileParsedCandidate(item.id, event)
                    }
                }
                refreshBankImportStatus()
                Toast.makeText(
                    context,
                    "Повторно распознано уведомлений: $reparsedCount из ${candidates.size}. Проверь суммы и направления перед добавлением.",
                    Toast.LENGTH_LONG
                ).show()
            } catch (error: Throwable) {
                Toast.makeText(
                    context,
                    error.message ?: "Не удалось повторно распознать старые уведомления.",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                bankReparsing = false
                refreshBankImportStatus()
            }
        }
    }

    fun importBankNotification(item: NotificationQueueItem) {
        if (!screenDataReady) {
            Toast.makeText(context, "Финансовые данные ещё загружаются.", Toast.LENGTH_SHORT).show()
            return
        }
        if (bankImportingIds.isNotEmpty()) {
            Toast.makeText(context, "Сначала дождись завершения текущего импорта.", Toast.LENGTH_SHORT).show()
            return
        }
        val latest = notificationQueueRepository.loadAll().firstOrNull { it.id == item.id }
        if (latest == null || !latest.isActionable) {
            refreshBankImportStatus()
            return
        }

        val amountKopecks = latest.effectiveAmountKopecks?.takeIf { it > 0L }
        if (amountKopecks == null) {
            Toast.makeText(context, "Сначала укажи корректную сумму операции.", Toast.LENGTH_LONG).show()
            return
        }
        val transactionDate = runCatching { LocalDate.parse(latest.effectiveDateIso) }.getOrNull()
        if (transactionDate == null) {
            Toast.makeText(context, "Проверь дату операции.", Toast.LENGTH_LONG).show()
            return
        }
        val flow = BankNotificationFlowResolver.resolve(latest)
        if (flow != TBankNotificationParser.Flow.EXPENSE && flow != TBankNotificationParser.Flow.INCOME) {
            Toast.makeText(
                context,
                "Эту операцию нельзя добавить автоматически. Проверь её направление или тип.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        bankImportingIds = bankImportingIds + latest.id
        fun finishImportAttempt() {
            bankImportingIds = bankImportingIds - latest.id
            refreshBankImportStatus()
        }
        fun markAlreadySaved(ledgerId: String) {
            screenDataScope.launch {
                val marked = withContext(Dispatchers.IO) {
                    notificationQueueRepository.markImported(
                        latest.id, ledgerId, System.currentTimeMillis()
                    )
                }
                finishImportAttempt()
                Toast.makeText(
                    context,
                    if (marked) "Операция уже была сохранена. Дубликат не создан."
                    else "Операция уже сохранена, но статус очереди не обновлён.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        val amount = Money(amountKopecks).toLegacyRubles()
        val dateIso = transactionDate.toString()
        val merchant = latest.effectiveMerchant?.trim()?.takeIf(String::isNotBlank)
        val operationType = runCatching {
            TBankNotificationParser.OperationType.valueOf(latest.operationType)
        }.getOrDefault(TBankNotificationParser.OperationType.UNKNOWN)
        val title = merchant ?: when (operationType) {
            TBankNotificationParser.OperationType.TRANSFER_IN -> "Входящий перевод"
            TBankNotificationParser.OperationType.TRANSFER_OUT -> "Исходящий перевод"
            TBankNotificationParser.OperationType.CASH_WITHDRAWAL -> "Снятие наличных"
            TBankNotificationParser.OperationType.CASH_DEPOSIT -> "Внесение наличных"
            TBankNotificationParser.OperationType.CASHBACK -> "Кэшбэк"
            TBankNotificationParser.OperationType.SUBSCRIPTION -> "Подписка"
            TBankNotificationParser.OperationType.REFUND -> "Возврат"
            else -> "Банковская операция"
        }
        val stableUuid = java.util.UUID.nameUUIDFromBytes(
            "thunbudget:tbank:${latest.id}".toByteArray(Charsets.UTF_8)
        )

        when (flow) {
            TBankNotificationParser.Flow.EXPENSE -> {
                val stableLong = (stableUuid.mostSignificantBits xor stableUuid.leastSignificantBits) and Long.MAX_VALUE
                val stableExpenseId = stableLong.takeIf { it > 0L } ?: 1L
                val existing = expenses.firstOrNull { it.id == stableExpenseId }
                if (existing != null) {
                    if (
                        Money.fromLegacyRubles(existing.amount).minorUnits == amountKopecks &&
                        existing.date == dateIso
                    ) {
                        markAlreadySaved(stableExpenseId.toString())
                    } else {
                        finishImportAttempt()
                        Toast.makeText(
                            context,
                            "Обнаружено совпадение идентификатора с другой операцией. Нужна ручная проверка.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return
                }

                val categoryNames = categories.map { it.name }
                val categoryRules = MerchantCategoryRuleStore(context)
                val category = BankNotificationCategoryResolver.resolve(
                    categoryCandidate = latest.effectiveCategory,
                    merchant = merchant,
                    sourcePayload = latest.sourcePayload,
                    availableCategories = categoryNames,
                    userRules = categoryRules.load(),
                    categoryWasEdited = latest.editedCategory != null
                )
                if (category.isNullOrBlank()) {
                    finishImportAttempt()
                    Toast.makeText(
                        context,
                        "В приложении пока нет категорий. Сначала создай категорию для расхода.",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                prepareLegacyUndoSnapshotIfNeeded()
                val updated = (
                    listOf(Expense(stableExpenseId, title, category, amount, dateIso)) + expenses
                ).sortedByDescending { it.date }
                saveExpenseCollection(
                    updated,
                    onSuccess = {
                        screenDataScope.launch {
                            val marked = withContext(Dispatchers.IO) {
                                notificationQueueRepository.markImported(
                                    latest.id, stableExpenseId.toString(), System.currentTimeMillis()
                                )
                            }
                            if (!merchant.isNullOrBlank() && latest.editedCategory != null) {
                                withContext(Dispatchers.IO) {
                                    runCatching { categoryRules.save(merchant, category) }
                                }
                            }
                            finishImportAttempt()
                            Toast.makeText(
                                context,
                                if (marked) "Расход «$title» добавлен в историю."
                                else "Расход сохранён, но очередь не обновлена. Повторное добавление защищено.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    },
                    onFailure = {
                        finishImportAttempt()
                    }
                )
            }

            TBankNotificationParser.Flow.INCOME -> {
                val stableIncomeId = "tbank-notification-${stableUuid}"
                val period = ReportingPeriodCalculator.periodFor(
                    transactionDate, firstPeriodStartDay, firstPeriodEndDay
                )
                val existing = incomeEntries.firstOrNull { it.id == stableIncomeId }
                if (existing != null) {
                    if (
                        Money.fromLegacyRubles(existing.amount).minorUnits == amountKopecks &&
                        existing.date == dateIso
                    ) {
                        markAlreadySaved(stableIncomeId)
                    } else {
                        finishImportAttempt()
                        Toast.makeText(
                            context,
                            "Обнаружено совпадение идентификатора дохода с другой записью. Нужна ручная проверка.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return
                }

                launchIncomeWrite(
                    operation = {
                        it.add(
                            title = title,
                            amount = amount,
                            date = dateIso,
                            start = period.start.toString(),
                            end = period.end.toString(),
                            isAdditional = true,
                            stableId = stableIncomeId
                        )
                    },
                    onSuccess = {
                        screenDataScope.launch {
                            val marked = withContext(Dispatchers.IO) {
                                notificationQueueRepository.markImported(
                                    latest.id, stableIncomeId, System.currentTimeMillis()
                                )
                            }
                            finishImportAttempt()
                            Toast.makeText(
                                context,
                                if (marked) "Доход «$title» добавлен в историю."
                                else "Доход сохранён, но очередь не обновлена. Повторное добавление защищено.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    },
                    onFailure = { finishImportAttempt() }
                )
            }

            else -> finishImportAttempt()
        }
    }

    fun confirmInternalBankTransfer(item: NotificationQueueItem) {
        if (!screenDataReady) {
            Toast.makeText(context, "Финансовые данные ещё загружаются.", Toast.LENGTH_SHORT).show()
            return
        }
        if (bankImportingIds.isNotEmpty()) {
            Toast.makeText(context, "Сначала дождись завершения текущего действия.", Toast.LENGTH_SHORT).show()
            return
        }
        val latest = notificationQueueRepository.loadAll().firstOrNull { it.id == item.id }
        if (latest == null || !latest.isActionable) {
            refreshBankImportStatus()
            return
        }
        if (BankNotificationFlowResolver.resolve(latest) != TBankNotificationParser.Flow.INTERNAL) {
            Toast.makeText(context, "Операция не распознана как перемещение между своими счетами.", Toast.LENGTH_LONG).show()
            return
        }
        if ((latest.effectiveAmountKopecks ?: 0L) <= 0L) {
            Toast.makeText(context, "Сначала укажи корректную сумму перемещения.", Toast.LENGTH_LONG).show()
            return
        }
        bankImportingIds = bankImportingIds + latest.id
        screenDataScope.launch {
            val acknowledged = withContext(Dispatchers.IO) {
                notificationQueueRepository.acknowledgeInternalTransfer(latest.id, System.currentTimeMillis())
            }
            bankImportingIds = bankImportingIds - latest.id
            refreshBankImportStatus()
            Toast.makeText(
                context,
                if (acknowledged) "Перемещение подтверждено. Оно не включено в доходы и расходы."
                else "Не удалось подтвердить перемещение. Проверь данные операции.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    val plansForAnalytics = if (autoAllocationEnabled) reportingPeriodCategoryPlans else emptyMap()
    val selectedOverviewPeriodCategoryPlan = ReportingPeriodCategoryPlanCalculator.periodPlan(
        currentShares = currentCategoryShares,
        savedPlans = plansForAnalytics,
        start = LocalDate.parse(periodStart),
        end = LocalDate.parse(periodEnd)
    )
    fun overviewCategoryPercent(categoryName: String): Double =
        selectedOverviewPeriodCategoryPlan.entries.firstOrNull {
            it.key.equals(categoryName, ignoreCase = true)
        }?.value ?: 0.0
    
    val selectedOverviewPeriodStart = LocalDate.parse(periodStart)
    val selectedOverviewPeriodEnd = LocalDate.parse(periodEnd)
    val hasSavedCategoryPlanForSelectedPeriod =
        reportingPeriodCategoryPlans.containsKey(periodStart to periodEnd)
    val selectedPeriodRedistributionAdjustments = BudgetRedistributionCalculator.netAdjustments(
        selectedOverviewPeriodStart, selectedOverviewPeriodEnd, redistributionLedger
    )
    // Overview category amounts and the overall period cap must use one income basis.
    // The period may cross a month boundary while analyticsMonth points to another month.
    val overviewBudgetCycleIncome = AnalyticsBudgetCalculator.reportingCycleIncome(
        periodIncomes,
        YearMonth.from(selectedOverviewPeriodStart),
        firstPeriodStartDay,
        firstPeriodEndDay
    ).totalIncome.takeIf { it > 0.0 } ?: income
    fun overviewCategoryBaseBudget(categoryName: String): Double =
        AnalyticsBudgetCalculator.periodCategoryBudget(
            periodIncome = effectivePeriodIncome,
            monthlyIncomeFallback = overviewBudgetCycleIncome,
            categoryPercent = overviewCategoryPercent(categoryName),
            start = selectedOverviewPeriodStart,
            end = selectedOverviewPeriodEnd,
            periodIncomeIsDefined = periodIncomeRow != null || carryoverIncome != 0.0
        )
    val analyticsCycleCategoryPlan = ReportingPeriodCategoryPlanCalculator.cyclePlan(
        currentShares = currentCategoryShares,
        savedPlans = plansForAnalytics,
        firstStart = analyticsCycleIncome.firstStart,
        firstEnd = analyticsCycleIncome.firstEnd,
        secondStart = analyticsCycleIncome.secondStart,
        secondEnd = analyticsCycleIncome.secondEnd,
        firstIncome = analyticsCycleIncome.firstIncome,
        secondIncome = analyticsCycleIncome.secondIncome
    )
    val analyticsCycleLedgerAdjustments = BudgetRedistributionCalculator.netAdjustmentsForPeriods(
        listOf(
            analyticsCycleIncome.firstStart to analyticsCycleIncome.firstEnd,
            analyticsCycleIncome.secondStart to analyticsCycleIncome.secondEnd
        ), redistributionLedger
    )
    val analyticsCyclePlanAmounts = currentCategoryShares.associate { (name, _) ->
        name to (
            analyticsIncomeForBudget.coerceAtLeast(0.0) *
                (analyticsCycleCategoryPlan.averagePercentages[name] ?: 0.0) / 100.0 +
                (analyticsCycleLedgerAdjustments[name] ?: 0.0)
            ).coerceAtLeast(0.0)
    }
    // Calendar-month category budgets use only the calendar-day overlap of
    // each saved reporting-period plan with the selected calendar month.
    val analyticsMonthPlanAmounts = ReportingPeriodCategoryPlanCalculator.monthlyPlan(
        currentShares = currentCategoryShares,
        periodIncomes = periodIncomes,
        savedPlans = plansForAnalytics,
        month = analyticsMonth,
        forecastIncome = expenseCalendarMonthIncomeEstimate.forecastIncome,
        firstStartDay = firstPeriodStartDay,
        firstEndDay = firstPeriodEndDay,
        incomeEntries = incomeEntries
    )
    val overviewBudgetStart = LocalDate.parse(periodStart)
    val overviewBudgetEnd = LocalDate.parse(periodEnd)
    val overviewBudgetSummary = ReportingPeriodBudgetSummaryCalculator.calculate(
        expenses = expenses,
        periodIncomes = periodIncomes,
        monthlyIncomeFallback = overviewBudgetCycleIncome,
        periodStart = overviewBudgetStart,
        periodEnd = overviewBudgetEnd,
        firstStartDay = firstPeriodStartDay,
        firstEndDay = firstPeriodEndDay
    )
    val totalSpent = overviewBudgetSummary.spent
    val planned = overviewBudgetSummary.plannedBudget
    val remaining = overviewBudgetSummary.remaining
    // Normalize the base plan to the exact period budget before applying the
    // redistribution ledger. The physical "Резервные средства" category is
    // preserved; only regular categories absorb any base-plan over-allocation.
    val overviewBaseCategoryBudgetReconciliation = CategoryBudgetReconciliationCalculator.reconcile(
        totalPeriodBudget = planned,
        categoryBudgetAmounts = orderedOverviewCategories
            .filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
            .associate { category ->
                category.name to overviewCategoryBaseBudget(category.name)
            },
        protectedCategoryNames = setOf(BudgetAllocationCalculator.RESERVE_CATEGORY)
    )
    val redistributionBasePlannedAmounts = overviewBaseCategoryBudgetReconciliation.categoryBudgetAmounts
        .mapValues { (_, amount) -> amount.toLegacyRubles() }
    val redistributionBaseUnallocatedAmount =
        overviewBaseCategoryBudgetReconciliation.unallocatedAmount.toLegacyRubles()

    // A transfer from the virtual buffer must never leave the effective category
    // limits above the period budget. If an old ledger entry exceeds the true
    // available buffer by a few kopecks, reverse only that excess from recipients.
    val virtualBufferTransferDebits = BudgetRedistributionCalculator.virtualBufferTransferDebits(
        selectedOverviewPeriodStart,
        selectedOverviewPeriodEnd,
        redistributionLedger
    )
    val rawEffectiveCategoryBudgetAmounts = redistributionBasePlannedAmounts.mapValues { (name, baseAmount) ->
        (baseAmount + (selectedPeriodRedistributionAdjustments[name] ?: 0.0)).coerceAtLeast(0.0)
    }
    val overviewCategoryBudgetReconciliation = CategoryBudgetReconciliationCalculator.reconcile(
        totalPeriodBudget = planned,
        categoryBudgetAmounts = rawEffectiveCategoryBudgetAmounts,
        preferredReductionAmounts = virtualBufferTransferDebits,
        protectedCategoryNames = setOf(BudgetAllocationCalculator.RESERVE_CATEGORY)
    )
    fun overviewCategoryBudget(categoryName: String): Double =
        overviewCategoryBudgetReconciliation.categoryBudgetAmounts[categoryName]?.toLegacyRubles() ?: 0.0

    val overviewEffectiveCategoryShares = orderedOverviewCategories
        .filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
        .map { category ->
            val adjustedBudget = overviewCategoryBudget(category.name)
            category.name to BudgetRedistributionCalculator.effectiveCategoryPercent(
                adjustedCategoryBudget = adjustedBudget,
                totalPeriodBudget = planned,
                fallbackPercent = overviewCategoryPercent(category.name)
            )
        }
    val overviewPeriodStart = LocalDate.parse(periodStart)
    val overviewPeriodEnd = LocalDate.parse(periodEnd)
    val unpaidRecurringPayments = RecurringPaymentCalculator.unpaidInPeriod(
        recurringPayments,
        expenses,
        overviewPeriodStart,
        overviewPeriodEnd,
        today
    )
    val reservedRecurringAmount = unpaidRecurringPayments
        .filter { !it.dueDate.isBefore(today) }
        .sumOf { it.payment.amount.coerceAtLeast(0.0) }
    val budgetAvailability = calculateBudgetAvailability(
        remainingBudget = remaining,
        upcomingPaymentsAmount = reservedRecurringAmount,
        periodStart = overviewPeriodStart,
        periodEnd = overviewPeriodEnd,
        today = today
    )
    val dailyDaysRemaining = budgetAvailability.daysRemaining
    val dailySpendingLimit = budgetAvailability.amountPerDay
    val spentToday = expenses.filter { it.date == today.toString() }.sumOf { it.amount }
    val monthExpenses = AnalyticsBudgetCalculator.reportingCycleCashExpenses(
        expenses, YearMonth.from(today), today, firstPeriodStartDay, firstPeriodEndDay
    )
    val monthTotal = monthExpenses.sumOf { it.amount }

    // Reuse the calibrated variable-spend model that Analytics uses.
    val redistributionForecastFrom = maxOf(today.plusDays(1), selectedOverviewPeriodStart)
    val redistributionForecastDays = if (redistributionForecastFrom.isAfter(selectedOverviewPeriodEnd)) 0 else
        (java.time.temporal.ChronoUnit.DAYS.between(redistributionForecastFrom, selectedOverviewPeriodEnd) + 1L).toInt()
    val redistributionRecurringHistoryKeys = recurringPayments.map {
        it.title.trim().lowercase(Locale.ROOT) to it.category.trim().lowercase(Locale.ROOT)
    }.toSet()
    val redistributionVariableHistoryExpenses = expenses.filterNot { row ->
        row.category.equals("Перенос средств", true) ||
            (row.title.trim().lowercase(Locale.ROOT) to row.category.trim().lowercase(Locale.ROOT)) in redistributionRecurringHistoryKeys
    }
    val redistributionForecastRows = redistributionVariableHistoryExpenses.mapNotNull { row ->
        runCatching { ForecastExpense(row.category, row.amount, LocalDate.parse(row.date)) }.getOrNull()
    }
    val redistributionForecastCategories = remember(categories) {
        categories.filterNot { it.name.equals("Перенос средств", true) }.map { it.name }
    }
    val redistributionForecastBacktestInput = remember(
        redistributionForecastRows,
        redistributionForecastCategories,
        today,
        firstPeriodStartDay,
        firstPeriodEndDay
    ) {
        ForecastBacktestInputKey(
            expenses = redistributionForecastRows,
            categories = redistributionForecastCategories,
            asOf = today,
            firstStartDay = firstPeriodStartDay,
            firstEndDay = firstPeriodEndDay
        )
    }
    var redistributionForecastBacktestState by remember {
        mutableStateOf<ForecastBacktestResultState?>(null)
    }
    LaunchedEffect(redistributionForecastBacktestInput) {
        try {
            val result = withContext(Dispatchers.Default) {
                BudgetForecastBacktester.evaluate(
                    categories = redistributionForecastBacktestInput.categories,
                    expenses = redistributionForecastBacktestInput.expenses,
                    asOf = redistributionForecastBacktestInput.asOf,
                    firstStartDay = redistributionForecastBacktestInput.firstStartDay,
                    firstEndDay = redistributionForecastBacktestInput.firstEndDay
                )
            }
            redistributionForecastBacktestState = ForecastBacktestResultState(
                input = redistributionForecastBacktestInput,
                metrics = result
            )
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            android.util.Log.w(
                "ThunBudget",
                "Forecast backtest failed; automatic redistribution remains paused.",
                error
            )
        }
    }
    val currentRedistributionForecastBacktest = redistributionForecastBacktestState
        ?.takeIf { it.input == redistributionForecastBacktestInput }
    val redistributionForecastBacktest = currentRedistributionForecastBacktest?.metrics
        ?: ForecastBacktestMetrics(0, 0, 0.0, 0.0, null, null, null)
    val redistributionForecastBacktestReady = currentRedistributionForecastBacktest != null
    val redistributionForecast = remember(
        redistributionForecastRows, categories, today, firstPeriodStartDay, firstPeriodEndDay,
        redistributionForecastDays, redistributionForecastBacktest.calibration, selectedOverviewPeriodEnd
    ) {
        BudgetForecastCalculator.calculate(
            categories = redistributionForecastCategories,
            expenses = redistributionForecastRows,
            asOf = today,
            firstStartDay = firstPeriodStartDay,
            firstEndDay = firstPeriodEndDay,
            monthsToAnalyze = 6,
            nextPeriodDays = redistributionForecastDays,
            calibration = redistributionForecastBacktest.calibration,
            forecastStartDate = redistributionForecastFrom.takeIf { redistributionForecastDays > 0 },
            forecastEndDate = selectedOverviewPeriodEnd.takeIf { redistributionForecastDays > 0 }
        )
    }
    val redistributionPeriodBudget = planned
    val redistributionPlannedAmounts = overviewCategoryBudgetReconciliation.categoryBudgetAmounts
        .mapValues { (_, amount) -> amount.toLegacyRubles() }
    val redistributionUnallocatedAmount =
        overviewCategoryBudgetReconciliation.unallocatedAmount.toLegacyRubles()
    val currentRedistributionInputs = remember(
        selectedOverviewPeriodStart, selectedOverviewPeriodEnd, today,
        categories, expenses, recurringPayments, redistributionForecast.categories,
        redistributionPlannedAmounts, redistributionUnallocatedAmount
    ) {
        BudgetRedistributionForecastAssembler.buildInputs(
            periodStart = selectedOverviewPeriodStart,
            periodEnd = selectedOverviewPeriodEnd,
            today = today,
            categories = categories,
            expenses = expenses,
            recurringPayments = recurringPayments,
            forecasts = redistributionForecast.categories,
            plannedAmounts = redistributionPlannedAmounts,
            includeStatisticalForecast = false,
            unallocatedBufferAmount = redistributionUnallocatedAmount
        )
    }
    val manualReserveAvailableAmount = currentRedistributionInputs
        .firstOrNull {
            it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
        }?.let { reserve ->
            (reserve.plannedAmount - reserve.actualToDate -
                reserve.knownFutureExpenses - reserve.unpaidRecurringPayments
            ).coerceAtLeast(0.0)
        } ?: 0.0
    val currentBudgetRedistributionProposal = remember(
        selectedOverviewPeriodStart, selectedOverviewPeriodEnd, redistributionPeriodBudget,
        currentRedistributionInputs, redistributionBasePlannedAmounts,
        redistributionBaseUnallocatedAmount
    ) {
        BudgetRedistributionCalculator.calculate(
            periodStart = selectedOverviewPeriodStart,
            periodEnd = selectedOverviewPeriodEnd,
            periodIncome = redistributionPeriodBudget,
            categories = currentRedistributionInputs,
            // Calculate against the effective (already adjusted) budgets, but
            // fingerprint the original period plan so a restart cannot apply
            // the very same transfer proposal a second time.
            fingerprintCategories = currentRedistributionInputs.map { input ->
                input.copy(
                    plannedAmount = if (input.name.equals(
                        BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true
                    )) redistributionBaseUnallocatedAmount
                    else redistributionBasePlannedAmounts[input.name] ?: input.plannedAmount
                )
            }
        )
    }

    LaunchedEffect(
        screenDataReady,
        autoAllocationEnabled,
        periodStart,
        periodEnd,
        reportingPeriodCategoryPlans,
        categories,
        expenses,
        periodIncomes,
        income,
        effectivePeriodIncome,
        manualAllocationSnapshot,
        firstPeriodStartDay,
        firstPeriodEndDay,
        today
    ) {
        if (!screenDataReady || !autoAllocationEnabled) return@LaunchedEffect

        val targetStart = runCatching { LocalDate.parse(periodStart) }.getOrNull()
            ?: return@LaunchedEffect
        val targetEnd = runCatching { LocalDate.parse(periodEnd) }.getOrNull()
            ?: return@LaunchedEffect
        val periodKey = periodStart to periodEnd

        // Existing or manually edited snapshots always win. Completed historical
        // periods are also left untouched; this feature creates plans only for
        // the active or a future reporting period.
        if (periodKey in reportingPeriodCategoryPlans) return@LaunchedEffect
        if (targetEnd.isBefore(today)) return@LaunchedEffect
        if (periodHistoryPlanGenerationInProgressFor == periodKey) return@LaunchedEffect
        if (periodHistoryPlanGenerationFailedFor == periodKey) return@LaunchedEffect

        val baseCategories = manualAllocationSnapshot.ifEmpty { categories }
        val historicalExpenses = expenses.mapNotNull { expense ->
            runCatching {
                AllocationExpense(
                    category = expense.category,
                    amount = expense.amount,
                    date = LocalDate.parse(expense.date)
                )
            }.getOrNull()
        }
        val suggestion = HistoricalPeriodCategoryPlanCalculator.calculate(
            categories = baseCategories,
            expenses = historicalExpenses,
            targetStart = targetStart,
            targetEnd = targetEnd,
            firstStartDay = firstPeriodStartDay,
            firstEndDay = firstPeriodEndDay,
            asOf = today,
            periodIncomeByRange = periodIncomes.associate { row ->
                (row.start to row.end) to (
                    row.amount + AnalyticsBudgetCalculator.carryoverBefore(
                        row.start,
                        periodIncomes,
                        expenses,
                        firstPeriodStartDay,
                        firstPeriodEndDay
                    )
                )
            },
            fallbackPeriodIncome = if (effectivePeriodIncome > 0.0) effectivePeriodIncome else income / 2.0
        ) ?: return@LaunchedEffect

        val updatedCategories = baseCategories.map { category ->
            category.copy(percent = suggestion.percentages[category.name] ?: category.percent)
        }.toMutableList()
        if (updatedCategories.none {
                it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
            }
        ) {
            val reservePercent = suggestion.percentages[BudgetAllocationCalculator.RESERVE_CATEGORY] ?: 0.0
            updatedCategories += BudgetCategory(BudgetAllocationCalculator.RESERVE_CATEGORY, reservePercent)
        }

        periodHistoryPlanGenerationInProgressFor = periodKey
        launchCategoryWrite(
            updated = updatedCategories,
            manualAllocationBaseline = baseCategories,
            preserveExactShares = true,
            onSuccess = {
                periodHistoryPlanGenerationInProgressFor = null
                periodHistoryPlanGenerationFailedFor = null
            },
            onFailure = {
                periodHistoryPlanGenerationInProgressFor = null
                periodHistoryPlanGenerationFailedFor = periodKey
            }
        )
    }

    LaunchedEffect(
        screenDataReady,
        redistributionForecastBacktestReady,
        autoRedistributionEnabled,
        autoAllocationEnabled,
        // The proposal depends on the fully assembled period inputs, including
        // persisted expense rows and plan/ledger reconciliation. Key the effect
        // on the proposal itself so no data refresh can update the screen without
        // re-running the automatic apply decision.
        currentBudgetRedistributionProposal,
        selectedOverviewPeriodCategoryPlan,
        selectedOverviewPeriodStart,
        selectedOverviewPeriodEnd,
        redistributionPeriodBudget,
        categories,
        successfulExpenseWriteRevision,
        redistributionLedger,
        recurringPayments,
        redistributionForecast.categories,
        today
    ) {
        if (!screenDataReady || !redistributionForecastBacktestReady) return@LaunchedEffect
        if (!BudgetRedistributionCalculator.shouldApplyAutomatically(
                enabled = autoRedistributionEnabled,
                proposal = currentBudgetRedistributionProposal,
                existingLedger = redistributionLedger
            )
        ) return@LaunchedEffect

        try {
            val result = financialWriteMutex.withLock {
                budgetRedistributionWriteDataSource.apply(
                    currentBudgetRedistributionProposal,
                    java.time.Instant.now().toString()
                )
            }
            redistributionLedger = result.snapshot.budgetRedistributionTransfers
            canUndo = actionUndoDataSource.hasUndo()
            lastBudgetRedistributionError = null
            Toast.makeText(
                context,
                "Автокомпенсация: перераспределено ${money(currentBudgetRedistributionProposal.totalTransferred)}.",
                Toast.LENGTH_SHORT
            ).show()
            if (currentBudgetRedistributionProposal.totalUncovered > 0.0001) {
                Toast.makeText(
                    context,
                    "Не удалось покрыть ${money(currentBudgetRedistributionProposal.totalUncovered)} перерасхода: свободного бюджета недостаточно.",
                    Toast.LENGTH_LONG
                ).show()
            }
            result.backupWarning?.let { warning ->
                Toast.makeText(
                    context,
                    "Перераспределение сохранено, но резервная копия не обновлена: $warning",
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (error: Exception) {
            // Compose cancels an effect when its keys change or it leaves the
            // composition. That normal cancellation must never be shown as an
            // application failure toast.
            if (error is kotlinx.coroutines.CancellationException) throw error
            lastBudgetRedistributionError = error.message ?: "Неизвестная ошибка сохранения переноса."
            Toast.makeText(
                context,
                error.message ?: "Не удалось автоматически перераспределить бюджет.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun launchManualReserveTransfer(destinationCategory: String, amount: Double) {
        if (!amount.isFinite() || amount <= 0.0 ||
            amount > manualReserveAvailableAmount + 0.0001
        ) {
            Toast.makeText(
                context,
                "Недостаточно свободных средств в ручном резерве. Доступно: ${money(manualReserveAvailableAmount)}.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val appliedAt = java.time.Instant.now().toString()
        val proposal = runCatching {
            BudgetRedistributionCalculator.manualReserveTransferProposal(
                periodStart = selectedOverviewPeriodStart,
                periodEnd = selectedOverviewPeriodEnd,
                destinationCategory = destinationCategory,
                amount = amount,
                createdAt = appliedAt
            )
        }.getOrElse { error ->
            Toast.makeText(
                context,
                error.message ?: "Не удалось подготовить ручной перевод.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (manualReserveTransferInProgress) return
        manualReserveTransferInProgress = true
        screenDataScope.launch {
            try {
                runCatching {
                    financialWriteMutex.withLock {
                        budgetRedistributionWriteDataSource.applyManual(proposal, appliedAt)
                    }
                }.onSuccess { result ->
                    redistributionLedger = result.snapshot.budgetRedistributionTransfers
                    canUndo = actionUndoDataSource.hasUndo()
                    showManualReserveTransferDialog = false
                    selectedCategory = null
                    Toast.makeText(
                        context,
                        "Переведено ${money(amount)} из ручного резерва в «$destinationCategory». Действие можно отменить.",
                        Toast.LENGTH_LONG
                    ).show()
                    result.backupWarning?.let { warning ->
                        Toast.makeText(
                            context,
                            "Перевод сохранён, но резервная копия не обновлена: $warning",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }.onFailure { error ->
                    Toast.makeText(
                        context,
                        error.message ?: "Не удалось выполнить перевод из ручного резерва.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                manualReserveTransferInProgress = false
            }
        }
    }

    fun prepareVoiceIncomeEditDraft(draft: VoiceExpenseDraft): VoiceExpenseDraft {
        val candidates = VoiceIncomeEditRules.candidates(
            entries = incomeEntries,
            periodStart = periodStart,
            periodEnd = periodEnd
        )
        voiceIncomeEditCandidates = candidates
        voiceIncomeEditExpanded = false
        val selected = candidates.firstOrNull()
        voiceSelectedIncomeEntryId = selected?.id
        return if (selected == null) {
            draft.copy(isIncomeEntryEdit = false)
        } else {
            draft.copy(
                title = selected.title,
                date = selected.date,
                isIncomeEntryEdit = true
            )
        }
    }

    fun handleAssistantPhrase(
        phrase: String,
        recognitionConfidence: Float? = null,
        recognitionAlternatives: List<VoiceRecognitionCandidate> = emptyList(),
        lowConfidenceAmountToken: Boolean = false
    ) {
        val normalizedPhrase = normalizeVoiceRecognitionText(phrase)

        val aliasTeaching = AssistantRecognitionDictionary.parseTeachingCommand(phrase)
        if (aliasTeaching != null) {
            val category = categories.firstOrNull {
                AssistantRecognitionDictionary.normalize(it.name) ==
                    AssistantRecognitionDictionary.normalize(aliasTeaching.category)
            }
            if (category == null) {
                voiceMessage = "Категория «${aliasTeaching.category}» не найдена. Укажи точное название категории из приложения."
            } else {
                runCatching {
                    assistantRecognitionRepository.rememberCategoryAlias(
                        aliasTeaching.alias,
                        category.name,
                        categories.map { it.name }
                    )
                }.onSuccess {
                    voiceMessage = "Запомнил: «${aliasTeaching.alias}» теперь распознаётся как категория «${category.name}». Старые операции не изменены."
                }.onFailure {
                    voiceMessage = it.message ?: "Не удалось сохранить синоним."
                }
            }
            return
        }

        val aliasToRemove = AssistantRecognitionDictionary.parseAliasRemovalCommand(phrase)
        if (aliasToRemove != null) {
            assistantRecognitionRepository.removeCategoryAlias(aliasToRemove)
            voiceMessage = "Удалил пользовательский синоним «$aliasToRemove». Встроенные правила и операции не изменены."
            return
        }

        if (listOf("покажи мои синонимы", "какие синонимы я сохранил", "мой словарь категорий").any { normalizedPhrase.contains(it) }) {
            val aliases = assistantRecognitionRepository.loadCategoryAliases()
            voiceMessage = if (aliases.isEmpty()) {
                "Пользовательских синонимов пока нет. Можно добавить командой: «Запомни синоним кофейня для категории Кафе и развлечения»."
            } else {
                "Сохранённые синонимы:\n" + aliases.toSortedMap().entries.joinToString("\n") { (alias, category) -> "• $alias → $category" }
            }
            return
        }

        if (listOf("очисти словарь синонимов", "удали все мои синонимы", "сбрось словарь категорий").any { normalizedPhrase.contains(it) }) {
            assistantRecognitionRepository.clear()
            voiceMessage = "Пользовательский словарь синонимов очищен. Встроенное распознавание категорий сохранено."
            return
        }
        if (listOf("очисти память помощника", "сбрось контекст помощника", "забудь предыдущий период").any { normalizedPhrase.contains(it) }) {
            assistantMemoryRepository.clear()
            assistantMemory = AssistantMemoryState()
            voiceMessage = "Контекст помощника очищен. Следующий запрос начнётся без привязки к предыдущему периоду или категории."
            return
        }
        if (listOf("что я могу сказать", "какие команды", "помощь", "справка").any { normalizedPhrase.contains(it) }) {
            voiceMessage = "Я умею добавлять доходы и расходы, искать операции, считать остаток до зарплаты, находить самые затратные дни и категории, показывать крупнейшие и средние траты, строить графики и давать рекомендации. Также могу формировать отчёты и пересчитывать доход по свободным периодам, сравнивать их и запоминать контекст коротких уточнений. Можно обучить меня синонимам: «Запомни синоним кофейня для категории Кафе и развлечения». Примеры: «Покажи отчёт за Отпуск», «А теперь только доход», «Построй график по категориям», «Сравни этот период с предыдущим», «Покажи мои синонимы»."
            return
        }
        val rememberedPeriodName = assistantMemory.lastPeriodId
            ?.let { savedId -> flexiblePeriods.firstOrNull { it.id == savedId }?.name }
            ?: assistantMemory.lastPeriodName?.takeIf { savedName -> flexiblePeriods.any { it.name.equals(savedName, true) } }
        val parsed = AssistantLocalParser.parse(
            phrase,
            categories.map { it.name },
            today,
            availablePeriods = flexiblePeriods,
            memoryPeriodName = rememberedPeriodName,
            userCategoryAliases = assistantRecognitionRepository.loadCategoryAliases()
        )
        if (parsed == null) {
            voiceMessage = "Пока не удалось понять запрос. Попробуй: «Сколько осталось до зарплаты?», «Сколько потратил на продукты в этом месяце?» или «Вчера потратил две тысячи на продукты»."
            return
        }
        when (val validation = AssistantCommandValidator.validate(
            parsed,
            categories.map { it.name },
            today,
            availablePeriodNames = flexiblePeriods.map { it.name }
        )) {
            is AssistantCommandValidation.NeedsClarification -> {
                voiceMessage = validation.reason
                return
            }
            is AssistantCommandValidation.Rejected -> {
                voiceMessage = validation.reason
                return
            }
            is AssistantCommandValidation.Valid -> {
                val command = validation.command
                if (command.intent == AssistantIntent.QUERY_FLEXIBLE_PERIOD_LIST) {
                    voiceMessage = if (flexiblePeriods.isEmpty()) {
                        "Свободные периоды ещё не созданы. Создай их во вкладке «Периоды»."
                    } else {
                        "Сохранённые свободные периоды:\n" + flexiblePeriods.sortedBy { it.start }.joinToString("\n") { period ->
                            val status = when {
                                period.end.isBefore(today) -> "завершён"
                                period.start.isAfter(today) -> "будущий"
                                else -> "текущий"
                            }
                            "• ${period.name}: ${period.start.format(formatter)} — ${period.end.format(formatter)} (${status})"
                        }
                    }
                    return
                }

                val flexibleQueryIntents = setOf(
                    AssistantIntent.QUERY_FLEXIBLE_PERIOD_REPORT,
                    AssistantIntent.QUERY_FLEXIBLE_PERIOD_INCOME,
                    AssistantIntent.QUERY_FLEXIBLE_PERIOD_CHART,
                    AssistantIntent.QUERY_FLEXIBLE_PERIOD_COMPARE
                )
                if (command.intent in flexibleQueryIntents) {
                    val orderedPeriods = flexiblePeriods.sortedBy { it.start }
                    val remembered = assistantMemory.lastPeriodId?.let { id -> orderedPeriods.firstOrNull { it.id == id } }
                    val chosenPeriod = command.periodName?.let { name -> orderedPeriods.firstOrNull { it.name.equals(name, true) } }
                        ?: remembered
                        ?: orderedPeriods.firstOrNull { !today.isBefore(it.start) && !today.isAfter(it.end) }
                        ?: orderedPeriods.lastOrNull()
                    if (chosenPeriod == null) {
                        voiceMessage = "Свободных периодов пока нет. Создай период во вкладке «Периоды», после этого я смогу сформировать по нему отчёт."
                        return
                    }
                    val report = buildFlexiblePeriodReport(
                        period = chosenPeriod,
                        expenses = expenses,
                        incomeEntries = incomeEntries,
                        categories = categories,
                        monthlyIncome = income,
                        recurringPayments = recurringPayments,
                        today = today,
                        firstPeriodStartDay = firstPeriodStartDay,
                        firstPeriodEndDay = firstPeriodEndDay
                    )
                    val periodRows = expenses.filter { it.date >= chosenPeriod.start.toString() && it.date <= chosenPeriod.end.toString() }
                    val periodLabel = "${chosenPeriod.start.format(formatter)} — ${chosenPeriod.end.format(formatter)}"
                    when (command.intent) {
                        AssistantIntent.QUERY_FLEXIBLE_PERIOD_INCOME -> {
                            val hasDatedIncome = report.earnedIncome + report.carryoverIncome > 0.0
                            voiceMessage = "Доход за свободный период «${chosenPeriod.name}» ($periodLabel):\n" +
                                "Фактические поступления: ${money(report.earnedIncome)}.\n" +
                                "Дополнительные поступления: ${money(report.additionalIncome)}.\n" +
                                "Перенос из предыдущего периода: ${money(report.carryoverIncome)}.\n" +
                                "Доход, использованный для расчёта бюджета: ${money(report.budgetIncome)}." +
                                if (hasDatedIncome) "" else "\nФактических поступлений за эти даты нет: использован расчёт по месячному доходу пропорционально календарным дням."
                        }
                        AssistantIntent.QUERY_FLEXIBLE_PERIOD_CHART -> {
                            val dailyChart = normalizedPhrase.contains("по дням") || normalizedPhrase.contains("динамик") || normalizedPhrase.contains("по датам")
                            val values = if (dailyChart) {
                                periodRows.filter { !LocalDate.parse(it.date).isAfter(today) }
                                    .groupBy { it.date }
                                    .toSortedMap()
                                    .map { (date, rows) -> LocalDate.parse(date).format(DateTimeFormatter.ofPattern("dd.MM")) to rows.sumOf { it.amount } }
                            } else {
                                report.categories.map { category ->
                                    val value = when {
                                        normalizedPhrase.contains("план") -> category.planned
                                        normalizedPhrase.contains("факт") -> category.actualToDate
                                        else -> category.projectedTotal
                                    }
                                    category.category to value
                                }.sortedByDescending { it.second }.take(12)
                            }
                            assistantChartTitle = when {
                                dailyChart -> "Расходы по дням — ${chosenPeriod.name}"
                                normalizedPhrase.contains("план") -> "План по категориям — ${chosenPeriod.name}"
                                normalizedPhrase.contains("факт") -> "Фактические расходы по категориям — ${chosenPeriod.name}"
                                else -> "Прогноз расходов по категориям — ${chosenPeriod.name}"
                            }
                            assistantChartData = values
                            voiceMessage = if (values.isEmpty()) {
                                "За период «${chosenPeriod.name}» пока нет данных для графика."
                            } else {
                                "График для периода «${chosenPeriod.name}» построен. Даты: $periodLabel. Показано показателей: ${values.size}. Сумма значений: ${money(values.sumOf { it.second })}."
                            }
                        }
                        AssistantIntent.QUERY_FLEXIBLE_PERIOD_COMPARE -> {
                            val explicitlyCompared = command.comparePeriodName?.let { name -> orderedPeriods.firstOrNull { it.name.equals(name, true) } }
                            val previous = explicitlyCompared ?: orderedPeriods.takeWhile { it.id != chosenPeriod.id }.lastOrNull()
                            if (previous == null) {
                                voiceMessage = "Для сравнения с «${chosenPeriod.name}» нужен предыдущий свободный период. Создай или выбери ещё один период."
                            } else {
                                val previousReport = buildFlexiblePeriodReport(
                                    period = previous,
                                    expenses = expenses,
                                    incomeEntries = incomeEntries,
                                    categories = categories,
                                    monthlyIncome = income,
                                    recurringPayments = recurringPayments,
                                    today = today,
                                    firstPeriodStartDay = firstPeriodStartDay,
                                    firstPeriodEndDay = firstPeriodEndDay
                                )
                                val expenseDelta = report.actualTotal - previousReport.actualTotal
                                val incomeDelta = report.budgetIncome - previousReport.budgetIncome
                                voiceMessage = "Сравнение свободных периодов:\n" +
                                    "${previous.name} (${previous.start.format(formatter)} — ${previous.end.format(formatter)}): доход ${money(previousReport.budgetIncome)}, расходы ${money(previousReport.actualTotal)}.\n" +
                                    "${chosenPeriod.name} ($periodLabel): доход ${money(report.budgetIncome)}, расходы ${money(report.actualTotal)}.\n" +
                                    "Изменение расходов: ${if (expenseDelta >= 0) "+" else ""}${money(expenseDelta)}. Изменение дохода: ${if (incomeDelta >= 0) "+" else ""}${money(incomeDelta)}."
                            }
                        }
                        else -> {
                            val categoriesSummary = report.categories.sortedByDescending { it.projectedTotal }.take(5)
                                .joinToString("\n") { category ->
                                    "• ${category.category}: факт ${money(category.actualToDate)}, план ${money(category.planned)}, прогноз ${money(category.projectedTotal)}"
                                }
                            voiceMessage = "Полный отчёт по свободному периоду «${chosenPeriod.name}» ($periodLabel):\n" +
                                "Доход: ${money(report.budgetIncome)} (заработок ${money(report.earnedIncome)}, включая разовые поступления ${money(report.additionalIncome)}; перенос ${money(report.carryoverIncome)}).\n" +
                                "План расходов: ${money(report.plannedTotal)}.\n" +
                                "Фактические расходы: ${money(report.actualTotal)}; операций: ${periodRows.count { !LocalDate.parse(it.date).isAfter(today) && !it.category.equals("Перенос средств", true) }}.\n" +
                                "Будущие внесённые расходы: ${money(report.futureEnteredTotal)}.\n" +
                                "Переменный прогноз: ${money(report.variableForecastTotal)}. Регулярные платежи: ${money(report.recurringForecastTotal)}.\n" +
                                "Ожидаемые расходы: ${money(report.projectedTotal)} (диапазон ${money(report.projectedLow)} — ${money(report.projectedHigh)}).\n" +
                                "Остаток плана по факту: ${money(report.remainingToPlan)}." +
                                (report.averageActualPerElapsedDay?.let { "\nСредний фактический расход в день: ${money(it)}." } ?: "") +
                                (report.requiredPerRemainingDay?.let { "\nОриентир на оставшиеся дни: ${money(it)} в день." } ?: "") +
                                (if (categoriesSummary.isNotBlank()) "\nКатегории:\n$categoriesSummary" else "")
                        }
                    }
                    assistantMemory = assistantMemoryRepository.remember(
                        current = assistantMemory,
                        intent = command.intent.wireValue,
                        period = chosenPeriod,
                        category = command.category
                    )
                    return
                }

                if (command.periodName != null) {
                    val namedPeriod = flexiblePeriods.firstOrNull { it.name.equals(command.periodName, true) }
                    if (namedPeriod != null) {
                        assistantMemory = assistantMemoryRepository.remember(
                            current = assistantMemory,
                            intent = command.intent.wireValue,
                            period = namedPeriod,
                            category = command.category
                        )
                    }
                }

                val from = command.periodStart ?: periodStart
                val to = command.periodEnd ?: periodEnd
                val rangeExpenses = expenses.filter { it.date >= from && it.date <= to }
                val spentInRange = rangeExpenses.sumOf { it.amount }
                val rangeIncome = if (from == periodStart && to == periodEnd && effectivePeriodIncome > 0.0) {
                    effectivePeriodIncome
                } else {
                    val targetMonth = runCatching { YearMonth.from(LocalDate.parse(to)) }.getOrNull()
                    targetMonth?.let { month ->
                        AnalyticsBudgetCalculator.monthlyIncome(
                            income, periodIncomes, month, true,
                            firstStartDay = firstPeriodStartDay,
                            firstEndDay = firstPeriodEndDay,
                            incomeEntries = incomeEntries
                        )
                    }?.takeIf { it > 0.0 } ?: income
                }
                val plannedRange = if (from == periodStart && to == periodEnd) planned
                    else categories.sumOf { plannedForPeriod(rangeIncome, it.percent, from, to) }
                val remainingRange = plannedRange - spentInRange
                val dateLabel = "${LocalDate.parse(from).format(formatter)} — ${LocalDate.parse(to).format(formatter)}"
                val queryRows = if (command.periodStart != null && command.periodEnd != null) expenses.filter { it.date >= from && it.date <= to } else expenses
                val categoryRows = command.category?.let { name -> queryRows.filter { it.category.equals(name, true) } } ?: queryRows

                when (command.intent) {
                    AssistantIntent.QUERY_REMAINING -> {
                        val days = if (today.isAfter(LocalDate.parse(periodEnd))) 0L
                            else java.time.temporal.ChronoUnit.DAYS.between(maxOf(today, LocalDate.parse(periodStart)), LocalDate.parse(periodEnd)) + 1
                        val average = if (days > 0) remaining.coerceAtLeast(0.0) / days else 0.0
                        voiceMessage = "За отчётный период осталось ${money(remaining)}.\nСредний доступный расход: ${money(average)} в день.\nПериод: ${LocalDate.parse(periodStart).format(formatter)} — ${LocalDate.parse(periodEnd).format(formatter)}."
                    }
                    AssistantIntent.QUERY_SPENDING -> {
                        voiceMessage = "Расходы за период $dateLabel: ${money(spentInRange)}.\nОпераций: ${rangeExpenses.size}."
                    }
                    AssistantIntent.QUERY_CATEGORY_SPENDING -> {
                        val rows = rangeExpenses.filter { it.category == command.category }
                        voiceMessage = "На категорию «${command.category}» потрачено ${money(rows.sumOf { it.amount })} за период $dateLabel.\nОпераций: ${rows.size}."
                    }
                    AssistantIntent.QUERY_TOP_SPENDING_DAY -> {
                        if (normalizedPhrase.contains("день недели") || normalizedPhrase.contains("по каким дням недели")) {
                            val top = AssistantAnalytics.topSpendingWeekday(queryRows)
                            val dayName = top?.first?.getDisplayName(java.time.format.TextStyle.FULL, Locale("ru", "RU"))
                                ?.replaceFirstChar { it.titlecase(Locale("ru", "RU")) }
                            voiceMessage = if (top == null) "За выбранный период расходов нет."
                                else "Больше всего потрачено по ${dayName?.lowercase(Locale("ru", "RU"))}: ${money(top.second)} за выбранный период."
                        } else {
                            val top = AssistantAnalytics.topSpendingDay(queryRows)
                            val dayName = top?.first?.dayOfWeek?.getDisplayName(java.time.format.TextStyle.FULL, Locale("ru", "RU"))
                                ?.replaceFirstChar { it.titlecase(Locale("ru", "RU")) }
                            voiceMessage = if (top == null) "За выбранный период расходов нет."
                                else "Самый затратный день — ${top.first.format(formatter)} ($dayName). Потрачено: ${money(top.second)}."
                        }
                    }
                    AssistantIntent.QUERY_SAVING_RECOMMENDATIONS -> {
                        val categoryBudgets = categories.associate { category ->
                            val cap = if (from == periodStart && to == periodEnd && effectivePeriodIncome > 0.0)
                                effectivePeriodIncome * category.percent / 100.0
                            else plannedForPeriod(rangeIncome, category.percent, from, to)
                            category.name to cap
                        }
                        val startDate = maxOf(today, LocalDate.parse(from))
                        val endDate = LocalDate.parse(to)
                        val days = if (today.isAfter(endDate)) 0L
                            else java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate) + 1L
                        val monthCount = if (startDate.isAfter(endDate)) -1L
                            else java.time.temporal.ChronoUnit.MONTHS.between(YearMonth.from(startDate), YearMonth.from(endDate))
                        val pendingPayments = if (monthCount < 0L) emptyList() else recurringPayments.filter { it.active }.flatMap { payment ->
                            (0L..monthCount).mapNotNull { offset ->
                                val month = YearMonth.from(startDate).plusMonths(offset)
                                val due = payment.dueDate(month)
                                due.takeIf { !it.isBefore(startDate) && !it.isAfter(endDate) && !payment.isCompleted(month) }
                                    ?.let { payment to it }
                            }
                        }
                        val pendingTotal = pendingPayments.sumOf { it.first.amount }
                        val availableAfterBills = remainingRange - pendingTotal
                        val daily = if (days > 0) availableAfterBills.coerceAtLeast(0.0) / days else 0.0
                        val recommendations = AssistantAnalytics.savingRecommendations(
                            rangeExpenses, categoryBudgets, availableAfterBills, days
                        )
                        val header = "До конца выбранного периода осталось $days дн. Бюджетный остаток: ${money(remainingRange)}." +
                            if (pendingTotal > 0.0) " Неотмеченные регулярные платежи: ${money(pendingTotal)}." else ""
                        voiceMessage = if (rangeExpenses.isEmpty()) {
                            "Пока нет расходов за выбранный период. $header Добавь операции, и я смогу предложить конкретные способы экономии."
                        } else if (recommendations.isEmpty()) {
                            "$header Данных для сокращения расходов недостаточно. Проверь регулярные платежи и запланированные покупки."
                        } else {
                            header + (if (availableAfterBills < 0.0) "\nС учётом регулярных платежей есть дефицит бюджета. Предлагаю временно сократить:" else "\nЧтобы сохранить запас до зарплаты, можно сократить:") +
                                recommendations.joinToString("\n") { "• ${it.category}: уменьшить траты примерно на ${money(it.suggestedReduction)}. Сейчас потрачено ${money(it.spent)}. ${it.reason}." } +
                                "\nОценочный дневной лимит после регулярных платежей: ${money(daily)}. Сокращения — рекомендации, а не автоматические изменения бюджета."
                        }
                    }
                    AssistantIntent.QUERY_TOP_SPENDING_CATEGORY -> {
                        val top = AssistantAnalytics.topCategoryByAmount(queryRows)
                        voiceMessage = if (top == null) "За выбранный период расходов нет."
                            else "Больше всего денег ушло на категорию «${top.first}»: ${money(top.second)}. Это самая затратная категория по общей сумме."
                    }
                    AssistantIntent.QUERY_TOP_CATEGORY_FREQUENCY -> {
                        val top = AssistantAnalytics.topCategoryByFrequency(queryRows)
                        voiceMessage = if (top == null) "За выбранный период операций нет." else "Самая частая категория: «${top.first}». Количество операций: ${top.second}."
                    }
                    AssistantIntent.QUERY_TOP_TITLE_FREQUENCY -> {
                        val top = AssistantAnalytics.topTitleByFrequency(queryRows)
                        voiceMessage = if (top == null) "За выбранный период операций нет." else "Самое частое название расхода: «${top.first}». Количество операций: ${top.second}."
                    }
                    AssistantIntent.QUERY_MAX_EXPENSE, AssistantIntent.QUERY_MIN_EXPENSE -> {
                        val selected = if (command.intent == AssistantIntent.QUERY_MAX_EXPENSE) AssistantAnalytics.largest(categoryRows) else AssistantAnalytics.smallest(categoryRows)
                        val label = if (command.intent == AssistantIntent.QUERY_MAX_EXPENSE) "Самый большой" else "Самый маленький"
                        voiceMessage = if (selected == null) "Подходящих расходов не найдено." else "$label расход: «${selected.title}» — ${money(selected.amount)}. Категория: ${selected.category}. Дата: ${LocalDate.parse(selected.date).format(formatter)}."
                    }
                    AssistantIntent.QUERY_AVERAGE_SPENDING -> {
                        val bucket = when { normalizedPhrase.contains("недел") -> SpendingBucket.WEEK; normalizedPhrase.contains("квартал") -> SpendingBucket.QUARTER; normalizedPhrase.contains("месяц") || normalizedPhrase.contains("месяч") -> SpendingBucket.MONTH; normalizedPhrase.contains("год") -> SpendingBucket.YEAR; normalizedPhrase.contains("день") -> SpendingBucket.DAY; else -> SpendingBucket.MONTH }
                        val average = AssistantAnalytics.average(queryRows, bucket, command.category)
                        val bucketName = when (bucket) { SpendingBucket.DAY -> "день"; SpendingBucket.WEEK -> "неделю"; SpendingBucket.MONTH -> "месяц"; SpendingBucket.QUARTER -> "квартал"; SpendingBucket.YEAR -> "год" }
                        voiceMessage = if (average == null) "Недостаточно расходов для расчёта среднего." else "Средний расход за $bucketName: ${money(average.average)}. Всего: ${money(average.total)} за ${average.bucketCount} период(ов)." + (command.category?.let { " Категория: $it." } ?: " По всем категориям.")
                    }
                    AssistantIntent.QUERY_CHART -> {
                        val monthly = normalizedPhrase.contains("по месяц") || normalizedPhrase.contains("динамик") || normalizedPhrase.contains("тренд")
                        val values = if (monthly) AssistantAnalytics.monthlyTotals(categoryRows) else AssistantAnalytics.categoryTotals(categoryRows).take(10)
                        assistantChartTitle = if (monthly) "Динамика расходов по месяцам" else if (command.category == null) "Расходы по категориям" else "Расходы: ${command.category}"
                        assistantChartData = values
                        voiceMessage = if (values.isEmpty()) "Нет данных для построения графика." else "Построен график: ${values.size} показателей. Общая сумма: ${money(values.sumOf { it.second })}."
                    }
                    AssistantIntent.QUERY_OVERSPENDING -> {
                        val exceeded = categories
                            .filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
                            .mapNotNull { category ->
                            val cap = if (from == periodStart && to == periodEnd) {
                                if (effectivePeriodIncome > 0.0) effectivePeriodIncome * category.percent / 100.0
                                else plannedForPeriod(income, category.percent, from, to)
                            } else plannedForPeriod(rangeIncome, category.percent, from, to)
                            val actual = rangeExpenses.filter { it.category == category.name }.sumOf { it.amount }
                            if (actual > cap) "${category.name}: превышение ${money(actual - cap)}" else null
                        }
                        voiceMessage = if (exceeded.isEmpty()) "За период $dateLabel превышений бюджета по категориям нет."
                            else "Превышения бюджета за период $dateLabel:\n" + exceeded.joinToString("\n")                    }
                    AssistantIntent.FORECAST -> {
                        val daily = command.amount ?: 0.0
                        val endDate = LocalDate.parse(to)
                        val days = if (today.isAfter(endDate)) 0L
                            else java.time.temporal.ChronoUnit.DAYS.between(maxOf(today, LocalDate.parse(from)), endDate) + 1
                        val projected = remainingRange - daily * days
                        voiceMessage = "Если тратить по ${money(daily)} в день ещё $days дн., к концу периода останется ${money(projected)}.\nСейчас доступно: ${money(remainingRange)}."
                    }
                    AssistantIntent.UPDATE_EXPENSE, AssistantIntent.DELETE_EXPENSE -> {
                        val target = expenses.sortedWith(compareByDescending<Expense> { it.date }.thenByDescending { it.id }).firstOrNull()
                        if (target == null) {
                            voiceMessage = "Пока нет расходов, которые можно изменить или удалить."
                        } else {
                            voiceEditCandidates = expenses.sortedWith(compareByDescending<Expense> { it.date }.thenByDescending { it.id })
                            voiceSelectedExpenseId = target.id
                            val deleting = command.intent == AssistantIntent.DELETE_EXPENSE
                            voiceDraft = VoiceExpenseDraft(
                                title = target.title,
                                category = target.category,
                                amount = command.amount ?: target.amount,
                                date = target.date,
                                sourcePhrase = phrase,
                                isEdit = true,
                                isDelete = deleting
                            )
                            voiceAmount = (command.amount ?: target.amount).toLong()
                                .takeIf { it.toDouble() == (command.amount ?: target.amount) }?.toString()
                                ?: (command.amount ?: target.amount).toString()
                        }
                    }
                    AssistantIntent.UPDATE_INCOME -> {
                        val amount = command.amount ?: return
                        val draft = VoiceExpenseDraft(
                            title = "Доход",
                            category = "Доход",
                            amount = amount,
                            date = command.date ?: today.toString(),
                            sourcePhrase = phrase,
                            recognitionConfidence = recognitionConfidence,
                            lowConfidenceAmountToken = lowConfidenceAmountToken,
                            recognizedAmountAlternatives = recognitionAlternatives
                                .mapNotNull { parseSpokenAmount(it.text) }
                                .distinct()
                                .filterNot { kotlin.math.abs(it - amount) < 0.0001 }
                                .take(3),
                            isIncomeEdit = true
                        )
                        voiceDraft = prepareVoiceIncomeEditDraft(draft)
                        voiceAmount = amount.toLong().takeIf { it.toDouble() == amount }?.toString()
                            ?: amount.toString()
                        voiceEditCandidates = emptyList()
                        voiceSelectedExpenseId = null
                    }
                    AssistantIntent.ADD_EXPENSE -> {
                        val amount = command.amount ?: return
                        voiceDraft = VoiceExpenseDraft(
                            title = command.title ?: command.category ?: "Расход",
                            category = command.category ?: return,
                            amount = amount,
                            date = command.date ?: today.toString(),
                            sourcePhrase = phrase,
                            recognitionConfidence = recognitionConfidence,
                            lowConfidenceAmountToken = lowConfidenceAmountToken,
                            recognizedAmountAlternatives = recognitionAlternatives
                                .mapNotNull { parseSpokenAmount(it.text) }
                                .distinct()
                                .filterNot { kotlin.math.abs(it - amount) < 0.0001 }
                                .take(3)
                        )
                        voiceAmount = amount.toLong().takeIf { it.toDouble() == amount }?.toString() ?: amount.toString()
                        voiceEditCandidates = emptyList()
                        voiceSelectedExpenseId = null
                    }
                    AssistantIntent.ADD_INCOME -> {
                        val amount = command.amount ?: return
                        voiceDraft = VoiceExpenseDraft(
                            title = command.title ?: "Доход",
                            category = "Доход",
                            amount = amount,
                            date = command.date ?: today.toString(),
                            sourcePhrase = phrase,
                            recognitionConfidence = recognitionConfidence,
                            lowConfidenceAmountToken = lowConfidenceAmountToken,
                            recognizedAmountAlternatives = recognitionAlternatives
                                .mapNotNull { parseSpokenAmount(it.text) }
                                .distinct()
                                .take(3),
                            isIncome = true
                        )
                        voiceAmount = amount.toLong().takeIf { it.toDouble() == amount }?.toString() ?: amount.toString()
                    }
                    else -> voiceMessage = "Эту команду пока не поддерживает локальный помощник. Она будет добавлена на следующем этапе."
                }
            }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun handleOfflineVoiceAlternatives(alternatives: List<VoiceRecognitionCandidate>) {
        isListening = false
        showAssistantDialog = false
        val ranked = rankVoiceRecognitionCandidates(alternatives)
        val recognizedAmounts = ranked
            .mapNotNull { parseSpokenAmount(it.text) }
            .distinct()
            .take(3)

        // Prefer the recognizer's own confidence/order, not transcript length:
        // a longer hypothesis must not win merely because it contains more words.
        val interpreted = ranked
            .firstNotNullOfOrNull { candidate ->
                AssistantLocalParser.parse(
                    candidate.text,
                    categories.map { it.name },
                    today,
                    availablePeriods = flexiblePeriods,
                    memoryPeriodName = assistantMemory.lastPeriodId
                        ?.let { savedId -> flexiblePeriods.firstOrNull { it.id == savedId }?.name }
                        ?: assistantMemory.lastPeriodName,
                    userCategoryAliases = assistantRecognitionRepository.loadCategoryAliases()
                )?.let { candidate to it }
            }
        if (interpreted != null) {
            handleAssistantPhrase(
                interpreted.first.text,
                interpreted.first.confidence,
                ranked,
                interpreted.first.lowConfidenceAmountToken
            )
            return
        }

        val parsed = ranked
            .firstNotNullOfOrNull { candidate ->
                parseVoiceExpense(candidate.text, categories)?.let { candidate to it }
            }
            ?.let { (candidate, draft) ->
                draft.copy(
                    sourcePhrase = candidate.text,
                    recognitionConfidence = candidate.confidence,
                    lowConfidenceAmountToken = candidate.lowConfidenceAmountToken,
                    recognizedAmountAlternatives = recognizedAmounts
                        .filterNot { kotlin.math.abs(it - draft.amount) < 0.0001 }
                )
            }
        if (parsed == null) {
            val phrases = ranked.map { it.text }
            val merchantHint = detectVoiceMerchantHint(phrases)
            val amountWasHeard = phrases.any { parseSpokenAmount(it) != null }
            voiceMessage = if (merchantHint != null && !amountWasHeard) {
                "Похоже, я услышал магазин «$merchantHint», но не расслышал сумму и тип операции. Повтори команду целиком: «Добавь расход 1 500 рублей в $merchantHint на продукты». Распознано: ${phrases.joinToString(" / ")}"
            } else {
                "Не удалось разобрать команду. Скажи сумму и назначение: «Добавь расход 1 500 рублей на продукты» или «Добавь доход 54 тысячи рублей». Распознано: ${phrases.joinToString(" / ")}"
            }
        } else if (parsed.isIncomeEdit) {
            voiceDraft = prepareVoiceIncomeEditDraft(parsed)
            voiceAmount = parsed.amount.toLong().takeIf { it.toDouble() == parsed.amount }?.toString()
                ?: parsed.amount.toString()
            voiceEditCandidates = emptyList()
            voiceSelectedExpenseId = null
        } else {
            voiceDraft = parsed
            voiceAmount = parsed.amount.toLong().takeIf { it.toDouble() == parsed.amount }?.toString()
                ?: parsed.amount.toString()
            if (parsed.isEdit) {
                voiceEditCandidates = expenses.filter { it.category == parsed.category }
                    .sortedWith(compareByDescending<Expense> { it.date }.thenByDescending { it.id })
                voiceSelectedExpenseId = voiceEditCandidates.firstOrNull()?.id
                if (voiceEditCandidates.isEmpty()) {
                    voiceDraft = null
                    voiceMessage = "Не найдена сохранённая операция в категории «${parsed.category}». Укажи категорию, например: «Измени расход продукты на 1500 рублей»."
                }
            } else {
                voiceEditCandidates = emptyList()
                voiceSelectedExpenseId = null
            }
        }
    }
    fun startOfflineVoiceRecognition() {
        val recognizer = offlineSpeechRecognizer
        if (recognizer == null) {
            isListening = false
            voiceMessage = "На устройстве недоступен локальный движок распознавания речи. Интернет-распознавание не запускается."
            return
        }
        isListening = true
        startOfflineSpeechRecognition(
            context,
            recognizer,
            onResult = ::handleOfflineVoiceAlternatives,
            onError = { code ->
                isListening = false
                if (code == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) {
                    offlineRussianDownloadAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    voiceMessage = "Русская офлайн-модель пока не установлена. Проверь её доступность или запроси системную загрузку ниже. Сетевой режим не используется."
                } else {
                    voiceMessage = "Не удалось распознать речь (код $code). Проверь установленный офлайн-пакет русского языка или попробуй ещё раз."
                }
            }
        )
    }

    fun checkOfflineRussianSupportThenStart() {
        val recognizer = offlineSpeechRecognizer
        if (recognizer == null) {
            voiceMessage = "На устройстве нет системного локального распознавателя. Интернет-распознавание приложение не запускает."
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            // API 31–32 exposes an on-device recognizer, but not the language-support
            // query/download API. A LANGUAGE_UNAVAILABLE error remains offline-only.
            startOfflineVoiceRecognition()
            return
        }

        try {
            recognizer.checkRecognitionSupport(
                createOfflineSpeechRecognizerIntent(),
                context.mainExecutor,
                object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: android.speech.RecognitionSupport) {
                        when (
                            resolveOfflineRussianLanguageState(
                                installed = recognitionSupport.installedOnDeviceLanguages,
                                pending = recognitionSupport.pendingOnDeviceLanguages,
                                supported = recognitionSupport.supportedOnDeviceLanguages
                            )
                        ) {
                            OfflineRussianLanguageState.INSTALLED -> {
                                offlineRussianDownloadAvailable = false
                                startOfflineVoiceRecognition()
                            }
                            OfflineRussianLanguageState.DOWNLOAD_AVAILABLE -> {
                                offlineRussianDownloadAvailable = true
                                voiceMessage = "Русский язык поддерживается локально, но офлайн-пакет ещё не установлен. Нажми «Загрузить офлайн-язык», чтобы открыть системный запрос загрузки."
                            }
                            OfflineRussianLanguageState.PENDING -> {
                                offlineRussianDownloadAvailable = false
                                voiceMessage = "Системная загрузка русского офлайн-пакета уже запланирована. После её завершения снова нажми микрофон."
                            }
                            OfflineRussianLanguageState.UNSUPPORTED -> {
                                offlineRussianDownloadAvailable = false
                                voiceMessage = "Системный локальный движок не сообщает поддержку русского языка. Сетевой распознаватель не используется; можно воспользоваться ручным вводом."
                            }
                        }
                    }

                    override fun onError(error: Int) {
                        // A failed capability query is not evidence that the offline
                        // recognizer is remote: it was created explicitly via the
                        // on-device factory. Try it once; its own result will surface
                        // LANGUAGE_UNAVAILABLE if the Russian model is missing.
                        offlineRussianDownloadAvailable = false
                        startOfflineVoiceRecognition()
                    }
                }
            )
        } catch (_: RuntimeException) {
            // If capability introspection is not implemented by the system service,
            // keep using only the explicitly on-device recognizer.
            offlineRussianDownloadAvailable = false
            startOfflineVoiceRecognition()
        }
    }

    val voicePermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            voiceMessage = "Для голосового ввода необходимо разрешить доступ к микрофону."
        } else {
            checkOfflineRussianSupportThenStart()
        }
    }
    var backupMessage by remember { mutableStateOf<String?>(null) }
    val exportLauncher= rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) { uri ->
        if (uri != null) {
            backupMessage = runCatching {
                val exportYear = LocalDate.now().year
                val exportMonthlyIncomes = (1..12).associate { monthNumber ->
                    val month = YearMonth.of(exportYear, monthNumber)
                    val cycleIncome = AnalyticsBudgetCalculator.reportingCycleIncome(
                        periodIncomes, month, firstPeriodStartDay, firstPeriodEndDay
                    ).totalIncome
                    month.toString() to (cycleIncome.takeIf { it > 0.0 } ?: income)
                }
                val exportMonthlyCategoryPlans = (1..12).associate { monthNumber ->
                    val month = YearMonth.of(exportYear, monthNumber)
                    val cycleIncome = AnalyticsBudgetCalculator.reportingCycleIncome(
                        periodIncomes, month, firstPeriodStartDay, firstPeriodEndDay
                    )
                    val cyclePlan = ReportingPeriodCategoryPlanCalculator.cyclePlan(
                        currentShares = currentCategoryShares,
                        savedPlans = plansForAnalytics,
                        firstStart = cycleIncome.firstStart,
                        firstEnd = cycleIncome.firstEnd,
                        secondStart = cycleIncome.secondStart,
                        secondEnd = cycleIncome.secondEnd,
                        firstIncome = cycleIncome.firstIncome,
                        secondIncome = cycleIncome.secondIncome
                    )
                    val planIncome = cycleIncome.totalIncome.takeIf { it > 0.0 } ?: income
                    month.toString() to currentCategoryShares.associate { (name, _) ->
                        name to planIncome.coerceAtLeast(0.0) *
                            (cyclePlan.averagePercentages[name] ?: 0.0) / 100.0
                    }
                }
                XlsxExporter.write(
                    context, uri, expenses, categories, income, exportYear,
                    periodStart, periodEnd, effectivePeriodIncome,
                    exportMonthlyIncomes, incomeEntries, exportMonthlyCategoryPlans,
                    firstPeriodStartDay, firstPeriodEndDay,
                    reportingPeriodCategoryPlan = selectedOverviewPeriodCategoryPlan,
                    budgetRedistributionTransfers = redistributionLedger
                )
                "Excel-отчёт успешно сохранён."
            }.getOrElse { "Не удалось сохранить Excel-отчёт: ${it.message ?: "ошибка формирования файла"}" }
        }
    }
    val bankStatementImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            screenDataScope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val displayName = runCatching {
                            context.contentResolver.query(
                                uri,
                                arrayOf(OpenableColumns.DISPLAY_NAME),
                                null,
                                null,
                                null
                            )?.use { cursor ->
                                if (cursor.moveToFirst()) cursor.getString(0) else null
                            }
                        }.getOrNull()
                        val mimeType = context.contentResolver.getType(uri)
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            BankStatementFileReader.read(
                                input = stream,
                                displayName = displayName,
                                mimeType = mimeType
                            )
                        } ?: error("Не удалось открыть файл банковской выписки.")
                    }
                }.onSuccess { table ->
                    bankStatementCategoryRules = MerchantCategoryRuleStore(context).load()
                    bankStatementImportTable = table
                    showSettings = false
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    Toast.makeText(
                        context,
                        "Не удалось прочитать банковскую выписку: ${error.message ?: "проверь формат файла"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }
    val excelImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            screenDataScope.launch {
                runCatching {
                    val imported = withContext(Dispatchers.IO) {
                        XlsxImporter.readExpenses(
                            { selected -> context.contentResolver.openInputStream(selected) },
                            uri
                        )
                    }
                    val existing = expenses.map {
                        "${it.date}| ${it.title.trim().lowercase(Locale.ROOT)}|${it.category.trim().lowercase(Locale.ROOT)}|${it.amount}"
                    }.toSet()
                    val fresh = imported.filterNot {
                        "${it.date}| ${it.title.trim().lowercase(Locale.ROOT)}|${it.category.trim().lowercase(Locale.ROOT)}|${it.amount}" in existing
                    }
                    if (fresh.isEmpty()) {
                        backupMessage = "Импортировано операций: 0. Пропущено повторов: ${imported.size}."
                    } else {
                        val newCategoryNames = fresh.map { it.category }.distinct()
                            .filterNot { name -> categories.any { it.name.equals(name, true) } }
                        val updatedCategories = categories +
                            newCategoryNames.map { BudgetCategory(it, 0.0) }
                        val updatedExpenses = (expenses + fresh)
                            .distinctBy { it.id }
                            .sortedByDescending { it.date }
                        launchCategoryWrite(
                            updated = updatedCategories,
                            expenseCollectionOverride = updatedExpenses,
                            onSuccess = {
                                backupMessage = "Импортировано операций: ${fresh.size}. Пропущено повторов: ${imported.size - fresh.size}."
                            }
                        )
                    }
                }.onFailure { error ->
                    backupMessage = "Не удалось импортировать Excel: ${error.message ?: "проверь формат файла"}"
                }
            }
        }
    }
    var externalBackupFolder by remember { mutableStateOf(store.externalBackupFolder()) }
    var showRestoreConfirmation by remember { mutableStateOf(false) }
    val externalBackupFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            backupMessage = runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                val previousFolder = externalBackupFolder
                context.contentResolver.takePersistableUriPermission(uri, flags)
                store.setExternalBackupFolder(uri.toString())
                externalBackupFolder = uri.toString()
                if (!previousFolder.isNullOrBlank() && previousFolder != uri.toString()) {
                    runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(previousFolder), flags) }
                }
                "Папка выбрана. Автокопия будет сохраняться через 10 минут после последнего изменения; хранится до 7 последних копий."
            }.getOrElse { "Не удалось подключить папку: ${it.message ?: "ошибка доступа"}" }
        }
    }
    val backupExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            screenDataScope.launch {
                backupMessage = runCatching {
                    val json = budgetBackupDataSource.exportBackup()
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(json.toByteArray(Charsets.UTF_8))
                        } ?: error("Не удалось открыть файл для записи.")
                    }
                    "Резервная копия успешно сохранена."
                }.getOrElse { "Не удалось создать копию: ${it.message ?: "ошибка записи"}" }
            }
        }
    }
    val backupImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            screenDataScope.launch {
                backupMessage = runCatching {
                    val json = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            ?: error("Не удалось прочитать выбранный файл.")
                    }
                    val restored = budgetBackupDataSource.restoreBackup(json).snapshot
                    income = restored.monthlyIncome
                    savingsGoal = restored.savingsGoalPercent
                    categories = restored.categories
                    autoRedistributionEnabled = restored.autoRedistributionEnabled
                    autoAllocationEnabled = restored.analyticsAutoAllocationEnabled
                    redistributionLedger = restored.budgetRedistributionTransfers
                    manualAllocationSnapshot = restored.manualCategoryAllocations ?: restored.categories
                    expenses = restored.expenses
                    recurringPayments = restored.recurringPayments
                    periodIncomes = restored.periodIncomes
                    incomeEntries = restored.incomeEntries
                    flexiblePeriods = restored.flexiblePeriods
                    reportingPeriodCategoryPlans = restored.reportingPeriodCategoryPlans
                    firstPeriodStartDay = restored.reportingFirstStartDay
                    firstPeriodEndDay = restored.reportingFirstEndDay
                    savedPeriodStart = restored.currentPeriodStart
                    savedPeriodEnd = restored.currentPeriodEnd
                    selectedPeriod = restored.selectedReportingPeriod ?: -1
                    restored.currentPeriodStart?.let { periodStart = it }
                    restored.currentPeriodEnd?.let { periodEnd = it }
                    screenDataReady = true
                    "Данные успешно восстановлены из резервной копии."
                }.getOrElse { "Не удалось восстановить данные: ${it.message ?: "ошибка чтения"}" }
            }
        }
    }
    // App-wide Material 3 roles are derived from the shared Balance Pro tokens.
    val visualPalette = if (darkTheme) ThunBudgetPalette.Dark else ThunBudgetPalette.Light
    val appColors = if (darkTheme) {
        darkColorScheme(
            primary = visualPalette.primary, onPrimary = visualPalette.onPrimary,
            primaryContainer = visualPalette.primaryContainer, onPrimaryContainer = visualPalette.onPrimaryContainer,
            secondary = visualPalette.secondary, onSecondary = visualPalette.onSecondary,
            secondaryContainer = visualPalette.secondaryContainer, onSecondaryContainer = visualPalette.onSecondaryContainer,
            tertiary = visualPalette.tertiary, onTertiary = visualPalette.onTertiary,
            tertiaryContainer = visualPalette.tertiaryContainer, onTertiaryContainer = visualPalette.onTertiaryContainer,
            background = visualPalette.background, surface = visualPalette.surface,
            surfaceVariant = visualPalette.surfaceVariant,
            surfaceDim = visualPalette.background, surfaceBright = visualPalette.surfaceContainerHighest,
            surfaceContainerLowest = visualPalette.surfaceContainerLowest, surfaceContainerLow = visualPalette.surfaceContainerLow,
            surfaceContainer = visualPalette.surfaceContainer, surfaceContainerHigh = visualPalette.surfaceContainerHigh,
            surfaceContainerHighest = visualPalette.surfaceContainerHighest, onSurface = visualPalette.onSurface,
            onSurfaceVariant = visualPalette.onSurfaceVariant, onBackground = visualPalette.onSurface,
            error = visualPalette.danger, outline = visualPalette.outline,
            outlineVariant = visualPalette.outline.copy(alpha = 0.58f)
        )
    } else {
        lightColorScheme(
            primary = visualPalette.primary, onPrimary = visualPalette.onPrimary,
            primaryContainer = visualPalette.primaryContainer, onPrimaryContainer = visualPalette.onPrimaryContainer,
            secondary = visualPalette.secondary, onSecondary = visualPalette.onSecondary,
            secondaryContainer = visualPalette.secondaryContainer, onSecondaryContainer = visualPalette.onSecondaryContainer,
            tertiary = visualPalette.tertiary, onTertiary = visualPalette.onTertiary,
            tertiaryContainer = visualPalette.tertiaryContainer, onTertiaryContainer = visualPalette.onTertiaryContainer,
            background = visualPalette.background, surface = visualPalette.surface,
            surfaceVariant = visualPalette.surfaceVariant,
            surfaceDim = visualPalette.background, surfaceBright = visualPalette.surfaceContainerHighest,
            surfaceContainerLowest = visualPalette.surfaceContainerLowest, surfaceContainerLow = visualPalette.surfaceContainerLow,
            surfaceContainer = visualPalette.surfaceContainer, surfaceContainerHigh = visualPalette.surfaceContainerHigh,
            surfaceContainerHighest = visualPalette.surfaceContainerHighest, onSurface = visualPalette.onSurface,
            onSurfaceVariant = visualPalette.onSurfaceVariant, onBackground = visualPalette.onSurface,
            error = visualPalette.danger, outline = visualPalette.outline,
            outlineVariant = visualPalette.outline.copy(alpha = 0.58f)
        )
    }
    ThunBudgetTheme(
        colorScheme = appColors,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(10.dp), small = RoundedCornerShape(14.dp),
            medium = RoundedCornerShape(20.dp), large = RoundedCornerShape(26.dp),
            extraLarge = RoundedCornerShape(30.dp)
        )
    ) {
        val navLabelStyle = if (compactLayout) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar={ TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Column(Modifier.widthIn(max = 176.dp)) {
                        Text("ThunBudget", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        Text("Личный бюджет", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                    }
                },
                actions = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        IconButton(onClick = { darkTheme = !darkTheme; store.saveDarkTheme(darkTheme) }) {
                            Icon(
                                if (darkTheme) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                                contentDescription = "Переключить тему",
                                modifier = Modifier.size(20.dp),
                                tint = visualPalette.primary
                            )
                        }
                        IconButton(onClick = { showAssistantDialog = true }) {
                            Icon(Icons.Outlined.SmartToy, contentDescription = "Помощник", modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Outlined.Settings, contentDescription = "Настройки", modifier = Modifier.size(20.dp))
                        }
                    }
                }
            ) },
            floatingActionButton = {
                // Quick actions float over the current screen; they do not reserve an opaque
                // strip above the navigation bar or push the page content upward.
                if (tab != 2 && tab != 5) {
                    Row(
                        modifier = Modifier.padding(end = 8.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (quickActionsExpanded) {
                            SmallFloatingActionButton(
                                onClick = { voicePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                                containerColor = visualPalette.secondaryContainer,
                                contentColor = visualPalette.onSecondaryContainer
                            ) {
                                Icon(Icons.Outlined.Mic, contentDescription = "Голосовой ввод")
                            }
                            Spacer(Modifier.width(8.dp))
                            SmallFloatingActionButton(
                                onClick = { showPeriodIncomeEditor = true },
                                containerColor = visualPalette.tertiaryContainer,
                                contentColor = visualPalette.onTertiaryContainer
                            ) {
                                Icon(Icons.Outlined.AccountBalanceWallet, contentDescription = "Добавить доход")
                            }
                            Spacer(Modifier.width(8.dp))
                            SmallFloatingActionButton(
                                onClick = { showAdd = true },
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ) {
                                Icon(Icons.Outlined.Add, contentDescription = "Добавить расход")
                            }
                            Spacer(Modifier.width(8.dp))
                        }
                        SmallFloatingActionButton(
                            onClick = {
                                quickActionsExpanded = !quickActionsExpanded
                                persistUiExpanded(context, "quick_actions_panel", quickActionsExpanded)
                            },
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ) {
                            Icon(if (quickActionsExpanded) Icons.Outlined.KeyboardArrowRight else Icons.Outlined.KeyboardArrowLeft, contentDescription = if (quickActionsExpanded) "Свернуть быстрые действия" else "Развернуть быстрые действия")
                        }
                    }
                }
            },
            bottomBar = {
                NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        tonalElevation = 0.dp
                    ) {
                        val navItems = listOf(
                            Triple(0, Icons.Outlined.Home, "Обзор"),
                            Triple(1, Icons.Outlined.Analytics, "Анализ"),
                            Triple(2, Icons.Outlined.BarChart, "Графики"),
                            Triple(3, Icons.Outlined.DateRange, "Периоды"),
                            Triple(4, Icons.Outlined.History, "История"),
                            Triple(5, Icons.Outlined.Payments, "Платежи")
                        )
                        navigationOrder.forEach { destination ->
                            val item = navItems.first { it.first == destination }
                            NavigationBarItem(
                                modifier = Modifier.pointerInput(destination, navigationOrder) {
                                    var dragDistance = 0f
                                    val threshold = size.width * 0.45f
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { dragDistance = 0f },
                                        onDragEnd = { },
                                        onDragCancel = { },
                                        onDrag = { change, dragAmount ->
                                            dragDistance += dragAmount.x
                                            if (kotlin.math.abs(dragDistance) >= threshold) {
                                                val currentIndex = navigationOrder.indexOf(destination)
                                                val direction = if (dragDistance < 0f) -1 else 1
                                                val targetIndex = (currentIndex + direction).coerceIn(0, navigationOrder.lastIndex)
                                                if (targetIndex != currentIndex) {
                                                    val reordered = navigationOrder.toMutableList()
                                                    val moved = reordered.removeAt(currentIndex)
                                                    reordered.add(targetIndex, moved)
                                                    navigationOrder = reordered
                                                    store.saveNavigationOrder(reordered)
                                                }
                                                dragDistance = 0f
                                            }
                                            change.consume()
                                        }
                                    )
                                },
                                selected = tab == destination,
                                onClick = { tab = destination },
                                icon = { Icon(imageVector = item.second, contentDescription = item.third) },
                                label = { Text(item.third, style = navLabelStyle, maxLines = 1, softWrap = false) },
                                alwaysShowLabel = true,
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = visualPalette.primary,
                                    selectedTextColor = visualPalette.primary,
                                    indicatorColor = visualPalette.secondaryContainer,
                                    unselectedIconColor = visualPalette.onSurfaceVariant,
                                    unselectedTextColor = visualPalette.onSurfaceVariant
                                )
                            )
                        }
                    }
            }
        ) { padding ->
            when(tab) {
                0 -> LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding).padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(top=10.dp,bottom=24.dp)) {
                    item { Text("Обзор",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold) }
                    items(dashboardOrder,key={it}) { section ->
                        when(section) {
                            "period" -> Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                TextButton(
                                    onClick = { showPeriodDetails = !showPeriodDetails; persistUiExpanded(context, "overview_period_details", showPeriodDetails) },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text(if (showPeriodDetails) "Отчётный период ▲" else "Отчётный период ▼") }
                                if (showPeriodDetails) {
                                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                        SegmentedButton(
                                            selected = selectedPeriod == 0,
                                            onClick = {
                                                val start = firstPeriodStart.toString()
                                                val end = firstPeriodEnd.toString()
                                                launchCategoryWrite(
                                                    updated = categories,
                                                    currentPeriodStart = start,
                                                    currentPeriodEnd = end,
                                                    budgetSettings = currentBudgetSettingsMutation(
                                                        currentPeriodStart = start,
                                                        currentPeriodEnd = end,
                                                        selectedReportingPeriod = 0
                                                    )
                                                )
                                            },
                                            shape = SegmentedButtonDefaults.itemShape(0, 2)
                                        ) { Text("$firstPeriodStartDay–$firstPeriodEndDay") }
                                        SegmentedButton(
                                            selected = selectedPeriod == 1,
                                            onClick = {
                                                val start = secondPeriodStart.toString()
                                                val end = secondPeriodEnd.toString()
                                                launchCategoryWrite(
                                                    updated = categories,
                                                    currentPeriodStart = start,
                                                    currentPeriodEnd = end,
                                                    budgetSettings = currentBudgetSettingsMutation(
                                                        currentPeriodStart = start,
                                                        currentPeriodEnd = end,
                                                        selectedReportingPeriod = 1
                                                    )
                                                )
                                            },
                                            shape = SegmentedButtonDefaults.itemShape(1, 2)
                                        ) { Text("${secondPeriodStart.dayOfMonth}–${secondPeriodEnd.dayOfMonth}") }
                                    }
                                    TextButton(onClick={showPeriodEditor=true},modifier=Modifier.fillMaxWidth()) { Text("Изменить отчётный период вручную") }
                                    Text("${LocalDate.parse(periodStart).format(formatter)} — ${LocalDate.parse(periodEnd).format(formatter)}",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (selectedPeriod == 0 && !today.isBefore(LocalDate.parse(periodEnd)) && remaining > 0.0) {
                                        OutlinedButton(
                                            onClick = {
                                                carryoverAmount = remaining.coerceAtLeast(0.0)
                                                showCarryoverConfirmation = carryoverAmount > 0.0
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Перенести остаток ${money(remaining)} во второй период") }
                                    }
                                }
                            }
                            "budget" -> Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                Card(colors=CardDefaults.cardColors(containerColor=visualPalette.budgetCardSurface),shape=RoundedCornerShape(26.dp)) {
                                    Column(
                                        Modifier.fillMaxWidth().padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Text(
                                            "Доступно в бюджете",
                                            color = visualPalette.budgetCardContent.copy(alpha = .78f),
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                        Text(
                                            money(remaining),
                                            style = MaterialTheme.typography.headlineLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = visualPalette.budgetCardContent
                                        )
                                        Text(
                                            "Потрачено ${money(totalSpent)} из ${money(planned)}",
                                            color = visualPalette.budgetCardContent.copy(alpha = .86f)
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(0.dp)
                                            ) {
                                                Text(
                                                    "Прогноз после обязательств",
                                                    color = visualPalette.budgetCardContent.copy(alpha = .76f),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    maxLines = 2
                                                )
                                                Text(
                                                    money(budgetAvailability.remainingAfterCommitments),
                                                    color = if (budgetAvailability.remainingAfterCommitments < 0.0) {
                                                        visualPalette.budgetCardDanger
                                                    } else {
                                                        visualPalette.budgetCardContent
                                                    },
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .width(1.dp)
                                                    .height(36.dp)
                                                    .background(visualPalette.budgetCardContent.copy(alpha = .18f))
                                            )
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(0.dp)
                                            ) {
                                                Text(
                                                    "Средний расход в день",
                                                    color = visualPalette.budgetCardContent.copy(alpha = .76f),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    maxLines = 2
                                                )
                                                Text(
                                                    if (budgetAvailability.remainingBudget > 0.0) {
                                                        money(dailySpendingLimit)
                                                    } else {
                                                        "0 ₽"
                                                    },
                                                    color = visualPalette.budgetCardContent,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                        if (budgetAvailability.upcomingPaymentsAmount > 0.0) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    "Платежи: " + unpaidRecurringPayments
                                                        .filter { !it.dueDate.isBefore(today) }
                                                        .take(2)
                                                        .joinToString(" · ") {
                                                            "${it.payment.title} — ${money(it.payment.amount)}"
                                                        },
                                                    modifier = Modifier.weight(1f),
                                                    color = visualPalette.budgetCardContent.copy(alpha = .72f),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    maxLines = 1
                                                )
                                                TextButton(
                                                    onClick = { tab = 5 },
                                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                                ) {
                                                    Text(money(budgetAvailability.upcomingPaymentsAmount), fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        }
                                        LinearProgressIndicator(
                                            progress = {
                                                if (planned > 0) (totalSpent / planned).coerceIn(0.0, 1.0).toFloat() else 0f
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                            color = visualPalette.budgetCardProgress,
                                            trackColor = visualPalette.budgetCardProgressTrack
                                        )                                    }
                                }
                                if(canUndo) OutlinedButton(onClick={showUndoConfirmation=true},modifier=Modifier.fillMaxWidth()) { Text("Отменить последнее действие") }
                            }
                            "income" -> Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), shape=RoundedCornerShape(16.dp)) {
                                Column(Modifier.fillMaxWidth().padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment=Alignment.CenterVertically) {
                                        Text("Доход за период",fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f))
                                        TextButton(
                                            onClick={showIncomeEntries=!showIncomeEntries;persistUiExpanded(context,"income_entries",showIncomeEntries)},
                                            contentPadding=PaddingValues(horizontal=4.dp, vertical=0.dp)
                                        ) {
                                            Text(if(showIncomeEntries) "Скрыть ▲" else "Показать ▼")
                                        }
                                    }
                                    if (showIncomeEntries) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            TextButton(
                                                onClick = { showPeriodIncomeEditor = true },
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                            ) {
                                                Icon(Icons.Outlined.AccountBalanceWallet, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Text("Основной доход")
                                            }
                                            TextButton(
                                                onClick = { showAdditionalIncomeEditor = true },
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                            ) {
                                                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Text("Разовое поступление")
                                            }
                                        }
                                    }
                                    if(showIncomeEntries) {
                                        val visibleIncomeEntries=incomeEntries.filter{it.periodStart==periodStart&&it.periodEnd==periodEnd}.sortedByDescending{it.date}
                                        if(visibleIncomeEntries.isEmpty()) Text("Отдельных поступлений пока нет. Основной доход задаётся отдельно; разовые поступления добавляются кнопкой выше.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                        else visibleIncomeEntries.forEach { entry ->
                                            Row(verticalAlignment=Alignment.CenterVertically) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(entry.title,fontWeight=FontWeight.Medium)
                                                    Text("${entry.date}${if(entry.isLegacyAggregate) " · перенесено из старой версии" else ""}${if(entry.isAdditional) " · дополнительный доход" else ""}${if(entry.isCarryover) " · перенос средств" else ""}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Text(money(entry.amount),fontWeight=FontWeight.SemiBold)
                                                TextButton(onClick={selectedIncomeEntry=entry}) { Text("Изменить") }
                                            }
                                        }
                                    }
                                }
                            }
                            "categories" -> Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Text("Бюджет по категориям",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,modifier=Modifier.weight(1f))
                                    TextButton(
                                        onClick = { showOverviewSharePlanDialog = true },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            "${String.format(Locale("ru", "RU"), "%.2f", overviewCategoryBudgetReconciliation.allocatedPercent)}%",
                                            color = visualPalette.positive,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            showOverviewCategories = !showOverviewCategories
                                            persistUiExpanded(context, "overview_categories", showOverviewCategories)
                                        },
                                        contentPadding=PaddingValues(horizontal=4.dp, vertical=0.dp)
                                    ) {
                                        Text(if(showOverviewCategories) "Скрыть ▲" else "Показать ▼")
                                    }
                                    IconButton(onClick={showOverviewCategorySortDialog=true}) {
                                        Icon(Icons.Outlined.Sort, contentDescription = "Сортировка категорий")
                                    }
                                    IconButton(onClick={showCategoryManager=true}) {
                                        Icon(Icons.Outlined.Add, contentDescription = "Управление категориями", tint = MaterialTheme.colorScheme.primary)
                                    }
                                }
                                if (showOverviewCategories) {
                                    val categoryMetrics = orderedOverviewCategories.associate { category ->
                                        val spent = expenses.asSequence().filter {
                                            it.category.equals(category.name, ignoreCase = true) &&
                                                it.date >= periodStart && it.date <= periodEnd &&
                                                it.date <= today.toString()
                                        }.sumOf { it.amount }
                                        val futurePlanned = RecurringPaymentCalculator.futurePlannedAmountInCategory(
                                            unpaidPayments = unpaidRecurringPayments,
                                            expenses = expenses,
                                            category = category.name,
                                            periodStart = overviewPeriodStart,
                                            periodEnd = overviewPeriodEnd,
                                            today = today
                                        )
                                        category.name to calculateCategoryBudgetAvailability(
                                            budget = overviewCategoryBudget(category.name),
                                            actualSpent = spent,
                                            reservedAmount = futurePlanned
                                        )
                                    }
                                    val displayCategoryOrder = CategoryDisplayOrder.sort(
                                        savedOrder = overviewCategoryOrder,
                                        currentNames = orderedOverviewCategories.map { it.name },
                                        mode = overviewCategorySortMode,
                                        remainingByName = categoryMetrics.mapValues { it.value.remainingAfterCommitments },
                                        spentByName = categoryMetrics.mapValues { it.value.actualSpent }
                                    )
                                    val categoriesByName = orderedOverviewCategories.associateBy { it.name }
                                    displayCategoryOrder.mapNotNull(categoriesByName::get).forEach { cat ->
                                        val metrics = categoryMetrics[cat.name]
                                            ?: calculateCategoryBudgetAvailability(0.0, 0.0, 0.0)
                                        val spent = metrics.actualSpent
                                        val futurePlanned = metrics.reservedAmount
                                        val cap = metrics.budget
                                        val planPercent = BudgetRedistributionCalculator.effectiveCategoryPercent(
                                            adjustedCategoryBudget = cap,
                                            totalPeriodBudget = planned,
                                            fallbackPercent = overviewCategoryPercent(cat.name)
                                        )
                                        Card(
                                            onClick={selectedCategory=cat.name},
                                            modifier=Modifier
                                                .onGloballyPositioned { coordinates ->
                                                    val bounds = coordinates.boundsInRoot()
                                                    if (overviewCategoryBounds[cat.name] != bounds) {
                                                        overviewCategoryBounds[cat.name] = bounds
                                                    }
                                                }
                                                .overviewCategoryDragTarget(
                                                    categoryName = cat.name,
                                                    savedOrder = overviewCategoryOrder,
                                                    currentCategoryNames = orderedOverviewCategories.map { it.name },
                                                    itemBounds = overviewCategoryBounds,
                                                    enabled = overviewCategorySortMode == OverviewCategorySortMode.MANUAL
                                                ) { newOrder ->
                                                overviewCategoryOrder = newOrder
                                                persistUiStringList(context, "overview_category_order_v1", newOrder)
                                            },
                                            colors = CardDefaults.cardColors(containerColor = visualPalette.categoryCardSurface),
                                            shape=RoundedCornerShape(16.dp)
                                        ) {
                                            Column(Modifier.fillMaxWidth().padding(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                                if (cat.name.equals("Перенос средств", ignoreCase = true)) {
                                                    Row(verticalAlignment=Alignment.CenterVertically) {
                                                        Text(cat.name, fontWeight = FontWeight.SemiBold, modifier=Modifier.weight(1f))
if (overviewCategorySortMode == OverviewCategorySortMode.MANUAL) overviewCategoryDragHandle(cat.name)
                                                    }
                                                    Text("Перенесено в следующий отчётный период: ${money(spent)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                } else {
                                                    Row(verticalAlignment=Alignment.CenterVertically) {
                                                        Column(Modifier.weight(1f)) {
                                                            Text(cat.name,fontWeight=FontWeight.SemiBold)
                                                            val statusText = when {
                                                                metrics.actualOverspend > 0.0 && cap > 0.0 ->
                                                                    "Превышение: ${String.format(Locale("ru", "RU"), "%.1f", metrics.actualOverspend / cap * 100.0)}%"
                                                                metrics.actualOverspend > 0.0 -> "Превышение расходов"
                                                                cap > 0.0 ->
                                                                    "Свободно: ${String.format(Locale("ru", "RU"), "%.1f", (metrics.freeToSpend / cap * 100.0).coerceIn(0.0, 100.0))}%"
                                                                else -> "Нет бюджета"
                                                            }
                                                            val statusColor = if (metrics.actualOverspend > 0.0) {
                                                                MaterialTheme.colorScheme.error
                                                            } else {
                                                                MaterialTheme.colorScheme.onSurfaceVariant
                                                            }
                                                            Text(
                                                                statusText,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = statusColor,
                                                                maxLines = 1
                                                            )
                                                        }
                                                        Text("${String.format(Locale("ru", "RU"), "%.1f", planPercent)}% · ${money(cap)}",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurface,fontWeight=FontWeight.SemiBold,maxLines=1)
                                                        if (!cat.name.equals(
                                                                BudgetAllocationCalculator.RESERVE_CATEGORY,
                                                                ignoreCase = true
                                                            )
                                                        ) {
                                                            IconButton(
                                                                onClick = { editingOverviewCategory = cat.name to planPercent },
                                                                modifier = Modifier.size(32.dp)
                                                            ) {
                                                                Icon(Icons.Outlined.Edit, contentDescription = "Изменить категорию", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(17.dp))
                                                            }
                                                        }
if (overviewCategorySortMode == OverviewCategorySortMode.MANUAL) overviewCategoryDragHandle(cat.name)
                                                    }
                                                    LinearProgressIndicator(
                                                        progress = {
                                                            if (cap > 0.0) (spent.coerceAtLeast(0.0) / cap).coerceIn(0.0, 1.0).toFloat()
                                                            else 0f
                                                        },
                                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                                        color = if (metrics.actualOverspend > 0.0) MaterialTheme.colorScheme.error else visualPalette.positive,
                                                        trackColor = visualPalette.progressTrack
                                                    )
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.weight(1f),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                                        ) {
                                                            Text(
                                                                "Факт: ${money(spent)}",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                maxLines = 1
                                                            )
                                                            Text(
                                                                "·",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                            Text(
                                                                "Обязательства: ${money(futurePlanned)}",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = if (futurePlanned > 0.0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                                modifier = if (futurePlanned > 0.0) {
                                                                    Modifier.clickable { selectedCommitmentCategory = cat.name }
                                                                } else {
                                                                    Modifier
                                                                }
                                                            )
                                                        }
                                                        Spacer(Modifier.width(8.dp))
                                                        Text(
                                                            if (metrics.actualOverspend > 0.0) {
                                                                "Превышение: ${money(metrics.actualOverspend)}"
                                                            } else {
                                                                "Осталось: ${money(metrics.freeToSpend)}"
                                                            },
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = if (metrics.actualOverspend > 0.0) MaterialTheme.colorScheme.error else visualPalette.positive,
                                                            maxLines = 1
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                1 -> LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=24.dp)) {
                    item { Text("Аналитика",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold) }
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = visualPalette.categoryCardSurface),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Настройки распределения бюджета",
                                        modifier = Modifier.weight(1f),
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    TextButton(
                                        onClick = {
                                            showAnalyticsDistributionSettings = !showAnalyticsDistributionSettings
                                            persistUiExpanded(
                                                context,
                                                "analytics_distribution_settings",
                                                showAnalyticsDistributionSettings
                                            )
                                        }
                                    ) {
                                        Text(if (showAnalyticsDistributionSettings) "Скрыть ▲" else "Показать ▼")
                                    }
                                }
                                if (showAnalyticsDistributionSettings) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(
                                            Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text("Автоматическая компенсация новых превышений", fontWeight = FontWeight.SemiBold)
                                        }
                                        Switch(
                                            checked = autoRedistributionEnabled,
                                            onCheckedChange = { enabled ->
                                                launchCategoryWrite(
                                                    updated = categories,
                                                    budgetSettings = currentBudgetSettingsMutation(
                                                        autoRedistribution = enabled
                                                    )
                                                )
                                            }
                                        )
                                    }
                                    if (autoRedistributionEnabled &&
                                        currentBudgetRedistributionProposal.totalUncovered > 0.0001
                                    ) {
                                        Text(
                                            "Не покрыто перераспределением: ${money(currentBudgetRedistributionProposal.totalUncovered)}.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    if (autoRedistributionEnabled) {
                                        TextButton(
                                            onClick = { showBudgetRedistributionDiagnostics = true },
                                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                                        ) {
                                            Text("Диагностика распределения")
                                        }
                                    }
                                    Divider()
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(
                                            Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text("Рассчитывать доли по истории периодов", fontWeight = FontWeight.SemiBold)
                                        }
                                        Switch(checked = autoAllocationEnabled, onCheckedChange = { enabled ->
                                            if (enabled) {
                                                periodHistoryPlanGenerationFailedFor = null
                                                val snapshot = categories.map { it.copy() }
                                                launchCategoryWrite(
                                                    updated = categories,
                                                    manualAllocationBaseline = snapshot,
                                                    budgetSettings = currentBudgetSettingsMutation(
                                                        analyticsAutoAllocation = true
                                                    ),
                                                    onSuccess = {}
                                                )
                                            } else {
                                                val restored = manualAllocationSnapshot.map { it.copy() }
                                                launchCategoryWrite(
                                                    updated = restored,
                                                    currentPeriodStart = null,
                                                    currentPeriodEnd = null,
                                                    budgetSettings = currentBudgetSettingsMutation(
                                                        analyticsAutoAllocation = false
                                                    ),
                                                    preserveExactShares = true,
                                                    onSuccess = {
                                                        periodHistoryPlanGenerationFailedFor = null
                                                    }
                                                )
                                            }
                                        })
                                    }
                                }
                            }
                        }
                    }
                    item {
                        val forecastPeriodProposal = ReportingPeriodCalculator.propose(
                            YearMonth.from(today), firstPeriodStartDay, firstPeriodEndDay
                        )
                        val nextForecastRange = listOf(
                            forecastPeriodProposal.first,
                            forecastPeriodProposal.second
                        ).firstOrNull { !it.end.isBefore(today) }
                            ?: ReportingPeriodCalculator.propose(
                                YearMonth.from(today).plusMonths(1), firstPeriodStartDay, firstPeriodEndDay
                            ).first
                        // Actuals include today, so forecast only starts tomorrow.
                        val forecastFrom = maxOf(today.plusDays(1), nextForecastRange.start)
                        val forecastDays = if (forecastFrom.isAfter(nextForecastRange.end)) 0 else
                            (java.time.temporal.ChronoUnit.DAYS.between(forecastFrom, nextForecastRange.end) + 1L).toInt()
                        // Reuse the already-calculated redistribution backtest. The overview
                        // forecast and redistribution use the same variable-spend history,
                        // categories, as-of date, and reporting-period boundaries. Re-running
                        // the rolling-origin backtest here doubled CPU work on every refresh.
                        val forecastRows = redistributionForecastRows
                        val forecastBacktest = redistributionForecastBacktest
                        val forecast = BudgetForecastCalculator.calculate(
                            categories = categories.filterNot { it.name.equals("Перенос средств", true) }.map { it.name },
                            expenses = forecastRows,
                            asOf = today,
                            firstStartDay = firstPeriodStartDay,
                            firstEndDay = firstPeriodEndDay,
                            monthsToAnalyze = 6,
                            nextPeriodDays = forecastDays,
                            calibration = forecastBacktest.calibration,
                            forecastStartDate = forecastFrom.takeIf { forecastDays > 0 },
                            forecastEndDate = nextForecastRange.end.takeIf { forecastDays > 0 }
                        )
                        val forecastActualToDate = expenses.filter { row ->
                            row.date >= nextForecastRange.start.toString() && row.date <= minOf(today, nextForecastRange.end).toString() &&
                                !row.category.equals("Перенос средств", true)
                        }.sumOf { it.amount }
                        // Explicit future-dated one-off expenses are known commitments.
                        // They are separate from actuals and from the statistical forecast.
                        val forecastFutureEnteredByCategory = expenses.asSequence()
                            .filter { row ->
                                row.date >= nextForecastRange.start.toString() &&
                                    row.date > today.toString() &&
                                    row.date <= nextForecastRange.end.toString() &&
                                    !row.category.equals("Перенос средств", true)
                            }
                            .groupBy { it.category }
                            .mapValues { (_, rows) -> rows.sumOf { it.amount } }
                        val forecastFutureEntered = forecastFutureEnteredByCategory.values.sum()
                        val recurringForecastByCategory = mutableMapOf<String, Double>()
                        recurringPayments.filter { it.active }.forEach { payment ->
                            var month = YearMonth.from(nextForecastRange.start)
                            val lastMonth = YearMonth.from(nextForecastRange.end)
                            while (!month.isAfter(lastMonth)) {
                                val dueDate = payment.dueDate(month)
                                val alreadyRecorded = expenses.any { row ->
                                    row.title.equals(payment.title, true) &&
                                        row.category.equals(payment.category, true) &&
                                        row.date == dueDate.toString()
                                }
                                if (!dueDate.isBefore(nextForecastRange.start) &&
                                    !dueDate.isAfter(nextForecastRange.end) &&
                                    !payment.isCompleted(month) && !alreadyRecorded
                                ) {
                                    recurringForecastByCategory[payment.category] =
                                        (recurringForecastByCategory[payment.category] ?: 0.0) + payment.amount
                                }
                                month = month.plusMonths(1)
                            }
                        }
                        val upcomingRecurringSpend = recurringForecastByCategory.values.sum()
                        val recurringMonthlyForecastByCategory = mutableMapOf<String, Double>()
                        val forecastNextCalendarMonth = YearMonth.from(today).plusMonths(1)
                        recurringPayments.filter { it.active }.forEach { payment ->
                            val dueDate = payment.dueDate(forecastNextCalendarMonth)
                            val alreadyRecorded = expenses.any { row ->
                                row.title.equals(payment.title, true) &&
                                    row.category.equals(payment.category, true) &&
                                    row.date == dueDate.toString()
                            }
                            if (!payment.isCompleted(forecastNextCalendarMonth) && !alreadyRecorded) {
                                recurringMonthlyForecastByCategory[payment.category] =
                                    (recurringMonthlyForecastByCategory[payment.category] ?: 0.0) + payment.amount
                            }
                        }
                        val recurringMonthlyForecast = recurringMonthlyForecastByCategory.values.sum()
                        val forecastIncomeRow = periodIncomes.firstOrNull {
                            it.start == nextForecastRange.start.toString() && it.end == nextForecastRange.end.toString()
                        }
                        val forecastCarryover = AnalyticsBudgetCalculator.carryoverBefore(
                            nextForecastRange.start.toString(), periodIncomes, expenses, firstPeriodStartDay, firstPeriodEndDay
                        )
                        val forecastAvailableIncome = forecastIncomeRow?.earnedAmount?.plus(forecastCarryover)
                            ?: plannedForPeriod(income, 100.0, nextForecastRange.start.toString(), nextForecastRange.end.toString())
                        val forecastProjection = BudgetForecastProjectionCalculator.calculate(
                            actualToDate = forecastActualToDate,
                            futureEnteredExpenses = forecastFutureEntered,
                            variableForecast = forecast.totalPeriodForecast,
                            recurringPayments = upcomingRecurringSpend,
                            availableIncome = forecastAvailableIncome
                        )
                        Card(shape = RoundedCornerShape(20.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Прогноз расходов", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                                    TextButton(onClick = { showExpenseForecast = !showExpenseForecast }) { Text(if (showExpenseForecast) "Свернуть ▲" else "Развернуть ▼") }
                                }
                                if (showExpenseForecast) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("Прогноз на следующий месяц", style = MaterialTheme.typography.bodySmall)
                                            Text(
                                                money(forecast.totalMonthlyForecast + recurringMonthlyForecast),
                                                fontWeight = FontWeight.Bold,
                                                style = MaterialTheme.typography.titleLarge
                                            )
                                        }
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                "Ожидаемые расходы до ${nextForecastRange.end.format(formatter)}",
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                            Text(
                                                money(forecastProjection.expectedSpend),
                                                fontWeight = FontWeight.Bold,
                                                style = MaterialTheme.typography.titleLarge
                                            )
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text("Уже потрачено", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Text(money(forecastProjection.actualToDate), fontWeight = FontWeight.SemiBold)
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text("Внесённые будущие расходы", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Text(money(forecastProjection.futureEnteredExpenses), fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text("Переменные расходы на остаток", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Text(money(forecastProjection.variableForecast), fontWeight = FontWeight.SemiBold)
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text("Неоплаченные регулярные", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Text(money(forecastProjection.recurringPayments), fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                    Divider()
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text("Доступный доход периода", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Text(money(forecastProjection.availableIncome), fontWeight = FontWeight.SemiBold)
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                if (forecastProjection.deficit > 0.0) "Прогнозируемый дефицит" else "Прогнозируемый остаток",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Text(
                                                money(if (forecastProjection.deficit > 0.0) forecastProjection.deficit else forecastProjection.surplus),
                                                fontWeight = FontWeight.Bold,
                                                color = if (forecastProjection.deficit > 0.0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                                            )
                                        }
                                    }
                                    Divider()
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        forecast.categories.forEach { categoryForecast ->
                                            val categoryActual = expenses.filter { row ->
                                                row.category.equals(categoryForecast.category, true) &&
                                                    row.date >= nextForecastRange.start.toString() &&
                                                    row.date <= minOf(today, nextForecastRange.end).toString()
                                            }.sumOf { it.amount }
                                            val categoryMonthlyForecast =
                                                categoryForecast.forecastForNextMonth +
                                                    (recurringMonthlyForecastByCategory[categoryForecast.category] ?: 0.0)
                                            val categoryPeriodForecast =
                                                categoryActual +
                                                    (forecastFutureEnteredByCategory[categoryForecast.category] ?: 0.0) +
                                                    categoryForecast.forecastForPeriod +
                                                    (recurringForecastByCategory[categoryForecast.category] ?: 0.0)
                                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Text(
                                                        categoryForecast.category,
                                                        modifier = Modifier.weight(1f),
                                                        fontWeight = FontWeight.Medium
                                                    )
                                                    Text(
                                                        money(categoryMonthlyForecast),
                                                        fontWeight = FontWeight.SemiBold
                                                    )
                                                }
                                                Text(
                                                    "До конца периода: ${money(categoryPeriodForecast)}",
                                                    modifier = Modifier.align(Alignment.End),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                if (categoryForecast.currentPeriodAnomaly) {
                                                    Text(
                                                        "Внимание: расходы выше обычного темпа. Прогноз до конца периода: ${money(categoryPeriodForecast)}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = MaterialTheme.colorScheme.error
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Источник дохода для расчёта бюджета", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                SegmentedButton(selected = analyticsIncomeMode == 0, onClick = { analyticsIncomeMode = 0 }, shape = SegmentedButtonDefaults.itemShape(0, 2)) {
                                    Text("Отчётный месяц")
                                }
                                SegmentedButton(selected = analyticsIncomeMode == 1, onClick = { analyticsIncomeMode = 1 }, shape = SegmentedButtonDefaults.itemShape(1, 2)) {
                                    Text("За 2 периода")
                                }
                            }
                            Text("Месяц доходов", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                TextButton(
                                    onClick = { analyticsIncomeMonth = analyticsIncomeMonth.minusMonths(1) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) { Text("‹") }
                                Text(
                                    analyticsIncomeMonth.format(DateTimeFormatter.ofPattern("LLLL yyyy", Locale("ru", "RU"))),
                                    modifier = Modifier.weight(1f),
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center
                                )
                                TextButton(
                                    onClick = { if (analyticsIncomeMonth < YearMonth.now()) analyticsIncomeMonth = analyticsIncomeMonth.plusMonths(1) },
                                    enabled = analyticsIncomeMonth < YearMonth.now(),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) { Text("›") }
                            }
                            if (analyticsIncomeMode == 0) {
                                Text(
                                    "Ожидаемый доход за календарный месяц: ${money(analyticsIncomeForBudget)}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Состав оценки",
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(
                                        onClick = {
                                            showCalendarIncomeBreakdown = !showCalendarIncomeBreakdown
                                            persistUiExpanded(
                                                context,
                                                "analytics_calendar_income_breakdown",
                                                showCalendarIncomeBreakdown
                                            )
                                        },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text(if (showCalendarIncomeBreakdown) "Скрыть ▲" else "Показать ▼")
                                    }
                                }
                                if (showCalendarIncomeBreakdown) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                "Учтено по периодам и поступлениям",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Text(
                                                money(calendarMonthIncomeEstimate.enteredIncome),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                "Прогноз на незакрытые дни",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Text(
                                                money(calendarMonthIncomeEstimate.forecastIncome),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                        if (calendarMonthIncomeEstimate.forecastDays > 0 &&
                                            calendarMonthIncomeEstimate.medianDailyIncome != null
                                        ) {
                                            Text(
                                                "${calendarMonthIncomeEstimate.forecastDays} дн. × ${money(calendarMonthIncomeEstimate.medianDailyIncome)} в день",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        } else {
                                            Text(
                                                "Незакрытых будущих дней для прогноза нет.",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            } else {
                                Text(
                                    "Итого за 2 отчётных периода: ${money(analyticsIncomeForBudget)}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Разбивка по периодам",
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(
                                        onClick = {
                                            showIncomePeriodBreakdown = !showIncomePeriodBreakdown
                                            persistUiExpanded(
                                                context,
                                                "analytics_income_period_breakdown",
                                                showIncomePeriodBreakdown
                                            )
                                        },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text(if (showIncomePeriodBreakdown) "Скрыть ▲" else "Показать ▼")
                                    }
                                }
                                if (showIncomePeriodBreakdown) {
                                    if (analyticsCycleIncome.totalIncome > 0.0) {
                                        Column(
                                            modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    Text("1-й отчётный период", fontWeight = FontWeight.Medium)
                                                    Text(
                                                        "${analyticsCycleIncome.firstStart.format(formatter)} — ${analyticsCycleIncome.firstEnd.format(formatter)}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                Text(money(analyticsCycleIncome.firstIncome), fontWeight = FontWeight.SemiBold)
                                            }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    Text("2-й отчётный период", fontWeight = FontWeight.Medium)
                                                    Text(
                                                        "${analyticsCycleIncome.secondStart.format(formatter)} — ${analyticsCycleIncome.secondEnd.format(formatter)}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                Text(money(analyticsCycleIncome.secondIncome), fontWeight = FontWeight.SemiBold)
                                            }
                                        }
                                    } else {
                                        Text(
                                            "За выбранные периоды доход ещё не внесён. Для расчёта бюджета используется установленный доход: ${money(analyticsIncomeForBudget)}.",
                                            modifier = Modifier.padding(start = 8.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Плановые и фактические расходы",
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    showPlanChart = !showPlanChart
                                    persistUiExpanded(context, "chart_plan", showPlanChart)
                                }
                            ) {
                                Text(if (showPlanChart) "Скрыть" else "Показать")
                            }
                        }
                    }
                    if (showPlanChart) {
                        items(categories.filterNot { it.name.equals("Перенос средств", ignoreCase = true) }, key = { "analysis-plan-" + it.name }) { category ->
                            val actual = AnalyticsBudgetCalculator.cashExpensesInRange(
                                expenses, analyticsCycleExpenseRange.start, analyticsCycleExpenseRange.visibleEnd
                            ).filter { it.category.equals(category.name, ignoreCase = true) }
                                .sumOf { it.amount }
                            val planned = analyticsCyclePlanAmounts[category.name] ?: 0.0
                            Card(onClick = {
                                selectedCategoryDialogRange = analyticsCycleExpenseRange.start.toString() to analyticsCycleExpenseRange.visibleEnd.toString()
                                selectedCategoryDialogBudget = planned
                                selectedCategory = category.name
                            }) {
                                Column(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            category.name,
                                            modifier = Modifier.weight(1f),
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            "${money(actual)} / ${money(planned)}",
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "Факт",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        LinearProgressIndicator(
                                            progress = {
                                                if (planned > 0.0) (actual / planned).coerceIn(0.0, 1.0).toFloat() else 0f
                                            },
                                            modifier = Modifier.weight(1f),
                                            color = if (actual > planned) MaterialTheme.colorScheme.error else visualPalette.positive,
                                            trackColor = visualPalette.progressTrack
                                        )
                                    }
                                    Text(
                                        "${if (actual > planned) "Превышение" else "Остаток"}: ${money(kotlin.math.abs(planned - actual))}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (actual > planned) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                                    )
                                    val metrics = AnalyticsBudgetCalculator.metrics(planned, actual)
                                    val remainingPercent = metrics.remainingPercent
                                    val budgetStatus = when {
                                        remainingPercent == null -> "План не задан"
                                        remainingPercent >= 0.0 ->
                                            "Свободный остаток: ${String.format(Locale("ru", "RU"), "%.1f", remainingPercent)}%"
                                        else ->
                                            "Превышение: ${String.format(Locale("ru", "RU"), "%.1f", kotlin.math.abs(remainingPercent))}%"
                                    }
                                    Text(
                                        budgetStatus,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if ((remainingPercent ?: 0.0) < 0.0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    item { Divider(); Text("Расходы за выбранный отчётный период",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold) }
                    item {
                        val periodProposal = ReportingPeriodCalculator.propose(
                            analyticsPeriodMonth, firstPeriodStartDay, firstPeriodEndDay
                        )
                        val firstPeriodLabel = "${periodProposal.first.start.dayOfMonth}–${periodProposal.first.end.dayOfMonth}"
                        val secondPeriodLabel = "${periodProposal.second.start.dayOfMonth}–${periodProposal.second.end.dayOfMonth}"
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected=analyticsPeriodType==0,onClick={analyticsPeriodType=0},label={Text(firstPeriodLabel)})
                            FilterChip(selected=analyticsPeriodType==1,onClick={analyticsPeriodType=1},label={Text(secondPeriodLabel)})
                        }
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            TextButton(onClick={analyticsPeriodMonth=analyticsPeriodMonth.minusMonths(1)}) { Text("‹") }
                            Text(analyticsPeriodMonth.format(DateTimeFormatter.ofPattern("LLLL yyyy",Locale("ru","RU"))),modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                            TextButton(onClick={if(analyticsPeriodMonth<YearMonth.now()) analyticsPeriodMonth=analyticsPeriodMonth.plusMonths(1)}) { Text("›") }
                        }
                    }
                    item {
                        val periodProposal = ReportingPeriodCalculator.propose(analyticsPeriodMonth, firstPeriodStartDay, firstPeriodEndDay)
                        val pStart=if(analyticsPeriodType==0) periodProposal.first.start else periodProposal.second.start
                        val pEnd=if(analyticsPeriodType==0) periodProposal.first.end else periodProposal.second.end
                        val visibleEnd=minOf(pEnd,today)
                        val periodTotal=if(visibleEnd.isBefore(pStart)) 0.0 else expenses.filter { it.date>=pStart.toString() && it.date<=visibleEnd.toString() }.sumOf { it.amount }
                        val periodIncomeTotal = incomeEntries.asSequence()
                            .filter { it.periodStart == pStart.toString() && it.periodEnd == pEnd.toString() && !it.isCarryover }
                            .sumOf { it.amount.coerceAtLeast(0.0) }
                        MetricCard("${pStart.format(formatter)} — ${pEnd.format(formatter)} · потрачено",money(periodTotal),Modifier.fillMaxWidth())
                        Text(
                            "Получено за период: ${money(periodIncomeTotal)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    item { TextButton(onClick={showPeriodCategories=!showPeriodCategories; persistUiExpanded(context,"period_categories",showPeriodCategories)},modifier=Modifier.fillMaxWidth()) { Text(if(showPeriodCategories) "Скрыть категории ▲" else "Показать категории ▼") } }
                    if(showPeriodCategories) items(categories.filterNot { it.name.equals("Перенос средств", true) },key={ "period-"+it.name }) { cat ->
                        val periodProposal = ReportingPeriodCalculator.propose(analyticsPeriodMonth, firstPeriodStartDay, firstPeriodEndDay)
                        val pStart=if(analyticsPeriodType==0) periodProposal.first.start else periodProposal.second.start
                        val pEnd=if(analyticsPeriodType==0) periodProposal.first.end else periodProposal.second.end
                        val visibleEnd=minOf(pEnd,today)
                        val fact=if(visibleEnd.isBefore(pStart)) 0.0 else expenses.filter { it.category==cat.name && it.date>=pStart.toString() && it.date<=visibleEnd.toString() }.sumOf { it.amount }
                        val pIncome=periodIncomes.firstOrNull { it.start==pStart.toString() && it.end==pEnd.toString() }?.amount ?: 0.0
                        val pCarryover=AnalyticsBudgetCalculator.carryoverBefore(pStart.toString(), periodIncomes, expenses, firstPeriodStartDay, firstPeriodEndDay)
                        val pEffectiveIncome=pIncome+pCarryover
                        val selectedPeriodCategoryPlan = ReportingPeriodCategoryPlanCalculator.periodPlan(
                            currentShares = currentCategoryShares,
                            savedPlans = plansForAnalytics,
                            start = pStart,
                            end = pEnd
                        )
                        val pPlanPercent = selectedPeriodCategoryPlan.entries.firstOrNull {
                            it.key.equals(cat.name, ignoreCase = true)
                        }?.value ?: cat.percent
                        val basePlan = AnalyticsBudgetCalculator.periodCategoryBudget(
                            periodIncome = pEffectiveIncome,
                            monthlyIncomeFallback = analyticsIncomeForBudget,
                            categoryPercent = pPlanPercent,
                            start = pStart,
                            end = pEnd,
                            periodIncomeIsDefined = periodIncomes.any { it.start == pStart.toString() && it.end == pEnd.toString() } || pCarryover != 0.0
                        )
                        val periodAdjustments = BudgetRedistributionCalculator.netAdjustments(pStart, pEnd, redistributionLedger)
                        val plan = (basePlan + (periodAdjustments[cat.name] ?: 0.0)).coerceAtLeast(0.0)
                        Card(modifier = Modifier.clickable {
                            selectedCategoryDialogRange = pStart.toString() to visibleEnd.toString()
                            selectedCategoryDialogBudget = plan
                            selectedCategory = cat.name
                        }, colors = CardDefaults.cardColors(containerColor = visualPalette.categoryCardSurface)) { Column(Modifier.padding(14.dp)) {
                            Row { Text(cat.name,modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold); Text(money(fact),fontWeight=FontWeight.Bold) }
                            val metrics = AnalyticsBudgetCalculator.metrics(plan, fact)
                            Text("План: ${money(plan)} · "+if(fact>plan) "Превышение: ${money(fact-plan)}" else "Остаток бюджета: ${money(plan-fact)}",style=MaterialTheme.typography.bodySmall,color=if(fact>plan) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
                            Text("Свободный остаток: ${metrics.remainingPercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}% · Повышение бюджета: ${metrics.requiredIncreasePercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}%",style=MaterialTheme.typography.labelSmall,color=if((metrics.remainingPercent ?: 0.0)<0.0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        } }
                    }
                    item { Text("Расходы за отчётный месяц",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold) }
                    item {
                        Text("Месяц расходов", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TextButton(
                                onClick = { analyticsMonth = analyticsMonth.minusMonths(1) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) { Text("‹") }
                            Text(
                                analyticsMonth.format(DateTimeFormatter.ofPattern("LLLL yyyy", Locale("ru", "RU"))),
                                modifier = Modifier.weight(1f),
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center
                            )
                            TextButton(
                                onClick = { if (analyticsMonth < YearMonth.now()) analyticsMonth = analyticsMonth.plusMonths(1) },
                                enabled = analyticsMonth < YearMonth.now(),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) { Text("›") }
                        }
                        val monthTotal = AnalyticsBudgetCalculator.calendarMonthCashExpenseTotal(
                            expenses, analyticsMonth, today
                        )
                        MetricCard("Итого за отчётный месяц",money(monthTotal),Modifier.fillMaxWidth())
                        Text(
                            "Получено за календарный месяц: ${money(expenseCalendarMonthIncomeEstimate.enteredIncome)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "${analyticsMonth.atDay(1).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))} — ${analyticsMonth.atEndOfMonth().format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    item {
                        val currentFrom = analyticsMonth.atDay(1)
                        val currentTo = AnalyticsBudgetCalculator.calendarMonthExpenseEnd(analyticsMonth, today)
                        val monthCashExpenses = AnalyticsBudgetCalculator.calendarMonthCashExpenses(
                            expenses, analyticsMonth, today
                        )
                        val currentTotal = monthCashExpenses.sumOf { it.amount.coerceAtLeast(0.0) }
                        val elapsedDays = if (currentTo.isBefore(currentFrom)) 0L else
                            java.time.temporal.ChronoUnit.DAYS.between(currentFrom, currentTo) + 1L
                        val dailyAverage = if (elapsedDays > 0) currentTotal / elapsedDays else 0.0
                        val topCategory = categories.filterNot { it.name.equals("Перенос средств", true) }.map { cat ->
                            cat.name to monthCashExpenses.filter { it.category == cat.name }.sumOf { it.amount }
                        }.maxByOrNull { it.second }
                        Card(shape = RoundedCornerShape(20.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Динамика расходов", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                                Text("Средний расход в день: " + money(dailyAverage), style = MaterialTheme.typography.bodyMedium)
                                Text("Крупнейшая категория: " +
                                    (topCategory?.takeIf { it.second > 0.0 }?.let { it.first + " · " + money(it.second) } ?: "нет расходов"),
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    item { TextButton(onClick={showMonthCategories=!showMonthCategories; persistUiExpanded(context,"month_categories",showMonthCategories)},modifier=Modifier.fillMaxWidth()) { Text(if(showMonthCategories) "Скрыть категории ▲" else "Показать категории ▼") } }
                    if(showMonthCategories) items(categories.filterNot { it.name.equals("Перенос средств", true) },key={ "month-"+it.name }) { cat ->
                        val monthCashExpenses = AnalyticsBudgetCalculator.calendarMonthCashExpenses(
                            expenses, analyticsMonth, today
                        )
                        val fact=monthCashExpenses
                            .filter { it.category == cat.name }.sumOf { it.amount.coerceAtLeast(0.0) }
                        val plan=analyticsMonthPlanAmounts[cat.name] ?: 0.0
                        Card(modifier = Modifier.clickable {
                            selectedCategoryDialogRange = analyticsMonth.atDay(1).toString() to AnalyticsBudgetCalculator.calendarMonthExpenseEnd(analyticsMonth, today).toString()
                            selectedCategoryDialogBudget = plan
                            selectedCategory = cat.name
                        }, colors = CardDefaults.cardColors(containerColor = visualPalette.categoryCardSurface)) { Column(Modifier.padding(14.dp)) {
                            Row { Text(cat.name,modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold); Text(money(fact),fontWeight=FontWeight.Bold) }
                            LinearProgressIndicator(progress={if(plan>0)(fact/plan).coerceIn(0.0,1.0).toFloat() else 0f},modifier=Modifier.fillMaxWidth().padding(vertical=8.dp),color=if(fact>plan) MaterialTheme.colorScheme.error else visualPalette.positive,trackColor=visualPalette.progressTrack)
                            val metrics = AnalyticsBudgetCalculator.metrics(plan, fact)
                            Text("План: ${money(plan)} · "+if(fact>plan) "Превышение: ${money(fact-plan)}" else "Остаток: ${money(plan-fact)}",style=MaterialTheme.typography.bodySmall,color=if(fact>plan) MaterialTheme.colorScheme.error else visualPalette.positive)
                            Text("Свободный остаток: ${metrics.remainingPercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}% · Повышение бюджета: ${metrics.requiredIncreasePercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}%",style=MaterialTheme.typography.labelSmall,color=if((metrics.remainingPercent ?: 0.0)<0.0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        } }
                    }
                    item { Divider(); Text("Расходы за год",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold) }
                    item {
                        val yearCashTotal = AnalyticsBudgetCalculator.cashExpenseTotalInRange(
                            expenses, LocalDate.of(today.year, 1, 1), today
                        )
                        MetricCard("Всего с начала года",money(yearCashTotal),Modifier.fillMaxWidth())
                    }
                    item { TextButton(onClick={showYearCategories=!showYearCategories; persistUiExpanded(context,"year_categories",showYearCategories)},modifier=Modifier.fillMaxWidth()) { Text(if(showYearCategories) "Скрыть категории ▲" else "Показать категории ▼") } }
                    if(showYearCategories) items(categories.filterNot { it.name.equals("Перенос средств", true) },key={ "year-"+it.name }) { cat ->
                        val yearStart=LocalDate.of(today.year,1,1)
                        val fact=AnalyticsBudgetCalculator.cashExpensesInRange(expenses, yearStart, today)
                            .filter { it.category == cat.name }.sumOf { it.amount }
                        val plan=plannedForPeriod(income,cat.percent,yearStart.toString(),today.toString())
                        Card(modifier = Modifier.clickable {
                            selectedCategoryDialogRange = yearStart.toString() to today.toString()
                            selectedCategoryDialogBudget = plan
                            selectedCategory = cat.name
                        }, colors = CardDefaults.cardColors(containerColor = visualPalette.categoryCardSurface)) { Column(Modifier.padding(14.dp)) {
                            Row { Text(cat.name,modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold); Text(money(fact),fontWeight=FontWeight.Bold) }
                            Text("План: ${money(plan)} · "+if(fact>plan) "Превышение: ${money(fact-plan)}" else "Остаток: ${money(plan-fact)}",style=MaterialTheme.typography.bodySmall,color=if(fact>plan) MaterialTheme.colorScheme.error else visualPalette.positive)
                            val metrics = AnalyticsBudgetCalculator.metrics(plan, fact)
                            Text(
                                "Свободный остаток: ${metrics.remainingPercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}% · Повышение бюджета: ${metrics.requiredIncreasePercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = if ((metrics.remainingPercent ?: 0.0) < 0.0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } }
                    }
                                        item { Row(verticalAlignment=Alignment.CenterVertically) { if(showSavingsInfo) Text("Цель накоплений: ${savingsGoal.toInt()}% от дохода — ${money(displayedMonthlyIncome*savingsGoal/100)}",style=MaterialTheme.typography.bodyLarge,modifier=Modifier.weight(1f)); TextButton(onClick={showSavingsInfo=!showSavingsInfo; persistUiExpanded(context,"savings_info",showSavingsInfo)}) { Text(if(showSavingsInfo) "Скрыть" else "Показать") } } }
                }
                2 -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding)) {
                    ChartsScreen(
                        expenses = expenses,
                        categories = categories,
                        month = analyticsMonth,
                        onMonthChange = { analyticsMonth = it },
                        periodType = chartsPeriodType,
                        onPeriodTypeChange = { chartsPeriodType = it },
                        firstPeriodStartDay = firstPeriodStartDay,
                        firstPeriodEndDay = firstPeriodEndDay,
                        selectedPeriodBreakdownCategoryNames = selectedPeriodBreakdownCategoryNames,
                        onSelectedPeriodBreakdownCategoryNamesChange = { selectedPeriodBreakdownCategoryNames = it },
                        showPeriodBreakdownPicker = showPeriodBreakdownPicker,
                        onShowPeriodBreakdownPickerChange = { showPeriodBreakdownPicker = it; persistUiExpanded(context, "chart_period_breakdown_picker", it) },
                        showPeriodBreakdown = showPeriodBreakdown,
                        onShowPeriodBreakdownChange = { showPeriodBreakdown = it; persistUiExpanded(context, "chart_period_breakdown", it) },
                        selectedMonthBreakdownCategoryNames = selectedMonthBreakdownCategoryNames,
                        onSelectedMonthBreakdownCategoryNamesChange = { selectedMonthBreakdownCategoryNames = it },
                        showMonthBreakdownPicker = showMonthBreakdownPicker,
                        onShowMonthBreakdownPickerChange = { showMonthBreakdownPicker = it; persistUiExpanded(context, "chart_month_breakdown_picker", it) },
                        showPie = showPieChart,
                        onShowPieChange = { showPieChart = it; persistUiExpanded(context, "chart_pie", it) },
                        annualYear = annualChartYear,
                        onAnnualYearChange = { annualChartYear = it },
                        selectedAnnualCategoryNames = selectedAnnualChartCategoryNames,
                        onSelectedAnnualCategoryNamesChange = { selectedAnnualChartCategoryNames = it },
                        selectedAnnualBreakdownCategoryNames = selectedAnnualBreakdownCategoryNames,
                        onSelectedAnnualBreakdownCategoryNamesChange = { selectedAnnualBreakdownCategoryNames = it },
                        showAnnualBreakdownPicker = showAnnualBreakdownPicker,
                        onShowAnnualBreakdownPickerChange = { showAnnualBreakdownPicker = it; persistUiExpanded(context, "chart_annual_breakdown_picker", it) },
                        showAnnualBreakdown = showAnnualBreakdown,
                        onShowAnnualBreakdownChange = { showAnnualBreakdown = it; persistUiExpanded(context, "chart_annual_breakdown", it) },
                        showAnnualCategoryCharts = showAnnualCategoryCharts,
                        onShowAnnualCategoryChartsChange = { showAnnualCategoryCharts = it; persistUiExpanded(context, "annual_category_charts", it) }
                    )
                }
                3 -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding)) {
                    FlexiblePeriodsScreen(
                        periods=flexiblePeriods,
                        onPeriodsChange={ updated ->
                            val normalized = runCatching { FlexiblePeriodRules.validateSequence(updated) }
                                .getOrElse { error ->
                                    Toast.makeText(
                                        context,
                                        error.message ?: "Не удалось проверить гибкие периоды.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    return@FlexiblePeriodsScreen
                                }
                            flexiblePeriods = normalized
                            val writeVersion = ++flexiblePeriodWriteVersion
                            screenDataScope.launch {
                                flexiblePeriodWriteMutex.withLock {
                                    runCatching {
                                        flexiblePeriodWriteDataSource.save(normalized)
                                    }.onFailure { error ->
                                        if (writeVersion == flexiblePeriodWriteVersion) {
                                            flexiblePeriods = withContext(Dispatchers.IO) {
                                                screenDataSource.load().flexiblePeriods
                                            }
                                        }
                                        Toast.makeText(
                                            context,
                                            error.message ?: "Не удалось сохранить гибкие периоды.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                        },
                        expenses=expenses,
                        incomeEntries=incomeEntries,
                        categories=categories,
                        monthlyIncome=income,
                        recurringPayments=recurringPayments,
                        firstPeriodStartDay=firstPeriodStartDay,
                        firstPeriodEndDay=firstPeriodEndDay
                    )
                }
                5 -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding)) {
                    RecurringPaymentsScreen(
                    payments = recurringPayments,
                    categories = categories,
                    onAdd = { payment ->
                        saveRecurringPaymentTemplates(recurringPayments + payment)
                        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                    onUpdate = { payment ->
                        saveRecurringPaymentTemplates(
                            recurringPayments.map { if (it.id == payment.id) payment else it }
                        )
                    },
                    onToggle = { payment ->
                        saveRecurringPaymentTemplates(
                            recurringPayments.map {
                                if (it.id == payment.id) it.copy(active = !it.active) else it
                            }
                        )
                    },
                    onDelete = { payment ->
                        saveRecurringPaymentTemplates(recurringPayments.filterNot { it.id == payment.id })
                    },
                    onConfirm = { payment, paymentMonth, allowEarly ->
                        screenDataScope.launch {
                            recurringPaymentWriteMutex.withLock {
                                runCatching {
                                    recurringPaymentWriteDataSource.confirm(
                                        paymentId = payment.id,
                                        month = paymentMonth,
                                        expenseId = System.currentTimeMillis(),
                                        today = LocalDate.now(),
                                        allowEarly = allowEarly
                                    )
                                }.onSuccess { result ->
                                    if (result != null) {
                                        expenses = (
                                            expenses.filterNot { it.id == result.recordedExpense.id } +
                                                result.recordedExpense
                                            ).sortedByDescending { it.date }
                                        recurringPayments = recurringPayments.map {
                                            if (it.id == result.payment.id) result.payment else it
                                        }
                                        canUndo = actionUndoDataSource.hasUndo()
                                        if (allowEarly) {
                                            val message = if (result.createdExpense == null) {
                                                "Ранее внесённый расход найден. Платёж отмечен оплаченным без повторного списания."
                                            } else {
                                                "Досрочная оплата внесена в расходы сегодняшним числом."
                                            }
                                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                        }
                                        result.backupWarning?.let { warning ->
                                            Toast.makeText(
                                                context,
                                                "Платёж подтверждён, но резервная копия не обновлена: $warning",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }.onFailure { error ->
                                    Toast.makeText(
                                        context,
                                        error.message ?: "Не удалось подтвердить регулярный платёж.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                    )
                }
                else -> LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding).padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    item { Text("История операций",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold) }
                    item {
                        BankNotificationHistorySection(
                            repository = notificationQueueRepository,
                            items = bankQueueItems,
                            categories = categories.map { it.name },
                            expanded = showHistoryBankImports,
                            importingIds = bankImportingIds,
                            onExpandedChange = {
                                showHistoryBankImports = it
                                persistUiExpanded(context, "history_bank_imports", it)
                            },
                            isRefreshing = bankReparsing,
                            onRefresh = { reparseLegacyBankNotifications() },
                            onImport = { item -> importBankNotification(item) },
                            onConfirmInternalTransfer = { item -> confirmInternalBankTransfer(item) },
                            onChanged = { refreshBankImportStatus() }
                        )
                    }
                    item { Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("Фильтры операций",fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f))
                        TextButton(onClick={showHistoryFilters=!showHistoryFilters; persistUiExpanded(context,"history_filters",showHistoryFilters)}) { Text(if(showHistoryFilters) "Скрыть ▲" else "Показать ▼") }
                    } }
                    if(showHistoryFilters) item {
                        var expandedCategory by rememberSaveable { mutableStateOf(false) }
                        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(value=historyQuery,onValueChange={historyQuery=it},modifier=Modifier.fillMaxWidth(),label={Text("Поиск по названию или категории")},singleLine=true,leadingIcon={Icon(Icons.Outlined.Search, contentDescription = null)}, colors = themedDialogOutlinedTextFieldColors())
                            ExposedDropdownMenuBox(expanded=expandedCategory,onExpandedChange={expandedCategory=it}) {
                                OutlinedTextField(value=historyCategoryFilter,onValueChange={},readOnly=true,modifier=Modifier.menuAnchor().fillMaxWidth(),label={Text("Категория")},trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expandedCategory)}, colors = themedDialogOutlinedTextFieldColors())
                                ExposedDropdownMenu(expanded=expandedCategory,onDismissRequest={expandedCategory=false}) {
                                    (listOf("Все категории")+categories.map { it.name }).distinct().forEach { option ->
                                        DropdownMenuItem(text={Text(option)},onClick={historyCategoryFilter=option;expandedCategory=false})
                                    }
                                }
                            }
                            val historyMonths = listOf("Все месяцы") + (1..12).map { it.toString().padStart(2,'0') }
                            val historyDays = listOf("Все числа") + (1..31).map { it.toString().padStart(2,'0') }
                            Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
                                var expandedYear by rememberSaveable { mutableStateOf(false) }
                                ExposedDropdownMenuBox(expanded=expandedYear,onExpandedChange={expandedYear=it},modifier=Modifier.weight(1f)) {
                                    OutlinedTextField(value=historyYearFilter,onValueChange={},readOnly=true,modifier=Modifier.menuAnchor().fillMaxWidth(),label={Text("Год")},trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expandedYear)},singleLine=true, colors = themedDialogOutlinedTextFieldColors())
                                    ExposedDropdownMenu(expanded=expandedYear,onDismissRequest={expandedYear=false}) {
                                        (listOf("Все годы")+historyYears).forEach { option -> DropdownMenuItem(text={Text(option)},onClick={historyYearFilter=option;expandedYear=false}) }
                                    }
                                }
                                var expandedMonth by rememberSaveable { mutableStateOf(false) }
                                ExposedDropdownMenuBox(expanded=expandedMonth,onExpandedChange={expandedMonth=it},modifier=Modifier.weight(1f)) {
                                    OutlinedTextField(value=historyMonthNumberFilter,onValueChange={},readOnly=true,modifier=Modifier.menuAnchor().fillMaxWidth(),label={Text("Месяц")},trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expandedMonth)},singleLine=true, colors = themedDialogOutlinedTextFieldColors())
                                    ExposedDropdownMenu(expanded=expandedMonth,onDismissRequest={expandedMonth=false}) {
                                        historyMonths.forEach { option ->
                                            val label=if(option=="Все месяцы") option else runCatching { java.time.Month.of(option.toInt()).getDisplayName(java.time.format.TextStyle.FULL,Locale("ru","RU")).replaceFirstChar { it.uppercase(Locale("ru","RU")) } }.getOrDefault(option)
                                            DropdownMenuItem(text={Text(label)},onClick={historyMonthNumberFilter=option;expandedMonth=false})
                                        }
                                    }
                                }
                                var expandedDay by rememberSaveable { mutableStateOf(false) }
                                ExposedDropdownMenuBox(expanded=expandedDay,onExpandedChange={expandedDay=it},modifier=Modifier.weight(0.8f)) {
                                    OutlinedTextField(value=historyDayFilter,onValueChange={},readOnly=true,modifier=Modifier.menuAnchor().fillMaxWidth(),label={Text("Число")},trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expandedDay)},singleLine=true, colors = themedDialogOutlinedTextFieldColors())
                                    ExposedDropdownMenu(expanded=expandedDay,onDismissRequest={expandedDay=false}) {
                                        historyDays.forEach { option -> DropdownMenuItem(text={Text(option)},onClick={historyDayFilter=option;expandedDay=false}) }
                                    }
                                }
                            }
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(value=historyFromDate,onValueChange={historyFromDate=it.filter(Char::isDigit).take(8)},modifier=Modifier.weight(1f),label={Text("С даты")},placeholder={Text("ДД.ММ.ГГГГ")},visualTransformation=DateDigitsVisualTransformation,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
                                OutlinedTextField(value=historyToDate,onValueChange={historyToDate=it.filter(Char::isDigit).take(8)},modifier=Modifier.weight(1f),label={Text("По дату")},placeholder={Text("ДД.ММ.ГГГГ")},visualTransformation=DateDigitsVisualTransformation,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
                            }
                            TextButton(onClick={historyQuery="";historyCategoryFilter="Все категории";historyYearFilter="Все годы";historyMonthNumberFilter="Все месяцы";historyDayFilter="Все числа";historyFromDate="";historyToDate="";amountLimit=expenses.maxOfOrNull { it.amount }?.toFloat()?.coerceAtLeast(100000f) ?: 100000f},modifier=Modifier.align(Alignment.End)) { Text("Сбросить фильтры") }
                        }
                    }
                    item {
                        var expandedSort by remember { mutableStateOf(false) }
                        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            ExposedDropdownMenuBox(expanded=expandedSort,onExpandedChange={expandedSort=it}) {
                                OutlinedTextField(value="Сортировка: $historySort",onValueChange={},readOnly=true,modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expandedSort)}, colors = themedDialogOutlinedTextFieldColors())
                                ExposedDropdownMenu(expanded=expandedSort,onDismissRequest={expandedSort=false}) {
                                    listOf("Название","Дата","Категория","Сумма").forEach { option -> DropdownMenuItem(text={Text(option)},onClick={historySort=option;expandedSort=false}) }
                                }
                            }
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Text("Порядок",modifier=Modifier.weight(1f))
                                TextButton(onClick={historyAscending=!historyAscending}) { Text(if(historyAscending) "По возрастанию ↑" else "По убыванию ↓") }
                            }
                            Text("Показывать операции до ${money(amountLimit.toDouble())}",style=MaterialTheme.typography.bodySmall)
                            Slider(value=amountLimit,onValueChange={amountLimit=it},valueRange=0f..(expenses.maxOfOrNull { it.amount }?.toFloat()?.coerceAtLeast(100000f) ?: 100000f))
                        }
                    }
                    if(filteredExpenses.isEmpty()) item {
                        Text(if(expenses.isEmpty()) "Пока нет расходов. Нажми +, чтобы добавить первую операцию." else "По заданным условиям операций не найдено.",color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if(filteredExpenses.isNotEmpty()) item {
                        Card(colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceVariant.copy(alpha=0.55f))) {
                            Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                                Text("Найдено: ${filteredExpenses.size}",modifier=Modifier.weight(1f),style=MaterialTheme.typography.labelLarge)
                                Text("Итого: ${money(historySelection.totalAmount)}",fontWeight=FontWeight.Bold,style=MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    items(sortedExpenses,key={it.id}) { e -> Card(onClick={ selectedExpense=e },shape=RoundedCornerShape(16.dp)) { Row(Modifier.fillMaxWidth().padding(14.dp),verticalAlignment=Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text(e.title,fontWeight=FontWeight.SemiBold); Text("${e.category} · ${e.date}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }; Text("−${money(e.amount)}",fontWeight=FontWeight.Bold,color=MaterialTheme.colorScheme.error) } } }
                }
            }
        }
    }
    // Modal overlays are emitted after Scaffold's theme scope. Re-enter the app theme
    // so LocalThunBudgetDarkTheme and MaterialTheme colors are available inside Dialog windows.
    ThunBudgetTheme(
        colorScheme = appColors,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(10.dp), small = RoundedCornerShape(14.dp),
            medium = RoundedCornerShape(20.dp), large = RoundedCornerShape(26.dp),
            extraLarge = RoundedCornerShape(30.dp)
        )
    ) {
    voiceDraft?.let { draft ->
        var voiceDate by remember(draft.date) { mutableStateOf(voiceDateDigits(draft.date)) }
        var voiceTitle by remember(draft) { mutableStateOf(draft.title) }
        var voiceCategory by remember(draft) { mutableStateOf(draft.category) }
        var voiceCategoryExpanded by remember(draft) { mutableStateOf(false) }
        val hasSelectedExpense = voiceEditCandidates.any { it.id == voiceSelectedExpenseId }
        val selectedVoiceIncomeEntry = voiceIncomeEditCandidates.firstOrNull {
            it.id == voiceSelectedIncomeEntryId
        }
        val hasSelectedIncomeEntry = selectedVoiceIncomeEntry != null
        val voiceAmountValid = voiceAmount.replace(',', '.').toDoubleOrNull()
            ?.let { it.isFinite() && it > 0.0 } == true
        val voiceDateValid = parseUserDate(voiceDate) != null
        val voiceIncomeDateValid = selectedVoiceIncomeEntry?.let {
            VoiceIncomeEditRules.isDateWithinPeriod(it, voiceDate)
        } == true
        val voiceTitleValid = voiceTitle.trim().isNotBlank()
        val voiceCategoryValid = draft.isIncome || draft.isIncomeEdit ||
            categories.any { it.name.equals(voiceCategory, ignoreCase = true) }
        val canConfirmVoiceDraft = when {
            draft.isCategoryRename || draft.isCategoryAdd || draft.isCategoryEdit -> true
            draft.isDelete -> hasSelectedExpense
            else -> voiceAmountValid && voiceDateValid &&
                (!draft.isEdit || hasSelectedExpense) &&
                (!draft.isIncomeEntryEdit || (hasSelectedIncomeEntry && voiceIncomeDateValid)) &&
                voiceTitleValid && voiceCategoryValid
        }
        AppAlertDialog(
                onDismissRequest={voiceDraft=null},
            title={Text(when { draft.isCategoryRename -> "Проверь переименование категории"; draft.isCategoryAdd -> "Проверь новую категорию"; draft.isCategoryEdit -> "Проверь изменение категории"; draft.isIncomeEdit -> "Проверь изменение дохода"; draft.isDelete -> "Подтверди удаление операции"; draft.isEdit -> "Проверь изменение операции"; draft.isIncome -> "Проверь распознанный доход"; else -> "Проверь распознанный расход" })},
            text={Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                if (draft.isCategoryRename) {
                    Text("Категория: «${draft.category}» → «${draft.title}»",fontWeight=FontWeight.Bold)
                } else if (draft.isCategoryAdd || draft.isCategoryEdit) {
                    Text("${draft.category}: ${draft.amount.toInt()}%",fontWeight=FontWeight.Bold)                } else {
                    Text("Распознано: ${draft.sourcePhrase}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                     draft.recognitionConfidence?.let { confidence ->
                         if (confidence < 0.60f) {
                             Text(
                                 "Низкая уверенность распознавания (${(confidence * 100).toInt()}%). Особенно внимательно проверь сумму.",
                                 style = MaterialTheme.typography.bodySmall,
                                 color = MaterialTheme.colorScheme.error
                             )
                         }
                     }
                     if (draft.lowConfidenceAmountToken) {
                         Text(
                             "Низкая уверенность в распознавании числового фрагмента. Проверь сумму вручную.",
                             style = MaterialTheme.typography.bodySmall,
                             color = MaterialTheme.colorScheme.error
                         )
                     }
                     val amountAlternatives = draft.recognizedAmountAlternatives.distinct()
                     if (amountAlternatives.isNotEmpty()) {
                         Text(
                             "Другие варианты суммы от распознавателя:",
                             style = MaterialTheme.typography.bodySmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant
                         )
                         amountAlternatives.forEach { alternativeAmount ->
                             TextButton(
                                 onClick = {
                                     voiceAmount = alternativeAmount.toLong()
                                         .takeIf { it.toDouble() == alternativeAmount }?.toString()
                                         ?: alternativeAmount.toString()
                                 }
                             ) {
                                 Text(money(alternativeAmount))
                             }
                         }
                     }
                    if (draft.isIncomeEntryEdit) {
                        val selectedIncome = voiceIncomeEditCandidates.firstOrNull {
                            it.id == voiceSelectedIncomeEntryId
                        }
                        ExposedDropdownMenuBox(
                            expanded = voiceIncomeEditExpanded,
                            onExpandedChange = { voiceIncomeEditExpanded = it }
                        ) {
                            OutlinedTextField(
                                value = selectedIncome?.let {
                                    "${it.title} · ${it.date} · ${money(it.amount)}"
                                } ?: "Запись не выбрана",
                                onValueChange = {},
                                readOnly = true,
                                modifier = Modifier.menuAnchor().fillMaxWidth(),
                                label = { Text("Какую запись дохода изменить") },
                                trailingIcon = {
                                    ExposedDropdownMenuDefaults.TrailingIcon(voiceIncomeEditExpanded)
                                },
                                colors = themedDialogOutlinedTextFieldColors()
                            )
                            ExposedDropdownMenu(
                                expanded = voiceIncomeEditExpanded,
                                onDismissRequest = { voiceIncomeEditExpanded = false }
                            ) {
                                voiceIncomeEditCandidates.forEach { candidate ->
                                    val kind = when {
                                        candidate.isAdditional -> " · разовое поступление"
                                        candidate.isLegacyAggregate -> " · сводная запись"
                                        else -> ""
                                    }
                                    DropdownMenuItem(
                                        text = {
                                            Text("${candidate.title} · ${candidate.date} · ${money(candidate.amount)}$kind")
                                        },
                                        onClick = {
                                            voiceSelectedIncomeEntryId = candidate.id
                                            voiceIncomeEditExpanded = false
                                            voiceTitle = candidate.title
                                            voiceAmount = candidate.amount.toLong()
                                                .takeIf { it.toDouble() == candidate.amount }?.toString()
                                                ?: candidate.amount.toString()
                                            voiceDate = voiceDateDigits(candidate.date)
                                        }
                                    )
                                }
                            }
                        }
                        selectedIncome?.let { entry ->
                            Text(
                                "Дата должна оставаться внутри периода ${entry.periodStart} — ${entry.periodEnd}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (draft.isEdit) {
                        val candidates = voiceEditCandidates
                        val selected = candidates.firstOrNull { it.id == voiceSelectedExpenseId }
                        ExposedDropdownMenuBox(expanded=voiceEditExpanded,onExpandedChange={voiceEditExpanded=it}) {
                            OutlinedTextField(
                                value=selected?.let { "${it.title} · ${it.date} · ${money(it.amount)}" } ?: "Операция не выбрана",
                                onValueChange={},readOnly=true,modifier=Modifier.menuAnchor().fillMaxWidth(),
                                label={Text(if (draft.isDelete) "Какую операцию удалить" else "Какую операцию изменить")},trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(voiceEditExpanded)}
                            , colors = themedDialogOutlinedTextFieldColors())
                            ExposedDropdownMenu(expanded=voiceEditExpanded,onDismissRequest={voiceEditExpanded=false}) {
                                candidates.forEach { candidate ->
                                    DropdownMenuItem(
                                        text={Text("${candidate.title} · ${candidate.date} · ${money(candidate.amount)}")},
                                        onClick={
                                            voiceSelectedExpenseId = candidate.id
                                            voiceEditExpanded = false
                                            voiceAmount = candidate.amount.toLong()
                                                .takeIf { it.toDouble() == candidate.amount }?.toString()
                                                ?: candidate.amount.toString()
                                            voiceDate = voiceDateDigits(candidate.date)
                                            voiceTitle = candidate.title
                                            voiceCategory = candidate.category
                                        }
                                    )
                                }
                            }
                        }
                        Text("Текущая сумма: ${selected?.let { money(it.amount) } ?: "не выбрана"}",style=MaterialTheme.typography.bodySmall)
                    }
                    if (!draft.isDelete &&
                        !draft.isCategoryRename && !draft.isCategoryAdd &&
                        !draft.isCategoryEdit &&
                        (!draft.isIncomeEdit || draft.isIncomeEntryEdit)
                    ) {
                        OutlinedTextField(
                            value = voiceTitle,
                            onValueChange = { voiceTitle = it },
                            label = {
                                Text(if (draft.isIncome || draft.isIncomeEdit) "Название дохода" else "Название / организация")
                            },
                            singleLine = true,
                            colors = themedDialogOutlinedTextFieldColors()
                        )
                        if (!draft.isIncome && !draft.isIncomeEdit) {
                            ExposedDropdownMenuBox(
                                expanded = voiceCategoryExpanded,
                                onExpandedChange = { voiceCategoryExpanded = it }
                            ) {
                                OutlinedTextField(
                                    value = voiceCategory,
                                    onValueChange = {},
                                    readOnly = true,
                                    modifier = Modifier.menuAnchor().fillMaxWidth(),
                                    label = { Text("Категория") },
                                    trailingIcon = {
                                        ExposedDropdownMenuDefaults.TrailingIcon(voiceCategoryExpanded)
                                    },
                                    colors = themedDialogOutlinedTextFieldColors()
                                )
                                ExposedDropdownMenu(
                                    expanded = voiceCategoryExpanded,
                                    onDismissRequest = { voiceCategoryExpanded = false }
                                ) {
                                    categories.forEach { category ->
                                        DropdownMenuItem(
                                            text = { Text(category.name) },
                                            onClick = {
                                                voiceCategory = category.name
                                                voiceCategoryExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (!draft.isDelete) OutlinedTextField(
                        value=voiceAmount,
                        onValueChange={ voiceAmount=it },
                        label={Text("Сумма, ₽")},
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),
                        singleLine=true
                    , colors = themedDialogOutlinedTextFieldColors())
                    if (!draft.isDelete) OutlinedTextField(
                        value=voiceDate,
                        onValueChange={voiceDate=it.filter(Char::isDigit).take(8)},
                        label={Text("Дата операции (ДД.ММ.ГГГГ)")},
                        placeholder={Text("ДД.ММ.ГГГГ")},
                        visualTransformation=DateDigitsVisualTransformation,
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
                        singleLine=true
                    , colors = themedDialogOutlinedTextFieldColors())
                    if (draft.isIncomeEdit) {
                        Text(
                            if (draft.isIncomeEntryEdit) {
                                "Можно изменить название, сумму и дату выбранной записи."
                            } else {
                                "Отдельных записей дохода для выбора нет. Будет изменена сумма основного дохода за период."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (!draft.isCategoryRename && !draft.isCategoryAdd &&
                        !draft.isCategoryEdit && !draft.isDelete
                    ) {
                        Text(
                            "Проверь и при необходимости исправь название, категорию, сумму и дату.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("Если распознавание пропустило слово «тысяч», исправь сумму здесь. Неверную сумму не сохраняй.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("Проверь данные перед сохранением.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }},
            confirmButton={Button(
                enabled = canConfirmVoiceDraft,
                onClick={
                val confirmedAmount = voiceAmount.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                val confirmedDate = parseUserDate(voiceDate)?.toString() ?: draft.date
                when {
                    draft.isCategoryRename -> {
                        val oldName = draft.category
                        val newName = draft.title.trim()
                        if (newName.isNotBlank() && categories.none { it.name.equals(newName, true) }) {
                            val updated = categories.map {
                                if (it.name == oldName) it.copy(name = newName) else it
                            }
                            launchCategoryWrite(
                                updated = updated,
                                renamedNames = mapOf(oldName to newName),
                                onSuccess = {
                                    voiceMessage = "Категория «$oldName» переименована в «$newName»."
                                }
                            )
                        } else {
                            voiceMessage = "Новое название пустое или такая категория уже существует."
                        }
                    }
                    draft.isIncomeEntryEdit -> {
                        val amount = confirmedAmount ?: return@Button
                        val target = incomeEntries.firstOrNull { it.id == voiceSelectedIncomeEntryId }
                            ?: run {
                                voiceMessage = "Выбранная запись дохода больше не найдена. Повтори команду."
                                return@Button
                            }
                        val updatedEntry = VoiceIncomeEditRules.updateEntry(
                            entry = target,
                            title = voiceTitle,
                            amount = amount,
                            dateDigits = voiceDate
                        )
                        if (updatedEntry == null) {
                            voiceMessage = "Не удалось изменить доход. Проверь название, сумму и дату внутри отчётного периода."
                        } else {
                            launchIncomeWrite(
                                operation = { it.update(updatedEntry) },
                                onSuccess = {
                                    voiceMessage = "Доход «${target.title}» обновлён: «${updatedEntry.title}», ${money(updatedEntry.amount)}, дата ${updatedEntry.date}."
                                }
                            )
                        }
                    }
                    draft.isIncomeEdit -> {
                        val amount = confirmedAmount ?: return@Button
                        val latestEntry = incomeEntries.filter {
                            it.periodStart == periodStart && it.periodEnd == periodEnd &&
                                !it.isCarryover && !it.isAdditional
                        }.maxByOrNull { it.date }
                        if (latestEntry != null) {
                            launchIncomeWrite(
                                operation = { it.update(latestEntry.copy(amount = amount)) },
                                onSuccess = { voiceMessage = "Последняя запись дохода «${latestEntry.title}» изменена на ${money(amount)}." }
                            )
                        } else {
                            launchIncomeWrite(
                                operation = { it.setPeriodTotal(periodStart, periodEnd, amount) },
                                onSuccess = { voiceMessage = "Общая сумма дохода за период установлена: ${money(amount)}." }
                            )
                        }
                    }
                    draft.isDelete -> {
                        val targetId = voiceSelectedExpenseId ?: return@Button
                        val target = expenses.firstOrNull { it.id == targetId } ?: return@Button
                        prepareLegacyUndoSnapshotIfNeeded()
                        saveExpenseCollection(expenses.filterNot { it.id == targetId })
                        voiceMessage = "Операция «${target.title}» от ${target.date} на ${money(target.amount)} удалена."
                    }
                    draft.isEdit -> {
                        val amount = confirmedAmount ?: return@Button
                        prepareLegacyUndoSnapshotIfNeeded()
                        val targetId = voiceSelectedExpenseId ?: return@Button
                        val target = expenses.firstOrNull { it.id == targetId } ?: return@Button
                        val confirmedTitle = voiceTitle.trim()
                        val confirmedCategory = voiceCategory
                        saveExpenseCollection(
                            expenses.map {
                                if (it.id == targetId) {
                                    it.copy(
                                        title = confirmedTitle,
                                        category = confirmedCategory,
                                        amount = amount,
                                        date = confirmedDate
                                    )
                                } else it
                            }.sortedByDescending { it.date }
                        )
                        voiceMessage = "Операция обновлена: «${target.title}» → «$confirmedTitle», категория «${target.category}» → «$confirmedCategory», сумма ${money(target.amount)} → ${money(amount)}, дата ${target.date} → $confirmedDate."
                    }
                    draft.isCategoryAdd -> {
                        if (categories.none { it.name.equals(draft.category,true) } &&
                            categories.sumOf { it.percent } + draft.amount <= 100.0
                        ) {
                            launchCategoryWrite(categories + BudgetCategory(draft.category,draft.amount))
                        } else {
                            voiceMessage = "Категория уже существует или сумма долей превысит 100%."
                        }
                    }
                    draft.isCategoryEdit -> {
                        val old = categories.firstOrNull { it.name.equals(draft.category,true) }
                        if (old != null &&
                            categories.filterNot { it.name==old.name }.sumOf { it.percent } + draft.amount <= 100.0
                        ) {
                            launchCategoryWrite(
                                categories.map { if (it.name==old.name) it.copy(percent=draft.amount) else it }
                            )
                        } else {
                            voiceMessage = "Не удалось изменить долю: проверь категорию и сумму процентов (не более 100%)."
                        }
                    }
                    draft.isIncome -> {
                        val amount = confirmedAmount ?: return@Button
                        val incomeDate = LocalDate.parse(confirmedDate)
                        val incomePeriod = ReportingPeriodCalculator.periodFor(
                            incomeDate, firstPeriodStartDay, firstPeriodEndDay
                        )
                        launchIncomeWrite(
                            operation = {
                                it.add(
                                    voiceTitle.trim().ifBlank { draft.title }, amount, confirmedDate,
                                    incomePeriod.start.toString(), incomePeriod.end.toString(),
                                    isAdditional = true
                                )
                            },
                            onSuccess = {
                                voiceMessage = "Дополнительный доход ${money(amount)} сохранён за отчётный период. Доступный бюджет с учётом поступления: ${money(effectivePeriodIncome + amount)}."
                            }
                        )
                    }
                    else -> {
                        val amount = confirmedAmount ?: return@Button
                        prepareLegacyUndoSnapshotIfNeeded()
                        val confirmedTitle = voiceTitle.trim()
                        val confirmedCategory = voiceCategory
                        val updated=(listOf(Expense(System.currentTimeMillis(),confirmedTitle,confirmedCategory,amount,confirmedDate))+expenses).sortedByDescending { it.date }
                        saveExpenseCollection(updated)
                        val cap = overviewCategoryBudget(confirmedCategory)
                        val spent=updated.filter { it.category==confirmedCategory && it.date>=periodStart && it.date<=periodEnd }.sumOf { it.amount }
                        voiceMessage = "Расход «$confirmedTitle» на ${money(amount)} в категории «$confirmedCategory» сохранён."
                        if(spent>cap) OverspendNotifier.notify(context,"Превышение бюджета","Категория «$confirmedCategory»: превышение ${money(spent-cap)} за выбранный период.")
                    }
                }
                voiceDraft=null
            }) { Text(when { draft.isDelete -> "Удалить операцию"; draft.isCategoryRename -> "Переименовать категорию"; draft.isCategoryAdd -> "Добавить категорию"; draft.isCategoryEdit -> "Изменить долю"; draft.isIncomeEntryEdit -> "Сохранить доход"; draft.isIncomeEdit -> "Изменить доход"; draft.isEdit -> "Сохранить изменения"; draft.isIncome -> "Сохранить доход"; else -> "Сохранить расход" }) }},
            dismissButton={TextButton(onClick={voiceDraft=null}) { Text("Отмена") }}
        )
    }
    voiceMessage?.let { message ->
        AppAlertDialog(
                onDismissRequest = { voiceMessage = null },
            title = { Text("Помощник ThunBudget") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(message)
                    if (assistantChartData.isNotEmpty()) {
                        Text(assistantChartTitle, fontWeight = FontWeight.SemiBold)
                        val maxValue = assistantChartData.maxOfOrNull { it.second }?.coerceAtLeast(1.0) ?: 1.0
                        assistantChartData.forEach { (label, value) ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                    Text(money(value), style = MaterialTheme.typography.labelSmall)
                                }
                                LinearProgressIndicator(progress = { (value / maxValue).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    if (offlineRussianDownloadAvailable &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ) {
                        TextButton(onClick = {
                            runCatching {
                                offlineSpeechRecognizer?.triggerModelDownload(
                                    createOfflineSpeechRecognizerIntent()
                                ) ?: error("Локальный распознаватель недоступен.")
                            }.onSuccess {
                                offlineRussianDownloadAvailable = false
                                voiceMessage = "Системный запрос загрузки русского офлайн-пакета отправлен. Подтверди системный запрос, если он появится. После загрузки снова нажми микрофон."
                            }.onFailure {
                                voiceMessage = "Не удалось запросить загрузку офлайн-пакета: ${it.message ?: "ошибка системной службы"}"
                            }
                        }) { Text("Загрузить офлайн-язык") }
                    }
                    Row {
                        Button(onClick = {
                            if (ttsReady) speechOutput.speak(assistantSpeechText(message), TextToSpeech.QUEUE_FLUSH, null, "thunbudget_assistant_manual")
                        }, enabled = ttsReady) { Text("Повторить голосом") }
                        TextButton(onClick = { voiceMessage = null; assistantChartData = emptyList() }) { Text("Понятно") }
                    }
                }
            }
        )
    }
    if (showDynamicAllocationDialog) {
        DynamicAllocationDialog(
            categories = categories,
            expenses = expenses,
            periodStart = periodStart,
            periodEnd = periodEnd,
            firstPeriodStartDay = firstPeriodStartDay,
            firstPeriodEndDay = firstPeriodEndDay,
            periodIncomeByRange = periodIncomes.associate { (it.start to it.end) to (it.amount + AnalyticsBudgetCalculator.carryoverBefore(it.start, periodIncomes, expenses, firstPeriodStartDay, firstPeriodEndDay)) },
            fallbackPeriodIncome = if (effectivePeriodIncome > 0.0) effectivePeriodIncome else income / 2.0,
            onDismiss = { showDynamicAllocationDialog = false },
            onSave = { updated ->
                launchCategoryWrite(
                    updated = updated,
                    manualAllocationBaseline = categories,
                    onSuccess = { showDynamicAllocationDialog = false }
                )
            }
        )
    }
    selectedCommitmentCategory?.let { categoryName ->
        val commitmentDetails = categoryCommitmentDetails(
            unpaidPayments = unpaidRecurringPayments,
            expenses = expenses,
            category = categoryName,
            periodStart = overviewPeriodStart,
            periodEnd = overviewPeriodEnd,
            today = today
        )
        val categoryActualSpent = expenses.asSequence().filter {
            it.category.equals(categoryName, ignoreCase = true) &&
                it.date >= periodStart && it.date <= periodEnd &&
                it.date <= today.toString()
        }.sumOf { it.amount }
        val categoryReservedAmount = RecurringPaymentCalculator.futurePlannedAmountInCategory(
            unpaidPayments = unpaidRecurringPayments,
            expenses = expenses,
            category = categoryName,
            periodStart = overviewPeriodStart,
            periodEnd = overviewPeriodEnd,
            today = today
        )
        val commitmentSummary = calculateCategoryBudgetAvailability(
            budget = overviewCategoryBudget(categoryName),
            actualSpent = categoryActualSpent,
            reservedAmount = categoryReservedAmount
        )
        AppAlertDialog(
            onDismissRequest = { selectedCommitmentCategory = null },
            title = { Text("Обязательства по категории") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(categoryName, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (commitmentSummary.commitmentShortfall > 0.0) {
                            "Прогнозируется нехватка на будущие платежи"
                        } else {
                            "Прогноз: будущие платежи покрываются текущим остатком"
                        },
                        color = if (commitmentSummary.commitmentShortfall > 0.0) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        fontWeight = FontWeight.Medium
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Прогноз обязательств", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(money(categoryReservedAmount), fontWeight = FontWeight.SemiBold)
                    }
                    if (commitmentSummary.commitmentShortfall > 0.0) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Прогнозный дефицит", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                money(commitmentSummary.commitmentShortfall),
                                color = MaterialTheme.colorScheme.tertiary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    if (commitmentDetails.isNotEmpty()) {
                        Divider()
                        Text("Ожидаемые списания", fontWeight = FontWeight.SemiBold)
                        commitmentDetails.take(4).forEach { detail ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(detail.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${detail.sourceLabel} · ${detail.dueDate.format(DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale("ru", "RU")))}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(money(detail.amount), fontWeight = FontWeight.SemiBold)
                            }
                        }
                        if (commitmentDetails.size > 4) {
                            Text(
                                "И ещё ${commitmentDetails.size - 4} платеж(а/ей)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Text(
                            "Подробные даты списаний для этой суммы недоступны.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedCommitmentCategory = null }) { Text("Закрыть") }
            }
        )
    }
    if (showAssistantDialog) {
        AppAlertDialog(
                onDismissRequest = { showAssistantDialog = false },
            title = { Text("Помощник ThunBudget") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = assistantTextInput,
                        onValueChange = { assistantTextInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Напиши команду или вопрос") },
                        placeholder = { Text("Например: сколько осталось до зарплаты?") },
                        minLines = 2,
                        maxLines = 4
                    , colors = themedDialogOutlinedTextFieldColors())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(
                            onClick = { voicePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                            enabled = !isListening,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = visualPalette.secondaryContainer,
                                contentColor = visualPalette.onSecondaryContainer,
                                disabledContainerColor = visualPalette.secondaryContainer.copy(alpha = 0.38f),
                                disabledContentColor = visualPalette.onSecondaryContainer.copy(alpha = 0.60f)
                            )
                        ) {
                            Icon(Icons.Outlined.Mic, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (isListening) "Слушаю…" else "Сказать голосом")
                        }
                    }
                    if (isListening) {
                        Text("Говори после звукового сигнала. Распознавание выполняется на устройстве.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    } else {
                        Text(
                            "Помощник работает локально, без отправки финансовых данных в облако. Можно спросить об остатке, расходах, категориях или продиктовать новую операцию.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = assistantTextInput.isNotBlank(),
                    onClick = {
                        val phrase = assistantTextInput.trim()
                        assistantTextInput = ""
                        showAssistantDialog = false
                        handleAssistantPhrase(phrase)
                    }
                ) { Text("Отправить") }
            },
            dismissButton = { TextButton(onClick = { showAssistantDialog = false }) { Text("Закрыть") } }
        )
    }
    if(showPeriodIncomeEditor) PeriodIncomeDialog(periodStart,periodEnd,periodEarnedIncome,onDismiss={showPeriodIncomeEditor=false},onSave={amount->
        launchIncomeWrite(
            operation = { it.setPeriodTotal(periodStart, periodEnd, amount) },
            onSuccess = { showPeriodIncomeEditor=false }
        )
    })
    if (showAdditionalIncomeEditor) AdditionalIncomeDialog(
        start = periodStart,
        end = periodEnd,
        onDismiss = { showAdditionalIncomeEditor = false },
        onSave = { title, amount, date ->
            launchIncomeWrite(
                operation = {
                    it.add(
                        title = title,
                        amount = amount,
                        date = date,
                        start = periodStart,
                        end = periodEnd,
                        isAdditional = true
                    )
                },
                onSuccess = {
                    showAdditionalIncomeEditor = false
                    Toast.makeText(context, "Дополнительный доход добавлен: ${money(amount)}", Toast.LENGTH_SHORT).show()
                }
            )
        }
    )
    if (showCarryoverConfirmation) {
        AppAlertDialog(
                        onDismissRequest = { showCarryoverConfirmation = false },
            title = { Text("Перенести остаток дохода?") },
            text = {
                Text("Сумма ${money(carryoverAmount)} будет учтена как расход «Перенос средств» в первом периоде и как дополнительный доход во втором периоде. В первом периоде доступный остаток станет 0 ₽. Перенос не будет повторно учитываться как заработанный месячный доход.")
            },
            confirmButton = {
                Button(onClick = {
                    val amount = carryoverAmount
                    if (amount > 0.0 && selectedPeriod == 0) {
                        val transferCategory = "Перенос средств"
                        val submitTransfer = {
                            val transferExpense = Expense(
                                id = System.currentTimeMillis(),
                                title = "Перенос остатка во второй отчётный период",
                                category = transferCategory,
                                amount = amount,
                                date = periodEnd
                            )
                            val nextStart = secondPeriodStart.toString()
                            val nextEnd = secondPeriodEnd.toString()
                            val carryoverEntry = IncomeEntry(
                                id = java.util.UUID.randomUUID().toString(),
                                title = "Перенос средств из ${periodStart} — ${periodEnd}",
                                amount = amount,
                                date = nextStart,
                                periodStart = nextStart,
                                periodEnd = nextEnd,
                                isCarryover = true,
                                linkedExpenseId = transferExpense.id
                            )
                            launchIncomeWrite(
                                operation = { it.addCarryover(transferExpense, carryoverEntry) },
                                onSuccess = { showCarryoverConfirmation = false }
                            )
                        }
                        if (categories.none { it.name.equals(transferCategory, true) }) {
                            launchCategoryWrite(
                                categories + BudgetCategory(transferCategory, 0.0),
                                onSuccess = { submitTransfer() }
                            )
                        } else {
                            submitTransfer()
                        }
                    } else {
                        showCarryoverConfirmation = false
                    }
                }) { Text("Перенести") }
            },
            dismissButton = { TextButton(onClick = { showCarryoverConfirmation = false }) { Text("Отмена") } }
        )
    }
    if(showPeriodEditor) PeriodEditorDialog(periodStart,periodEnd,onDismiss={showPeriodEditor=false},onSave={from,to->
        launchCategoryWrite(
            updated = categories,
            currentPeriodStart = from,
            currentPeriodEnd = to,
            budgetSettings = currentBudgetSettingsMutation(
                currentPeriodStart = from,
                currentPeriodEnd = to,
                selectedReportingPeriod = -1
            ),
            onSuccess = { showPeriodEditor = false }
        )
    })
    if (showCategoryManager) CategoryManagerDialog(
        categories = categories,
        onDismiss = { showCategoryManager = false },
        onAdd = { name, percent ->
            val normalizedName = name.trim()
            if (normalizedName.isBlank() || categories.any { it.name.equals(normalizedName, true) }) {
                false
            } else {
                launchCategoryWrite(categories + BudgetCategory(normalizedName, percent))
                true
            }
        },
        onDelete = { cat ->
            if (!cat.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)) {
                launchCategoryWrite(
                    categories.filterNot { it.name == cat.name },
                    onSuccess = { showCategoryManager = false }
                )
            }
        },
        onEdit = { cat ->
            if (!cat.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)) {
                editingCategory = cat
                showCategoryManager = false
            }
        }
    )
    editingCategory?.let { oldCat ->
        CategoryEditDialog(oldCat,onDismiss={editingCategory=null},onSave={name,percent->
            if(categories.none{it.name.equals(name,true)&&it.name!=oldCat.name}) {
                val updated = categories.map {
                    if(it.name==oldCat.name) it.copy(name=name,percent=percent) else it
                }
                launchCategoryWrite(
                    updated = updated,
                    renamedNames = if (oldCat.name == name) emptyMap() else mapOf(oldCat.name to name),
                    onSuccess = { editingCategory = null }
                )
            }
        })
    }
    editingOverviewCategory?.let { (categoryName, initialEffectivePercent) ->
        OverviewPeriodCategoryShareEditDialog(
            categoryName = categoryName,
            initialPercent = initialEffectivePercent,
            periodStart = periodStart,
            periodEnd = periodEnd,
            onDismiss = { editingOverviewCategory = null },
            onSave = { editedEffectivePercent ->
                val adjustment = selectedPeriodRedistributionAdjustments[categoryName] ?: 0.0
                val storedPlanPercent =
                    BudgetRedistributionCalculator.planPercentForEditedEffectivePercent(
                        editedEffectivePercent = editedEffectivePercent,
                        redistributionAdjustment = adjustment,
                        totalPeriodBudget = planned,
                        categoryPlanIncomeBasis = planned
                    )

                val periodPlanByName = linkedMapOf<String, Double>()
                selectedOverviewPeriodCategoryPlan.forEach { (name, percent) ->
                    periodPlanByName[name] = percent
                }
                categories.forEach { category ->
                    if (periodPlanByName.keys.none { it.equals(category.name, ignoreCase = true) }) {
                        periodPlanByName[category.name] = category.percent
                    }
                }
                val existingTarget = periodPlanByName.keys.firstOrNull {
                    it.equals(categoryName, ignoreCase = true)
                }
                periodPlanByName[existingTarget ?: categoryName] = storedPlanPercent

                val normalizedPlan = runCatching {
                    // A one-category edit must not rescale every other category.
                    // Any unassigned remainder belongs to the virtual buffer.
                    BudgetAllocationCalculator.withReservePreservingShares(
                        periodPlanByName.entries.map { it.key to it.value }
                    )
                }.getOrElse { error ->
                    Toast.makeText(
                        context,
                        error.message ?: "Не удалось сохранить доли категорий.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@OverviewPeriodCategoryShareEditDialog
                }
                val existingCategoriesByName = categories.associateBy {
                    it.name.trim().lowercase(Locale.ROOT)
                }
                val updatedCategories = normalizedPlan.map { (name, percent) ->
                    existingCategoriesByName[name.trim().lowercase(Locale.ROOT)]
                        ?.copy(percent = percent)
                        ?: BudgetCategory(name, percent)
                }

                val keepManualBaseline = if (autoAllocationEnabled) {
                    manualAllocationSnapshot.ifEmpty { categories.map { it.copy() } }
                } else {
                    updatedCategories
                }
                launchCategoryWrite(
                    updated = updatedCategories,
                    currentPeriodStart = if (autoAllocationEnabled) periodStart else null,
                    currentPeriodEnd = if (autoAllocationEnabled) periodEnd else null,
                    manualAllocationBaseline = keepManualBaseline,
                    preserveExactShares = true,
                    onSuccess = { editingOverviewCategory = null }
                )
            }
        )
    }
    if (showOverviewSharePlanDialog) {
        OverviewPeriodCategorySharePlanDialog(
            initialShares = overviewEffectiveCategoryShares,
            totalPeriodBudget = planned,
            periodStart = periodStart,
            periodEnd = periodEnd,
            onDismiss = { showOverviewSharePlanDialog = false },
            onSave = { editedRegularShares ->
                val storedPlanShares = runCatching {
                    BudgetRedistributionCalculator.planPercentsForEditedEffectiveShares(
                        editedRegularShares = editedRegularShares,
                        redistributionAdjustments = selectedPeriodRedistributionAdjustments,
                        totalPeriodBudget = planned
                    )
                }.getOrElse { error ->
                    Toast.makeText(
                        context,
                        error.message ?: "Проверь проценты категорий.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@OverviewPeriodCategorySharePlanDialog
                }

                val updatedCategories = categories.map { category ->
                    val storedPercent = storedPlanShares.entries.firstOrNull {
                        it.key.equals(category.name, ignoreCase = true)
                    }?.value
                    if (storedPercent == null) category else category.copy(percent = storedPercent)
                }.toMutableList()

                if (updatedCategories.none {
                    it.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
                }) {
                    storedPlanShares.entries.firstOrNull {
                        it.key.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)
                    }?.let { (name, percent) ->
                        updatedCategories += BudgetCategory(name, percent)
                    }
                }

                val keepManualBaseline = if (autoAllocationEnabled) {
                    manualAllocationSnapshot.ifEmpty { categories.map { it.copy() } }
                } else {
                    updatedCategories.toList()
                }
                launchCategoryWrite(
                    updated = updatedCategories,
                    currentPeriodStart = if (autoAllocationEnabled) periodStart else null,
                    currentPeriodEnd = if (autoAllocationEnabled) periodEnd else null,
                    manualAllocationBaseline = keepManualBaseline,
                    preserveExactShares = true,
                    onSuccess = { showOverviewSharePlanDialog = false }
                )
            }
        )
    }
    if (showBudgetRedistributionDiagnostics) {
        BudgetRedistributionDiagnosticsDialog(
            periodStart = selectedOverviewPeriodStart,
            periodEnd = selectedOverviewPeriodEnd,
            periodIncome = redistributionPeriodBudget,
            enabled = autoRedistributionEnabled,
            proposal = currentBudgetRedistributionProposal,
            existingLedger = redistributionLedger,
            lastApplyError = lastBudgetRedistributionError,
            onDismiss = { showBudgetRedistributionDiagnostics = false }
        )
    }
    if (showManualReserveTransferDialog) {
        ManualReserveTransferDialog(
            categories = categories,
            availableAmount = manualReserveAvailableAmount,
            isSaving = manualReserveTransferInProgress,
            onDismiss = { if (!manualReserveTransferInProgress) showManualReserveTransferDialog = false },
            onConfirm = { destination, amount ->
                launchManualReserveTransfer(destination, amount)
            }
        )
    }
    selectedCategory?.let { categoryName ->
        val cat=categories.firstOrNull { it.name==categoryName }
        val dialogRange = selectedCategoryDialogRange ?: (periodStart to periodEnd)
        val dialogStart = dialogRange.first
        val dialogEnd = dialogRange.second
        var categorySort by remember(categoryName) { mutableStateOf("Дата") }
        var categoryAscending by remember(categoryName) { mutableStateOf(false) }
        val rawPeriod=expenses.filter { it.category==categoryName && it.date>=dialogStart && it.date<=dialogEnd }
        val inPeriod=when(categorySort) {
            "Название" -> if(categoryAscending) rawPeriod.sortedBy { it.title.lowercase() } else rawPeriod.sortedByDescending { it.title.lowercase() }
            "Сумма" -> if(categoryAscending) rawPeriod.sortedBy { it.amount } else rawPeriod.sortedByDescending { it.amount }
            else -> if(categoryAscending) rawPeriod.sortedBy { it.date } else rawPeriod.sortedByDescending { it.date }
        }
        AppAlertDialog(
                onDismissRequest={selectedCategory=null;selectedCategoryDialogRange=null;selectedCategoryDialogBudget=Double.NaN},title={Text(categoryName)},text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.heightIn(max=500.dp)) {
                Text("Операции за отчётный период",fontWeight=FontWeight.SemiBold)
                Text("${LocalDate.parse(dialogStart).format(formatter)} — ${LocalDate.parse(dialogEnd).format(formatter)}",style=MaterialTheme.typography.bodySmall)
                val categoryBudget = selectedCategoryDialogBudget.takeIf { it.isFinite() } ?: (cat?.let { overviewCategoryBudget(it.name) } ?: 0.0)
                val categoryFact = inPeriod.sumOf { it.amount }
                if (categoryName.equals("Перенос средств", true)) {
                    Text("Перенесено в следующий отчётный период: ${money(categoryFact)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Text("Потрачено: ${money(categoryFact)} · Бюджет: ${money(categoryBudget)}")
                    val metrics = AnalyticsBudgetCalculator.metrics(categoryBudget, categoryFact)
                    Text(
                        "Свободный остаток: ${metrics.remainingPercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}% · Повышение бюджета: ${metrics.requiredIncreasePercent?.let { String.format(Locale("ru","RU"), "%.1f", it) } ?: "—"}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = if ((metrics.remainingPercent ?: 0.0) < 0.0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (categoryName.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true)) {
                    Text(
                        "Доступно для ручного перевода: ${money(manualReserveAvailableAmount)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = {
                            selectedCategory = null
                            showManualReserveTransferDialog = true
                        },
                        enabled = manualReserveAvailableAmount > 0.0,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Перевести в категорию")
                    }
                }
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    var sortExpanded by remember { mutableStateOf(false) }
                    Box(Modifier.weight(1f)) {
                        OutlinedButton(onClick={sortExpanded=true},modifier=Modifier.fillMaxWidth()) { Text("Сортировка: $categorySort") }
                        DropdownMenu(expanded=sortExpanded,onDismissRequest={sortExpanded=false}) { listOf("Дата","Название","Сумма").forEach { option -> DropdownMenuItem(text={Text(option)},onClick={categorySort=option;sortExpanded=false}) } }
                    }
                    TextButton(onClick={categoryAscending=!categoryAscending}) { Text(if(categoryAscending) "↑" else "↓") }
                }
                if(inPeriod.isEmpty()) Text("За этот период операций пока нет.")
                else LazyColumn(Modifier.heightIn(max=280.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    items(inPeriod,key={it.id}) { expense ->
                        Card(onClick={selectedExpense=expense;selectedCategory=null;selectedCategoryDialogRange=null;selectedCategoryDialogBudget=Double.NaN}) {
                            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(expense.title,fontWeight=FontWeight.Medium)
                                        Text(expense.date,style=MaterialTheme.typography.bodySmall)
                                    }
                                    Text("−${money(expense.amount)}",fontWeight=FontWeight.SemiBold)
                                }
                                Text("Нажми, чтобы изменить или удалить",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },confirmButton={Button(onClick={addFromCategory=categoryName;selectedCategory=null;selectedCategoryDialogRange=null;selectedCategoryDialogBudget=Double.NaN;showAdd=true}) { Text("Добавить расход") }},dismissButton={TextButton(onClick={selectedCategory=null;selectedCategoryDialogRange=null;selectedCategoryDialogBudget=Double.NaN}) { Text("Закрыть") }})
    }
    if (showOverviewCategorySortDialog) {
        var selectedOverviewSortModeKey by remember { mutableStateOf(overviewCategorySortModeKey) }
        AppAlertDialog(
            onDismissRequest = { showOverviewCategorySortDialog = false },
            title = { Text("Сортировка категорий") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Выбери, в каком порядке показывать категории. При автоматической сортировке перетаскивание отключается.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OverviewCategorySortMode.values().forEach { option ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                selectedOverviewSortModeKey = option.preferenceValue
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selectedOverviewSortModeKey == option.preferenceValue,
                                onClick = { selectedOverviewSortModeKey = option.preferenceValue }
                            )
                            Column(Modifier.weight(1f)) {
                                Text(option.title, fontWeight = FontWeight.Medium)
                                Text(
                                    option.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    overviewCategorySortModeKey = selectedOverviewSortModeKey
                    persistUiStringList(
                        context,
                        "overview_category_sort_mode_v1",
                        listOf(selectedOverviewSortModeKey)
                    )
                    showOverviewCategorySortDialog = false
                }) { Text("Применить") }
            },
            dismissButton = {
                TextButton(onClick = { showOverviewCategorySortDialog = false }) { Text("Отмена") }
            }
        )
    }
    if(showAdd) AddExpenseDialog(categories,initialCategory=addFromCategory,onDismiss={showAdd=false},onSave={title,category,amount,date->
        prepareLegacyUndoSnapshotIfNeeded()
        val updated=(listOf(Expense(System.currentTimeMillis(),title,category,amount,date))+expenses).sortedByDescending { it.date }
        val spentAfter=updated.filter { it.category==category && it.date>=periodStart && it.date<=periodEnd }.sumOf { it.amount }
        val cap = overviewCategoryBudget(category)
        saveExpenseCollection(updated); showAdd=false; addFromCategory=null
        if(spentAfter>cap) OverspendNotifier.notify(context, "Превышение бюджета", "Категория «$category»: превышение ${money(spentAfter-cap)} за выбранный период.")
    })
    selectedIncomeEntry?.let { selected ->
        IncomeEntryEditDialog(selected, onDismiss={selectedIncomeEntry=null}, onSave={amount->
            launchIncomeWrite(
                operation = { it.update(selected.copy(amount=amount)) },
                onSuccess = { selectedIncomeEntry=null }
            )
        }, onDelete={
            launchIncomeWrite(
                operation = { it.delete(selected.id) },
                onSuccess = { selectedIncomeEntry=null }
            )
        })
    }
    selectedExpense?.let { selected ->
        ExpenseEditDialog(selected,categories,onDismiss={selectedExpense=null},onSave={edited->
            prepareLegacyUndoSnapshotIfNeeded()
            saveExpenseCollection(
                expenses.map { if(it.id==selected.id) edited else it }.sortedByDescending { it.date },
                onSuccess = {
                    // A category change made in the ordinary expense history is
                    // an explicit correction too; teach the same local merchant rulebook.
                    if (
                        !edited.title.isBlank() &&
                        !edited.category.equals(selected.category, ignoreCase = true)
                    ) {
                        screenDataScope.launch(Dispatchers.IO) {
                            runCatching {
                                MerchantCategoryRuleStore(context).save(edited.title, edited.category)
                            }
                        }
                    }
                    selectedExpense=null
                }
            )
        },onDelete={
            prepareLegacyUndoSnapshotIfNeeded()
            saveExpenseCollection(expenses.filterNot { it.id==selected.id }); selectedExpense=null
        })
    }
    if(showSettings) SettingsDialog(
        income, savingsGoal, categories, periodStart, periodEnd,
        darkTheme=darkTheme,
        bankNotificationAccessEnabled=bankNotificationAccessEnabled,
        bankListenerDiagnostics=bankListenerDiagnostics,
        pendingBankNotificationCount=bankQueueItems.count { it.isActionable },
        onEnableBankNotificationAccess={NotificationListenerDiagnosticsStore.openAccessSettings(context)},
        onRefreshBankImportStatus={refreshBankImportStatus()},
        onOpenBankNotificationQueue={
            refreshBankImportStatus()
            showSettings = false
            tab = 4
        },
        onThemeChange={ darkTheme=it; store.saveDarkTheme(it) },
        onRequestReset={showResetConfirmation=true},
        hasPreviousRestoreBackup=hasPreviousRestoreBackup,
        hasAutomaticBackup=hasAutomaticBackup,
        externalBackupFolder=externalBackupFolder,
        externalBackupLastSuccess=store.externalBackupLastSuccess(),
        externalBackupLastError=store.externalBackupLastError(),
        onChooseExternalFolder={ externalBackupFolderLauncher.launch(null) },
        onExportExcel={ exportLauncher.launch("thunbudget-${LocalDate.now()}.xlsx") },
        onImportExcel={ excelImportLauncher.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream")) },
        onImportBankStatement={
            bankStatementImportLauncher.launch(
                arrayOf(
                    "text/csv",
                    "text/plain",
                    "application/vnd.ms-excel",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/x-ofx",
                    "application/ofx",
                    "application/octet-stream"
                )
            )
        },
        onClearExternalFolder={
        externalBackupFolder?.let { raw -> runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(raw), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
        store.setExternalBackupFolder(null)
        externalBackupFolder=null
    },onDismiss={showSettings=false},onArrangeDashboard={showSettings=false;showDashboardArrangeDialog=true},firstPeriodStartDay=firstPeriodStartDay,firstPeriodEndDay=firstPeriodEndDay,onSaveReportingDays={startDay,endDay->
        launchCategoryWrite(
            updated = categories,
            budgetSettings = currentBudgetSettingsMutation(
                reportingFirstStartDay = startDay,
                reportingFirstEndDay = endDay
            ),
            onSuccess = { showSettings=false }
        )
    },onRestoreAutomatic={
        screenDataScope.launch {
            try {
                val restored = automaticBackupDataSource.restoreAutomaticBackup()
                if (restored != null) {
                    val periodSnapshot = restored.snapshot
                    val periodStartToKeep = periodSnapshot.currentPeriodStart ?: periodStart
                    val periodEndToKeep = periodSnapshot.currentPeriodEnd ?: periodEnd
                    val snapshot = periodSettingsDataSource.saveSelection(
                        selectedPeriod = -1,
                        periodStart = periodStartToKeep,
                        periodEnd = periodEndToKeep
                    )
                    applyScreenDataSnapshot(snapshot, restorePeriodSelection = true)
                    canUndo = actionUndoDataSource.hasUndo()
                    backupMessage = "Автоматическая резервная копия восстановлена."
                } else {
                    backupMessage = "Не удалось восстановить автоматическую копию."
                }
                hasAutomaticBackup = automaticBackupDataSource.hasAutomaticBackup()
                hasPreviousRestoreBackup = automaticBackupDataSource.hasPreviousRestoreBackup()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                backupMessage = error.message ?: "Не удалось восстановить автоматическую копию."
            }
            showSettings = false
        }
    },onBackup={
        backupExportLauncher.launch("ThunBudget-backup-${LocalDate.now()}.json")
    },onRestore={showSettings=false;showRestoreConfirmation=true},onRestorePrevious={
        screenDataScope.launch {
            try {
                val restored = automaticBackupDataSource.restorePreviousBackup()
                if (restored != null) {
                    val periodSnapshot = restored.snapshot
                    val periodStartToKeep = periodSnapshot.currentPeriodStart ?: periodStart
                    val periodEndToKeep = periodSnapshot.currentPeriodEnd ?: periodEnd
                    val snapshot = periodSettingsDataSource.saveSelection(
                        selectedPeriod = -1,
                        periodStart = periodStartToKeep,
                        periodEnd = periodEndToKeep
                    )
                    applyScreenDataSnapshot(snapshot, restorePeriodSelection = true)
                    canUndo = actionUndoDataSource.hasUndo()
                    backupMessage = "Предыдущее состояние данных восстановлено."
                } else {
                    backupMessage = "Не удалось восстановить предыдущую копию."
                }
                hasAutomaticBackup = automaticBackupDataSource.hasAutomaticBackup()
                hasPreviousRestoreBackup = automaticBackupDataSource.hasPreviousRestoreBackup()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                backupMessage = error.message ?: "Не удалось восстановить предыдущую копию."
            }
            showSettings = false
        }
    },onSave={newIncome,newSavings,newCats,start,end,renameMap->
        launchCategoryWrite(
            updated = newCats,
            renamedNames = renameMap,
            manualAllocationBaseline = if (autoAllocationEnabled) newCats.map { it.copy() } else null,
            currentPeriodStart = start,
            currentPeriodEnd = end,
            budgetSettings = currentBudgetSettingsMutation(
                monthlyIncome = newIncome,
                savingsGoalPercent = newSavings,
                currentPeriodStart = start,
                currentPeriodEnd = end,
                selectedReportingPeriod = -1
            ),
            onSuccess = { showSettings=false }
        )
    })
    bankStatementImportTable?.let { table ->
        BankStatementImportPreviewDialog(
            table = table,
            categories = categories,
            existingOperations = bankStatementExistingOperations,
            userRules = bankStatementCategoryRules,
            onDismiss = { bankStatementImportTable = null },
            onImport = { rows ->
                screenDataScope.launch {
                    runCatching {
                        val writer = requireNotNull(bankStatementImportWriteDataSource) {
                            "Импорт выписок доступен после завершения миграции финансовой базы Room."
                        }
                        financialWriteMutex.withLock {
                            writer.import(
                                parsedRows = rows,
                                firstPeriodStartDay = firstPeriodStartDay,
                                firstPeriodEndDay = firstPeriodEndDay
                            )
                        }
                    }.onSuccess { result ->
                        // Direct Room imports bypass saveExpenseCollection(), so refresh
                        // learned rules from the committed snapshot here as well.
                        val refreshedCategoryRules = runCatching {
                            withContext(Dispatchers.IO) {
                                MerchantCategoryRuleStore(context).let { ruleStore ->
                                    ruleStore.refreshFromExpenseHistory(result.snapshot.expenses)
                                    ruleStore.load()
                                }
                            }
                        }.getOrNull()
                        if (refreshedCategoryRules != null) {
                            bankStatementCategoryRules = refreshedCategoryRules
                        }
                        applyScreenDataSnapshot(result.snapshot)
                        canUndo = actionUndoDataSource.hasUndo()
                        BudgetWidgetProvider.refreshAll(context.applicationContext)
                        bankStatementImportTable = null
                        Toast.makeText(
                            context,
                            "Импортировано: ${result.importedExpenses} расходов и ${result.importedIncomeEntries} доходов. Повторов пропущено: ${result.duplicatesSkipped}. Строк на проверку: ${result.reviewRowsSkipped}.",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { error ->
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        Toast.makeText(
                            context,
                            error.message ?: "Не удалось импортировать банковскую выписку.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        )
    }
    if(showResetConfirmation) AppAlertDialog(
                onDismissRequest={showResetConfirmation=false},
        title={Text("Полностью сбросить данные?")},
        text={Text("Все операции, доходы, категории, настройки бюджета и локальные резервные копии будут удалены без возможности отмены. Внешние экспортированные файлы не затрагиваются.")},
        confirmButton={
            Button(onClick={
                showResetConfirmation = false
                screenDataScope.launch {
                    try {
                        val resetToday = LocalDate.now()
                        val resetFirstStartDay = 9
                        val resetFirstEndDay = 23
                        val resetBaseMonth = YearMonth.from(
                            if (resetToday.dayOfMonth < resetFirstStartDay) resetToday.minusMonths(1) else resetToday
                        )
                        val resetFirstStart = resetBaseMonth.atDay(
                            resetFirstStartDay.coerceAtMost(resetBaseMonth.lengthOfMonth())
                        )
                        val resetFirstEnd = resetBaseMonth.atDay(
                            resetFirstEndDay.coerceAtMost(resetBaseMonth.lengthOfMonth())
                        )
                        val resetSecondStart = resetFirstEnd.plusDays(1)
                        val resetNextMonth = resetBaseMonth.plusMonths(1)
                        val resetSecondEnd = resetNextMonth.atDay(
                            resetFirstStartDay.coerceAtMost(resetNextMonth.lengthOfMonth())
                        ).minusDays(1)
                        val resetSelectedPeriod = if (
                            resetToday.dayOfMonth < resetFirstStartDay ||
                            resetToday.dayOfMonth > resetFirstEndDay
                        ) 1 else 0
                        val resetPeriodStart = if (resetSelectedPeriod == 1) {
                            resetSecondStart.toString()
                        } else {
                            resetFirstStart.toString()
                        }
                        val resetPeriodEnd = if (resetSelectedPeriod == 1) {
                            resetSecondEnd.toString()
                        } else {
                            resetFirstEnd.toString()
                        }

                        val result = budgetResetDataSource.reset(
                            currentPeriodStart = resetPeriodStart,
                            currentPeriodEnd = resetPeriodEnd,
                            selectedReportingPeriod = resetSelectedPeriod
                        )
                        if (result != null) {
                            applyScreenDataSnapshot(result.snapshot, restorePeriodSelection = true)
                            canUndo = actionUndoDataSource.hasUndo()
                            selectedExpense = null
                            selectedIncomeEntry = null
                            selectedCategory = null
                            historyQuery = ""
                            historyCategoryFilter = "Все категории"
                            historyYearFilter = "Все годы"
                            historyMonthNumberFilter = "Все месяцы"
                            historyDayFilter = "Все числа"
                            historyFromDate = ""
                            historyToDate = ""
                            amountLimit = 100000f
                            darkTheme = withContext(Dispatchers.IO) { store.loadDarkTheme() }
                            externalBackupFolder = null
                            tab = 0
                            hasAutomaticBackup = automaticBackupDataSource.hasAutomaticBackup()
                            hasPreviousRestoreBackup = automaticBackupDataSource.hasPreviousRestoreBackup()
                            backupMessage = buildString {
                                append("Все данные приложения сброшены. Можно начать новый бюджет.")
                                if (result.cleanupWarnings.isNotEmpty()) {
                                    append("\n\nПредупреждения:\n")
                                    append(result.cleanupWarnings.joinToString("\n"))
                                }
                            }
                        } else {
                            backupMessage = "Не удалось выполнить полный сброс. Данные не были очищены полностью."
                        }
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        backupMessage = error.message ?: "Не удалось выполнить полный сброс."
                    }
                    showSettings = false
                }
            }) { Text("Да, удалить всё",color=MaterialTheme.colorScheme.error) }
        },
        dismissButton={TextButton(onClick={showResetConfirmation=false}) { Text("Отмена") }}
    )
    if(showRestoreConfirmation) AppAlertDialog(
                onDismissRequest={showRestoreConfirmation=false},
        title={Text("Восстановить резервную копию?")},
        text={Text("Текущие данные приложения будут заменены данными из выбранного файла. Перед продолжением убедись, что текущая версия бюджета сохранена отдельно.")},
        confirmButton={Button(onClick={showRestoreConfirmation=false;backupImportLauncher.launch(arrayOf("application/json","text/*"))}) { Text("Выбрать файл") }},
        dismissButton={TextButton(onClick={showRestoreConfirmation=false}) { Text("Отмена") }}
    )
    if(showUndoConfirmation) AppAlertDialog(
                onDismissRequest={showUndoConfirmation=false},
        title={Text("Отменить последнее действие?")},
        text={Text("Будут отменены последнее сохранённое изменение и восстановлены расходы, доходы, категории и настройки бюджета до него.")},
        confirmButton={Button(onClick={
            showUndoConfirmation=false
            screenDataScope.launch {
                runCatching { actionUndoDataSource.undo() }
                    .onSuccess { restored ->
                        if (restored != null) {
                            applyScreenDataSnapshot(restored, restorePeriodSelection = true)
                            canUndo = actionUndoDataSource.hasUndo()
                            backupMessage="Последнее действие отменено."
                        } else {
                            canUndo=false
                            backupMessage="Не удалось отменить последнее действие."
                        }
                    }
                    .onFailure { error ->
                        canUndo = actionUndoDataSource.hasUndo()
                        backupMessage = error.message ?: "Не удалось отменить последнее действие."
                    }
            }
        }) { Text("Отменить") }},
        dismissButton={TextButton(onClick={showUndoConfirmation=false}) { Text("Оставить") }}
    )
    backupMessage?.let { message ->
        AppAlertDialog(
                onDismissRequest={backupMessage=null},title={Text("Результат операции")},text={Text(message)},confirmButton={Button(onClick={backupMessage=null}) { Text("Понятно") }})
    }
    if(showDashboardArrangeDialog) {
        AppAlertDialog(
                onDismissRequest={showDashboardArrangeDialog=false},
            title={Text("Настроить окна обзора")},
            text={
                Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("Меняй порядок блоков кнопками ↑ и ↓. Порядок сохранится на этом устройстве.")
                    dashboardOrder.forEachIndexed { index,key ->
                        val label=when(key) { "period"->"Отчётный период"; "budget"->"Доступный бюджет"; "income"->"Операции дохода"; else->"Бюджет по категориям" }
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text(label,modifier=Modifier.weight(1f))
                            IconButton(enabled=index>0,onClick={val next=dashboardOrder.toMutableList();val value=next.removeAt(index);next.add(index-1,value);dashboardOrder=next;store.saveDashboardOrder(next)}) { Text("↑") }
                            IconButton(enabled=index<dashboardOrder.lastIndex,onClick={val next=dashboardOrder.toMutableList();val value=next.removeAt(index);next.add(index+1,value);dashboardOrder=next;store.saveDashboardOrder(next)}) { Text("↓") }
                        }
                    }
                }
            },
            confirmButton={Button(onClick={showDashboardArrangeDialog=false}) { Text("Готово") }},
            dismissButton={TextButton(onClick={val defaults=listOf("period","budget","income","categories");dashboardOrder=defaults;store.saveDashboardOrder(defaults)}) { Text("Сбросить") }}
        )
    }
    if (screenDataRefreshing) {
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.96f)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }
    }
    screenDataError?.let { message ->
        AppAlertDialog(
            onDismissRequest = {},
            title = { Text("Не удалось загрузить бюджет") },
            text = { Text(message) },
            confirmButton = {
                Button(onClick = refreshScreenData) { Text("Повторить") }
            }
        )
    }
    roomMigrationError?.let { message ->
        AppAlertDialog(
            onDismissRequest = {},
            title = { Text("Не удалось завершить перенос данных") },
            text = {
                Text(
                    "$message\n\nИсходные данные и защитная копия сохранены. Переключение на Room не выполнено. " +
                        "Пока не закрыта проверка, операции через виджет будут заблокированы."
                )
            },
            confirmButton = {
                Button(onClick = {
                    roomMigrationError = null
                    screenDataRefreshing = true
                    roomMigrationRetryNonce += 1
                }) {
                    Text("Повторить перенос")
                }
            }
        )
    }
    }
}

private fun parseSpokenAmountCore(normalized: String): Double? {
    // SpeechRecognizer may use narrow/non-breaking spaces in grouped numbers (e.g. «2 000»).
    // A dot followed by three digits is treated as a thousands separator («2.000»).
    val canonical = normalized.replace(Regex("""[\s\p{Z}]+"""), " ").trim()
    val digitMatch = Regex(
        """(?<!\d)(\d+(?:(?:[ \u00A0\u202F\u2009]|\.)\d{3})*(?:[,.]\d{1,2})?)\s*(тысяч[а-я]*|тыс\.?|миллион[а-я]*|млн\.?|миллиард[а-я]*|млрд\.?)?"""
    ).find(canonical)
    if (digitMatch != null) {
        val rawNumber = digitMatch.groupValues[1].replace(Regex("""[\s\p{Z}]+"""), "")
        val normalizedNumber = if (Regex("""^\d{1,3}(?:\.\d{3})+$""").matches(rawNumber)) {
            rawNumber.replace(".", "")
        } else rawNumber
        val number = normalizedNumber.replace(',', '.').toDoubleOrNull()
        if (number != null && number > 0.0) {
            val scale = when {
                digitMatch.groupValues[2].startsWith("миллиард") || digitMatch.groupValues[2].startsWith("млрд") -> 1_000_000_000.0
                digitMatch.groupValues[2].startsWith("миллион") || digitMatch.groupValues[2].startsWith("млн") -> 1_000_000.0
                digitMatch.groupValues[2].startsWith("тысяч") || digitMatch.groupValues[2].startsWith("тыс") -> 1_000.0
                else -> 1.0
            }
            val baseAmount = number * scale
            if (!baseAmount.isFinite()) return null

            // A spoken amount may mix digits and Russian number words:
            // "1 тысяча пятьсот", "1 тысяча 500", "1 миллион 200 тысяч".
            // Continue parsing only when a multiplier was present and the next
            // token is clearly another number, not a description or currency.
            val hasMultiplier = digitMatch.groupValues[2].isNotBlank()
            if (!hasMultiplier) return baseAmount

            val remainder = canonical.substring(digitMatch.range.last + 1).trimStart()
            val continuation = remainder.removePrefix("и ").trimStart()
            val firstToken = continuation.split(Regex("""[\s,]+""")).firstOrNull()
            val numberWords = setOf(
                "ноль", "один", "одна", "одно", "одну", "одного", "одной",
                "два", "две", "двух", "три", "четыре", "пять", "шесть",
                "семь", "восемь", "девять", "десять", "одиннадцать",
                "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
                "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать",
                "двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят",
                "семьдесят", "восемьдесят", "девяносто", "сто", "двести",
                "триста", "четыреста", "пятьсот", "шестьсот", "семьсот",
                "восемьсот", "девятьсот"
            )
            val hasNumericContinuation = firstToken?.firstOrNull()?.isDigit() == true ||
                (firstToken != null && firstToken in numberWords)
            val continuationAmount = if (hasNumericContinuation) {
                parseSpokenAmountCore(continuation) ?: 0.0
            } else 0.0
            return (baseAmount + continuationAmount).takeIf { it.isFinite() }
        }
    }

    val words = mapOf(
        "ноль" to 0, "один" to 1, "одна" to 1, "одно" to 1, "одну" to 1,
        "одного" to 1, "одной" to 1, "два" to 2, "две" to 2, "двух" to 2,
        "три" to 3, "четыре" to 4, "пять" to 5, "шесть" to 6, "семь" to 7,
        "восемь" to 8, "девять" to 9, "десять" to 10, "одиннадцать" to 11,
        "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14,
        "пятнадцать" to 15, "шестнадцать" to 16, "семнадцать" to 17,
        "восемнадцать" to 18, "девятнадцать" to 19, "двадцать" to 20,
        "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50, "шестьдесят" to 60,
        "семьдесят" to 70, "восемьдесят" to 80, "девяносто" to 90,
        "сто" to 100, "двести" to 200, "триста" to 300, "четыреста" to 400,
        "пятьсот" to 500, "шестьсот" to 600, "семьсот" to 700,
        "восемьсот" to 800, "девятьсот" to 900
    )
    var current = 0L
    var total = 0.0
    var found = false
    for (raw in normalized.split(Regex("""[\s,]+"""))) {
        val token = raw.trim('.', ',', '!', '?', ':', ';')
        when {
            words.containsKey(token) -> {
                current += words.getValue(token)
                found = true
            }
            token.startsWith("тысяч") -> {
                total += (if (current == 0L) 1L else current) * 1_000.0
                current = 0
                found = true
            }
            token.startsWith("миллион") || token == "млн" || token == "млн." -> {
                total += (if (current == 0L) 1L else current) * 1_000_000.0
                current = 0
                found = true
            }
            token.startsWith("миллиард") || token == "млрд" || token == "млрд." -> {
                total += (if (current == 0L) 1L else current) * 1_000_000_000.0
                current = 0
                found = true
            }
            token in setOf("тысячу", "тысяча", "тысячи", "тысячей", "тысяче") -> {
                total += (if (current == 0L) 1L else current) * 1_000.0
                current = 0
                found = true
            }
            token in setOf("рубль", "рубля", "рублей", "руб", "руб.", "р", "р.") -> if (found) break
            found -> break
        }
    }
    val result = total + current
    return result.takeIf { found && it > 0.0 }
}

internal fun parseSpokenAmount(normalized: String): Double? {
    val withoutDate = normalized.replace(Regex("""\b\d{1,2}[./-]\d{1,2}[./-]\d{2,4}\b"""), " ")
    val kopecksMatch = Regex("""(?<!\d)(\d{1,2})\s*(?:коп(?:еек|ейки)?|коп\.)""").find(withoutDate.lowercase(Locale("ru", "RU")))
    val kopecks = kopecksMatch?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 99) ?: 0
    val withoutKopecks = if (kopecksMatch != null) withoutDate.removeRange(kopecksMatch.range) else withoutDate
    val amount = parseSpokenAmountCore(withoutKopecks) ?: return null
    return amount + kopecks / 100.0
}

private fun voiceRecognitionScore(phrase: String, categories: List<BudgetCategory>): Int {
    val normalized = normalizeVoiceRecognitionText(phrase)
    var score = normalized.length.coerceAtMost(120)
    if (Regex("""\b(тысяч[а-я]*|тыс\.?|миллион[а-я]*|млн\.?|миллиард[а-я]*|млрд\.?)\b""").containsMatchIn(normalized)) score += 100
    if (Regex("""\d[ \u00A0]\d{3}""").containsMatchIn(normalized)) score += 80
    if (listOf("руб", "рублей", "рубля", "р.", "р ").any { normalized.contains(it) }) score += 20
    if (listOf("доход", "поступление", "зарплата", "получил", "получила", "добавь", "добавить", "расход", "потратил", "потратила", "купил", "купила", "оплатил", "оплатила").any { normalized.contains(it) }) score += 35
    if (categories.any { normalized.contains(it.name.lowercase(Locale("ru", "RU")).replace('ё', 'е')) }) score += 35
    return score
}

private fun parseVoiceExpense(spoken: String, categories: List<BudgetCategory>): VoiceExpenseDraft? {
    val normalized = normalizeVoiceRecognitionText(spoken)
    val date = parseVoiceDate(normalized, LocalDate.now()) ?: LocalDate.now()

    val renameMatch = Regex("""(?:переименуй|переименовать|назови|назвать)\s+категори(?:ю|и)\s+(.+?)\s+(?:в|на)\s+(.+)$""").find(normalized)
    if (renameMatch != null) {
        val oldName = renameMatch.groupValues[1].trim()
        val newName = renameMatch.groupValues[2].trim().removeSuffix(".")
        val existing = categories.firstOrNull { it.name.equals(oldName, true) }
        if (existing != null && newName.isNotBlank()) {
            return VoiceExpenseDraft(
                title = newName.replaceFirstChar { it.uppercase(Locale("ru", "RU")) },
                category = existing.name,
                amount = 0.0,
                date = date.toString(),
                isCategoryRename = true
            )
        }
        return null
    }

    val isIncomeEdit = listOf("измени доход", "изменить доход", "поменяй доход", "поменять доход", "исправь доход", "отредактируй доход")
        .any { normalized.contains(it) }
    val amount = parseSpokenAmount(normalized) ?: return null
    if (isIncomeEdit) {
        return VoiceExpenseDraft(
            title = "Доход за отчётный период",
            category = "Доход",
            amount = amount,
            date = date.toString(),
            isIncomeEdit = true
        )
    }
    val categoryIntent = listOf("категори", "процент", "долю").any { normalized.contains(it) }
    val categoryAddIntent = categoryIntent &&
        listOf("добавь", "добавить", "создай", "новую").any { normalized.contains(it) }
    if (categoryAddIntent && amount <= 100.0) {
        val marker = Regex("""категори[яюи]?\s+(.+?)\s+(?=(?:\d|ноль|один|одна|одно|одну|два|две|три|четыре|пять|шесть|семь|восемь|девять|десять|одиннадцать|двенадцать|тринадцать|четырнадцать|пятнадцать|шестнадцать|семнадцать|восемнадцать|девятнадцать|двадцать|тридцать|сорок|пятьдесят|шестьдесят|семьдесят|восемьдесят|девяносто|сто|двести|триста|четыреста|пятьсот|шестьсот|семьсот|восемьсот|девятьсот))""").find(normalized)
        val name = marker?.groupValues?.get(1)?.trim()?.removePrefix("на ")?.trim()
        if (!name.isNullOrBlank()) return VoiceExpenseDraft(
            title = name.replaceFirstChar { it.uppercase(Locale("ru", "RU")) },
            category = name.replaceFirstChar { it.uppercase(Locale("ru", "RU")) },
            amount = amount, date = date.toString(), isCategoryAdd = true
        )
    }

    val categoryEditIntent = categoryIntent &&
        listOf("измени", "изменить", "поменяй", "поменять", "установи", "поставь", "скорректируй").any { normalized.contains(it) }
    if (categoryEditIntent && amount <= 100.0) {
        val matched = categories.sortedByDescending { it.name.length }.firstOrNull {
            normalized.contains(it.name.lowercase(Locale("ru", "RU")).replace('ё', 'е'))
        } ?: return null
        return VoiceExpenseDraft(matched.name, matched.name, amount, date.toString(), isCategoryEdit = true)
    }

    val isIncome = listOf(
        "доход", "поступление", "получил", "получила", "зарплата", "зачислили",
        "внеси доход", "добавить доход", "добавь доход", "мне перевели"
    ).any { normalized.contains(it) }
    val isEdit = listOf("измени расход", "изменить расход", "поменяй расход", "поменять расход", "отредактируй расход", "исправь расход").any { normalized.contains(it) }
    val hasExpenseCommand = listOf(
        "добавь", "добавить", "запиши", "записать", "потратил", "потратила",
        "расход", "внеси", "купил", "купила", "оплатил", "оплатила",
        "измени", "изменить", "поменяй", "поменять", "отредактируй", "исправь"
    ).any { normalized.contains(it) }
    if (!isIncome && !hasExpenseCommand) return null

    val matchedCategory = if (isIncome) null else findVoiceCategory(normalized, categories) ?: return null

    return VoiceExpenseDraft(
        title = if (isIncome) "Голосовой доход" else extractVoiceExpenseTitle(spoken, matchedCategory!!.name),
        category = if (isIncome) "Доход" else matchedCategory!!.name,
        amount = amount, date = date.toString(), isIncome = isIncome, isEdit = isEdit
    )


}

@Composable
private fun IncomeEntryEditDialog(entry: IncomeEntry, onDismiss:()->Unit, onSave:(Double)->Unit, onDelete:()->Unit) {
    var amount by remember(entry.id) { mutableStateOf(entry.amount.toString()) }
    val parsed=amount.replace(',','.').toDoubleOrNull()
    AppAlertDialog(
                onDismissRequest=onDismiss,
        title={Text("Изменить доход")},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(entry.title, fontWeight=FontWeight.SemiBold)
                Text("Дата: ${entry.date} · ${entry.periodStart} — ${entry.periodEnd}", style=MaterialTheme.typography.bodySmall)
                if(entry.isLegacyAggregate) Text("Это перенесённая общая сумма старого периода, а не отдельное поступление.", style=MaterialTheme.typography.bodySmall)
                if(entry.isAdditional) Text("Это разовое дополнительное поступление. Оно увеличивает бюджет периода, но не используется как база прогноза регулярного дохода.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if(entry.isCarryover) Text("Это перенос между отчётными периодами. Изменение или удаление суммы синхронно изменит запись «Перенос средств» в исходном периоде.", style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value=amount,onValueChange={amount=it},label={Text("Сумма, ₽")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            }
        },
        confirmButton={Button(enabled=parsed!=null && parsed.isFinite() && parsed>0.0,onClick={onSave(parsed!!)}) { Text("Сохранить") }},
        dismissButton={Row {
            TextButton(onClick=onDelete) { Text("Удалить") }
            TextButton(onClick=onDismiss) { Text("Отмена") }
        }}
    )
}

@Composable
private fun PeriodIncomeDialog(start:String,end:String,current:Double,onDismiss:()->Unit,onSave:(Double)->Unit) {
    var amount by remember(start,end) { mutableStateOf(if(current>0) current.toString() else "") }
    val parsed=amount.replace(',','.').toDoubleOrNull()
    AppAlertDialog(
                onDismissRequest=onDismiss,title={Text("Заработанный доход за период")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("${LocalDate.parse(start).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))} — ${LocalDate.parse(end).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))}",style=MaterialTheme.typography.bodySmall)
            OutlinedTextField(value=amount,onValueChange={amount=it},label={Text("Заработанный доход, ₽")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            Text("Основной и дополнительный заработок двух отчётных периодов суммируются в месячный доход. Дополнительные поступления влияют на фактический бюджет, но не используются для прогноза регулярного заработка. Перенос учитывается в доступном бюджете отдельно и не увеличивает заработанный доход.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    },confirmButton={Button(onClick={if(parsed!=null&&parsed>=0) onSave(parsed)},enabled=parsed!=null&&parsed>=0){Text("Сохранить")}},dismissButton={
        Row { if(current>0) TextButton(onClick={onSave(0.0)}) { Text("Очистить") }; TextButton(onClick=onDismiss){Text("Отмена")} }
    })
}


@Composable
private fun AdditionalIncomeDialog(
    start: String,
    end: String,
    onDismiss: () -> Unit,
    onSave: (title: String, amount: Double, date: String) -> Unit
) {
    val periodStart = remember(start) { LocalDate.parse(start) }
    val periodEnd = remember(end) { LocalDate.parse(end) }
    var title by remember(start, end) { mutableStateOf("") }
    var amount by remember(start, end) { mutableStateOf("") }
    var date by remember(start, end) {
        val today = LocalDate.now()
        val selectedDate = if (!today.isBefore(periodStart) && !today.isAfter(periodEnd)) {
            today
        } else {
            periodStart
        }
        mutableStateOf(selectedDate.format(DateTimeFormatter.ofPattern("ddMMyyyy")))
    }
    val parsedAmount = amount.replace(',', '.').toDoubleOrNull()
    val parsedDate = parseUserDate(date)
    val dateWithinPeriod = parsedDate != null &&
        !parsedDate.isBefore(periodStart) && !parsedDate.isAfter(periodEnd)
    val valid = title.isNotBlank() && parsedAmount != null &&
        parsedAmount.isFinite() && parsedAmount > 0.0 && dateWithinPeriod

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Дополнительный доход") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Разовое поступление прибавится к основному доходу этого отчётного периода и увеличит доступные бюджеты категорий. В прогноз регулярного заработка оно не попадёт.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(80) },
                    label = { Text("Название поступления") },
                    placeholder = { Text("Например, премия") },
                    singleLine = true,
                    colors = themedDialogOutlinedTextFieldColors()
                )
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it.filter { ch -> ch.isDigit() || ch == ',' || ch == '.' } },
                    label = { Text("Сумма, ₽") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    colors = themedDialogOutlinedTextFieldColors()
                )
                OutlinedTextField(
                    value = date,
                    onValueChange = { date = it.filter(Char::isDigit).take(8) },
                    label = { Text("Дата поступления") },
                    placeholder = { Text("ДД.ММ.ГГГГ") },
                    visualTransformation = DateDigitsVisualTransformation,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    colors = themedDialogOutlinedTextFieldColors()
                )
                if (parsedDate != null && !dateWithinPeriod) {
                    Text(
                        "Дата должна находиться внутри выбранного отчётного периода.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                val current = parsedAmount?.takeIf { it.isFinite() && it > 0.0 }
                if (current != null) {
                    Text(
                        "После сохранения доступный бюджет увеличится на ${money(current)}.",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (valid) onSave(title.trim(), parsedAmount!!, parsedDate!!.toString())
                },
                enabled = valid
            ) { Text("Добавить доход") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
private fun ChartsScreen(
    expenses: List<Expense>,
    categories: List<BudgetCategory>,
    month: YearMonth,
    onMonthChange: (YearMonth) -> Unit,
    periodType: Int,
    onPeriodTypeChange: (Int) -> Unit,
    firstPeriodStartDay: Int,
    firstPeriodEndDay: Int,
    selectedPeriodBreakdownCategoryNames: String,
    onSelectedPeriodBreakdownCategoryNamesChange: (String) -> Unit,
    showPeriodBreakdownPicker: Boolean,
    onShowPeriodBreakdownPickerChange: (Boolean) -> Unit,
    showPeriodBreakdown: Boolean,
    onShowPeriodBreakdownChange: (Boolean) -> Unit,
    selectedMonthBreakdownCategoryNames: String,
    onSelectedMonthBreakdownCategoryNamesChange: (String) -> Unit,
    showMonthBreakdownPicker: Boolean,
    onShowMonthBreakdownPickerChange: (Boolean) -> Unit,
    showPie: Boolean,
    onShowPieChange: (Boolean) -> Unit,
    annualYear: Int,
    onAnnualYearChange: (Int) -> Unit,
    selectedAnnualCategoryNames: String,
    onSelectedAnnualCategoryNamesChange: (String) -> Unit,
    selectedAnnualBreakdownCategoryNames: String,
    onSelectedAnnualBreakdownCategoryNamesChange: (String) -> Unit,
    showAnnualBreakdownPicker: Boolean,
    onShowAnnualBreakdownPickerChange: (Boolean) -> Unit,
    showAnnualBreakdown: Boolean,
    onShowAnnualBreakdownChange: (Boolean) -> Unit,
    showAnnualCategoryCharts: Boolean,
    onShowAnnualCategoryChartsChange: (Boolean) -> Unit
) {
    val today = LocalDate.now()
    val monthStart = month.atDay(1)
    val monthEnd = AnalyticsBudgetCalculator.calendarMonthExpenseEnd(month, today)
    val monthExpenses = AnalyticsBudgetCalculator.cashExpensesInRange(expenses, monthStart, monthEnd)
    val monthTotal = monthExpenses.sumOf { it.amount }

    val proposal = ReportingPeriodCalculator.propose(month, firstPeriodStartDay, firstPeriodEndDay)
    val selectedPeriod = if (periodType == 0) proposal.first else proposal.second
    val periodVisibleEnd = minOf(selectedPeriod.end, today)
    val periodExpenses = if (selectedPeriod.start.isAfter(today) || periodVisibleEnd.isBefore(selectedPeriod.start)) {
        emptyList()
    } else {
        expenses.filter { it.date >= selectedPeriod.start.toString() && it.date <= periodVisibleEnd.toString() }
    }
    val periodTotal = periodExpenses.sumOf { it.amount }

    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        item { Text("Графики", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }

        // 1. Reporting periods.
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Расходы за отчётный период", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onMonthChange(month.minusMonths(1)) }) { Text("‹") }
                    Text(
                        month.format(DateTimeFormatter.ofPattern("LLLL yyyy", Locale("ru", "RU"))),
                        modifier = Modifier.weight(1f),
                        fontWeight = FontWeight.SemiBold
                    )
                    TextButton(onClick = { if (month < YearMonth.now()) onMonthChange(month.plusMonths(1)) }) { Text("›") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = periodType == 0, onClick = { onPeriodTypeChange(0) }, label = { Text("9–23") })
                    FilterChip(selected = periodType == 1, onClick = { onPeriodTypeChange(1) }, label = { Text("24–8") })
                }
                Text(
                    "${selectedPeriod.start.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))} — ${selectedPeriod.end.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                MetricCard("Фактические расходы за период", money(periodTotal), Modifier.fillMaxWidth())
            }
        }
        item {
            CategoryDonutBreakdown(
                title = "Структура расходов за период",
                categories = categories,
                amounts = categories.associate { category ->
                    category.name to periodExpenses.filter { it.category.equals(category.name, ignoreCase = true) }.sumOf { it.amount }
                },
                selectedCategoryNames = selectedPeriodBreakdownCategoryNames,
                onSelectedCategoryNamesChange = onSelectedPeriodBreakdownCategoryNamesChange,
                pickerExpanded = showPeriodBreakdownPicker,
                onPickerExpandedChange = onShowPeriodBreakdownPickerChange,
                expanded = showPeriodBreakdown,
                onExpandedChange = onShowPeriodBreakdownChange,
                emptyText = "За выбранный отчётный период расходов нет."
            )
        }

        // 2. Calendar month: actuals share the exact date window with the Analysis tab.
        item {
            Divider()
            Text("Расходы за календарный месяц", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                month.format(DateTimeFormatter.ofPattern("LLLL yyyy", Locale("ru", "RU"))),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            MetricCard("Фактические расходы за календарный месяц", money(monthTotal), Modifier.fillMaxWidth())
        }
        item {
            CategoryDonutBreakdown(
                title = "Структура расходов за календарный месяц",
                categories = categories,
                amounts = categories.associate { category ->
                    category.name to monthExpenses.filter { it.category.equals(category.name, ignoreCase = true) }.sumOf { it.amount }
                },
                selectedCategoryNames = selectedMonthBreakdownCategoryNames,
                onSelectedCategoryNamesChange = onSelectedMonthBreakdownCategoryNamesChange,
                pickerExpanded = showMonthBreakdownPicker,
                onPickerExpandedChange = onShowMonthBreakdownPickerChange,
                expanded = showPie,
                onExpandedChange = onShowPieChange,
                emptyText = "За выбранный месяц расходов пока нет."
            )
        }

        // 3. Annual charts are the final section.
        item {
            AnnualChartsSection(
                expenses = expenses,
                categories = categories,
                year = annualYear,
                onYearChange = onAnnualYearChange,
                selectedCategoryNames = selectedAnnualCategoryNames,
                onSelectedCategoryNamesChange = onSelectedAnnualCategoryNamesChange,
                selectedBreakdownCategoryNames = selectedAnnualBreakdownCategoryNames,
                onSelectedBreakdownCategoryNamesChange = onSelectedAnnualBreakdownCategoryNamesChange,
                showBreakdownPicker = showAnnualBreakdownPicker,
                onShowBreakdownPickerChange = onShowAnnualBreakdownPickerChange,
                showBreakdown = showAnnualBreakdown,
                onShowBreakdownChange = onShowAnnualBreakdownChange,
                showCategoryCharts = showAnnualCategoryCharts,
                onShowCategoryChartsChange = onShowAnnualCategoryChartsChange
            )
        }
    }
}


@Composable
private fun CategoryDonutBreakdown(
    title: String,
    categories: List<BudgetCategory>,
    amounts: Map<String, Double>,
    selectedCategoryNames: String,
    onSelectedCategoryNamesChange: (String) -> Unit,
    pickerExpanded: Boolean,
    onPickerExpandedChange: (Boolean) -> Unit,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    emptyText: String
) {
    val palette = ThunBudgetPalette.ChartSeries
    val available = categories
    val selected = when {
        selectedCategoryNames == "__NONE__" -> emptySet()
        selectedCategoryNames.isBlank() -> available.map { it.name }.toSet()
        else -> selectedCategoryNames.split("|").filter { it.isNotBlank() }.toSet()
    }
    val values = available.filter { it.name in selected }.mapNotNull { category ->
        val amount = (amounts[category.name] ?: 0.0).coerceAtLeast(0.0)
        if (amount > 0.0) category to amount else null
    }
    val total = values.sumOf { it.second }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { onExpandedChange(!expanded) }) {
                Text(if (expanded) "Скрыть график ▲" else "Показать график ▼")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Категории диаграммы", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { onPickerExpandedChange(!pickerExpanded) }) {
                Text(if (pickerExpanded) "Скрыть ▲" else "Выбрать ▼")
            }
        }

        if (pickerExpanded) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Выберите категории, которые должны отображаться на диаграмме.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                available.chunked(2).forEach { group ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        group.forEach { category ->
                            FilterChip(
                                selected = category.name in selected,
                                onClick = {
                                    val next = if (category.name in selected) selected - category.name else selected + category.name
                                    val encoded = when {
                                        next.isEmpty() -> "__NONE__"
                                        next.size == available.size -> ""
                                        else -> next.joinToString("|")
                                    }
                                    onSelectedCategoryNamesChange(encoded)
                                },
                                label = { Text(category.name) }
                            )
                        }
                    }
                }
            }
        }

        if (expanded) {
            Card(colors = CardDefaults.cardColors(containerColor = thunBudgetCategoryCardSurface())) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (values.isEmpty() || total <= 0.0) {
                        Text(emptyText, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        BoxWithConstraints(contentAlignment = Alignment.Center) {
                            val chartSize = minOf(210.dp, maxWidth * 0.68f)
                            Canvas(Modifier.size(chartSize)) {
                                var angle = -90f
                                val sum = total.toFloat().coerceAtLeast(1f)
                                val strokeWidth = size.minDimension * 0.22f
                                val inset = strokeWidth / 2f
                                val arcSize = androidx.compose.ui.geometry.Size(size.width - strokeWidth, size.height - strokeWidth)
                                values.forEach { pair ->
                                    val categoryIndex = available.indexOfFirst { it.name == pair.first.name }.coerceAtLeast(0)
                                    val sweep = pair.second.toFloat() / sum * 360f
                                    drawArc(
                                        color = palette[categoryIndex % palette.size],
                                        startAngle = angle,
                                        sweepAngle = sweep,
                                        useCenter = false,
                                        topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                                        size = arcSize,
                                        style = Stroke(width = strokeWidth)
                                    )
                                    angle += sweep
                                }
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(money(total), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
                                Text("Всего", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        values.forEach { pair ->
                            val categoryIndex = available.indexOfFirst { it.name == pair.first.name }.coerceAtLeast(0)
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Box(Modifier.size(10.dp).background(palette[categoryIndex % palette.size], RoundedCornerShape(3.dp)))
                                Spacer(Modifier.width(8.dp))
                                Text(pair.first.name, modifier = Modifier.weight(1f), maxLines = 2)
                                Text(
                                    "${money(pair.second)} · ${(pair.second / total * 100.0).toInt()}%",
                                    fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
@Composable
private fun ScaledBarChart(values:List<Double>,xLabels:List<String>,color:Color,height:androidx.compose.ui.unit.Dp) {
    val maxValue=values.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
    val middleValue=maxValue/2.0
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.62f)
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text("тыс. ₽",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.width(42.dp).height(height),verticalArrangement=Arrangement.SpaceBetween) {
                Text(String.format(Locale("ru","RU"),"%.1f",maxValue/1000.0),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurface)
                Text(String.format(Locale("ru","RU"),"%.1f",middleValue/1000.0),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurface)
                Text("0",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurface)
            }
            Canvas(Modifier.weight(1f).height(height)) {
                val slot=size.width/values.size.coerceAtLeast(1)
                val barWidth=(slot*.62f).coerceAtLeast(2f)
                drawLine(gridColor,androidx.compose.ui.geometry.Offset(0f,0f),androidx.compose.ui.geometry.Offset(size.width,0f),strokeWidth=1f)
                drawLine(gridColor,androidx.compose.ui.geometry.Offset(0f,size.height/2f),androidx.compose.ui.geometry.Offset(size.width,size.height/2f),strokeWidth=1f)
                drawLine(gridColor,androidx.compose.ui.geometry.Offset(0f,size.height),androidx.compose.ui.geometry.Offset(size.width,size.height),strokeWidth=1f)
                values.forEachIndexed { index,value ->
                    val barHeight=(value/maxValue).toFloat()*size.height
                    drawRoundRect(color=color, topLeft=androidx.compose.ui.geometry.Offset(index*slot+(slot-barWidth)/2f,size.height-barHeight), size=androidx.compose.ui.geometry.Size(barWidth,barHeight), cornerRadius=androidx.compose.ui.geometry.CornerRadius(barWidth * 0.18f, barWidth * 0.18f))
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start=42.dp),horizontalArrangement=Arrangement.SpaceBetween) {
            xLabels.forEach { label -> Text(label,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun AnnualChartsSection(
    expenses:List<Expense>,
    categories:List<BudgetCategory>,
    year:Int,
    onYearChange:(Int)->Unit,
    selectedCategoryNames:String,
    onSelectedCategoryNamesChange:(String)->Unit,
    selectedBreakdownCategoryNames:String,
    onSelectedBreakdownCategoryNamesChange:(String)->Unit,
    showBreakdownPicker:Boolean,
    onShowBreakdownPickerChange:(Boolean)->Unit,
    showBreakdown:Boolean,
    onShowBreakdownChange:(Boolean)->Unit,
    showCategoryCharts:Boolean,
    onShowCategoryChartsChange:(Boolean)->Unit
) {
    val selected=selectedCategoryNames.split("|").filter { it.isNotBlank() }.toSet()
    val today = LocalDate.now()
    val yearStart = LocalDate.of(year, 1, 1)
    val yearEnd = if (year == today.year) today else YearMonth.of(year, 12).atEndOfMonth()
    val yearExpenses = AnalyticsBudgetCalculator.cashExpensesInRange(
        expenses, yearStart, yearEnd
    )
    val totals=(1..12).map { month ->
        yearExpenses.filter { runCatching { LocalDate.parse(it.date).monthValue==month }.getOrDefault(false) }.sumOf { it.amount }
    }
    val total=totals.sum()
    val labels=listOf("Я","Ф","М","А","М","И","И","А","С","О","Н","Д")
    val palette = ThunBudgetPalette.ChartSeries
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Divider()
        Text("Расходы за год",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
        Row(verticalAlignment=Alignment.CenterVertically) {
            TextButton(onClick={onYearChange(year-1)}) { Text("‹") }
            Text(year.toString(),modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.titleMedium)
            TextButton(onClick={if(year<LocalDate.now().year) onYearChange(year+1)}) { Text("›") }
        }
        MetricCard("Фактические расходы за год",money(total),Modifier.fillMaxWidth())
        CategoryDonutBreakdown(
            title = "Структура расходов за год",
            categories = categories,
            amounts = categories.associate { category ->
                category.name to yearExpenses.filter { it.category.equals(category.name, ignoreCase = true) }.sumOf { it.amount }
            },
            selectedCategoryNames = selectedBreakdownCategoryNames,
            onSelectedCategoryNamesChange = onSelectedBreakdownCategoryNamesChange,
            pickerExpanded = showBreakdownPicker,
            onPickerExpandedChange = onShowBreakdownPickerChange,
            expanded = showBreakdown,
            onExpandedChange = onShowBreakdownChange,
            emptyText = "За выбранный год расходов пока нет."
        )
        Card(colors = CardDefaults.cardColors(containerColor = thunBudgetCategoryCardSurface())) { Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Расходы по месяцам",fontWeight=FontWeight.Bold)
            if(total==0.0) Text("За этот год расходов пока нет.",color=MaterialTheme.colorScheme.onSurfaceVariant)
            else ScaledBarChart(values=totals,xLabels=labels,color=MaterialTheme.colorScheme.primary,height=145.dp)
        } }
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("Графики по категориям",fontWeight=FontWeight.Bold,modifier=Modifier.weight(1f))
            TextButton(onClick={onShowCategoryChartsChange(!showCategoryCharts)}) {
                Text(if(showCategoryCharts) "Свернуть ▲" else "Развернуть ▼")
            }
        }
        if(showCategoryCharts) {
            Text("Выберите категории для сравнения расходов по месяцам.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            categories.chunked(2).forEach { group ->
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    group.forEach { category ->
                        FilterChip(
                            selected=selected.contains(category.name),
                            onClick={
                                val next=if(selected.contains(category.name)) selected-category.name else selected+category.name
                                onSelectedCategoryNamesChange(next.joinToString("|"))
                            },
                            label={Text(category.name)}
                        )
                    }
                }
            }
            selected.filter { name -> categories.any { it.name==name } }.forEach { name ->
                val values=(1..12).map { month ->
                    yearExpenses.filter { it.category==name && runCatching { LocalDate.parse(it.date).monthValue==month }.getOrDefault(false) }.sumOf { it.amount }
                }
                val sum=values.sum()
                Card(colors = CardDefaults.cardColors(containerColor = thunBudgetCategoryCardSurface())) {
                    Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text(name,modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                            Text(money(sum),fontWeight=FontWeight.Bold)
                            TextButton(onClick={onSelectedCategoryNamesChange((selected-name).joinToString("|"))}) { Text("Убрать") }
                        }
                        if(sum==0.0) Text("Расходов по категории за год нет.",style=MaterialTheme.typography.bodySmall)
                        else {
                            val color=palette[(categories.indexOfFirst { it.name==name }.coerceAtLeast(0))%palette.size]
                            ScaledBarChart(values=values,xLabels=labels,color=color,height=120.dp)
                            values.forEachIndexed { index,value ->
                                if(value>0.0) Text(java.time.Month.of(index+1).getDisplayName(java.time.format.TextStyle.FULL,Locale("ru","RU"))+": "+money(value),style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AnnualChartsScreen(expenses:List<Expense>,categories:List<BudgetCategory>,year:Int,onYearChange:(Int)->Unit,selectedCategoryNames:String,onSelectedCategoryNamesChange:(String)->Unit,showCategoryCharts:Boolean,onShowCategoryChartsChange:(Boolean)->Unit) {
    val selected=selectedCategoryNames.split("|").filter { it.isNotBlank() }.toSet()
    val yearStart = LocalDate.of(year, 1, 1)
    val yearEnd = if (year == LocalDate.now().year) LocalDate.now() else YearMonth.of(year, 12).atEndOfMonth()
    val yearExpenses = AnalyticsBudgetCalculator.cashExpensesInRange(expenses, yearStart, yearEnd)
    val totals=(1..12).map { m -> yearExpenses.filter { runCatching { LocalDate.parse(it.date).monthValue==m }.getOrDefault(false) }.sumOf { it.amount } }
    val total=totals.sum()
    val labels=listOf("Я","Ф","М","А","М","И","И","А","С","О","Н","Д")
    val palette = ThunBudgetPalette.ChartSeries
    LazyColumn(Modifier.fillMaxSize().padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=24.dp)) {
        item { Text("Графики за год",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold) }
        item { Row(verticalAlignment=Alignment.CenterVertically) {
            TextButton(onClick={onYearChange(year-1)}) { Text("‹") }
            Text(year.toString(),modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.titleMedium)
            TextButton(onClick={if(year<LocalDate.now().year) onYearChange(year+1)}) { Text("›") }
        } }
        item { MetricCard("Расходы за год",money(total),Modifier.fillMaxWidth()) }
        item { Card { Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Расходы по месяцам",fontWeight=FontWeight.Bold)
            if(total==0.0) Text("За этот год расходов пока нет.",color=MaterialTheme.colorScheme.onSurfaceVariant) else {
                ScaledBarChart(values=totals,xLabels=labels,color=MaterialTheme.colorScheme.primary,height=145.dp)
            }
        } } }
        item {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Графики по категориям",fontWeight=FontWeight.Bold,modifier=Modifier.weight(1f))
                TextButton(onClick={onShowCategoryChartsChange(!showCategoryCharts)}) {
                    Text(if(showCategoryCharts) "Свернуть ▲" else "Развернуть ▼")
                }
            }
        }
        if(showCategoryCharts) {
            item { Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Выберите категории для сравнения расходов по месяцам.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                categories.chunked(2).forEach { group -> Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    group.forEach { cat -> FilterChip(selected=selected.contains(cat.name),onClick={
                        val next=if(selected.contains(cat.name)) selected-cat.name else selected+cat.name
                        onSelectedCategoryNamesChange(next.joinToString("|"))
                    },label={Text(cat.name)}) }
                } }
            } }
            items(selected.filter { name -> categories.any { it.name==name } }.toList(),key={"annual-"+it}) { name ->
            val values=(1..12).map { m -> yearExpenses.filter { it.category==name && runCatching { LocalDate.parse(it.date).monthValue==m }.getOrDefault(false) }.sumOf { it.amount } }
            val sum=values.sum()
            Card { Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(name,modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                    Text(money(sum),fontWeight=FontWeight.Bold)
                    TextButton(onClick={onSelectedCategoryNamesChange((selected-name).joinToString("|"))}) { Text("Убрать") }
                }
                if(sum==0.0) Text("Расходов по категории за год нет.",style=MaterialTheme.typography.bodySmall) else {
                    val color=palette[(categories.indexOfFirst { it.name==name }.coerceAtLeast(0))%palette.size]
                    ScaledBarChart(values=values,xLabels=labels,color=color,height=120.dp)
                    values.forEachIndexed { i,v -> if(v>0.0) Text(java.time.Month.of(i+1).getDisplayName(java.time.format.TextStyle.FULL,Locale("ru","RU"))+": "+money(v),style=MaterialTheme.typography.bodySmall) }
                }
            } }
        }
        }
    }
}

@Composable
private fun SpendingBreakdownCard(
    expenses:List<Expense>,
    categories:List<BudgetCategory>,
    from:String,
    to:String,
    title:String
) {
    val palette = ThunBudgetPalette.ChartSeries
    val values=categories.map { cat ->
        cat to expenses.filter { it.category==cat.name && it.date>=from && it.date<=to }.sumOf { it.amount }
    }.filter { it.second>0.0 }.sortedByDescending { it.second }
    val total=values.sumOf { it.second }
    Card(colors = CardDefaults.cardColors(containerColor = thunBudgetCategoryCardSurface()), shape=RoundedCornerShape(24.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(title,fontWeight=FontWeight.Bold,style=MaterialTheme.typography.titleMedium)
            if(total<=0.0) {
                Text("За выбранный период расходов пока нет.",color=MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                    Box(Modifier.size(142.dp),contentAlignment=Alignment.Center) {
                        Canvas(Modifier.fillMaxSize()) {
                            var angle=-90f
                            values.forEachIndexed { index,pair ->
                                val sweep=(pair.second/total*360.0).toFloat()
                                drawArc(color=palette[index%palette.size],startAngle=angle,sweepAngle=sweep,useCenter=false,style=Stroke(width=size.minDimension*.22f))
                                angle+=sweep
                            }
                        }
                        Column(horizontalAlignment=Alignment.CenterHorizontally) {
                            Text(money(total),fontWeight=FontWeight.Bold,style=MaterialTheme.typography.titleMedium)
                            Text("Всего",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        values.take(6).forEachIndexed { index,pair ->
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Box(Modifier.size(9.dp).background(palette[index%palette.size],RoundedCornerShape(50)))
                                Spacer(Modifier.width(7.dp))
                                Text(pair.first.name,modifier=Modifier.weight(1f),style=MaterialTheme.typography.labelMedium,maxLines=1)
                                Text("${(pair.second/total*100).toInt()}%",style=MaterialTheme.typography.labelMedium,fontWeight=FontWeight.SemiBold)
                            }
                        }
                    }
                }
                values.forEachIndexed { index,pair ->
                    if(index<values.size) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text(pair.first.name,modifier=Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                            Text(money(pair.second),style=MaterialTheme.typography.bodySmall,fontWeight=FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
        }
    }

private fun persistUiExpanded(context: Context, key: String, expanded: Boolean) {
    context.getSharedPreferences("thunbudget_ui_state", Context.MODE_PRIVATE)
        .edit().putBoolean(key, expanded).commit()
}

private fun loadUiStringList(context: Context, key: String): List<String> {
    val preferences = context.getSharedPreferences("thunbudget_ui_state", Context.MODE_PRIVATE)
    val raw = preferences.getString(key, null) ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf(String::isNotBlank)
        }
    }.getOrDefault(emptyList())
}

private fun persistUiStringList(context: Context, key: String, values: List<String>) {
    val array = JSONArray().apply { values.forEach { put(it) } }
    context.getSharedPreferences("thunbudget_ui_state", Context.MODE_PRIVATE)
        .edit().putString(key, array.toString()).commit()
}

@Composable
private fun rememberUiInt(context: Context, key: String, defaultValue: Int): MutableIntState {
    val preferences = remember(context) {
        context.getSharedPreferences("thunbudget_ui_state", Context.MODE_PRIVATE)
    }
    val state = rememberSaveable(key) {
        mutableIntStateOf(preferences.getInt(key, defaultValue))
    }
    SideEffect {
        preferences.edit().putInt(key, state.intValue).apply()
    }
    return state
}

@Composable
private fun rememberUiExpanded(context: Context, key: String, defaultValue: Boolean = true): MutableState<Boolean> {
    val preferences = remember(context) {
        context.getSharedPreferences("thunbudget_ui_state", Context.MODE_PRIVATE)
    }
    val state = rememberSaveable(key) {
        mutableStateOf(preferences.getBoolean(key, defaultValue))
    }
    SideEffect {
        preferences.edit().putBoolean(key, state.value).apply()
    }
    return state
}

@Composable
private fun overviewCategoryDragHandle(categoryName: String) {
    Icon(
        imageVector = Icons.Outlined.DragHandle,
        contentDescription = "Удерживай категорию, чтобы переместить: $categoryName",
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(28.dp)
    )
}

private fun Modifier.overviewCategoryDragTarget(
    categoryName: String,
    savedOrder: List<String>,
    currentCategoryNames: List<String>,
    itemBounds: Map<String, Rect>,
    enabled: Boolean,
    onOrderChanged: (List<String>) -> Unit
): Modifier = pointerInput(categoryName, savedOrder, currentCategoryNames, enabled) {
    if (!enabled) return@pointerInput

    var pointerStartTop = Float.NaN
    var latestPointerY = Float.NaN
    var validDragStart = false
    detectDragGesturesAfterLongPress(
        onDragStart = { localStart ->
            val startBounds = itemBounds[categoryName]
            validDragStart = startBounds != null
            pointerStartTop = startBounds?.top ?: Float.NaN
            latestPointerY = if (validDragStart) pointerStartTop + localStart.y else Float.NaN
        },
        onDragEnd = {
            if (validDragStart && latestPointerY.isFinite()) {
                val order = CategoryDisplayOrder.merge(savedOrder, currentCategoryNames)
                val topByName = currentCategoryNames.mapNotNull { name ->
                    itemBounds[name]?.let { name to it.top }
                }.toMap()
                val bottomByName = currentCategoryNames.mapNotNull { name ->
                    itemBounds[name]?.let { name to it.bottom }
                }.toMap()
                val destinationIndex = CategoryDisplayOrder.destinationIndexFromPointer(
                    order = order,
                    draggedCategory = categoryName,
                    topByName = topByName,
                    bottomByName = bottomByName,
                    pointerY = latestPointerY
                )
                val fromIndex = order.indexOf(categoryName)
                if (fromIndex >= 0 && destinationIndex != null) {
                    val updated = CategoryDisplayOrder.move(order, fromIndex, destinationIndex)
                    if (updated != order) onOrderChanged(updated)
                }
            }
            validDragStart = false
        },
        onDragCancel = {
            validDragStart = false
            latestPointerY = Float.NaN
        },
        onDrag = { change, _ ->
            if (validDragStart) {
                // Use the current pointer coordinate in the original card's
                // local space. This avoids cumulative delta drift across events.
                latestPointerY = pointerStartTop + change.position.y
            }
            change.consume()
        }
    )
}

@Composable
private fun MetricCard(label:String,value:String,modifier:Modifier=Modifier) {
    Card(modifier=modifier,shape=RoundedCornerShape(16.dp)) { Column(Modifier.padding(14.dp)) { Text(label,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.height(6.dp)); Text(value,fontWeight=FontWeight.Bold,style=MaterialTheme.typography.titleLarge) } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddExpenseDialog(categories:List<BudgetCategory>,initialCategory:String?=null,onDismiss:()->Unit,onSave:(String,String,Double,String)->Unit) {
    var title by remember { mutableStateOf("") }; var amount by remember { mutableStateOf("") }; var category by remember(initialCategory,categories) { mutableStateOf(initialCategory ?: categories.firstOrNull()?.name ?: "Прочее") }; var date by remember { mutableStateOf(LocalDate.now().format(DateTimeFormatter.ofPattern("ddMMyyyy"))) }; var expanded by remember { mutableStateOf(false) }
    AppAlertDialog(
                onDismissRequest=onDismiss,title={Text("Новый расход")},text={
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(title,{title=it},label={Text("Описание")},singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            OutlinedTextField(amount,{amount=it},label={Text("Сумма, ₽")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            ExposedDropdownMenuBox(expanded=expanded,onExpandedChange={expanded=it}) {
                OutlinedTextField(value=category,onValueChange={},modifier=Modifier.menuAnchor(),readOnly=true,label={Text("Категория")},trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded)}, colors = themedDialogOutlinedTextFieldColors())
                ExposedDropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) { categories.forEach { DropdownMenuItem(text={Text(it.name)},onClick={category=it.name;expanded=false}) } }
            }
            OutlinedTextField(date,{date=it.filter(Char::isDigit).take(8)},label={Text("Дата (ДД.ММ.ГГГГ)")},placeholder={Text("ДД.ММ.ГГГГ")},visualTransformation=DateDigitsVisualTransformation,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
        }
    },confirmButton={ Button(onClick={ val v=amount.replace(',','.').toDoubleOrNull(); if(title.isNotBlank() && v!=null && v>0 && parseUserDate(date)!=null) onSave(title,category,v,parseUserDate(date)!!.toString()) },enabled=title.isNotBlank() && (amount.replace(',','.').toDoubleOrNull() ?: 0.0)>0 && parseUserDate(date)!=null) { Text("Сохранить") } },dismissButton={TextButton(onClick=onDismiss){Text("Отмена")}})
}

@Composable
private fun BudgetRedistributionDiagnosticsDialog(
    periodStart: LocalDate,
    periodEnd: LocalDate,
    periodIncome: Double,
    enabled: Boolean,
    proposal: BudgetRedistributionProposal,
    existingLedger: List<AppliedBudgetRedistributionTransfer>,
    lastApplyError: String?,
    onDismiss: () -> Unit
) {
    val matchingTransfers = remember(proposal.fingerprint, existingLedger) {
        existingLedger.filter { it.proposalFingerprint == proposal.fingerprint }
    }
    val eligibleDonors = proposal.donorDiagnostics.filter { it.eligibleAsDonor }
    val eligibleTotal = eligibleDonors.sumOf { it.transferableAmount }
    val applyAllowed = BudgetRedistributionCalculator.shouldApplyAutomatically(
        enabled = enabled,
        proposal = proposal,
        existingLedger = existingLedger
    )
    val statusText = when {
        !lastApplyError.isNullOrBlank() ->
            "Последняя попытка записи переноса завершилась ошибкой: $lastApplyError"
        !enabled -> "Автоматическая компенсация выключена."
        proposal.deficits.isEmpty() ->
            "Калькулятор не обнаружил перерасхода в выбранном отчётном периоде."
        matchingTransfers.isNotEmpty() ->
            "Предложение с таким отпечатком уже записано в журнале. Повторное применение заблокировано."
        proposal.transfers.isEmpty() ->
            "Перерасход найден, но источники для компенсации не прошли условия допуска."
        proposal.totalUncovered > 0.0001 ->
            "Компенсация рассчитана частично: доступных средств недостаточно для полного покрытия."
        applyAllowed ->
            "Источник средств найден. Предложение ожидает автоматической записи."
        else ->
            "Предложение не будет применено автоматически. Проверьте переключатель и журнал переносов."
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Диагностика распределения") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "${periodStart.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))} — " +
                        periodEnd.format(DateTimeFormatter.ofPattern("dd.MM.yyyy")),
                    fontWeight = FontWeight.SemiBold
                )
                Text("Доход для расчёта: ${money(periodIncome)}")
                Text("Перерасходов найдено: ${proposal.deficits.size}")
                Text("Доступно у доноров: ${money(eligibleTotal)}")
                Text("Предлагается перенести: ${money(proposal.totalTransferred)}")
                Text(
                    "Не покрыто: ${money(proposal.totalUncovered)}",
                    color = if (proposal.totalUncovered > 0.0001) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    statusText,
                    color = if (applyAllowed || matchingTransfers.isNotEmpty()) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    fontWeight = FontWeight.SemiBold
                )
                if (matchingTransfers.isNotEmpty()) {
                    Text("Совпадающих записей в журнале: ${matchingTransfers.size}")
                    matchingTransfers.forEach { transfer ->
                        Text(
                            "${transfer.fromCategory} → ${transfer.toCategory}: ${money(transfer.amount)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (proposal.deficits.isNotEmpty()) {
                    Divider()
                    Text("Категории с перерасходом", fontWeight = FontWeight.SemiBold)
                    proposal.deficits.forEach { deficit ->
                        Text(
                            "${deficit.category}: ${money(deficit.actualSpend)} из " +
                                "${money(deficit.plannedAmount)}, не хватает ${money(deficit.amount)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (proposal.transfers.isNotEmpty()) {
                    Divider()
                    Text("Распределённые переводы", fontWeight = FontWeight.SemiBold)
                    proposal.transfers.forEach { transfer ->
                        Text(
                            "${transfer.fromCategory} → ${transfer.toCategory}: ${money(transfer.amount)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Divider()
                Text("Проверка каждой категории", fontWeight = FontWeight.SemiBold)
                proposal.donorDiagnostics.forEach { item ->
                    val status = when {
                        item.isVirtualBuffer && item.transferableAmount > 0.0 -> "Первый источник"
                        item.eligibleAsDonor -> "Донор"
                        item.deficit > 0.0 -> "Получатель перерасхода"
                        else -> "Исключена"
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "${item.category} · $status",
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                item.eligibleAsDonor -> MaterialTheme.colorScheme.primary
                                item.deficit > 0.0 -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurface
                            }
                        )
                        Text(
                            "Лимит: ${money(item.plannedAmount)} · факт: ${money(item.actualToDate)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "Будущие расходы: ${money(item.knownFutureExpenses)} · " +
                                "регулярные платежи: ${money(item.unpaidRecurringPayments)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "Остаток: ${money(item.remainingAmount)} · " +
                                "защищённый минимум: ${money(item.protectedMinimum)} · " +
                                "доступно: ${money(item.transferableAmount)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            item.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (item.eligibleAsDonor) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                    Divider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                Text(
                    "Отпечаток предложения: ${proposal.fingerprint.take(16)}…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManualReserveTransferDialog(
    categories: List<BudgetCategory>,
    availableAmount: Double,
    isSaving: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String, Double) -> Unit
) {
    val targets = remember(categories) {
        categories.filterNot { category ->
            category.name.equals(BudgetAllocationCalculator.RESERVE_CATEGORY, ignoreCase = true) ||
                category.name.equals(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, ignoreCase = true) ||
                category.name.equals("Перенос средств", ignoreCase = true)
        }
    }
    var selectedTarget by remember(targets) {
        mutableStateOf(targets.firstOrNull()?.name.orEmpty())
    }
    var amountText by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    val amount = amountText.replace(',', '.').toDoubleOrNull()
    val canConfirm = targets.isNotEmpty() &&
        selectedTarget.isNotBlank() &&
        amount != null &&
        amount.isFinite() &&
        amount > 0.0 &&
        amount <= availableAmount + 0.0001

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Перевод из ручного резерва") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Свободно в ручном резерве: " +
                        String.format(Locale("ru", "RU"), "%,.2f ₽", availableAmount),
                    fontWeight = FontWeight.SemiBold
                )
                if (targets.isEmpty()) {
                    Text("Нет доступных категорий для перевода.")
                } else {
                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { expanded = it }
                    ) {
                        OutlinedTextField(
                            value = selectedTarget,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Категория-получатель") },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded)
                            },
                            modifier = Modifier.menuAnchor().fillMaxWidth(),
                            colors = themedDialogOutlinedTextFieldColors()
                        )
                        ExposedDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false }
                        ) {
                            targets.forEach { category ->
                                DropdownMenuItem(
                                    text = { Text(category.name) },
                                    onClick = {
                                        selectedTarget = category.name
                                        expanded = false
                                    }
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = amountText,
                        onValueChange = { amountText = it.filter { char ->
                            char.isDigit() || char == ',' || char == '.'
                        } },
                        label = { Text("Сумма перевода, ₽") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        colors = themedDialogOutlinedTextFieldColors()
                    )
                    if (amount != null && amount > availableAmount + 0.0001) {
                        Text(
                            "Сумма превышает доступный остаток ручного резерва.",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text(
                        "Изменятся только плановые лимиты категорий. Реальные доходы и расходы не создаются. Перевод можно отменить.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val value = amount
                    if (canConfirm && value != null) onConfirm(selectedTarget, value)
                },
                enabled = canConfirm && !isSaving
            ) {
                Text(if (isSaving) "Перевод…" else "Перевести")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSaving) { Text("Отмена") }
        }
    )
}

@Composable
private fun SettingsDialog(
    income:Double,savings:Double,categories:List<BudgetCategory>,start:String,end:String,
    darkTheme:Boolean,
    bankNotificationAccessEnabled:Boolean,
    bankListenerDiagnostics:NotificationListenerDiagnostics,
    pendingBankNotificationCount:Int,
    onEnableBankNotificationAccess:()->Unit,
    onRefreshBankImportStatus:()->Unit,
    onOpenBankNotificationQueue:()->Unit,
    onImportBankStatement:()->Unit,
    onThemeChange:(Boolean)->Unit,onRequestReset:()->Unit,hasPreviousRestoreBackup:Boolean,hasAutomaticBackup:Boolean,
    externalBackupFolder:String?,externalBackupLastSuccess:String?,externalBackupLastError:String?,
    onChooseExternalFolder:()->Unit,onClearExternalFolder:()->Unit,onExportExcel:()->Unit,onImportExcel:()->Unit,
    onDismiss:()->Unit,onRestoreAutomatic:()->Unit,onBackup:()->Unit,onRestore:()->Unit,
    onRestorePrevious:()->Unit,onArrangeDashboard:()->Unit,
    firstPeriodStartDay:Int,firstPeriodEndDay:Int,onSaveReportingDays:(Int,Int)->Unit,
    onSave:(Double,Double,List<BudgetCategory>,String,String,Map<String,String>)->Unit
) {
    var inc by remember { mutableStateOf(income.toString()) }
    var sav by remember { mutableStateOf(savings.toString()) }
    var cats by remember { mutableStateOf(categories) }
    var categoryPercentTexts by remember { mutableStateOf(categories.map { it.percent.toString() }) }
    var sourceNames by remember { mutableStateOf(categories.map { it.name }) }
    var from by remember { mutableStateOf(runCatching { LocalDate.parse(start).format(DateTimeFormatter.ofPattern("ddMMyyyy")) }.getOrDefault("")) }
    var to by remember { mutableStateOf(runCatching { LocalDate.parse(end).format(DateTimeFormatter.ofPattern("ddMMyyyy")) }.getOrDefault("")) }
    var section by rememberSaveable { mutableStateOf("categories") }
    val sections = listOf(
        "categories" to "Категории",
        "income" to "Доход",
        "period" to "Период",
        "overview" to "Обзор",
        "bank" to "Импорт",
        "export" to "Excel",
        "backup" to "Копирование",
        "reset" to "Сброс данных"
    )
    val validIncome = inc.replace(',','.').toDoubleOrNull()
    val validSavings = sav.replace(',','.').toDoubleOrNull()
    val parsedFrom = parseUserDate(from)
    val parsedTo = parseUserDate(to)
    val validDates = parsedFrom != null && parsedTo != null && !parsedTo.isBefore(parsedFrom)
    val parsedCategoryPercents = categoryPercentTexts.map { it.replace(',', '.').toDoubleOrNull() }
    val validPriorityFloors = cats.all {
        it.minimumProtectedRemainingPercent.isFinite() &&
            it.minimumProtectedRemainingPercent in 0.0..95.0
    }
    val validCategories = cats.isNotEmpty() && categoryPercentTexts.size == cats.size &&
        parsedCategoryPercents.all { it != null && it.isFinite() && it >= 0.0 } &&
        cats.all { it.name.isNotBlank() } &&
        cats.map { it.name.trim().lowercase() }.distinct().size == cats.size &&
        cats.none {
            it.name.trim().equals(
                BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
                ignoreCase = true
            )
        } &&
        parsedCategoryPercents.sumOf { it ?: 0.0 } <= 100.0 &&
        validPriorityFloors

    fun updateCategoryPercent(index: Int, raw: String) {
        val updatedTexts = categoryPercentTexts.toMutableList()
        updatedTexts[index] = raw
        val parsed = raw.replace(',', '.').toDoubleOrNull()
        if (parsed == null || !parsed.isFinite() || parsed < 0.0) {
            categoryPercentTexts = updatedTexts
            return
        }

        val updatedCategories = cats.toMutableList()
        updatedCategories[index] = updatedCategories[index].copy(percent = parsed)
        cats = updatedCategories
        categoryPercentTexts = updatedTexts
    }
    AppAlertDialog(
                onDismissRequest=onDismiss,
        title={Text("Настройки")},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(10.dp),modifier=Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState())) {
                androidx.compose.foundation.lazy.LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    items(sections) { (key,label) ->
                        FilterChip(selected=section==key,onClick={section=key},label={Text(label)})
                    }
                }
                Divider()
                when(section) {
                    "income" -> Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text("Доход и накопления",fontWeight=FontWeight.Bold)
                        OutlinedTextField(inc,{inc=it},label={Text("Месячный доход, ₽")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true,modifier=Modifier.fillMaxWidth(), colors = themedDialogOutlinedTextFieldColors())
                        OutlinedTextField(sav,{sav=it},label={Text("Цель накоплений, %")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true,modifier=Modifier.fillMaxWidth(), colors = themedDialogOutlinedTextFieldColors())
                        Text("Цель рассчитывается от дохода и используется в планировании бюджета.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    "period" -> ReportingPeriodSettingsSection(startDay=firstPeriodStartDay,endDay=firstPeriodEndDay,onSave=onSaveReportingDays)
                    "overview" -> Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text("Настройка главного экрана",fontWeight=FontWeight.Bold)
                        Text("Измени порядок информационных блоков на вкладке «Обзор».",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(onClick=onArrangeDashboard,modifier=Modifier.fillMaxWidth()) { Text("Настроить окна обзора") }
                    }
                    "categories" -> LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.heightIn(max=340.dp)) {
                        item { Text("Категории бюджета",fontWeight=FontWeight.Bold) }
                        items(cats.size) { index ->
                            Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                val category = cats[index]
                                val reserveCategory = category.name.equals(
                                    BudgetAllocationCalculator.RESERVE_CATEGORY,
                                    ignoreCase = true
                                )
                                OutlinedTextField(
                                    category.name,
                                    { value -> cats = cats.toMutableList().also { it[index] = it[index].copy(name = value) } },
                                    readOnly = reserveCategory,
                                    label = {
                                        Text(if (reserveCategory) "Резервная категория" else "Название категории")
                                    },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = themedDialogOutlinedTextFieldColors()
                                )
                                val alwaysProtected =
                                    category.name.trim().lowercase(Locale.ROOT).contains("накоп") ||
                                        reserveCategory
                                val isProtected = category.protectedFromRedistribution
                                    ?: BudgetRedistributionProtectionDefaults.isProtectedByDefault(category.name)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = category.priorityCategory,
                                        enabled = !alwaysProtected && !isProtected,
                                        onCheckedChange = { checked ->
                                            cats = cats.toMutableList().also {
                                                it[index] = it[index].copy(priorityCategory = checked)
                                            }
                                        }
                                    )
                                    Text(
                                        "Сохранять минимальный остаток",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (category.priorityCategory) {
                                    Text(
                                        "Минимальный остаток: ${category.minimumProtectedRemainingPercent.toInt()}%",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Slider(
                                        value = category.minimumProtectedRemainingPercent.toFloat(),
                                        onValueChange = { value ->
                                            cats = cats.toMutableList().also {
                                                it[index] = it[index].copy(
                                                    minimumProtectedRemainingPercent = value.toDouble()
                                                )
                                            }
                                        },
                                        valueRange = 0f..95f,
                                        steps = 94
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(
                                        value = categoryPercentTexts.getOrNull(index).orEmpty(),
                                        onValueChange = { raw -> updateCategoryPercent(index, raw) },
                                        label = {
                                            Text(if (reserveCategory) "Ручной резерв, %" else "Доля, %")
                                        },
                                        modifier = Modifier.weight(1f),
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                        colors = themedDialogOutlinedTextFieldColors()
                                    )
                                    if (!reserveCategory) {
                                        TextButton(onClick = {
                                            val updatedCategories = cats.filterIndexed { idx, _ -> idx != index }.toMutableList()
                                            val updatedTexts = categoryPercentTexts.filterIndexed { idx, _ -> idx != index }.toMutableList()
                                            cats = updatedCategories
                                            categoryPercentTexts = updatedTexts
                                            sourceNames = sourceNames.filterIndexed { idx, _ -> idx != index }
                                        }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        when {
                                            reserveCategory -> "Ручной резерв всегда защищён"
                                            alwaysProtected -> "Накопления всегда защищены"
                                            else -> "Не передавать остаток другим категориям"
                                        },
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Switch(
                                        checked = isProtected || alwaysProtected,
                                        enabled = !alwaysProtected,
                                        onCheckedChange = { checked ->
                                            cats = cats.toMutableList().also {
                                                it[index] = it[index].copy(protectedFromRedistribution = checked)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                        item { OutlinedButton(onClick={
                            cats=cats+BudgetCategory("",0.0)
                            categoryPercentTexts=categoryPercentTexts+""
                            sourceNames=sourceNames+""
                        },modifier=Modifier.fillMaxWidth()) { Text("Добавить категорию") } }
                        item {
                            val percentTotal = parsedCategoryPercents.sumOf { it ?: 0.0 }
                            if (percentTotal > 100.0) {
                                Text(
                                    "Сумма долей не должна превышать 100%.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                    "bank" -> Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text("Импорт банковских операций", fontWeight=FontWeight.Bold)
                        BankNotificationSourcesSettingsSection()
                        Text(
                            "Ожидают добавления: $pendingBankNotificationCount",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Последнее уведомление: " + bankListenerDiagnostics.lastNotificationAtMillis
                                .takeIf { it > 0L }
                                ?.let { timestamp ->
                                    runCatching {
                                        DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
                                            .withZone(java.time.ZoneId.systemDefault())
                                            .format(java.time.Instant.ofEpochMilli(timestamp))
                                    }.getOrDefault("—")
                                }.orEmpty().ifBlank { "—" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick=onEnableBankNotificationAccess,
                            modifier=Modifier.fillMaxWidth()
                        ) {
                            Text(if(bankNotificationAccessEnabled) "Открыть настройки доступа Android" else "Предоставить доступ к уведомлениям")
                        }
                        OutlinedButton(
                            onClick=onRefreshBankImportStatus,
                            modifier=Modifier.fillMaxWidth()
                        ) { Text("Обновить состояние импорта") }
                        OutlinedButton(
                            onClick=onImportBankStatement,
                            modifier=Modifier.fillMaxWidth()
                        ) { Text("Импортировать банковскую выписку (CSV, XLSX, OFX)") }
                        Text(
                            "CSV, XLSX и OFX будут проверены до записи. Повторы и неоднозначные операции автоматически не добавляются.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick=onOpenBankNotificationQueue,
                            modifier=Modifier.fillMaxWidth()
                        ) {
                            Text(if (pendingBankNotificationCount > 0)
                                "Открыть историю ($pendingBankNotificationCount)"
                                else "Открыть историю операций")
                        }
                    }
                    "export" -> Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text("Импорт и экспорт Excel",fontWeight=FontWeight.Bold)
                        Text("Перенос операций выполняется без удаления текущих данных. Повторяющиеся операции пропускаются. Резервная копия приложения находится в отдельном разделе.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(onClick=onExportExcel,modifier=Modifier.fillMaxWidth()) { Text("Экспорт полного отчёта в Excel (.xlsx)") }
                        OutlinedButton(onClick=onImportExcel,modifier=Modifier.fillMaxWidth()) { Text("Импорт операций из Excel (.xlsx)") }
                        Text("Для импорта в книге должен быть лист «Операции» со столбцами: Дата, Описание, Категория, Сумма.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    "backup" -> Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text("Резервное копирование",fontWeight=FontWeight.Bold)
                        Text("Резервные копии предназначены для восстановления данных приложения.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Автокопия создаётся через 10 минут после последнего изменения. Хранятся до 7 последних дневных копий. Выбери папку облачного хранилища, чтобы копии сохранялись вне телефона.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if(externalBackupFolder.isNullOrBlank()) "Автоматическое сохранение во внешнюю папку выключено" else "Автоматическое сохранение во внешнюю папку включено",style=MaterialTheme.typography.bodySmall)
                        externalBackupLastSuccess?.let { Text("Последняя внешняя копия: $it",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }
                        externalBackupLastError?.let { Text("Ошибка внешнего резервирования: $it",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error) }
                        OutlinedButton(onClick=onChooseExternalFolder,modifier=Modifier.fillMaxWidth()) { Text(if(externalBackupFolder.isNullOrBlank()) "Выбрать папку для автокопий" else "Изменить папку автокопий") }
                        if(!externalBackupFolder.isNullOrBlank()) OutlinedButton(onClick=onClearExternalFolder,modifier=Modifier.fillMaxWidth()) { Text("Отключить внешние автокопии") }
                        OutlinedButton(onClick=onBackup,modifier=Modifier.fillMaxWidth()) { Text("Создать резервную копию вручную") }
                        if(hasAutomaticBackup) OutlinedButton(onClick=onRestoreAutomatic,modifier=Modifier.fillMaxWidth()) { Text("Восстановить автокопию приложения") }
                        OutlinedButton(onClick=onRestore,modifier=Modifier.fillMaxWidth()) { Text("Восстановить из файла") }
                        if(hasPreviousRestoreBackup) OutlinedButton(onClick=onRestorePrevious,modifier=Modifier.fillMaxWidth()) { Text("Отменить последнее восстановление") }
                    }
                    "reset" -> Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text("Полный сброс данных",fontWeight=FontWeight.Bold)
                        Text("Удалит все операции, доходы, категории, настройки бюджета и локальные резервные копии. Внешние файлы, которые ты ранее экспортировал или сохранил в облачную папку, останутся отдельно.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(
                            onClick=onRequestReset,
                            modifier=Modifier.fillMaxWidth(),
                            colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error,contentColor=Color.White)
                        ) { Text("Полностью сбросить данные") }
                    }
                }
            }
        },
        confirmButton={
            Button(
                onClick={
                    if(validIncome!=null && validIncome.isFinite() && validIncome>0 &&
                        validSavings!=null && validSavings.isFinite() && validSavings in 0.0..100.0 &&
                        validCategories && validDates) {
                        val finalCategories = cats.mapIndexed { index, category ->
                            category.copy(name = category.name.trim(), percent = parsedCategoryPercents[index] ?: category.percent)
                        }
                        onSave(validIncome,validSavings,finalCategories,parsedFrom!!.toString(),parsedTo!!.toString(),
                            sourceNames.zip(finalCategories).filter{it.first.isNotBlank()}.associate{it.first to it.second.name.trim()})
                    }
                },
                enabled=validIncome!=null && validIncome.isFinite() && validIncome>0 &&
                    validSavings!=null && validSavings.isFinite() && validSavings in 0.0..100.0 &&
                    validCategories && validDates
            ) { Text("Сохранить") }
        },
        dismissButton={TextButton(onClick=onDismiss){Text("Закрыть")}}
    )
}

@Composable
private fun ReportingPeriodSettingsSection(startDay: Int, endDay: Int, onSave: (Int, Int) -> Unit) {
    var startText by remember(startDay) { mutableStateOf(startDay.toString()) }
    var endText by remember(endDay) { mutableStateOf(endDay.toString()) }
    var showConfirmation by remember { mutableStateOf(false) }
    val start = startText.toIntOrNull()
    val end = endText.toIntOrNull()
    val valid = start != null && end != null && start in 1..31 && end in start..31
    val preview = if (valid) runCatching { ReportingPeriodCalculator.propose(YearMonth.now(), start!!, end!!) }.getOrNull() else null
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Два отчётных периода", fontWeight = FontWeight.Bold)
        OutlinedTextField(value=startText,onValueChange={startText=it.filter(Char::isDigit).take(2)},label={Text("Начало первого окна (день месяца)")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true,modifier=Modifier.fillMaxWidth(), colors = themedDialogOutlinedTextFieldColors())
        OutlinedTextField(value=endText,onValueChange={endText=it.filter(Char::isDigit).take(2)},label={Text("Окончание первого окна (день месяца)")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true,modifier=Modifier.fillMaxWidth(), colors = themedDialogOutlinedTextFieldColors())
        if (preview != null) {
            val firstDays = java.time.temporal.ChronoUnit.DAYS.between(preview.first.start, preview.first.end) + 1
            val secondDays = java.time.temporal.ChronoUnit.DAYS.between(preview.second.start, preview.second.end) + 1
            Text("Первый период: ${preview.first.start.format(DateTimeFormatter.ofPattern("dd.MM"))} — ${preview.first.end.format(DateTimeFormatter.ofPattern("dd.MM"))} · $firstDays дн.")
            Text("Второй период: ${preview.second.start.format(DateTimeFormatter.ofPattern("dd.MM"))} — ${preview.second.end.format(DateTimeFormatter.ofPattern("dd.MM"))} · $secondDays дн.")
            Text("Второй период автоматически занимает все оставшиеся дни до начала следующего первого периода. Периоды не пересекаются и не оставляют пропусков; длительность рассчитывается по календарю, включая февраль и високосный год.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        } else Text("Укажи корректные дни: окончание первого периода не может быть раньше начала.",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
        Button(onClick={if(valid) showConfirmation=true},enabled=valid,modifier=Modifier.fillMaxWidth()) { Text("Проверить второе окно") }
    }
    if (showConfirmation && preview != null && start != null && end != null) {
        AppAlertDialog(
                onDismissRequest={showConfirmation=false},
            title={Text("Подтвердить отчётные окна")},
            text={
                Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("Первое окно: ${preview.first.start.format(DateTimeFormatter.ofPattern("dd.MM"))} — ${preview.first.end.format(DateTimeFormatter.ofPattern("dd.MM"))}")
                    Text("Второе окно: ${preview.second.start.format(DateTimeFormatter.ofPattern("dd.MM"))} — ${preview.second.end.format(DateTimeFormatter.ofPattern("dd.MM"))}")
                    Text("Второе окно автоматически заполнит оставшиеся календарные дни до следующего первого окна.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton={Button(onClick={showConfirmation=false;onSave(start,end)}){Text("Подтвердить")}},
            dismissButton={
                Row {
                    TextButton(onClick={showConfirmation=false}){Text("Изменить период")}
                    TextButton(onClick={startText=startDay.toString();endText=endDay.toString();showConfirmation=false}){Text("Отменить действие")}
                }
            }
        )
    }
}

@Composable
private fun PeriodEditorDialog(start:String,end:String,onDismiss:()->Unit,onSave:(String,String)->Unit) {
    var from by remember(start) { mutableStateOf(runCatching { LocalDate.parse(start).format(DateTimeFormatter.ofPattern("ddMMyyyy")) }.getOrDefault("")) }
    var to by remember(end) { mutableStateOf(runCatching { LocalDate.parse(end).format(DateTimeFormatter.ofPattern("ddMMyyyy")) }.getOrDefault("")) }
    val parsedFrom = parseUserDate(from)
    val parsedTo = parseUserDate(to)
    val valid = parsedFrom != null && parsedTo != null && !parsedTo.isBefore(parsedFrom)
    AppAlertDialog(
                onDismissRequest=onDismiss,title={Text("Отчётный период")},text={
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("Укажи любые даты. Например, с 1-го по 14-е число или с 1-го по конец месяца.")
            OutlinedTextField(from,{from=it.filter(Char::isDigit).take(8)},label={Text("Начало (ДД.ММ.ГГГГ)")},placeholder={Text("ДД.ММ.ГГГГ")},visualTransformation=DateDigitsVisualTransformation,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            OutlinedTextField(to,{to=it.filter(Char::isDigit).take(8)},label={Text("Окончание (ДД.ММ.ГГГГ)")},placeholder={Text("ДД.ММ.ГГГГ")},visualTransformation=DateDigitsVisualTransformation,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            if(!valid) Text("Проверь даты и порядок периода.",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
        }
    },confirmButton={Button(onClick={if(valid) onSave(parsedFrom!!.toString(),parsedTo!!.toString())},enabled=valid){Text("Применить")}},dismissButton={TextButton(onClick=onDismiss){Text("Отмена")}})
}

@Composable
private fun CategoryManagerDialog(
    categories: List<BudgetCategory>,
    onDismiss: () -> Unit,
    onAdd: (String, Double) -> Boolean,
    onDelete: (BudgetCategory) -> Unit,
    onEdit: (BudgetCategory) -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Категории бюджета") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Существующие категории", fontWeight = FontWeight.SemiBold)
                Divider()
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())
                ) {
                    categories.forEach { cat ->
                        val automaticReserve = cat.name.equals(
                            BudgetAllocationCalculator.RESERVE_CATEGORY,
                            ignoreCase = true
                        )
                        Surface(
                            modifier = Modifier.fillMaxWidth().height(if (automaticReserve) 54.dp else 42.dp),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize().padding(start = 14.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        cat.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1
                                    )
                                    if (automaticReserve) {
                                        Text(
                                            "Автоматический остаток · ${String.format(Locale("ru", "RU"), "%.1f", cat.percent)}%",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                }
                                if (!automaticReserve) {
                                    IconButton(
                                        onClick = { onEdit(cat) },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            Icons.Outlined.Edit,
                                            contentDescription = "Изменить категорию",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { onDelete(cat) },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            Icons.Outlined.Close,
                                            contentDescription = "Удалить категорию",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = { showAddDialog = true },
                    modifier = Modifier.weight(1f).height(40.dp),
                    shape = RoundedCornerShape(50)
                ) {
                    Text("＋ Добавить категорию", maxLines = 1)
                }
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text("Готово")
                }
            }
        },
        dismissButton = {}
    )

    if (showAddDialog) {
        CategoryAddDialog(
            categories = categories,
            onDismiss = { showAddDialog = false },
            onAdd = { name, percent ->
                val added = onAdd(name, percent)
                if (added) showAddDialog = false
                added
            }
        )
    }
}

@Composable
private fun CategoryAddDialog(
    categories: List<BudgetCategory>,
    onDismiss: () -> Unit,
    onAdd: (String, Double) -> Boolean
) {
    var name by remember { mutableStateOf("") }
    var percent by remember { mutableStateOf("0") }
    var validationMessage by remember { mutableStateOf<String?>(null) }
    val parsedPercent = percent.replace(',', '.').toDoubleOrNull()
    val validPercent = parsedPercent != null && parsedPercent.isFinite() && parsedPercent in 0.0..100.0
    val cleanName = name.trim()
    val duplicate = cleanName.isNotBlank() && categories.any { it.name.equals(cleanName, true) }

    AppAlertDialog(
                onDismissRequest = onDismiss,
        title = { Text("Добавить категорию") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it.take(40)
                        validationMessage = null
                    },
                    label = { Text("Название категории") },
                    placeholder = { Text("Например, Одежда") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                , colors = themedDialogOutlinedTextFieldColors())
                OutlinedTextField(
                    value = percent,
                    onValueChange = {
                        percent = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }.take(6)
                        validationMessage = null
                    },
                    label = { Text("Доля бюджета, %") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                , colors = themedDialogOutlinedTextFieldColors())
                if (validationMessage != null) {
                    Text(
                        validationMessage!!,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    when {
                        cleanName.isBlank() -> validationMessage = "Введи название категории."
                        duplicate -> validationMessage = "Такая категория уже существует."
                        !validPercent -> validationMessage = "Укажи долю от 0 до 100%."
                        !onAdd(cleanName, parsedPercent!!) ->
                            validationMessage = "Не удалось добавить категорию. Проверь название."
                    }
                },
                enabled = cleanName.isNotBlank() && !duplicate && validPercent
            ) { Text("Добавить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}
@Composable
private fun OverviewPeriodCategoryShareEditDialog(
    categoryName: String,
    initialPercent: Double,
    periodStart: String,
    periodEnd: String,
    onDismiss: () -> Unit,
    onSave: (Double) -> Unit
) {
    var percent by remember(categoryName, periodStart, periodEnd, initialPercent) {
        mutableStateOf(formatPercentInput(initialPercent))
    }
    val value = percent.replace(',', '.').toDoubleOrNull()
    val dateFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
    val periodLabel = runCatching {
        "${LocalDate.parse(periodStart).format(dateFormatter)} — ${LocalDate.parse(periodEnd).format(dateFormatter)}"
    }.getOrDefault("$periodStart — $periodEnd")

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Изменить долю периода") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(categoryName, fontWeight = FontWeight.SemiBold)
                Text(
                    "Отчётный период: $periodLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = percent,
                    onValueChange = { percent = it },
                    label = { Text("Доля бюджета в выбранном периоде, %") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    colors = themedDialogOutlinedTextFieldColors()
                )
                Text(
                    "Значение соответствует проценту на карточке обзора. Уже применённые переносы учитываются при сохранении.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (value != null) onSave(value) },
                enabled = value != null && value in 0.0..100.0
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

@Composable
private fun OverviewPeriodCategorySharePlanDialog(
    initialShares: List<Pair<String, Double>>,
    totalPeriodBudget: Double,
    periodStart: String,
    periodEnd: String,
    onDismiss: () -> Unit,
    onSave: (Map<String, Double>) -> Unit
) {
    var values by remember(initialShares, periodStart, periodEnd) {
        mutableStateOf(initialShares.associate {
            it.first to formatPercentInput(it.second)
        })
    }
    val parsedValues = values.mapValues { (_, text) ->
        text.replace(',', '.').toDoubleOrNull()
    }
    val allValuesValid = parsedValues.values.all { value ->
        value != null && value.isFinite() && value in 0.0..100.0
    }
    val assignedTotal = parsedValues.values.sumOf { it ?: 0.0 }
    val unallocatedPercent = (100.0 - assignedTotal).coerceAtLeast(0.0)
    val overAllocatedPercent = (assignedTotal - 100.0).coerceAtLeast(0.0)
    val overAllocatedAmount = totalPeriodBudget.coerceAtLeast(0.0) * overAllocatedPercent / 100.0
    val canSave = allValuesValid && assignedTotal <= 100.000001
    val dateFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
    val periodLabel = runCatching {
        "${LocalDate.parse(periodStart).format(dateFormatter)} — ${LocalDate.parse(periodEnd).format(dateFormatter)}"
    }.getOrDefault("$periodStart — $periodEnd")

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Доли бюджета на период") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Отчётный период: $periodLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Измени доли категорий, включая ручной резерв. Свободный остаток останется виртуальным буфером и не будет записан как категория.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                initialShares.forEach { (name, _) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            name,
                            modifier = Modifier.weight(1f),
                            fontWeight = FontWeight.Medium,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        OutlinedTextField(
                            value = values[name].orEmpty(),
                            onValueChange = { next -> values = values + (name to next) },
                            label = { Text("Доля, %") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.width(124.dp),
                            colors = themedDialogOutlinedTextFieldColors()
                        )
                    }
                }
                Divider()
                if (overAllocatedPercent > 0.000001) {
                    Text(
                        "Превышение общего лимита: ${String.format(Locale("ru", "RU"), "%.3f", overAllocatedPercent)}% · ${moneyWithKopecks(overAllocatedAmount)}",
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    Text(
                        "Нераспределённые средства: ${String.format(Locale("ru", "RU"), "%.3f", unallocatedPercent)}%",
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    "Ручной резерв входит в распределённые категории и редактируется выше. Буфер не сохраняется как расходная категория.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Распределено: ${String.format(Locale("ru", "RU"), "%.1f", assignedTotal)}% / 100%",
                    fontWeight = FontWeight.SemiBold,
                    color = if (canSave) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
                )
                if (!allValuesValid) {
                    Text(
                        "Укажи корректные значения от 0 до 100%.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val result = parsedValues.mapNotNull { (name, value) ->
                        value?.let { name to it }
                    }.toMap()
                    onSave(result)
                },
                enabled = canSave
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

@Composable
private fun CategoryEditDialog(category:BudgetCategory,onDismiss:()->Unit,onSave:(String,Double)->Unit) {
    var name by remember(category.name) { mutableStateOf(category.name) }
    var percent by remember(category.name) { mutableStateOf(category.percent.toString()) }
    val value=percent.replace(',','.').toDoubleOrNull()
    AppAlertDialog(
                onDismissRequest=onDismiss,title={Text("Изменить категорию")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name,{name=it},label={Text("Название категории")},singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            OutlinedTextField(percent,{percent=it},label={Text("Доля бюджета, %")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal), colors = themedDialogOutlinedTextFieldColors())
        }
    },confirmButton={Button(onClick={if(name.isNotBlank()&&value!=null&&value>=0) onSave(name.trim(),value)},enabled=name.isNotBlank()&&value!=null&&value>=0){Text("Сохранить")}},dismissButton={TextButton(onClick=onDismiss){Text("Отмена")}})
}

private fun plannedForPeriod(income: Double, percent: Double, start: String, end: String): Double =
    AnalyticsBudgetCalculator.proratedPeriodBudget(
        monthlyIncome = income,
        categoryPercent = percent,
        start = LocalDate.parse(start),
        end = LocalDate.parse(end)
    )

private fun money(value:Double):String = String.format(Locale("ru","RU"),"%,.0f ₽",value)

private fun moneyWithKopecks(value: Double): String =
    String.format(Locale("ru", "RU"), "%,.2f ₽", value)

private fun formatPercentInput(value: Double): String =
    BigDecimal.valueOf(value)
        .setScale(8, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString()


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExpenseEditDialog(
    expense: Expense,
    categories: List<BudgetCategory>,
    onDismiss: () -> Unit,
    onSave: (Expense) -> Unit,
    onDelete: () -> Unit
) {
    var title by remember(expense.id) { mutableStateOf(expense.title) }
    var amount by remember(expense.id) { mutableStateOf(expense.amount.toString()) }
    var category by remember(expense.id) { mutableStateOf(expense.category) }
    var date by remember(expense.id) { mutableStateOf(runCatching { LocalDate.parse(expense.date).format(DateTimeFormatter.ofPattern("ddMMyyyy")) }.getOrDefault("")) }
    var expanded by remember { mutableStateOf(false) }
    AppAlertDialog(
                onDismissRequest=onDismiss,
        title={Text("Изменить расход")},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(title,{title=it},label={Text("Описание")},singleLine=true, colors = themedDialogOutlinedTextFieldColors())
                OutlinedTextField(amount,{amount=it},label={Text("Сумма, ₽")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
                ExposedDropdownMenuBox(expanded=expanded,onExpandedChange={expanded=it}) {
                    OutlinedTextField(value=category,onValueChange={},modifier=Modifier.menuAnchor(),readOnly=true,label={Text("Категория")},trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded)}, colors = themedDialogOutlinedTextFieldColors())
                    ExposedDropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) { categories.forEach { DropdownMenuItem(text={Text(it.name)},onClick={category=it.name;expanded=false}) } }
                }
                OutlinedTextField(date,{date=it.filter(Char::isDigit).take(8)},label={Text("Дата (ДД.ММ.ГГГГ)")},placeholder={Text("ДД.ММ.ГГГГ")},visualTransformation=DateDigitsVisualTransformation,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true, colors = themedDialogOutlinedTextFieldColors())
            }
        },
        confirmButton={
            Button(onClick={
                val v=amount.replace(',','.').toDoubleOrNull()
                if(title.isNotBlank() && v!=null && v>0 && parseUserDate(date)!=null)
                    onSave(expense.copy(title=title,category=category,amount=v,date=parseUserDate(date)!!.toString()))
            },enabled=title.isNotBlank() && (amount.replace(',','.').toDoubleOrNull() ?: 0.0)>0 && parseUserDate(date)!=null) { Text("Сохранить") }
        },
        dismissButton={
            Row {
                TextButton(onClick=onDelete) { Text("Удалить",color=MaterialTheme.colorScheme.error) }
                TextButton(onClick=onDismiss) { Text("Отмена") }
            }
        }
    )
}


private data class VoiceExpenseDraft(
    val title: String,
    val category: String,
    val amount: Double,
    val date: String,
    val sourcePhrase: String = "",
    val isIncome: Boolean = false,
    val isCategoryAdd: Boolean = false,
    val isCategoryEdit: Boolean = false,
    val isEdit: Boolean = false,
    val isCategoryRename: Boolean = false,
    val isIncomeEdit: Boolean = false,
    val isIncomeEntryEdit: Boolean = false,
    val isDelete: Boolean = false,
    val recognitionConfidence: Float? = null,
    val lowConfidenceAmountToken: Boolean = false,
    val recognizedAmountAlternatives: List<Double> = emptyList()
)

internal fun createOfflineSpeechRecognizerIntent(): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU")
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_CONFIDENCE, true)
        }
    }

internal fun startOfflineSpeechRecognition(
    context: Context,
    recognizer: SpeechRecognizer,
    onResult: (List<VoiceRecognitionCandidate>) -> Unit,
    onError: (Int) -> Unit
) {
    val errorCallback = onError
    recognizer.setRecognitionListener(object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onError(error: Int) { errorCallback(error) }
        @Suppress("NewApi")
        override fun onResults(results: Bundle?) {
            val recognizedTexts = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.toList()
                .orEmpty()
            val confidenceScores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
            val wordConfidenceParts = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                results?.getParcelableArrayList(
                    SpeechRecognizer.RECOGNITION_PARTS,
                    android.speech.RecognitionPart::class.java
                )?.map { part ->
                    VoiceRecognitionWordConfidence(part.rawText, part.confidenceLevel)
                }.orEmpty()
            } else {
                emptyList()
            }
            var candidates = buildVoiceRecognitionCandidates(
                recognizedTexts,
                confidenceScores,
                wordConfidenceParts
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val spanAlternatives = results?.getParcelableArrayList(
                    SpeechRecognizer.RESULTS_ALTERNATIVES,
                    android.speech.AlternativeSpans::class.java
                )?.mapIndexed { resultIndex, alternativeSet ->
                    val originalText = recognizedTexts.getOrNull(resultIndex).orEmpty()
                    val leadingWhitespace = originalText.takeWhile { it.isWhitespace() }.length
                    alternativeSet.spans.map { span ->
                        VoiceRecognitionSpanAlternative(
                            startPosition = span.startPosition - leadingWhitespace,
                            endPosition = span.endPosition - leadingWhitespace,
                            alternatives = span.alternatives
                        )
                    }
                }.orEmpty()
                candidates = buildVoiceNumericAlternativeCandidates(candidates, spanAlternatives)
            }
            if (candidates.isEmpty()) onError(SpeechRecognizer.ERROR_NO_MATCH) else onResult(candidates)
        }
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    })
    recognizer.startListening(createOfflineSpeechRecognizerIntent())


}
