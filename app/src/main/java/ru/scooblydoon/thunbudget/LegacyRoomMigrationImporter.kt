package ru.scooblydoon.thunbudget

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

/**
 * Complete read-back view of the local Room database used to decide whether
 * it is safe to start an import and to reconcile every inserted row.
 */
internal data class LegacyRoomDatabaseSnapshot(
    val expenses: List<ExpenseEntity> = emptyList(),
    val incomeEntries: List<IncomeEntryEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val periodCategoryPlans: List<PeriodCategoryPlanEntity> = emptyList(),
    val recurringPayments: List<RecurringPaymentEntity> = emptyList(),
    val recurringPaymentCompletions: List<RecurringPaymentCompletionEntity> = emptyList(),
    val flexiblePeriods: List<FlexiblePeriodEntity> = emptyList(),
    val manualCategoryAllocations: List<ManualCategoryAllocationEntity> = emptyList(),
    val budgetRedistributionTransfers: List<BudgetRedistributionTransferEntity> = emptyList(),
    val budgetSettings: List<BudgetSettingsEntity> = emptyList(),
    val migrationMarkers: List<LegacyMigrationMarkerEntity> = emptyList()
) {
    fun isCompletelyEmpty(): Boolean =
        expenses.isEmpty() &&
            incomeEntries.isEmpty() &&
            categories.isEmpty() &&
            periodCategoryPlans.isEmpty() &&
            recurringPayments.isEmpty() &&
            recurringPaymentCompletions.isEmpty() &&
            flexiblePeriods.isEmpty() &&
            manualCategoryAllocations.isEmpty() &&
            budgetRedistributionTransfers.isEmpty() &&
            budgetSettings.isEmpty() &&
            migrationMarkers.isEmpty()

    fun matches(batch: LegacyRoomMigrationBatch): Boolean =
        sameRows(expenses, batch.expenses) &&
            sameRows(incomeEntries, batch.incomeEntries) &&
            sameRows(categories, batch.categories) &&
            sameRows(periodCategoryPlans, batch.periodCategoryPlans) &&
            sameRows(recurringPayments, batch.recurringPayments) &&
            sameRows(recurringPaymentCompletions, batch.recurringPaymentCompletions) &&
            sameRows(flexiblePeriods, batch.flexiblePeriods) &&
            sameRows(manualCategoryAllocations, batch.manualCategoryAllocations) &&
            sameRows(budgetRedistributionTransfers, batch.budgetRedistributionTransfers) &&
            sameRows(budgetSettings, listOf(batch.budgetSettings))
}

/**
 * Storage port deliberately requires a real transaction around the entire
 * read/insert/read/marker sequence. Implementations must roll back all writes
 * made in the block when any operation throws.
 */
internal interface LegacyRoomMigrationStore {
    suspend fun <T> inTransaction(block: suspend () -> T): T
    suspend fun readSnapshot(): LegacyRoomDatabaseSnapshot
    suspend fun insertBatch(batch: LegacyRoomMigrationBatch)
    suspend fun insertMigrationMarker(marker: LegacyMigrationMarkerEntity)
    /** Optional post-import structural validation; test stores may keep the default no-op. */
    suspend fun verifyDatabaseIntegrity() = Unit
}

/** Production adapter. The database is passed in explicitly and is not opened by app startup. */
internal class RoomLegacyRoomMigrationStore(
    private val database: ThunBudgetDatabase
) : LegacyRoomMigrationStore {

    override suspend fun <T> inTransaction(block: suspend () -> T): T =
        database.withTransaction { block() }

    override suspend fun readSnapshot(): LegacyRoomDatabaseSnapshot =
        LegacyRoomDatabaseSnapshot(
            expenses = database.expenseDao().getAll(),
            incomeEntries = database.incomeEntryDao().getAll(),
            categories = database.categoryDao().getAll(),
            periodCategoryPlans = database.periodCategoryPlanDao().getAll(),
            recurringPayments = database.recurringPaymentDao().getAll(),
            recurringPaymentCompletions = database.recurringPaymentCompletionDao().getAll(),
            flexiblePeriods = database.flexiblePeriodDao().getAll(),
            manualCategoryAllocations = database.manualCategoryAllocationDao().getAll(),
            budgetRedistributionTransfers = database.budgetRedistributionTransferDao().getAll(),
            budgetSettings = database.budgetSettingsDao().getAll(),
            migrationMarkers = database.legacyMigrationMarkerDao().getAll()
        )

    override suspend fun insertBatch(batch: LegacyRoomMigrationBatch) {
        // No destructive writes are allowed here. The importer accepts only a
        // completely empty database and uses the legacy IDs as the Room keys.
        database.expenseDao().upsertAll(batch.expenses)
        database.incomeEntryDao().upsertAll(batch.incomeEntries)
        database.categoryDao().upsertAll(batch.categories)
        database.periodCategoryPlanDao().upsertAll(batch.periodCategoryPlans)
        database.recurringPaymentDao().upsertAll(batch.recurringPayments)
        // The completion rows reference recurring payment templates.
        database.recurringPaymentCompletionDao().upsertAll(batch.recurringPaymentCompletions)
        database.flexiblePeriodDao().upsertAll(batch.flexiblePeriods)
        database.manualCategoryAllocationDao().upsertAll(batch.manualCategoryAllocations)
        database.budgetRedistributionTransferDao().upsertAll(batch.budgetRedistributionTransfers)
        database.budgetSettingsDao().upsert(batch.budgetSettings)
    }

    override suspend fun insertMigrationMarker(marker: LegacyMigrationMarkerEntity) {
        database.legacyMigrationMarkerDao().upsert(marker)
    }

    override suspend fun verifyDatabaseIntegrity() {
        val snapshot = try {
            RoomBudgetRepository(database).readSnapshot()
        } catch (error: Exception) {
            if (error is CancellationException || error is SQLiteException ||
                RoomDatabaseCorruptionClassifier.isCorruption(error)
            ) throw error
            throw RoomDatabaseIntegrityException(
                "Не удалось проверить импортированный снимок Room.",
                error
            )
        }

        try {
            verifyRoomDatabaseQuickCheck(database)
        } catch (error: Exception) {
            if (error is CancellationException || error is SQLiteException ||
                RoomDatabaseCorruptionClassifier.isCorruption(error)
            ) throw error
            throw RoomDatabaseIntegrityException(
                "SQLite quick_check не подтвердил структуру базы Room.",
                error
            )
        }

        try {
            RoomBackupV2Codec.encode(snapshot, emptyMap())
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw RoomDatabaseIntegrityException(
                "Импортированные данные Room не прошли проверку доменных инвариантов.",
                error
            )
        }
    }
}

internal enum class LegacyRoomMigrationImportResult {
    IMPORTED,
    ALREADY_IMPORTED
}

/**
 * One-shot, idempotent SharedPreferences-to-Room importer.
 *
 * The marker is written only after every table has been read back and matched
 * to the conversion batch. A repeated import with the same fingerprint is a
 * no-op only when the stored rows still reconcile exactly. A different source
 * fingerprint, or any non-empty unmarked database, is a hard stop.
 */
internal class LegacyRoomMigrationImporter(
    private val store: LegacyRoomMigrationStore
) {
    companion object {
        private val FINGERPRINT_PATTERN = Regex("""^[0-9a-f]{64}$""")
    }

    suspend fun import(
        batch: LegacyRoomMigrationBatch,
        completedAtEpochMillis: Long
    ): LegacyRoomMigrationImportResult {
        require(FINGERPRINT_PATTERN.matches(batch.sourceFingerprint)) {
            "Некорректный отпечаток исходных данных Room-миграции."
        }
        require(completedAtEpochMillis >= 0L)

        return store.inTransaction {
            val before = store.readSnapshot()
            val migrationMarkers = before.migrationMarkers.filter {
                it.migrationKey == LegacyRoomMigrationMapper.MIGRATION_KEY
            }

            if (migrationMarkers.isNotEmpty()) {
                require(migrationMarkers.size == 1 && before.migrationMarkers.size == 1) {
                    "В Room обнаружены повторяющиеся или посторонние маркеры миграции."
                }
                val existingMarker = migrationMarkers.single()
                require(existingMarker.sourceFingerprint == batch.sourceFingerprint) {
                    "Room уже содержит данные из другого исходного снимка. Автоматическая перезапись запрещена."
                }
                require(before.matches(batch)) {
                    "Маркер Room-миграции найден, но сохранённые данные не совпадают с исходным снимком."
                }
                require(existingMarker.completedAtEpochMillis >= 0L)
                LegacyRoomMigrationImportResult.ALREADY_IMPORTED
            } else {
                require(before.isCompletelyEmpty()) {
                    "Room уже содержит данные без маркера этой миграции. Импорт остановлен без перезаписи."
                }

                store.insertBatch(batch)

                val afterInsert = store.readSnapshot()
                require(afterInsert.migrationMarkers.isEmpty()) {
                    "Маркер появился до проверки импортированных таблиц."
                }
                require(afterInsert.matches(batch)) {
                    "Контрольная сверка Room после импорта не совпала. Транзакция будет отменена."
                }

                val marker = batch.migrationMarker(completedAtEpochMillis)
                store.insertMigrationMarker(marker)

                val afterMarker = store.readSnapshot()
                require(afterMarker.matches(batch)) {
                    "Данные Room изменились при записи маркера миграции."
                }
                require(afterMarker.migrationMarkers == listOf(marker)) {
                    "Не удалось подтвердить единственный маркер Room-миграции."
                }

                LegacyRoomMigrationImportResult.IMPORTED
            }
        }
    }
}

private fun <T> sameRows(actual: List<T>, expected: List<T>): Boolean =
    actual.size == expected.size && actual.toSet() == expected.toSet()
