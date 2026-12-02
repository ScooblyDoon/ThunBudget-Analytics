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
 * Runs against a real SQLite-backed Room database (in-memory, synthetic data).
 * The JVM FakeStore tests cover injected failures; this test covers the actual
 * Room schema, generated DAOs, foreign key ordering and Room transaction path.
 */
@RunWith(AndroidJUnit4::class)
class LegacyRoomMigrationRoomIntegrationTest {

    @Test
    fun importsAllTablesIntoRealRoomAndASecondImportIsAnExactNoOp() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            val batch = sampleBatch()
            val store = RoomLegacyRoomMigrationStore(database)
            val importer = LegacyRoomMigrationImporter(store)

            assertEquals(
                LegacyRoomMigrationImportResult.IMPORTED,
                importer.import(batch, completedAtEpochMillis = 1234L)
            )

            val imported = store.readSnapshot()
            assertTrue(imported.matches(batch))
            assertEquals(1, imported.migrationMarkers.size)
            assertEquals(batch.summary.expenseTotalMinorUnits,
                database.expenseDao().sumMinorUnitsForCategory("Продукты"))
            assertEquals(batch.summary.incomeTotalMinorUnits,
                database.incomeEntryDao().sumMinorUnitsForPeriod(
                    "2026-11-09",
                    "2026-11-23"
                ))

            // The final selector must not be committed until the same provider used
            // by production screen/write adapters can open and validate the imported DB.
            val productionProvider = RoomBudgetRepositoryProvider(
                databaseFactory = { database }
            )
            productionProvider.withReadyRepository { repository ->
                val productionSnapshot = repository.readSnapshot()
                assertEquals(batch.budgetSettings, productionSnapshot.budgetSettings)
                assertEquals(batch.sourceFingerprint, productionSnapshot.migrationMarkers.single().sourceFingerprint)
                assertTrue(repository.isMigrationComplete())
            }

            assertEquals(
                LegacyRoomMigrationImportResult.ALREADY_IMPORTED,
                importer.import(batch, completedAtEpochMillis = 9999L)
            )
            assertEquals(1, store.readSnapshot().migrationMarkers.size)
            assertEquals(1234L, store.readSnapshot().migrationMarkers.single().completedAtEpochMillis)
        } finally {
            database.close()
        }
    }

    private fun sampleBatch(): LegacyRoomMigrationBatch {
        val periodStart = "2026-11-09"
        val periodEnd = "2026-11-23"
        val expense = ExpenseEntity(
            id = 1001L,
            title = "Продукты",
            categoryName = "Продукты",
            amountMinorUnits = 125045L,
            dateIso = "2026-11-10"
        )
        val income = IncomeEntryEntity(
            id = "income-1001",
            title = "Дополнительное поступление",
            amountMinorUnits = 50000L,
            dateIso = "2026-11-15",
            periodStartIso = periodStart,
            periodEndIso = periodEnd,
            isLegacyAggregate = true,
            isCarryover = false,
            isAdditional = true,
            linkedExpenseId = null
        )
        val category = CategoryEntity(
            name = "Продукты",
            percent = 25.0,
            protectedFromRedistribution = false
        )
        val periodPlan = PeriodCategoryPlanEntity(
            periodStartIso = periodStart,
            periodEndIso = periodEnd,
            categoryName = "Продукты",
            percent = 25.0
        )
        val recurringPayment = RecurringPaymentEntity(
            id = "rent-1001",
            title = "Аренда",
            amountMinorUnits = 2500000L,
            categoryName = "Жильё",
            dayOfMonth = 10,
            active = true
        )
        val recurringCompletion = RecurringPaymentCompletionEntity(
            paymentId = recurringPayment.id,
            yearMonth = "2026-11"
        )
        val flexiblePeriod = FlexiblePeriodEntity(
            id = "holiday-1001",
            name = "Отпуск",
            startDateIso = "2026-11-01",
            endDateIso = "2026-11-14"
        )
        val manualAllocation = ManualCategoryAllocationEntity(
            categoryName = "Продукты",
            percent = 30.0,
            protectedFromRedistribution = true
        )
        val redistribution = BudgetRedistributionTransferEntity(
            id = "transfer-1001",
            periodStartIso = periodStart,
            periodEndIso = periodEnd,
            fromCategoryName = "Транспорт",
            toCategoryName = "Продукты",
            amountMinorUnits = 2500L,
            proposalFingerprint = "a".repeat(64),
            appliedAtIso = "2026-11-15T12:00:00Z"
        )
        val settings = BudgetSettingsEntity(
            settingsId = BudgetSettingsEntity.SINGLETON_ID,
            baseIncomeMinorUnits = 5000000L,
            savingsGoalPercent = 10.0,
            reportingFirstStartDay = 9,
            reportingFirstEndDay = 23,
            currentPeriodStartIso = periodStart,
            currentPeriodEndIso = periodEnd,
            selectedReportingPeriod = 0,
            autoRedistributionEnabled = true,
            analyticsAutoAllocationEnabled = false,
            manualCategoryAllocationSnapshotPresent = true
        )

        val summary = LegacyRoomMigrationSummary(
            expenseCount = 1,
            expenseTotalMinorUnits = 125045L,
            expenseTotalsByCategoryMinorUnits = mapOf("Продукты" to 125045L),
            incomeEntryCount = 1,
            incomeTotalMinorUnits = 50000L,
            incomeTotalsByPeriodMinorUnits = mapOf((periodStart to periodEnd) to 50000L),
            categoryCount = 1,
            periodCategoryPlanCount = 1,
            recurringPaymentCount = 1,
            recurringPaymentCompletionCount = 1,
            flexiblePeriodCount = 1,
            manualCategoryAllocationCount = 1,
            budgetRedistributionTransferCount = 1,
            budgetRedistributionTotalMinorUnits = 2500L
        )

        return LegacyRoomMigrationBatch(
            expenses = listOf(expense),
            incomeEntries = listOf(income),
            categories = listOf(category),
            periodCategoryPlans = listOf(periodPlan),
            recurringPayments = listOf(recurringPayment),
            recurringPaymentCompletions = listOf(recurringCompletion),
            flexiblePeriods = listOf(flexiblePeriod),
            manualCategoryAllocations = listOf(manualAllocation),
            budgetRedistributionTransfers = listOf(redistribution),
            budgetSettings = settings,
            sourceFingerprint = "b".repeat(64),
            summary = summary
        )
    }
}
