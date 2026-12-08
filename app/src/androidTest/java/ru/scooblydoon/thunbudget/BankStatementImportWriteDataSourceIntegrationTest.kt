package ru.scooblydoon.thunbudget

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises the final bank-statement write boundary against a real in-memory
 * SQLite Room database. Parser/preview tests alone cannot prove atomic writes.
 */
@RunWith(AndroidJUnit4::class)
class BankStatementImportWriteDataSourceIntegrationTest {

    @Test
    fun importsExpenseAndIncomeTogetherAndSkipsBothOnRepeatedImport() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            val provider = createReadyProvider(database)
            val writer = RoomBankStatementImportWriteDataSource(provider)
            val rows = listOf(
                expenseRow(rowNumber = 1),
                incomeRow(rowNumber = 2)
            )

            val first = writer.import(
                parsedRows = rows,
                firstPeriodStartDay = 9,
                firstPeriodEndDay = 23
            )

            assertEquals(1, first.importedExpenses)
            assertEquals(1, first.importedIncomeEntries)
            assertEquals(0, first.duplicatesSkipped)
            assertEquals(0, first.reviewRowsSkipped)
            assertEquals(1, first.snapshot.expenses.size)
            assertEquals(1, first.snapshot.incomeEntries.size)

            val committed = provider.withReadyRepository { it.readDomainSnapshot() }
            assertEquals("Тест Магнит", committed.expenses.single().title)
            assertEquals("Продукты", committed.expenses.single().category)
            assertEquals(12_550L, Money.fromLegacyRubles(committed.expenses.single().amount).minorUnits)
            assertEquals("Тестовое зачисление", committed.incomeEntries.single().title)
            assertEquals(850_000L, Money.fromLegacyRubles(committed.incomeEntries.single().amount).minorUnits)

            // The final writer rechecks duplicates against the live Room ledger,
            // even when the caller passes the same rows that were previewed earlier.
            val repeated = writer.import(
                parsedRows = rows,
                firstPeriodStartDay = 9,
                firstPeriodEndDay = 23
            )
            val afterRepeatedImport = provider.withReadyRepository { it.readDomainSnapshot() }

            assertEquals(0, repeated.importedExpenses)
            assertEquals(0, repeated.importedIncomeEntries)
            assertEquals(2, repeated.duplicatesSkipped)
            assertEquals(0, repeated.reviewRowsSkipped)
            assertEquals(committed.expenses, afterRepeatedImport.expenses)
            assertEquals(committed.incomeEntries, afterRepeatedImport.incomeEntries)
        } finally {
            database.close()
        }
    }

    @Test
    fun invalidatedCategoryRollsBackTheWholeMixedImport() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            val provider = createReadyProvider(database)
            val writer = RoomBankStatementImportWriteDataSource(provider)

            // Income is deliberately first. The writer must not persist it if
            // a later expense refers to a category deleted after preview.
            val rows = listOf(
                incomeRow(rowNumber = 1),
                expenseRow(
                    rowNumber = 2,
                    categorySuggestion = "Удалённая категория"
                )
            )

            val error = runCatching {
                writer.import(
                    parsedRows = rows,
                    firstPeriodStartDay = 9,
                    firstPeriodEndDay = 23
                )
            }.exceptionOrNull()

            assertTrue(error is IllegalStateException)
            val afterFailure = provider.withReadyRepository { it.readDomainSnapshot() }
            assertTrue(afterFailure.expenses.isEmpty())
            assertTrue(afterFailure.incomeEntries.isEmpty())
        } finally {
            database.close()
        }
    }

    private suspend fun createReadyProvider(
        database: ThunBudgetDatabase
    ): RoomBudgetRepositoryProvider {
        database.legacyMigrationMarkerDao().upsert(
            LegacyMigrationMarkerEntity(
                migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
                sourceFingerprint = "c".repeat(64),
                completedAtEpochMillis = 1_234L
            )
        )
        val repository = RoomBudgetRepository(database)
        repository.saveBudgetSettings(
            BudgetSettingsEntity(
                baseIncomeMinorUnits = 3_000_000L,
                savingsGoalPercent = 0.0,
                reportingFirstStartDay = 9,
                reportingFirstEndDay = 23,
                currentPeriodStartIso = "2026-11-24",
                currentPeriodEndIso = "2026-12-08",
                selectedReportingPeriod = 1,
                autoRedistributionEnabled = false,
                analyticsAutoAllocationEnabled = false,
                manualCategoryAllocationSnapshotPresent = false
            )
        )
        repository.replaceCategories(
            listOf(
                BudgetCategory("Продукты", 60.0, false),
                BudgetCategory("Покупки", 40.0, false)
            )
        )
        return RoomBudgetRepositoryProvider(databaseFactory = { database })
    }

    private fun expenseRow(
        rowNumber: Int,
        categorySuggestion: String = "Продукты"
    ) = BankStatementParsedRow(
        rowNumber = rowNumber,
        dateIso = "2026-12-05",
        description = "Тест Магнит",
        amountMinorUnits = 12_550L,
        direction = BankStatementDirection.EXPENSE,
        currencyCode = "RUB",
        categorySuggestion = categorySuggestion,
        categorySource = BankStatementCategorySource.BUILT_IN,
        status = BankStatementRowStatus.READY
    )

    private fun incomeRow(rowNumber: Int) = BankStatementParsedRow(
        rowNumber = rowNumber,
        dateIso = "2026-12-06",
        description = "Тестовое зачисление",
        amountMinorUnits = 850_000L,
        direction = BankStatementDirection.INCOME,
        currencyCode = "RUB",
        categorySuggestion = null,
        categorySource = null,
        status = BankStatementRowStatus.READY
    )
}
