package ru.scooblydoon.thunbudget

import androidx.room.withTransaction
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

/**
 * Read-only snapshot of all application-owned Room data.
 * The migration marker is intentionally included so callers can verify that
 * the original SharedPreferences import remains the committed source.
 */
internal data class RoomBudgetSnapshot(
    val expenses: List<ExpenseEntity>,
    val incomeEntries: List<IncomeEntryEntity>,
    val categories: List<CategoryEntity>,
    val periodCategoryPlans: List<PeriodCategoryPlanEntity>,
    val recurringPayments: List<RecurringPaymentEntity>,
    val recurringPaymentCompletions: List<RecurringPaymentCompletionEntity>,
    val flexiblePeriods: List<FlexiblePeriodEntity>,
    val manualCategoryAllocations: List<ManualCategoryAllocationEntity>,
    val budgetRedistributionTransfers: List<BudgetRedistributionTransferEntity>,
    val budgetSettings: BudgetSettingsEntity?,
    val migrationMarkers: List<LegacyMigrationMarkerEntity>
)

internal data class RoomBackupV2RestoreResult(
    val migrationMarker: LegacyMigrationMarkerEntity,
    val retainedPreferences: Map<String, Any>,
    val backupCreatedAt: String
)

internal data class RoomBudgetDomainSnapshot(
    val expenses: List<Expense>,
    val incomeEntries: List<IncomeEntry>,
    val categories: List<BudgetCategory>,
    val reportingPeriodCategoryPlans: Map<Pair<String, String>, Map<String, Double>>,
    val recurringPayments: List<RecurringPayment>,
    val flexiblePeriods: List<FlexiblePeriodDefinition>,
    val manualCategoryAllocations: List<BudgetCategory>?,
    val budgetRedistributionTransfers: List<AppliedBudgetRedistributionTransfer>,
    val budgetSettings: BudgetSettingsEntity?,
    val migrationMarkers: List<LegacyMigrationMarkerEntity>
)

internal data class RoomRecurringPaymentConfirmationResult(
    /** null means an identical expense was already present and was not duplicated. */
    val expense: Expense?,
    val payment: RecurringPayment,
    /** Existing matching manual expense or newly created expense, for UI reconciliation. */
    val recordedExpense: Expense
)

/**
 * The single application-facing access layer for Room.
 *
 * Every collection replacement is atomic. Money conversion is centralized at
 * the compatibility boundary; database rows and all SQL aggregates remain
 * integer kopecks. Main screens and write adapters use this repository only
 * after the production provider verifies the migration marker and settings.
 */
internal class RoomBudgetRepository(
    private val database: ThunBudgetDatabase
) {
    suspend fun readSnapshot(): RoomBudgetSnapshot = database.withTransaction {
        readSnapshotFromDaos()
    }

    private suspend fun readSnapshotFromDaos(): RoomBudgetSnapshot = RoomBudgetSnapshot(
        expenses = database.expenseDao().getAll(),
        incomeEntries = database.incomeEntryDao().getAll(),
        categories = database.categoryDao().getAll(),
        periodCategoryPlans = database.periodCategoryPlanDao().getAll(),
        recurringPayments = database.recurringPaymentDao().getAll(),
        recurringPaymentCompletions = database.recurringPaymentCompletionDao().getAll(),
        flexiblePeriods = database.flexiblePeriodDao().getAll(),
        manualCategoryAllocations = database.manualCategoryAllocationDao().getAll(),
        budgetRedistributionTransfers = database.budgetRedistributionTransferDao().getAll(),
        budgetSettings = database.budgetSettingsDao().get(BudgetSettingsEntity.SINGLETON_ID),
        migrationMarkers = database.legacyMigrationMarkerDao().getAll()
    )

    suspend fun migrationMarker(): LegacyMigrationMarkerEntity? =
        database.legacyMigrationMarkerDao().get(LegacyRoomMigrationMapper.MIGRATION_KEY)

    suspend fun isMigrationComplete(): Boolean {
        val markers = database.legacyMigrationMarkerDao().getAll()
        if (markers.size != 1) return false
        val marker = markers.single()
        return marker.migrationKey == LegacyRoomMigrationMapper.MIGRATION_KEY &&
            marker.sourceFingerprint.matches(Regex("^[0-9a-f]{64}$")) &&
            marker.completedAtEpochMillis >= 0L
    }

    suspend fun readDomainSnapshot(): RoomBudgetDomainSnapshot =
        toDomainSnapshot(readSnapshot())

    /**
     * Maps a previously loaded, internally consistent Room snapshot without
     * issuing another set of DAO queries. Callers must pass a snapshot read
     * from this repository; migration invariants are checked again here.
     */
    internal fun toDomainSnapshot(snapshot: RoomBudgetSnapshot): RoomBudgetDomainSnapshot {
        requireCompletedMigration(snapshot)
        return RoomBudgetDomainMapper.toDomain(snapshot)
    }

    /**
     * Applies one logical domain change across every Room-owned budget table.
     *
     * The transform runs inside the same SQLite transaction as the read and
     * write. It must be fast, deterministic and side-effect free: no UI work,
     * filesystem access, network calls, or nested repository operations.
     *
     * The migration marker is immutable through this API. This prevents a
     * normal feature write from accidentally bypassing the one-time import
     * gate. All entity conversion and validation happens before the first
     * destructive statement; the final database read-back is compared with
     * the requested rows before the transaction can commit.
     */
    suspend fun updateDomainSnapshot(
        transform: (RoomBudgetDomainSnapshot) -> RoomBudgetDomainSnapshot
    ): RoomBudgetDomainSnapshot = database.withTransaction {
        val before = readSnapshotFromDaos()
        requireCompletedMigration(before)
        val current = RoomBudgetDomainMapper.toDomain(before)
        val requested = transform(current)

        require(requested.migrationMarkers == current.migrationMarkers) {
            "Обычное обновление данных не может изменять маркер миграции Room."
        }
        val requestedSettings = requireNotNull(requested.budgetSettings) {
            "В Room отсутствуют обязательные настройки бюджета."
        }
        val settings = requestedSettings.copy(
            manualCategoryAllocationSnapshotPresent = requested.manualCategoryAllocations != null
        )
        validateBudgetSettings(settings)

        // Prepare and validate every table representation before touching SQLite.
        val expenses = RoomBudgetDomainMapper.toExpenseEntities(requested.expenses)
        val incomeEntries = RoomBudgetDomainMapper.toIncomeEntities(requested.incomeEntries)
        val categories = RoomBudgetDomainMapper.toCategoryEntities(requested.categories)
        val periodPlans = RoomBudgetDomainMapper.toPeriodCategoryPlanEntities(
            requested.reportingPeriodCategoryPlans
        )
        val (recurringPayments, recurringCompletions) =
            RoomBudgetDomainMapper.toRecurringPaymentTables(requested.recurringPayments)
        val flexiblePeriods = RoomBudgetDomainMapper.toFlexiblePeriodEntities(requested.flexiblePeriods)
        val manualAllocations = RoomBudgetDomainMapper.toManualAllocationEntities(
            requested.manualCategoryAllocations
        )
        val redistributionTransfers =
            RoomBudgetDomainMapper.toBudgetRedistributionTransferEntities(
                requested.budgetRedistributionTransfers
            )

        // Clear child tables before parents; all changes remain uncommitted until read-back succeeds.
        database.recurringPaymentCompletionDao().clear()
        database.recurringPaymentDao().clear()
        database.expenseDao().clear()
        database.incomeEntryDao().clear()
        database.categoryDao().clear()
        database.periodCategoryPlanDao().clear()
        database.flexiblePeriodDao().clear()
        database.manualCategoryAllocationDao().clear()
        database.budgetRedistributionTransferDao().clear()

        database.expenseDao().upsertAll(expenses)
        database.incomeEntryDao().upsertAll(incomeEntries)
        database.categoryDao().upsertAll(categories)
        database.periodCategoryPlanDao().upsertAll(periodPlans)
        database.recurringPaymentDao().upsertAll(recurringPayments)
        database.recurringPaymentCompletionDao().upsertAll(recurringCompletions)
        database.flexiblePeriodDao().upsertAll(flexiblePeriods)
        database.manualCategoryAllocationDao().upsertAll(manualAllocations)
        database.budgetRedistributionTransferDao().upsertAll(redistributionTransfers)
        database.budgetSettingsDao().upsert(settings)

        val expected = RoomBudgetSnapshot(
            expenses = expenses,
            incomeEntries = incomeEntries,
            categories = categories,
            periodCategoryPlans = periodPlans,
            recurringPayments = recurringPayments,
            recurringPaymentCompletions = recurringCompletions,
            flexiblePeriods = flexiblePeriods,
            manualCategoryAllocations = manualAllocations,
            budgetRedistributionTransfers = redistributionTransfers,
            budgetSettings = settings,
            migrationMarkers = before.migrationMarkers
        )
        val after = readSnapshotFromDaos()
        check(roomSnapshotsMatch(after, expected)) {
            "Сверка Room после атомарного обновления не совпала. Транзакция будет отменена."
        }
        RoomBudgetDomainMapper.toDomain(after)
    }

    /**
     * Restores a previously verified v2 backup in one Room transaction.
     *
     * The caller must first persist and verify an app-private safety backup of
     * the current Room state and pass the exact snapshot read before that backup
     * was created. The equality check prevents applying a restore over data
     * changed concurrently while the backup was being prepared.
     *
     * Portable preferences are returned to the caller; this method deliberately
     * does not mutate SharedPreferences or Android device-local state.
     */
    suspend fun restoreBackupV2(
        json: String,
        expectedCurrentSnapshot: RoomBudgetSnapshot,
        restoredAtEpochMillis: Long
    ): RoomBackupV2RestoreResult {
        require(restoredAtEpochMillis >= 0L) {
            "Время восстановления не может быть отрицательным."
        }
        val payload = RoomBackupV2Codec.decode(json)
        val restoredMarker = LegacyMigrationMarkerEntity(
            migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
            sourceFingerprint = sha256(json),
            completedAtEpochMillis = restoredAtEpochMillis
        )

        database.withTransaction {
            val current = readSnapshotFromDaos()
            check(current == expectedCurrentSnapshot) {
                "Данные Room изменились после создания защитной копии. Восстановление остановлено."
            }

            // Child confirmation rows reference recurring-payment templates.
            database.recurringPaymentCompletionDao().clear()
            database.recurringPaymentDao().clear()

            database.expenseDao().clear()
            database.incomeEntryDao().clear()
            database.categoryDao().clear()
            database.periodCategoryPlanDao().clear()
            database.flexiblePeriodDao().clear()
            database.manualCategoryAllocationDao().clear()
            database.budgetRedistributionTransferDao().clear()
            database.budgetSettingsDao().clear()
            database.legacyMigrationMarkerDao().clear()

            val source = payload.snapshot
            database.expenseDao().upsertAll(source.expenses)
            database.incomeEntryDao().upsertAll(source.incomeEntries)
            database.categoryDao().upsertAll(source.categories)
            database.periodCategoryPlanDao().upsertAll(source.periodCategoryPlans)
            database.recurringPaymentDao().upsertAll(source.recurringPayments)
            database.recurringPaymentCompletionDao().upsertAll(source.recurringPaymentCompletions)
            database.flexiblePeriodDao().upsertAll(source.flexiblePeriods)
            database.manualCategoryAllocationDao().upsertAll(source.manualCategoryAllocations)
            database.budgetRedistributionTransferDao().upsertAll(source.budgetRedistributionTransfers)
            source.budgetSettings?.let { database.budgetSettingsDao().upsert(it) }

            // A backup from another installation cannot carry proof that this
            // installation completed its own import. Write a fresh local marker.
            database.legacyMigrationMarkerDao().upsert(restoredMarker)

            val after = readSnapshotFromDaos()
            val expectedRestored = source.copy(migrationMarkers = listOf(restoredMarker))
            check(roomSnapshotsMatch(after, expectedRestored)) {
                "Сверка Room после восстановления не совпала. Транзакция будет отменена."
            }
        }

        return RoomBackupV2RestoreResult(
            migrationMarker = restoredMarker,
            retainedPreferences = payload.retainedPreferences,
            backupCreatedAt = payload.createdAt
        )
    }

    /**
     * Rehydrates a freshly-created empty database from a validated internal
     * Room v2 snapshot. This is intentionally separate from user restore:
     * it cannot overwrite an existing database and it does not change device
     * preferences or the user's external-folder permission.
     */
    suspend fun restoreVerifiedBackupIntoEmptyDatabase(
        json: String,
        restoredAtEpochMillis: Long
    ): RoomBackupV2RestoreResult {
        require(restoredAtEpochMillis >= 0L)
        val payload = RoomBackupV2Codec.decode(json)
        val restoredMarker = LegacyMigrationMarkerEntity(
            migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
            sourceFingerprint = sha256(json),
            completedAtEpochMillis = restoredAtEpochMillis
        )

        database.withTransaction {
            val current = readSnapshotFromDaos()
            check(
                current.expenses.isEmpty() &&
                    current.incomeEntries.isEmpty() &&
                    current.categories.isEmpty() &&
                    current.periodCategoryPlans.isEmpty() &&
                    current.recurringPayments.isEmpty() &&
                    current.recurringPaymentCompletions.isEmpty() &&
                    current.flexiblePeriods.isEmpty() &&
                    current.manualCategoryAllocations.isEmpty() &&
                    current.budgetRedistributionTransfers.isEmpty() &&
                    current.budgetSettings == null &&
                    current.migrationMarkers.isEmpty()
            ) {
                "Аварийное восстановление разрешено только в пустую новую базу Room."
            }

            val source = payload.snapshot
            database.expenseDao().upsertAll(source.expenses)
            database.incomeEntryDao().upsertAll(source.incomeEntries)
            database.categoryDao().upsertAll(source.categories)
            database.periodCategoryPlanDao().upsertAll(source.periodCategoryPlans)
            database.recurringPaymentDao().upsertAll(source.recurringPayments)
            database.recurringPaymentCompletionDao().upsertAll(source.recurringPaymentCompletions)
            database.flexiblePeriodDao().upsertAll(source.flexiblePeriods)
            database.manualCategoryAllocationDao().upsertAll(source.manualCategoryAllocations)
            database.budgetRedistributionTransferDao().upsertAll(source.budgetRedistributionTransfers)
            database.budgetSettingsDao().upsert(requireNotNull(source.budgetSettings))
            database.legacyMigrationMarkerDao().upsert(restoredMarker)

            val after = readSnapshotFromDaos()
            val expected = source.copy(migrationMarkers = listOf(restoredMarker))
            check(roomSnapshotsMatch(after, expected)) {
                "Сверка данных после аварийного восстановления Room не совпала. Транзакция отменена."
            }
        }

        return RoomBackupV2RestoreResult(
            migrationMarker = restoredMarker,
            retainedPreferences = payload.retainedPreferences,
            backupCreatedAt = payload.createdAt
        )
    }

    /**
     * Replaces the expense collection while preserving the explicit carryover
     * relationship in the canonical income ledger. A linked carryover follows
     * an edited expense amount and is removed when its linked expense is removed.
     */
    suspend fun replaceExpenses(items: List<Expense>) {
        val rows = RoomBudgetDomainMapper.toExpenseEntities(items)
        database.withTransaction {
            requireMigrationComplete()
            val currentIncome = database.incomeEntryDao().getAll()
            requireUniqueIncomeExpenseLinks(currentIncome)
            val expensesById = rows.associateBy { it.id }
            val reconciledIncome = currentIncome.mapNotNull { income ->
                val linkedId = income.linkedExpenseId ?: return@mapNotNull income
                val linkedExpense = expensesById[linkedId] ?: return@mapNotNull null
                income.copy(amountMinorUnits = linkedExpense.amountMinorUnits)
            }

            // The ledger is cleared first so a removed linked expense cannot
            // leave a dangling carryover reference in the same committed state.
            database.incomeEntryDao().clear()
            database.incomeEntryDao().upsertAll(reconciledIncome)
            database.expenseDao().clear()
            database.expenseDao().upsertAll(rows)

            check(database.expenseDao().getAll().toSet() == rows.toSet()) {
                "Сверка расходов Room после замены не совпала."
            }
            check(database.incomeEntryDao().getAll().toSet() == reconciledIncome.toSet()) {
                "Сверка связанного журнала доходов Room после замены не совпала."
            }
        }
    }

    /**
     * Replaces the canonical income ledger and reconciles every linked
     * carryover expense in the same transaction. Removing a linked carryover
     * removes its generated expense; changing its amount updates that expense.
     */
    suspend fun replaceIncomeEntries(items: List<IncomeEntry>) {
        val rows = RoomBudgetDomainMapper.toIncomeEntities(items)
        database.withTransaction {
            requireMigrationComplete()
            val existing = database.incomeEntryDao().getAll()
            replaceIncomeEntriesWithinTransaction(rows, existing)
        }
    }

    /**
     * Creates the expense and its linked carryover income row atomically.
     * The two rows either both exist or neither does.
     */
    suspend fun addCarryover(expense: Expense, entry: IncomeEntry) {
        require(entry.isCarryover && !entry.isAdditional && entry.linkedExpenseId == expense.id) {
            "Перенос должен быть связан с расходом того же идентификатора."
        }
        require(Money.fromLegacyRubles(entry.amount).minorUnits == Money.fromLegacyRubles(expense.amount).minorUnits) {
            "Сумма расхода переноса и доходной записи должна совпадать."
        }
        val expenseRow = RoomBudgetDomainMapper.toExpenseEntities(listOf(expense)).single()
        val incomeRow = RoomBudgetDomainMapper.toIncomeEntities(listOf(entry)).single()
        database.withTransaction {
            requireMigrationComplete()
            val currentEntries = database.incomeEntryDao().getAll()
            val currentExpenses = database.expenseDao().getAll()
            check(currentEntries.none { it.id == incomeRow.id }) { "Запись переноса уже существует." }
            check(currentEntries.none { it.linkedExpenseId == expense.id }) { "Расход уже связан с другим переносом." }
            check(currentExpenses.none { it.id == expense.id }) { "Идентификатор расхода уже используется." }
            requireUniqueIncomeExpenseLinks(currentEntries + incomeRow)
            database.expenseDao().upsert(expenseRow)
            database.incomeEntryDao().upsert(incomeRow)
            check(database.expenseDao().getById(expense.id) == expenseRow) {
                "Не удалось проверить сохранение расхода переноса."
            }
            check(database.incomeEntryDao().getById(entry.id) == incomeRow) {
                "Не удалось проверить сохранение дохода переноса."
            }
        }
    }

    /** Inserts one income row. A linked carryover must point at an existing expense. */
    suspend fun addIncomeEntry(entry: IncomeEntry) {
        val row = RoomBudgetDomainMapper.toIncomeEntities(listOf(entry)).single()
        database.withTransaction {
            requireMigrationComplete()
            val current = database.incomeEntryDao().getAll()
            check(current.none { it.id == row.id }) {
                "Запись дохода с таким идентификатором уже существует."
            }
            val combined = current + row
            requireUniqueIncomeExpenseLinks(combined)
            row.linkedExpenseId?.let { linkedId ->
                val expense = database.expenseDao().getById(linkedId)
                    ?: error("Связанный расход для переноса не найден.")
                database.expenseDao().upsert(expense.copy(amountMinorUnits = row.amountMinorUnits))
            }
            database.incomeEntryDao().upsert(row)
            check(database.incomeEntryDao().getById(row.id) == row) {
                "Не удалось проверить сохранение дохода в Room."
            }
        }
    }

    /**
     * Updates an income entry and its linked carryover expense atomically.
     * Returns false when the income ID is not present.
     */
    suspend fun updateIncomeEntry(entry: IncomeEntry): Boolean {
        val row = RoomBudgetDomainMapper.toIncomeEntities(listOf(entry)).single()
        return database.withTransaction {
            requireMigrationComplete()
            val current = database.incomeEntryDao().getAll()
            if (current.none { it.id == row.id }) return@withTransaction false
            val original = current.single { it.id == row.id }
            val combined = current.filterNot { it.id == row.id } + row
            requireUniqueIncomeExpenseLinks(combined)

            val oldLinkedId = original.linkedExpenseId
            val newLinkedId = row.linkedExpenseId
            val removedLinkedExpenseId = oldLinkedId?.takeIf { oldId ->
                oldId != newLinkedId && combined.none { it.linkedExpenseId == oldId }
            }
            removedLinkedExpenseId?.let { database.expenseDao().deleteById(it) }

            newLinkedId?.let { linkedId ->
                val expense = database.expenseDao().getById(linkedId)
                    ?: error("Связанный расход для переноса не найден.")
                database.expenseDao().upsert(expense.copy(amountMinorUnits = row.amountMinorUnits))
            }
            database.incomeEntryDao().upsert(row)

            check(database.incomeEntryDao().getById(row.id) == row) {
                "Не удалось проверить изменение дохода в Room."
            }
            removedLinkedExpenseId?.let { removedId ->
                check(database.expenseDao().getById(removedId) == null) {
                    "Не удалось удалить расход, связь с которым была снята."
                }
            }
            newLinkedId?.let { linkedId ->
                check(database.expenseDao().getById(linkedId)?.amountMinorUnits == row.amountMinorUnits) {
                    "Сумма связанного расхода Room не совпадает с доходом-переносом."
                }
            }
            true
        }
    }

    /**
     * Changes only the primary income for a reporting period. Additional
     * receipts and carryovers are retained by the existing ledger rules.
     */
    suspend fun setPeriodIncomeTotal(
        start: String,
        end: String,
        amount: Double
    ): List<IncomeEntry> = database.withTransaction {
        requireMigrationComplete()
        val existing = database.incomeEntryDao().getAll()
        val domain = RoomBudgetDomainMapper.toDomainIncomeEntries(existing)
        val updated = IncomeLedgerRules.replacePrimaryIncome(domain, start, end, amount)
        val rows = RoomBudgetDomainMapper.toIncomeEntities(updated)
        replaceIncomeEntriesWithinTransaction(rows, existing)
        RoomBudgetDomainMapper.toDomainIncomeEntries(database.incomeEntryDao().getAll())
    }

    private suspend fun replaceIncomeEntriesWithinTransaction(
        rows: List<IncomeEntryEntity>,
        existing: List<IncomeEntryEntity>
    ) {
        requireUniqueIncomeExpenseLinks(rows)
        val currentExpenses = database.expenseDao().getAll()
        val expensesById = currentExpenses.associateBy { it.id }
        val linkedByExpenseId = rows.mapNotNull { row ->
            row.linkedExpenseId?.let { linkedId ->
                require(expensesById.containsKey(linkedId)) {
                    "Связанный расход для переноса не найден."
                }
                linkedId to row
            }
        }.toMap()
        val retainedLinkedExpenseIds = linkedByExpenseId.keys
        val removedLinkedExpenseIds = existing.mapNotNull { it.linkedExpenseId }
            .toSet() - retainedLinkedExpenseIds

        val updatedExpenses = currentExpenses
            .filterNot { it.id in removedLinkedExpenseIds }
            .map { expense ->
                val linkedIncome = linkedByExpenseId[expense.id]
                if (linkedIncome == null) expense
                else expense.copy(amountMinorUnits = linkedIncome.amountMinorUnits)
            }

        removedLinkedExpenseIds.forEach { database.expenseDao().deleteById(it) }
        database.expenseDao().upsertAll(updatedExpenses)
        database.incomeEntryDao().clear()
        database.incomeEntryDao().upsertAll(rows)

        check(database.incomeEntryDao().getAll().toSet() == rows.toSet()) {
            "Сверка журнала доходов Room после замены не совпала."
        }
        check(database.expenseDao().getAll().toSet() == updatedExpenses.toSet()) {
            "Сверка связанных расходов Room после замены доходов не совпала."
        }
    }

    private fun requireUniqueIncomeExpenseLinks(rows: List<IncomeEntryEntity>) {
        val linkedIds = rows.mapNotNull { it.linkedExpenseId }
        require(linkedIds.distinct().size == linkedIds.size) {
            "Один расход не может быть привязан к нескольким записям переноса."
        }
    }

    suspend fun replaceCategories(items: List<BudgetCategory>) {
        val rows = RoomBudgetDomainMapper.toCategoryEntities(items)
        database.withTransaction {
            requireMigrationComplete()
            database.categoryDao().clear()
            database.categoryDao().upsertAll(rows)
        }
    }

    /**
     * Updates the active category configuration and reconciles references affected by
     * explicit user renames in one Room transaction. The selected period plan is
     * refreshed only when its category allocation actually changes; older period
     * plans remain historical snapshots.
     *
     * Expense labels, recurring templates, the manual allocation baseline and the
     * budget redistribution ledger follow the same rename map as the legacy UI.
     * A rename into a category that still exists is rejected rather than merged.
     */
    suspend fun updateCategoriesAndReconcileRenames(
        items: List<BudgetCategory>,
        renamedNames: Map<String, String>,
        currentPeriodStart: String? = null,
        currentPeriodEnd: String? = null
    ): RoomBudgetDomainSnapshot = saveCategoryConfiguration(
        items = items,
        renamedNames = renamedNames,
        currentPeriodStart = currentPeriodStart,
        currentPeriodEnd = currentPeriodEnd
    )

    /**
     * Saves additions, edits and removals from the active category configuration.
     * Explicit renames must be supplied separately so historical expense labels
     * are changed only when the user actually asked for a rename.
     *
     * A plain removal keeps historical expenses, recurring-payment references,
     * manual-allocation snapshots and old reporting-period plans intact, matching
     * the existing application's behavior. The active reporting-period plan is
     * refreshed only when its allocation changes.
     */
    /**
     * One-time conversion from the pre-1.3.80 model where the read-only reserve
     * row stored the unassigned remainder. This changes only allocation metadata
     * and budget-only transfer labels; income and expense ledgers stay untouched.
     */
    suspend fun migrateLegacyAutomaticReserveToVirtualBuffer(): RoomBudgetDomainSnapshot =
        updateDomainSnapshot { current ->
            BudgetAllocationModelMigration.requireNoVirtualCategoryCollision(current.categories)
            BudgetAllocationModelMigration.requireNoVirtualCategoryCollision(
                current.manualCategoryAllocations.orEmpty()
            )
            val migratedTransfers = BudgetAllocationModelMigration.migrateTransfers(
                current.budgetRedistributionTransfers
            )
            BudgetRedistributionLedgerCodec.validate(migratedTransfers)
            current.copy(
                categories = BudgetAllocationModelMigration.migrateCategories(current.categories),
                manualCategoryAllocations =
                    BudgetAllocationModelMigration.migrateManualAllocationSnapshot(
                        current.manualCategoryAllocations
                    ),
                reportingPeriodCategoryPlans =
                    BudgetAllocationModelMigration.migratePeriodPlans(
                        current.reportingPeriodCategoryPlans
                    ),
                budgetRedistributionTransfers = migratedTransfers
            )
        }

    suspend fun saveCategoryConfiguration(
        items: List<BudgetCategory>,
        renamedNames: Map<String, String> = emptyMap(),
        currentPeriodStart: String? = null,
        currentPeriodEnd: String? = null,
        manualAllocationSnapshot: List<BudgetCategory>? = null,
        budgetSettings: BudgetSettingsMutation? = null,
        preserveExactShares: Boolean = false,
        expensesOverride: List<Expense>? = null
    ): RoomBudgetDomainSnapshot {
        require((currentPeriodStart == null) == (currentPeriodEnd == null)) {
            "Для обновления плана нужно передать обе границы отчётного периода."
        }

        return updateDomainSnapshot { current ->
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
                val normalizedPairs = BudgetAllocationCalculator.withReserve(
                    items.map { it.name to it.percent }
                )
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
                val existing = current.categories.firstOrNull {
                    it.name.trim().equals(rawOldName.trim(), ignoreCase = true)
                } ?: throw IllegalArgumentException("Категория для переименования не найдена.")
                val target = normalized.firstOrNull {
                    it.name.trim().equals(newName, ignoreCase = true)
                } ?: throw IllegalArgumentException("Новое название отсутствует в обновлённом списке категорий.")
                renameByOldName[existing.name] = target.name
            }

            val sourceKeys = renameByOldName.keys.map {
                it.trim().lowercase(Locale.ROOT)
            }.toSet()
            val destinationKeys = renameByOldName.values.map {
                it.trim().lowercase(Locale.ROOT)
            }
            require(destinationKeys.distinct().size == destinationKeys.size) {
                "Несколько категорий нельзя переименовать в одно название."
            }
            renameByOldName.values.forEach { targetName ->
                val conflictingCategory = current.categories.firstOrNull {
                    it.name.equals(targetName, ignoreCase = true) &&
                        it.name.trim().lowercase(Locale.ROOT) !in sourceKeys
                }
                require(conflictingCategory == null) {
                    "Категория с таким названием уже существует. Объединение категорий не выполняется автоматически."
                }
            }

            fun renamedCategoryName(value: String): String =
                renameByOldName.entries.firstOrNull {
                    it.key.equals(value, ignoreCase = true)
                }?.value ?: value

            val updatedExpenses = (expensesOverride ?: current.expenses).map { expense ->
                val nextCategory = renamedCategoryName(expense.category)
                if (nextCategory == expense.category) expense
                else expense.copy(category = nextCategory)
            }
            val updatedRecurringPayments = current.recurringPayments.map { payment ->
                val nextCategory = renamedCategoryName(payment.category)
                if (nextCategory == payment.category) payment
                else payment.copy(category = nextCategory)
            }
            val updatedManualAllocations = current.manualCategoryAllocations?.map { category ->
                val nextName = renamedCategoryName(category.name)
                if (nextName == category.name) category
                else category.copy(name = nextName)
            }
            val updatedTransfers = current.budgetRedistributionTransfers.map { transfer ->
                transfer.copy(
                    fromCategory = renamedCategoryName(transfer.fromCategory),
                    toCategory = renamedCategoryName(transfer.toCategory)
                )
            }
            require(updatedTransfers.none {
                it.fromCategory.equals(it.toCategory, ignoreCase = true)
            }) {
                "Переименование превратило бы исторический перенос в перевод категории самой в себя."
            }

            fun planShares(categories: List<BudgetCategory>) = categories
                .filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
                .associate { it.name.lowercase(Locale.ROOT) to it.percent }

            val previousPlan = planShares(current.categories)
            val nextPlan = planShares(normalized)
            val planActuallyChanged =
                previousPlan.any { (name, previousPercent) ->
                    val nextPercent = nextPlan[name]
                    nextPercent == null || kotlin.math.abs(nextPercent - previousPercent) > 0.0001
                } || nextPlan.any { (name, nextPercent) ->
                    name !in previousPlan && nextPercent > 0.0001
                }

            val updatedPeriodPlans = current.reportingPeriodCategoryPlans.toMutableMap()
            if ((planActuallyChanged || preserveExactShares) &&
                currentPeriodStart != null && currentPeriodEnd != null
            ) {
                val start = LocalDate.parse(currentPeriodStart)
                val end = LocalDate.parse(currentPeriodEnd)
                require(!end.isBefore(start)) {
                    "Границы текущего отчётного периода заданы неверно."
                }
                updatedPeriodPlans[start.toString() to end.toString()] =
                    normalized.associate { it.name to it.percent }
            }

            val updatedBudgetSettings = budgetSettings?.let { mutation ->
                mutation.validate()
                requireNotNull(current.budgetSettings) {
                    "В Room отсутствуют сохранённые настройки бюджета."
                }.copy(
                    baseIncomeMinorUnits = Money.fromLegacyRubles(mutation.monthlyIncome).minorUnits,
                    savingsGoalPercent = mutation.savingsGoalPercent,
                    reportingFirstStartDay = mutation.reportingFirstStartDay,
                    reportingFirstEndDay = mutation.reportingFirstEndDay,
                    currentPeriodStartIso = mutation.currentPeriodStart,
                    currentPeriodEndIso = mutation.currentPeriodEnd,
                    selectedReportingPeriod = mutation.selectedReportingPeriod,
                    autoRedistributionEnabled = mutation.autoRedistributionEnabled,
                    analyticsAutoAllocationEnabled = mutation.analyticsAutoAllocationEnabled
                )
            } ?: current.budgetSettings

            current.copy(
                expenses = updatedExpenses,
                categories = normalized,
                reportingPeriodCategoryPlans = updatedPeriodPlans,
                recurringPayments = updatedRecurringPayments,
                manualCategoryAllocations = manualAllocationSnapshot ?: updatedManualAllocations,
                budgetRedistributionTransfers = updatedTransfers,
                budgetSettings = updatedBudgetSettings
            )
        }
    }

    suspend fun replaceReportingPeriodCategoryPlans(
        plans: Map<Pair<String, String>, Map<String, Double>>
    ) {
        val rows = RoomBudgetDomainMapper.toPeriodCategoryPlanEntities(plans)
        database.withTransaction {
            requireMigrationComplete()
            database.periodCategoryPlanDao().clear()
            database.periodCategoryPlanDao().upsertAll(rows)
        }
    }

    /**
     * Replaces recurring templates but never drops completion months for a
     * template that still exists. This also protects against a stale UI list
     * overwriting a completion committed by a worker or another screen.
     * Deleting a template removes only its template/completion state; actual
     * expenses already written to the expense ledger remain untouched.
     */
    suspend fun replaceRecurringPayments(items: List<RecurringPayment>) {
        database.withTransaction {
            requireMigrationComplete()
            val oldTemplates = database.recurringPaymentDao().getAll()
            val oldCompletions = database.recurringPaymentCompletionDao().getAll()
            val oldDomain = RoomBudgetDomainMapper.toDomainRecurringPayments(
                oldTemplates,
                oldCompletions
            ).associateBy { it.id }

            val reconciledItems = items.map { item ->
                val previouslyCompleted = oldDomain[item.id]?.completedMonths.orEmpty()
                item.copy(completedMonths = item.completedMonths + previouslyCompleted)
            }
            val (payments, completions) =
                RoomBudgetDomainMapper.toRecurringPaymentTables(reconciledItems)

            // Child confirmation rows must be deleted before their parent rows.
            database.recurringPaymentCompletionDao().clear()
            database.recurringPaymentDao().clear()
            database.recurringPaymentDao().upsertAll(payments)
            database.recurringPaymentCompletionDao().upsertAll(completions)

            check(database.recurringPaymentDao().getAll().toSet() == payments.toSet()) {
                "Сверка шаблонов регулярных платежей Room не совпала."
            }
            check(database.recurringPaymentCompletionDao().getAll().toSet() == completions.toSet()) {
                "Сверка истории подтверждений регулярных платежей Room не совпала."
            }
        }
    }

    /**
     * Confirms one recurring-payment occurrence in a single transaction:
     * inserts the generated expense (unless an identical manual expense
     * already exists) and commits the payment/month completion row.
     *
     * Returns null for a missing, inactive, not-yet-due or already-completed
     * occurrence. Repeating the same request is therefore idempotent.
     */
    suspend fun confirmRecurringPayment(
        paymentId: String,
        month: YearMonth,
        expenseId: Long,
        today: LocalDate,
        allowEarly: Boolean = false
    ): RoomRecurringPaymentConfirmationResult? = database.withTransaction {
        requireMigrationComplete()
        val template = database.recurringPaymentDao().getById(paymentId)
            ?: return@withTransaction null
        val periodKey = month.toString()
        if (database.recurringPaymentCompletionDao().get(paymentId, periodKey) != null) {
            return@withTransaction null
        }

        val existingCompletions = database.recurringPaymentCompletionDao()
            .getForPayment(paymentId)
        val payment = RoomBudgetDomainMapper.toDomainRecurringPayments(
            listOf(template),
            existingCompletions
        ).single()
        val dueDate = payment.dueDate(month)
        val canConfirmEarly = allowEarly &&
            payment.active &&
            !payment.isCompleted(month) &&
            today.isBefore(dueDate)
        if (!payment.canConfirm(month, today) && !canConfirmEarly) {
            return@withTransaction null
        }

        val dueDateIso = dueDate.toString()
        val cycleStartIso = payment.dueDate(month.minusMonths(1)).plusDays(1).toString()
        val paymentAmountMinorUnits = Money.fromLegacyRubles(payment.amount).minorUnits
        val existingExpenses = database.expenseDao().getAll()
        val identicalExpense = existingExpenses
            .filter { existing ->
                existing.dateIso >= cycleStartIso &&
                    existing.dateIso <= dueDateIso &&
                    existing.title.equals(payment.title, ignoreCase = true) &&
                    existing.categoryName.equals(payment.category, ignoreCase = true) &&
                    existing.amountMinorUnits == paymentAmountMinorUnits
            }
            .maxByOrNull { it.dateIso }

        val expenseDate = if (allowEarly && today.isBefore(dueDate)) today.toString() else dueDateIso
        val proposedExpense = Expense(
            id = expenseId,
            title = payment.title,
            category = payment.category,
            amount = payment.amount,
            date = expenseDate
        )
        val proposedExpenseRow = RoomBudgetDomainMapper.toExpenseEntities(
            listOf(proposedExpense)
        ).single()

        val createdExpense = if (identicalExpense == null) {
            check(database.expenseDao().getById(expenseId) == null) {
                "Идентификатор нового расхода уже используется."
            }
            database.expenseDao().upsert(proposedExpenseRow)
            check(database.expenseDao().getById(expenseId) == proposedExpenseRow) {
                "Не удалось проверить сохранение расхода регулярного платежа."
            }
            proposedExpense
        } else {
            null
        }
        val recordedExpense = if (identicalExpense == null) {
            proposedExpense
        } else {
            RoomBudgetDomainMapper.toDomainExpenses(listOf(identicalExpense)).single()
        }

        val completion = RecurringPaymentCompletionEntity(paymentId, periodKey)
        database.recurringPaymentCompletionDao().upsert(completion)
        check(database.recurringPaymentCompletionDao().get(paymentId, periodKey) == completion) {
            "Не удалось проверить подтверждение регулярного платежа."
        }

        RoomRecurringPaymentConfirmationResult(
            expense = createdExpense,
            payment = payment.copy(completedMonths = payment.completedMonths + periodKey),
            recordedExpense = recordedExpense
        )
    }

    suspend fun replaceFlexiblePeriods(items: List<FlexiblePeriodDefinition>) {
        val rows = RoomBudgetDomainMapper.toFlexiblePeriodEntities(items)
        database.withTransaction {
            requireMigrationComplete()
            database.flexiblePeriodDao().clear()
            database.flexiblePeriodDao().upsertAll(rows)
            val actual = database.flexiblePeriodDao().getAll()
            check(actual.toSet() == rows.toSet()) {
                "Сверка гибких периодов в Room не совпала. Транзакция будет отменена."
            }
        }
    }

    /**
     * null means that no manual snapshot was ever saved; an empty list means
     * the user deliberately saved an empty snapshot. The distinction is kept
     * in budget_settings.manualCategoryAllocationSnapshotPresent.
     */
    suspend fun replaceManualCategoryAllocations(items: List<BudgetCategory>?) {
        val rows = RoomBudgetDomainMapper.toManualAllocationEntities(items)
        database.withTransaction {
            requireMigrationComplete()
            database.manualCategoryAllocationDao().clear()
            database.manualCategoryAllocationDao().upsertAll(rows)
            val settings = database.budgetSettingsDao().get(BudgetSettingsEntity.SINGLETON_ID)
            require(settings != null || items == null) {
                "Сначала необходимо сохранить основные настройки бюджета."
            }
            if (settings != null) {
                database.budgetSettingsDao().upsert(
                    settings.copy(manualCategoryAllocationSnapshotPresent = items != null)
                )
            }
        }
    }

    suspend fun replaceBudgetRedistributionTransfers(
        items: List<AppliedBudgetRedistributionTransfer>
    ) {
        val rows = RoomBudgetDomainMapper.toBudgetRedistributionTransferEntities(items)
        database.withTransaction {
            requireMigrationComplete()
            database.budgetRedistributionTransferDao().clear()
            database.budgetRedistributionTransferDao().upsertAll(rows)
        }
    }

    /**
     * Appends an automatically applied proposal through the same verified
     * multi-table transaction used by other financial writes.
     */
    suspend fun applyBudgetRedistribution(
        proposal: BudgetRedistributionProposal,
        appliedAt: String
    ): List<AppliedBudgetRedistributionTransfer> =
        updateDomainSnapshot { current ->
            current.copy(
                budgetRedistributionTransfers = BudgetRedistributionCalculator.appendAppliedTransfers(
                    proposal = proposal,
                    existingLedger = current.budgetRedistributionTransfers,
                    appliedAt = appliedAt
                )
            )
        }.budgetRedistributionTransfers

    /**
     * Removes one applied proposal as a single verified Room transaction.
     * A missing fingerprint is an error; an undo must never silently succeed.
     */
    suspend fun removeBudgetRedistributionProposal(
        fingerprint: String
    ): List<AppliedBudgetRedistributionTransfer> {
        require(fingerprint.matches(Regex("[0-9a-f]{64}"))) {
            "Некорректный идентификатор переноса."
        }
        return updateDomainSnapshot { current ->
            val updated = current.budgetRedistributionTransfers.filterNot {
                it.proposalFingerprint == fingerprint
            }
            check(updated.size < current.budgetRedistributionTransfers.size) {
                "Перенос уже отменён или не найден."
            }
            current.copy(budgetRedistributionTransfers = updated)
        }.budgetRedistributionTransfers
    }

    /**
     * Reverts all applied transfers for one exact period and pauses automatic
     * compensation in the same Room transaction so the same proposal cannot
     * be immediately applied again.
     */
    suspend fun removeBudgetRedistributionForPeriod(
        start: LocalDate,
        end: LocalDate
    ): List<AppliedBudgetRedistributionTransfer> {
        require(!end.isBefore(start)) {
            "Некорректные даты периода для отмены перераспределения."
        }
        return updateDomainSnapshot { current ->
            val updated = current.budgetRedistributionTransfers.filterNot {
                it.periodStart == start && it.periodEnd == end
            }
            check(updated.size < current.budgetRedistributionTransfers.size) {
                "За выбранный период нет применённых переносов."
            }
            val settings = requireNotNull(current.budgetSettings) {
                "В Room отсутствуют настройки бюджета."
            }.copy(autoRedistributionEnabled = false)
            current.copy(
                budgetRedistributionTransfers = updated,
                budgetSettings = settings
            )
        }.budgetRedistributionTransfers
    }

    suspend fun saveBudgetSettings(settings: BudgetSettingsEntity) {
        require(settings.settingsId == BudgetSettingsEntity.SINGLETON_ID) {
            "Настройки бюджета должны использовать единственную системную запись."
        }
        validateBudgetSettings(settings)
        database.withTransaction {
            requireMigrationComplete()
            database.budgetSettingsDao().upsert(settings)
        }
    }

    suspend fun deleteExpense(id: Long) {
        database.withTransaction {
            requireMigrationComplete()
            database.incomeEntryDao().getAll()
                .filter { it.linkedExpenseId == id }
                .forEach { database.incomeEntryDao().deleteById(it.id) }
            database.expenseDao().deleteById(id)
        }
    }

    suspend fun deleteIncomeEntry(id: String): Boolean = database.withTransaction {
        requireMigrationComplete()
        val existing = database.incomeEntryDao().getById(id) ?: return@withTransaction false
        database.incomeEntryDao().deleteById(id)
        existing.linkedExpenseId?.let { linkedId ->
            val stillReferenced = database.incomeEntryDao().getAll()
                .any { it.linkedExpenseId == linkedId }
            if (!stillReferenced) database.expenseDao().deleteById(linkedId)
        }
        true
    }

    suspend fun periodIncomeMinorUnits(start: String, end: String): Long {
        val startDate = LocalDate.parse(start)
        val endDate = LocalDate.parse(end)
        require(!endDate.isBefore(startDate))
        requireMigrationComplete()
        return database.incomeEntryDao().sumMinorUnitsForPeriod(start, end)
    }

    suspend fun categoryExpenseMinorUnits(categoryName: String): Long {
        requireMigrationComplete()
        return database.expenseDao().sumMinorUnitsForCategory(categoryName)
    }

    private suspend fun requireMigrationComplete() {
        val markers = database.legacyMigrationMarkerDao().getAll()
        check(markers.size == 1) {
            "Room не содержит единственный подтверждённый маркер миграции."
        }
        val marker = markers.single()
        check(
            marker.migrationKey == LegacyRoomMigrationMapper.MIGRATION_KEY &&
                marker.sourceFingerprint.matches(Regex("^[0-9a-f]{64}$")) &&
                marker.completedAtEpochMillis >= 0L
        ) {
            "Маркер Room-миграции повреждён. Доступ к данным остановлен."
        }
    }

    private fun requireCompletedMigration(snapshot: RoomBudgetSnapshot) {
        check(snapshot.migrationMarkers.size == 1) {
            "Room не содержит единственный подтверждённый маркер миграции."
        }
        val marker = snapshot.migrationMarkers.single()
        check(
            marker.migrationKey == LegacyRoomMigrationMapper.MIGRATION_KEY &&
                marker.sourceFingerprint.matches(Regex("^[0-9a-f]{64}$")) &&
                marker.completedAtEpochMillis >= 0L
        ) {
            "Маркер Room-миграции повреждён. Доступ к данным остановлен."
        }
    }

    private fun validateBudgetSettings(settings: BudgetSettingsEntity) {
        require(settings.baseIncomeMinorUnits == null || settings.baseIncomeMinorUnits > 0L) {
            "Базовый доход должен быть положительной суммой."
        }
        require(
            settings.savingsGoalPercent == null ||
                (settings.savingsGoalPercent.isFinite() && settings.savingsGoalPercent in 0.0..100.0)
        ) {
            "Процент цели накоплений должен находиться в диапазоне 0–100."
        }
        val startDay = settings.reportingFirstStartDay
        val endDay = settings.reportingFirstEndDay
        require((startDay == null) == (endDay == null)) {
            "Границы первого отчётного окна должны быть заданы одновременно."
        }
        if (startDay != null && endDay != null) {
            require(startDay in 1..31 && endDay in startDay..31) {
                "Некорректные границы отчётного окна."
            }
        }
        val periodStart = settings.currentPeriodStartIso
        val periodEnd = settings.currentPeriodEndIso
        require((periodStart == null) == (periodEnd == null)) {
            "Границы текущего отчётного периода должны быть заданы одновременно."
        }
        if (periodStart != null && periodEnd != null) {
            require(!LocalDate.parse(periodEnd).isBefore(LocalDate.parse(periodStart))) {
                "Окончание отчётного периода раньше его начала."
            }
        }
        require(settings.selectedReportingPeriod == null || settings.selectedReportingPeriod in -1..1) {
            "Некорректный индекс выбранного отчётного периода."
        }
    }
}

private fun roomSnapshotsMatch(
    actual: RoomBudgetSnapshot,
    expected: RoomBudgetSnapshot
): Boolean =
    actual.expenses.toSet() == expected.expenses.toSet() &&
        actual.incomeEntries.toSet() == expected.incomeEntries.toSet() &&
        actual.categories.toSet() == expected.categories.toSet() &&
        actual.periodCategoryPlans.toSet() == expected.periodCategoryPlans.toSet() &&
        actual.recurringPayments.toSet() == expected.recurringPayments.toSet() &&
        actual.recurringPaymentCompletions.toSet() == expected.recurringPaymentCompletions.toSet() &&
        actual.flexiblePeriods.toSet() == expected.flexiblePeriods.toSet() &&
        actual.manualCategoryAllocations.toSet() == expected.manualCategoryAllocations.toSet() &&
        actual.budgetRedistributionTransfers.toSet() == expected.budgetRedistributionTransfers.toSet() &&
        actual.budgetSettings == expected.budgetSettings &&
        actual.migrationMarkers.toSet() == expected.migrationMarkers.toSet()

private fun sha256(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

internal object RoomBudgetDomainMapper {

    fun toExpenseEntities(items: List<Expense>): List<ExpenseEntity> {
        require(items.map { it.id }.distinct().size == items.size) {
            "В расходах повторяются идентификаторы."
        }
        return items.map { item ->
            require(item.title.isNotBlank() && item.category.isNotBlank()) {
                "У расхода отсутствует описание или категория."
            }
            ExpenseEntity(
                id = item.id,
                title = item.title,
                categoryName = item.category,
                amountMinorUnits = positiveMinorUnits(item.amount, "Расход"),
                dateIso = LocalDate.parse(item.date).toString()
            )
        }.sortedWith(compareByDescending<ExpenseEntity> { it.dateIso }.thenByDescending { it.id })
    }

    fun toDomainExpenses(items: List<ExpenseEntity>): List<Expense> =
        items.map {
            Expense(
                id = it.id,
                title = it.title,
                category = it.categoryName,
                amount = Money(it.amountMinorUnits).toLegacyRubles(),
                date = LocalDate.parse(it.dateIso).toString()
            )
        }

    fun toIncomeEntities(items: List<IncomeEntry>): List<IncomeEntryEntity> {
        require(items.map { it.id }.distinct().size == items.size) {
            "В журнале доходов повторяются идентификаторы."
        }
        return items.map { item ->
            require(item.id.isNotBlank() && item.title.isNotBlank()) {
                "У поступления отсутствует идентификатор или описание."
            }
            require(!(item.isCarryover && item.isAdditional)) {
                "Перенос средств не может одновременно быть дополнительным доходом."
            }
            require(item.linkedExpenseId == null || (item.isCarryover && item.linkedExpenseId > 0L)) {
                "Некорректная связь переноса с расходом."
            }
            val start = LocalDate.parse(item.periodStart)
            val end = LocalDate.parse(item.periodEnd)
            val date = LocalDate.parse(item.date)
            require(!end.isBefore(start) && !date.isBefore(start) && !date.isAfter(end)) {
                "Дата поступления находится за пределами отчётного периода."
            }
            IncomeEntryEntity(
                id = item.id,
                title = item.title,
                amountMinorUnits = positiveMinorUnits(item.amount, "Доход"),
                dateIso = date.toString(),
                periodStartIso = start.toString(),
                periodEndIso = end.toString(),
                isLegacyAggregate = item.isLegacyAggregate,
                isCarryover = item.isCarryover,
                isAdditional = item.isAdditional,
                linkedExpenseId = item.linkedExpenseId
            )
        }.sortedBy { it.id }
    }

    fun toDomainIncomeEntries(items: List<IncomeEntryEntity>): List<IncomeEntry> =
        items.map {
            IncomeEntry(
                id = it.id,
                title = it.title,
                amount = Money(it.amountMinorUnits).toLegacyRubles(),
                date = LocalDate.parse(it.dateIso).toString(),
                periodStart = LocalDate.parse(it.periodStartIso).toString(),
                periodEnd = LocalDate.parse(it.periodEndIso).toString(),
                isLegacyAggregate = it.isLegacyAggregate,
                isCarryover = it.isCarryover,
                linkedExpenseId = it.linkedExpenseId,
                isAdditional = it.isAdditional
            )
        }

    fun toCategoryEntities(items: List<BudgetCategory>): List<CategoryEntity> {
        validateCategoryNames(items, "Категории")
        require(items.all { it.percent in 0.0..100.0 }) {
            "Доля категории должна находиться в диапазоне 0–100%."
        }
        require(items.all {
            it.minimumProtectedRemainingPercent.isFinite() &&
                it.minimumProtectedRemainingPercent in 0.0..95.0
        }) {
            "Минимальный защищённый остаток категории должен находиться в диапазоне 0–95%."
        }
        require(items.sumOf { it.percent } <= 100.0001) {
            "Сумма долей категорий превышает 100%."
        }
        return items.mapIndexed { index, item ->
            CategoryEntity(
                name = item.name,
                percent = item.percent,
                protectedFromRedistribution = item.protectedFromRedistribution,
                priorityCategory = item.priorityCategory,
                minimumProtectedRemainingPercent = item.minimumProtectedRemainingPercent,
                sortOrder = index
            )
        }
    }

    fun toDomainCategories(items: List<CategoryEntity>): List<BudgetCategory> =
        items.map {
            BudgetCategory(
                it.name, it.percent, it.protectedFromRedistribution,
                it.priorityCategory, it.minimumProtectedRemainingPercent
            )
        }

    fun toPeriodCategoryPlanEntities(
        plans: Map<Pair<String, String>, Map<String, Double>>
    ): List<PeriodCategoryPlanEntity> {
        val ranges = mutableSetOf<Pair<String, String>>()
        return plans.flatMap { (range, shares) ->
            val start = LocalDate.parse(range.first)
            val end = LocalDate.parse(range.second)
            require(!end.isBefore(start)) { "Исторический план имеет обратный диапазон дат." }
            require(ranges.add(start.toString() to end.toString())) {
                "Исторический план периода повторяется."
            }
            val names = mutableSetOf<String>()
            var total = 0.0
            shares.map { (name, percent) ->
                require(name.isNotBlank() && names.add(name.trim().lowercase(Locale.ROOT))) {
                    "Исторический план содержит пустую или повторяющуюся категорию."
                }
                require(percent.isFinite() && percent in 0.0..100.0) {
                    "Исторический план содержит долю вне диапазона 0–100."
                }
                total += percent
                PeriodCategoryPlanEntity(start.toString(), end.toString(), name, percent)
            }.also {
                require(total.isFinite() && total <= 100.0001) {
                    "Сумма долей исторического плана превышает 100%."
                }
            }
        }.sortedWith(compareBy<PeriodCategoryPlanEntity> { it.periodStartIso }
            .thenBy { it.periodEndIso }.thenBy { it.categoryName.lowercase(Locale.ROOT) })
    }

    fun toDomainPeriodCategoryPlans(
        items: List<PeriodCategoryPlanEntity>
    ): Map<Pair<String, String>, Map<String, Double>> =
        items.groupBy { it.periodStartIso to it.periodEndIso }
            .toSortedMap(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .mapValues { (_, rows) -> rows.associate { it.categoryName to it.percent } }

    fun toRecurringPaymentTables(
        items: List<RecurringPayment>
    ): Pair<List<RecurringPaymentEntity>, List<RecurringPaymentCompletionEntity>> {
        require(items.map { it.id }.distinct().size == items.size) {
            "В регулярных платежах повторяются идентификаторы."
        }
        val payments = items.map { item ->
            require(item.id.isNotBlank() && item.title.isNotBlank() && item.category.isNotBlank())
            require(item.dayOfMonth in 1..31)
            RecurringPaymentEntity(
                id = item.id,
                title = item.title,
                amountMinorUnits = positiveMinorUnits(item.amount, "Регулярный платёж"),
                categoryName = item.category,
                dayOfMonth = item.dayOfMonth,
                active = item.active
            )
        }.sortedBy { it.id }
        val completions = items.flatMap { item ->
            item.completedMonths.map { month ->
                YearMonth.parse(month)
                RecurringPaymentCompletionEntity(item.id, month)
            }
        }.distinct().sortedWith(compareBy<RecurringPaymentCompletionEntity> { it.paymentId }.thenBy { it.yearMonth })
        return payments to completions
    }

    fun toDomainRecurringPayments(
        payments: List<RecurringPaymentEntity>,
        completions: List<RecurringPaymentCompletionEntity>
    ): List<RecurringPayment> {
        val paymentIds = payments.map { it.id }.toSet()
        require(completions.all { it.paymentId in paymentIds }) {
            "Найдены подтверждения регулярных платежей без шаблона."
        }
        val completedByPayment = completions.groupBy { it.paymentId }
            .mapValues { (_, rows) -> rows.map { YearMonth.parse(it.yearMonth).toString() }.toSet() }
        return payments.map {
            RecurringPayment(
                id = it.id,
                title = it.title,
                amount = Money(it.amountMinorUnits).toLegacyRubles(),
                category = it.categoryName,
                dayOfMonth = it.dayOfMonth,
                active = it.active,
                completedMonths = completedByPayment[it.id].orEmpty()
            )
        }
    }

    fun toFlexiblePeriodEntities(
        items: List<FlexiblePeriodDefinition>
    ): List<FlexiblePeriodEntity> =
        FlexiblePeriodRules.validateSequence(items).map {
            FlexiblePeriodEntity(it.id, it.name, it.start.toString(), it.end.toString())
        }

    fun toDomainFlexiblePeriods(items: List<FlexiblePeriodEntity>): List<FlexiblePeriodDefinition> =
        FlexiblePeriodRules.validateSequence(items.map {
            FlexiblePeriodDefinition(
                id = it.id,
                name = it.name,
                start = LocalDate.parse(it.startDateIso),
                end = LocalDate.parse(it.endDateIso)
            )
        })

    fun toManualAllocationEntities(
        items: List<BudgetCategory>?
    ): List<ManualCategoryAllocationEntity> {
        if (items == null) return emptyList()
        validateCategoryNames(items, "Ручной снимок распределения")
        require(items.all { it.percent.isFinite() && it.percent in 0.0..100.0 }) {
            "Ручной снимок распределения содержит некорректную долю."
        }
        require(items.all {
            it.minimumProtectedRemainingPercent.isFinite() &&
                it.minimumProtectedRemainingPercent in 0.0..95.0
        }) {
            "Ручной снимок содержит защищённый остаток вне диапазона 0–95%."
        }
        return items.mapIndexed { index, item ->
            ManualCategoryAllocationEntity(
                categoryName = item.name,
                percent = item.percent,
                protectedFromRedistribution = item.protectedFromRedistribution,
                priorityCategory = item.priorityCategory,
                minimumProtectedRemainingPercent = item.minimumProtectedRemainingPercent,
                sortOrder = index
            )
        }
    }

    fun toDomainManualAllocations(
        items: List<ManualCategoryAllocationEntity>,
        snapshotPresent: Boolean
    ): List<BudgetCategory>? =
        if (!snapshotPresent) null
        else items.map {
            BudgetCategory(
                it.categoryName, it.percent, it.protectedFromRedistribution,
                it.priorityCategory, it.minimumProtectedRemainingPercent
            )
        }

    fun toBudgetRedistributionTransferEntities(
        items: List<AppliedBudgetRedistributionTransfer>
    ): List<BudgetRedistributionTransferEntity> {
        // One proposal may legitimately produce several transfers, all sharing
        // the same fingerprint and appliedAt. Validate the complete transfer
        // identity instead of treating those rows as duplicates.
        BudgetRedistributionLedgerCodec.validate(items)
        return items.map { item ->
            val start = item.periodStart.toString()
            val end = item.periodEnd.toString()
            require(!item.periodEnd.isBefore(item.periodStart))
            require(item.fromCategory.isNotBlank() && item.toCategory.isNotBlank())
            require(item.fromCategory != item.toCategory)
            require(item.proposalFingerprint.matches(Regex("^[0-9a-f]{64}$")))
            Instant.parse(item.appliedAt)
            val amountMinor = positiveMinorUnits(item.amount, "Перераспределение бюджета")
            val id = deterministicTransferId(
                start, end, item.fromCategory, item.toCategory, amountMinor,
                item.proposalFingerprint, item.appliedAt
            )
            BudgetRedistributionTransferEntity(
                id = id,
                periodStartIso = start,
                periodEndIso = end,
                fromCategoryName = item.fromCategory,
                toCategoryName = item.toCategory,
                amountMinorUnits = amountMinor,
                proposalFingerprint = item.proposalFingerprint,
                appliedAtIso = item.appliedAt
            )
        }.sortedBy { it.id }
    }

    fun toDomainBudgetRedistributionTransfers(
        items: List<BudgetRedistributionTransferEntity>
    ): List<AppliedBudgetRedistributionTransfer> =
        items.map {
            AppliedBudgetRedistributionTransfer(
                periodStart = LocalDate.parse(it.periodStartIso),
                periodEnd = LocalDate.parse(it.periodEndIso),
                fromCategory = it.fromCategoryName,
                toCategory = it.toCategoryName,
                amount = Money(it.amountMinorUnits).toLegacyRubles(),
                proposalFingerprint = it.proposalFingerprint,
                appliedAt = Instant.parse(it.appliedAtIso).toString()
            )
        }

    fun toDomain(snapshot: RoomBudgetSnapshot): RoomBudgetDomainSnapshot {
        val settings = snapshot.budgetSettings
        return RoomBudgetDomainSnapshot(
            expenses = toDomainExpenses(snapshot.expenses),
            incomeEntries = toDomainIncomeEntries(snapshot.incomeEntries),
            categories = toDomainCategories(snapshot.categories),
            reportingPeriodCategoryPlans = toDomainPeriodCategoryPlans(snapshot.periodCategoryPlans),
            recurringPayments = toDomainRecurringPayments(
                snapshot.recurringPayments,
                snapshot.recurringPaymentCompletions
            ),
            flexiblePeriods = toDomainFlexiblePeriods(snapshot.flexiblePeriods),
            manualCategoryAllocations = toDomainManualAllocations(
                snapshot.manualCategoryAllocations,
                settings?.manualCategoryAllocationSnapshotPresent == true
            ),
            budgetRedistributionTransfers = toDomainBudgetRedistributionTransfers(
                snapshot.budgetRedistributionTransfers
            ),
            budgetSettings = settings,
            migrationMarkers = snapshot.migrationMarkers
        )
    }

    private fun validateCategoryNames(items: List<BudgetCategory>, label: String) {
        require(items.map { it.name.trim().lowercase(Locale.ROOT) }.distinct().size == items.size) {
            "$label содержит повторяющиеся категории."
        }
        require(items.all { it.name.isNotBlank() }) { "$label содержит пустое имя категории." }
    }

    private fun positiveMinorUnits(value: Double, label: String): Long {
        require(value.isFinite() && value > 0.0) { "$label должна быть положительной конечной суммой." }
        val minorUnits = Money.fromLegacyRubles(value).minorUnits
        require(minorUnits > 0L) { "$label должна составлять не менее одной копейки." }
        return minorUnits
    }

    private fun deterministicTransferId(
        start: String,
        end: String,
        from: String,
        to: String,
        amountMinorUnits: Long,
        fingerprint: String,
        appliedAt: String
    ): String {
        val canonical = listOf(
            "budget-transfer-v1", start, end, from, to,
            amountMinorUnits.toString(), fingerprint, appliedAt
        ).joinToString("") { value -> "${value.length}:$value" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        val hash = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "legacy-$hash"
    }
}
