package ru.scooblydoon.thunbudget

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Upsert
import androidx.room.Query

/**
 * Local Room representation of one real cash expense.
 *
 * Monetary values are stored as integer kopecks. Category names are denormalized
 * strings, not foreign keys. A user-requested rename explicitly reconciles these
 * labels through one repository transaction; deleting a category never triggers
 * an implicit cascade over recorded expenses.
 */
@Entity(
    tableName = "expenses",
    indices = [
        Index(value = ["dateIso"]),
        Index(value = ["categoryName"])
    ]
)
data class ExpenseEntity(
    @PrimaryKey val id: Long,
    val title: String,
    val categoryName: String,
    val amountMinorUnits: Long,
    val dateIso: String
)

/**
 * Canonical, dated income ledger. The legacy period_incomes aggregate is not
 * represented as a second independent income table.
 */
@Entity(
    tableName = "income_entries",
    indices = [
        Index(value = ["periodStartIso", "periodEndIso"]),
        Index(value = ["dateIso"]),
        Index(value = ["linkedExpenseId"])
    ]
)
data class IncomeEntryEntity(
    @PrimaryKey val id: String,
    val title: String,
    val amountMinorUnits: Long,
    val dateIso: String,
    val periodStartIso: String,
    val periodEndIso: String,
    val isLegacyAggregate: Boolean,
    val isCarryover: Boolean,
    val isAdditional: Boolean,
    val linkedExpenseId: Long?
)

/** Current category configuration. percent is a ratio, not a money amount. */
@Entity(tableName = "categories")
data class CategoryEntity(
    @PrimaryKey val name: String,
    val percent: Double,
    val protectedFromRedistribution: Boolean?,
    @ColumnInfo(defaultValue = "0") val priorityCategory: Boolean = false,
    @ColumnInfo(defaultValue = "20.0") val minimumProtectedRemainingPercent: Double = 20.0,
    @ColumnInfo(defaultValue = "0") val sortOrder: Int = 0
)

/** Historical category percentages are frozen for each reporting period. */
@Entity(
    tableName = "period_category_plans",
    primaryKeys = ["periodStartIso", "periodEndIso", "categoryName"],
    indices = [Index(value = ["categoryName"])]
)
data class PeriodCategoryPlanEntity(
    val periodStartIso: String,
    val periodEndIso: String,
    val categoryName: String,
    val percent: Double
)

/** Recurring-payment template; completed months are normalized separately. */
@Entity(
    tableName = "recurring_payments",
    indices = [Index(value = ["categoryName"])]
)
data class RecurringPaymentEntity(
    @PrimaryKey val id: String,
    val title: String,
    val amountMinorUnits: Long,
    val categoryName: String,
    val dayOfMonth: Int,
    val active: Boolean
)

/**
 * One confirmed occurrence of a recurring payment. The composite primary key
 * makes a payment/month confirmation idempotent.
 */
@Entity(
    tableName = "recurring_payment_completions",
    primaryKeys = ["paymentId", "yearMonth"],
    foreignKeys = [
        ForeignKey(
            entity = RecurringPaymentEntity::class,
            parentColumns = ["id"],
            childColumns = ["paymentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["paymentId"])]
)
data class RecurringPaymentCompletionEntity(
    val paymentId: String,
    val yearMonth: String
)

/** User-defined date ranges; their totals are calculated from the shared ledgers. */
@Entity(tableName = "flexible_periods")
data class FlexiblePeriodEntity(
    @PrimaryKey val id: String,
    val name: String,
    val startDateIso: String,
    val endDateIso: String
)

/** User's explicit/manual distribution snapshot, separate from historical plans. */
@Entity(tableName = "manual_category_allocations")
data class ManualCategoryAllocationEntity(
    @PrimaryKey val categoryName: String,
    val percent: Double,
    val protectedFromRedistribution: Boolean?,
    @ColumnInfo(defaultValue = "0") val priorityCategory: Boolean = false,
    @ColumnInfo(defaultValue = "20.0") val minimumProtectedRemainingPercent: Double = 20.0,
    @ColumnInfo(defaultValue = "0") val sortOrder: Int = 0
)

/**
 * Budget-only reallocation between categories. This is not a real expense,
 * income, transfer out of the user's cash pool, or payment transaction.
 */
@Entity(
    tableName = "budget_redistribution_transfers",
    indices = [
        Index(value = ["periodStartIso", "periodEndIso"]),
        Index(value = ["proposalFingerprint"])
    ]
)
data class BudgetRedistributionTransferEntity(
    @PrimaryKey val id: String,
    val periodStartIso: String,
    val periodEndIso: String,
    val fromCategoryName: String,
    val toCategoryName: String,
    val amountMinorUnits: Long,
    val proposalFingerprint: String,
    val appliedAtIso: String
)

/**
 * Structured financial settings. UI appearance, OS permissions, notification
 * delivery flags, and collapsed/expanded state remain device-local preferences.
 */
@Entity(tableName = "budget_settings")
data class BudgetSettingsEntity(
    @PrimaryKey val settingsId: Int = SINGLETON_ID,
    val baseIncomeMinorUnits: Long?,
    val savingsGoalPercent: Double?,
    val reportingFirstStartDay: Int?,
    val reportingFirstEndDay: Int?,
    val currentPeriodStartIso: String?,
    val currentPeriodEndIso: String?,
    val selectedReportingPeriod: Int?,
    val autoRedistributionEnabled: Boolean?,
    val analyticsAutoAllocationEnabled: Boolean?,
    /** Distinguishes no manual snapshot from an intentionally empty one. */
    val manualCategoryAllocationSnapshotPresent: Boolean
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}

/**
 * Idempotency markers for import from the old SharedPreferences/JSON store.
 * A marker must be committed in the same Room transaction as the imported rows.
 */
@Entity(tableName = "legacy_migration_markers")
data class LegacyMigrationMarkerEntity(
    @PrimaryKey val migrationKey: String,
    val sourceFingerprint: String,
    val completedAtEpochMillis: Long
)

@Dao
interface ExpenseDao {
    @Query("DELETE FROM expenses")
    suspend fun clear()

    @Query("SELECT * FROM expenses ORDER BY dateIso DESC, id DESC")
    suspend fun getAll(): List<ExpenseEntity>

    @Query("SELECT * FROM expenses WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): ExpenseEntity?

    @Query("SELECT COALESCE(SUM(amountMinorUnits), 0) FROM expenses WHERE categoryName = :categoryName")
    suspend fun sumMinorUnitsForCategory(categoryName: String): Long

    @Upsert
    suspend fun upsert(item: ExpenseEntity)

    @Upsert
    suspend fun upsertAll(items: List<ExpenseEntity>)

    @Query("DELETE FROM expenses WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface IncomeEntryDao {
    @Query("DELETE FROM income_entries")
    suspend fun clear()

    @Query("SELECT * FROM income_entries ORDER BY dateIso DESC, id")
    suspend fun getAll(): List<IncomeEntryEntity>

    @Query("SELECT * FROM income_entries WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): IncomeEntryEntity?

    @Query(
        """SELECT * FROM income_entries
           WHERE periodStartIso = :periodStartIso AND periodEndIso = :periodEndIso
           ORDER BY dateIso, id"""
    )
    suspend fun getForPeriod(periodStartIso: String, periodEndIso: String): List<IncomeEntryEntity>

    @Query(
        """SELECT COALESCE(SUM(amountMinorUnits), 0) FROM income_entries
           WHERE periodStartIso = :periodStartIso AND periodEndIso = :periodEndIso"""
    )
    suspend fun sumMinorUnitsForPeriod(periodStartIso: String, periodEndIso: String): Long

    @Upsert
    suspend fun upsert(item: IncomeEntryEntity)

    @Upsert
    suspend fun upsertAll(items: List<IncomeEntryEntity>)

    @Query("DELETE FROM income_entries WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface CategoryDao {
    @Query("DELETE FROM categories")
    suspend fun clear()

    @Query("SELECT * FROM categories ORDER BY sortOrder, name COLLATE NOCASE")
    suspend fun getAll(): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): CategoryEntity?

    @Upsert
    suspend fun upsertAll(items: List<CategoryEntity>)

    @Upsert
    suspend fun upsert(item: CategoryEntity)

    @Query("DELETE FROM categories WHERE name = :name")
    suspend fun deleteByName(name: String)
}

@Dao
interface PeriodCategoryPlanDao {
    @Query("DELETE FROM period_category_plans")
    suspend fun clear()

    @Query("SELECT * FROM period_category_plans ORDER BY periodStartIso, periodEndIso, categoryName COLLATE NOCASE")
    suspend fun getAll(): List<PeriodCategoryPlanEntity>

    @Query(
        """SELECT * FROM period_category_plans
           WHERE periodStartIso = :periodStartIso AND periodEndIso = :periodEndIso
           ORDER BY categoryName COLLATE NOCASE"""
    )
    suspend fun getForPeriod(periodStartIso: String, periodEndIso: String): List<PeriodCategoryPlanEntity>

    @Upsert
    suspend fun upsertAll(items: List<PeriodCategoryPlanEntity>)

    @Query("DELETE FROM period_category_plans WHERE periodStartIso = :start AND periodEndIso = :end")
    suspend fun deleteForPeriod(start: String, end: String)
}

@Dao
interface RecurringPaymentDao {
    @Query("DELETE FROM recurring_payments")
    suspend fun clear()

    @Query("SELECT * FROM recurring_payments ORDER BY title COLLATE NOCASE")
    suspend fun getAll(): List<RecurringPaymentEntity>

    @Query("SELECT * FROM recurring_payments WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): RecurringPaymentEntity?

    @Upsert
    suspend fun upsert(item: RecurringPaymentEntity)

    @Upsert
    suspend fun upsertAll(items: List<RecurringPaymentEntity>)

    @Query("DELETE FROM recurring_payments WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface RecurringPaymentCompletionDao {
    @Query("DELETE FROM recurring_payment_completions")
    suspend fun clear()

    @Query("SELECT * FROM recurring_payment_completions ORDER BY paymentId, yearMonth")
    suspend fun getAll(): List<RecurringPaymentCompletionEntity>

    @Query(
        "SELECT * FROM recurring_payment_completions WHERE paymentId = :paymentId AND yearMonth = :yearMonth LIMIT 1"
    )
    suspend fun get(paymentId: String, yearMonth: String): RecurringPaymentCompletionEntity?

    @Query(
        """SELECT * FROM recurring_payment_completions
           WHERE paymentId = :paymentId ORDER BY yearMonth"""
    )
    suspend fun getForPayment(paymentId: String): List<RecurringPaymentCompletionEntity>

    @Upsert
    suspend fun upsert(item: RecurringPaymentCompletionEntity)

    @Upsert
    suspend fun upsertAll(items: List<RecurringPaymentCompletionEntity>)

    @Query("DELETE FROM recurring_payment_completions WHERE paymentId = :paymentId AND yearMonth = :yearMonth")
    suspend fun deleteOccurrence(paymentId: String, yearMonth: String)
}

@Dao
interface FlexiblePeriodDao {
    @Query("DELETE FROM flexible_periods")
    suspend fun clear()

    @Query("SELECT * FROM flexible_periods ORDER BY startDateIso, endDateIso, name COLLATE NOCASE")
    suspend fun getAll(): List<FlexiblePeriodEntity>

    @Upsert
    suspend fun upsertAll(items: List<FlexiblePeriodEntity>)

    @Query("DELETE FROM flexible_periods WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ManualCategoryAllocationDao {
    @Query("SELECT * FROM manual_category_allocations ORDER BY sortOrder, categoryName COLLATE NOCASE")
    suspend fun getAll(): List<ManualCategoryAllocationEntity>

    @Upsert
    suspend fun upsertAll(items: List<ManualCategoryAllocationEntity>)

    @Query("DELETE FROM manual_category_allocations")
    suspend fun clear()
}

@Dao
interface BudgetRedistributionTransferDao {
    @Query("DELETE FROM budget_redistribution_transfers")
    suspend fun clear()

    @Query("SELECT * FROM budget_redistribution_transfers ORDER BY appliedAtIso, id")
    suspend fun getAll(): List<BudgetRedistributionTransferEntity>

    @Query(
        """SELECT * FROM budget_redistribution_transfers
           WHERE periodStartIso = :start AND periodEndIso = :end
           ORDER BY appliedAtIso, id"""
    )
    suspend fun getForPeriod(start: String, end: String): List<BudgetRedistributionTransferEntity>

    @Upsert
    suspend fun upsertAll(items: List<BudgetRedistributionTransferEntity>)

    @Query("DELETE FROM budget_redistribution_transfers WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface BudgetSettingsDao {
    @Query("DELETE FROM budget_settings")
    suspend fun clear()

    @Query("SELECT * FROM budget_settings ORDER BY settingsId")
    suspend fun getAll(): List<BudgetSettingsEntity>

    @Query("SELECT * FROM budget_settings WHERE settingsId = :id LIMIT 1")
    suspend fun get(id: Int = BudgetSettingsEntity.SINGLETON_ID): BudgetSettingsEntity?

    @Upsert
    suspend fun upsert(item: BudgetSettingsEntity)
}

@Dao
interface LegacyMigrationMarkerDao {
    @Query("DELETE FROM legacy_migration_markers")
    suspend fun clear()

    @Query("SELECT * FROM legacy_migration_markers ORDER BY migrationKey")
    suspend fun getAll(): List<LegacyMigrationMarkerEntity>

    @Query("SELECT * FROM legacy_migration_markers WHERE migrationKey = :key LIMIT 1")
    suspend fun get(key: String): LegacyMigrationMarkerEntity?

    @Upsert
    suspend fun upsert(marker: LegacyMigrationMarkerEntity)
}

@Database(
    entities = [
        ExpenseEntity::class,
        IncomeEntryEntity::class,
        CategoryEntity::class,
        PeriodCategoryPlanEntity::class,
        RecurringPaymentEntity::class,
        RecurringPaymentCompletionEntity::class,
        FlexiblePeriodEntity::class,
        ManualCategoryAllocationEntity::class,
        BudgetRedistributionTransferEntity::class,
        BudgetSettingsEntity::class,
        LegacyMigrationMarkerEntity::class
    ],
    version = 3,
    exportSchema = true
)
abstract class ThunBudgetDatabase : RoomDatabase() {
    abstract fun expenseDao(): ExpenseDao
    abstract fun incomeEntryDao(): IncomeEntryDao
    abstract fun categoryDao(): CategoryDao
    abstract fun periodCategoryPlanDao(): PeriodCategoryPlanDao
    abstract fun recurringPaymentDao(): RecurringPaymentDao
    abstract fun recurringPaymentCompletionDao(): RecurringPaymentCompletionDao
    abstract fun flexiblePeriodDao(): FlexiblePeriodDao
    abstract fun manualCategoryAllocationDao(): ManualCategoryAllocationDao
    abstract fun budgetRedistributionTransferDao(): BudgetRedistributionTransferDao
    abstract fun budgetSettingsDao(): BudgetSettingsDao
    abstract fun legacyMigrationMarkerDao(): LegacyMigrationMarkerDao

    companion object {
        const val DATABASE_NAME = "thunbudget.db"

        /**
         * Adds deterministic display positions without rewriting financial data.
         * Databases created by Room v1 displayed categories alphabetically, so
         * that order becomes the compatibility baseline for an existing v1 file.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE `categories` ADD COLUMN `sortOrder` INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    """UPDATE `categories`
                       SET `sortOrder` = (
                           SELECT COUNT(*) FROM `categories` AS `preceding`
                           WHERE `preceding`.`name` COLLATE NOCASE < `categories`.`name` COLLATE NOCASE
                              OR (
                                  `preceding`.`name` COLLATE NOCASE = `categories`.`name` COLLATE NOCASE
                                  AND `preceding`.`name` < `categories`.`name`
                              )
                       )"""
                )
                database.execSQL(
                    "ALTER TABLE `manual_category_allocations` ADD COLUMN `sortOrder` INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    """UPDATE `manual_category_allocations`
                       SET `sortOrder` = (
                           SELECT COUNT(*) FROM `manual_category_allocations` AS `preceding`
                           WHERE `preceding`.`categoryName` COLLATE NOCASE < `manual_category_allocations`.`categoryName` COLLATE NOCASE
                              OR (
                                  `preceding`.`categoryName` COLLATE NOCASE = `manual_category_allocations`.`categoryName` COLLATE NOCASE
                                  AND `preceding`.`categoryName` < `manual_category_allocations`.`categoryName`
                              )
                       )"""
                )
            }
        }

        /** Persist per-category redistribution floors without rewriting any existing financial rows. */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `categories` ADD COLUMN `priorityCategory` INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE `categories` ADD COLUMN `minimumProtectedRemainingPercent` REAL NOT NULL DEFAULT 20.0")
                database.execSQL("ALTER TABLE `manual_category_allocations` ADD COLUMN `priorityCategory` INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE `manual_category_allocations` ADD COLUMN `minimumProtectedRemainingPercent` REAL NOT NULL DEFAULT 20.0")
            }
        }

        @Volatile
        private var instance: ThunBudgetDatabase? = null

        /**
         * This factory does not enable destructive migrations or main-thread queries.
         * The first Room database is opened only after the verified legacy safety
         * snapshot and preflight have completed in the startup migration runner.
         */
        fun getInstance(context: Context): ThunBudgetDatabase =
            instance ?: synchronized(this) {
                instance ?: buildDatabase(context.applicationContext, DATABASE_NAME).also {
                    instance = it
                }
            }

        /**
         * Deletes and recreates the production DB only after the caller has
         * located and validated a complete Room v2 recovery snapshot.
         * Ordinary I/O/permission errors never call this method.
         */
        internal fun recreateAfterVerifiedCorruption(context: Context): ThunBudgetDatabase =
            synchronized(this) {
                val appContext = context.applicationContext
                val previous = instance
                instance = null
                // SQLite may already have invalidated the connection as part of
                // its corruption callback. A best-effort close is followed by a
                // strict delete check before any replacement database is opened.
                runCatching { previous?.close() }
                check(
                    appContext.deleteDatabase(DATABASE_NAME) ||
                        !appContext.getDatabasePath(DATABASE_NAME).exists()
                ) {
                    "Не удалось удалить повреждённую базу Room. Защитная копия сохранена."
                }
                buildDatabase(appContext, DATABASE_NAME).also { instance = it }
            }

        private fun buildDatabase(context: Context, databaseName: String): ThunBudgetDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                ThunBudgetDatabase::class.java,
                databaseName
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    }
}
