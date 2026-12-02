package ru.scooblydoon.thunbudget

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

/**
 * Result of an explicit full-budget reset. Cleanup warnings are reported
 * separately because the Room transaction may already have committed.
 */
internal data class RoomBudgetResetResult(
    override val snapshot: BudgetScreenDataSnapshot,
    override val cleanupWarnings: List<String>
) : BudgetResetOutcome

/**
 * Room reset adapter for the post-cutover app.
 *
 * The database reset itself is one verified SQLite transaction. The local
 * Room selector and migration marker are deliberately retained: clearing
 * either would make the application fall back to stale legacy data or expose
 * an uninitialized database. The internal migration rollback snapshot is also
 * retained until migration acceptance.
 */
internal class RoomBudgetResetDataSource(
    context: Context,
    private val provider: RoomBudgetRepositoryProvider,
    automaticBackupDirectory: File = File(context.applicationContext.filesDir, "room-automatic-backups"),
    actionUndoDirectory: File = File(context.applicationContext.filesDir, "room-action-undo"),
    restoreSafetyDirectory: File = File(context.applicationContext.filesDir, "room-backup-v2-safety"),
    preferencesFileName: String = "thunbudget",
    private val refreshWidgets: (() -> Unit)? = null
) : BudgetResetDataSource {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(preferencesFileName, Context.MODE_PRIVATE)
    private val automaticBackupWriter = RoomAutomaticBackupWriter(
        context = appContext,
        directory = automaticBackupDirectory,
        preferencesFileName = preferencesFileName
    )
    private val actionUndoSnapshots = RoomBackupV2SafetySnapshotStore(
        directory = actionUndoDirectory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
        maxSnapshots = 1
    )
    private val restoreSafetySnapshots = RoomBackupV2SafetySnapshotStore(
        directory = restoreSafetyDirectory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess }
    )

    override suspend fun reset(
        currentPeriodStart: String,
        currentPeriodEnd: String,
        selectedReportingPeriod: Int
    ): RoomBudgetResetResult = withContext(Dispatchers.IO) {
        val start = LocalDate.parse(currentPeriodStart).toString()
        val end = LocalDate.parse(currentPeriodEnd).toString()
        require(!LocalDate.parse(end).isBefore(LocalDate.parse(start))) {
            "Окончание отчётного периода раньше его начала."
        }
        require(selectedReportingPeriod in 0..1) {
            "После сброса должен быть выбран один из двух стандартных отчётных периодов."
        }
        check(preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
            "Сброс Room недоступен, пока Room не выбрана активным хранилищем."
        }

        val externalBackupFolder = preferences.getString(ExternalBackupSettings.URI_KEY, null)
        var releaseExternalBackupPermission = false
        val resetResult = provider.withExclusiveRepository { repository ->
            val resetDomain = repository.updateDomainSnapshot { current ->
                val settings = requireNotNull(current.budgetSettings) {
                    "В Room отсутствуют настройки бюджета."
                }
                current.copy(
                    expenses = emptyList(),
                    incomeEntries = emptyList(),
                    categories = DEFAULT_CATEGORIES,
                    reportingPeriodCategoryPlans = emptyMap(),
                    recurringPayments = emptyList(),
                    flexiblePeriods = emptyList(),
                    manualCategoryAllocations = null,
                    budgetRedistributionTransfers = emptyList(),
                    budgetSettings = settings.copy(
                        baseIncomeMinorUnits = DEFAULT_INCOME_MINOR_UNITS,
                        savingsGoalPercent = DEFAULT_SAVINGS_GOAL_PERCENT,
                        reportingFirstStartDay = DEFAULT_FIRST_PERIOD_START_DAY,
                        reportingFirstEndDay = DEFAULT_FIRST_PERIOD_END_DAY,
                        currentPeriodStartIso = start,
                        currentPeriodEndIso = end,
                        selectedReportingPeriod = selectedReportingPeriod,
                        autoRedistributionEnabled = false,
                        analyticsAutoAllocationEnabled = false,
                        manualCategoryAllocationSnapshotPresent = false
                    )
                )
            }

            val warnings = mutableListOf<String>()
            // Once SQLite commits the destructive reset, finish the local
            // cleanup even if the caller's UI coroutine is cancelled.
            withContext(NonCancellable) {
                try {
                    actionUndoSnapshots.clear()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    warnings += "Не удалось полностью очистить точку отмены последнего действия: " +
                        (error.message ?: "ошибка файлового хранилища.")
                }
                try {
                    restoreSafetySnapshots.clear()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    warnings += "Не удалось полностью очистить локальные копии восстановления: " +
                        (error.message ?: "ошибка файлового хранилища.")
                }
                try {
                    automaticBackupWriter.clearHistory()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    warnings += "Не удалось полностью очистить историю автокопий Room: " +
                        (error.message ?: "ошибка файлового хранилища.")
                }

                val resetAt = System.currentTimeMillis()
                val preferencesCleared = preferences.edit()
                    .clear()
                    .putBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, true)
                    .putLong(RoomActionUndoWriter.RESET_CUTOFF_KEY, resetAt)
                    .commit()
                releaseExternalBackupPermission =
                    preferencesCleared && !externalBackupFolder.isNullOrBlank()

                if (!preferencesCleared) {
                    warnings += "Не удалось очистить локальные настройки устройства."
                } else {
                    try {
                        // Replace the legacy post-reset empty-state backup
                        // with a clean schema-v2 baseline.
                        automaticBackupWriter.save(repository)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        preferences.edit()
                            .putString(
                                RoomAutomaticBackupWriter.LAST_ERROR_KEY,
                                error.message ?: "Не удалось создать чистую автокопию после сброса."
                            )
                            .commit()
                        warnings += "Данные сброшены, но чистую автоматическую копию сохранить не удалось: " +
                            (error.message ?: "ошибка файлового хранилища.")
                    }
                }
            }

            RoomBudgetResetResult(
                snapshot = BudgetScreenDataMapper.fromRoom(resetDomain),
                cleanupWarnings = warnings
            )
        }

        // Complete device-local cleanup/refresh as part of the committed reset.
        withContext(NonCancellable) {
            val warnings = resetResult.cleanupWarnings.toMutableList()
            if (releaseExternalBackupPermission && !externalBackupFolder.isNullOrBlank()) {
                try {
                    appContext.contentResolver.releasePersistableUriPermission(
                        Uri.parse(externalBackupFolder),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (error: Exception) {
                    warnings += "Не удалось освободить разрешение внешней папки резервного копирования."
                }
            }
            try {
                (refreshWidgets ?: { BudgetWidgetProvider.refreshAll(appContext) }).invoke()
            } catch (error: Exception) {
                warnings += "Не удалось обновить виджеты после сброса."
            }
            resetResult.copy(cleanupWarnings = warnings)
        }
    }

    companion object {
        private const val DEFAULT_INCOME_MINOR_UNITS = 10_000_000L
        private const val DEFAULT_SAVINGS_GOAL_PERCENT = 10.0
        private const val DEFAULT_FIRST_PERIOD_START_DAY = 9
        private const val DEFAULT_FIRST_PERIOD_END_DAY = 23

        private val DEFAULT_CATEGORIES = listOf(
            BudgetCategory("Продукты", 25.0),
            BudgetCategory("Транспорт", 10.0),
            BudgetCategory("Жильё и ЖКХ", 20.0),
            BudgetCategory("Кафе и развлечения", 10.0),
            BudgetCategory("Покупки", 10.0),
            BudgetCategory("Здоровье", 5.0),
            BudgetCategory("Накопления", 10.0),
            BudgetCategory("Прочее", 10.0)
        )
    }
}
