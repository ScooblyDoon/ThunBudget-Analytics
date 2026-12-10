package ru.scooblydoon.thunbudget

import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Synthetic, non-gating performance baseline for the full Room screen snapshot
 * and rolling forecast backtest. Timings are logged for comparison only because
 * emulator/CI hardware varies; this test deliberately has no flaky time limit.
 *
 * The fixture never reads or writes a user's real budget data.
 */
@RunWith(AndroidJUnit4::class)
class RoomFinancialReadPerformanceBaselineTest {

    @Test
    fun measuresRoomSnapshotAndForecastAtIncreasingLedgerSizes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            ThunBudgetDatabase::class.java
        ).build()

        try {
            val categories = (0 until 8).map { index -> "Тестовая категория ${index + 1}" }
            database.legacyMigrationMarkerDao().upsert(
                LegacyMigrationMarkerEntity(
                    migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
                    sourceFingerprint = "d".repeat(64),
                    completedAtEpochMillis = 1L
                )
            )
            database.budgetSettingsDao().upsert(
                BudgetSettingsEntity(
                    baseIncomeMinorUnits = 5_000_000L,
                    savingsGoalPercent = 10.0,
                    reportingFirstStartDay = 9,
                    reportingFirstEndDay = 23,
                    currentPeriodStartIso = "2026-11-24",
                    currentPeriodEndIso = "2026-12-08",
                    selectedReportingPeriod = 0,
                    autoRedistributionEnabled = false,
                    analyticsAutoAllocationEnabled = false,
                    manualCategoryAllocationSnapshotPresent = false
                )
            )
            database.categoryDao().upsertAll(
                categories.mapIndexed { index, name ->
                    CategoryEntity(name = name, percent = 12.5, protectedFromRedistribution = false, sortOrder = index)
                }
            )

            val repository = RoomBudgetRepository(database)
            val historyStart = LocalDate.of(2019, 1, 1)
            val asOf = LocalDate.of(2026, 12, 10)

            for (rowCount in listOf(100, 1_000, 5_000, 10_000)) {
                val rows = (0 until rowCount).map { index ->
                    val date = historyStart.plusDays((index.toLong() * 11L) % 2_500L)
                    ExpenseEntity(
                        id = index + 1L,
                        title = "Тестовая операция ${index + 1}",
                        categoryName = categories[index % categories.size],
                        amountMinorUnits = ((1_000 + index % 500) * 100L),
                        dateIso = date.toString()
                    )
                }
                database.expenseDao().clear()
                database.expenseDao().upsertAll(rows)

                // One warm-up read, followed by three measurements.
                val warmup = repository.readDomainSnapshot()
                assertEquals(rowCount, warmup.expenses.size)
                val readSamples = mutableListOf<Long>()
                repeat(3) {
                    val started = SystemClock.elapsedRealtimeNanos()
                    val snapshot = repository.readDomainSnapshot()
                    readSamples += SystemClock.elapsedRealtimeNanos() - started
                    assertEquals(rowCount, snapshot.expenses.size)
                }

                val forecastRows = rows.map { row ->
                    ForecastExpense(
                        category = row.categoryName,
                        amount = row.amountMinorUnits / 100.0,
                        date = LocalDate.parse(row.dateIso)
                    )
                }
                // Warm the rolling-origin backtest, then time two identical evaluations.
                val warmupBacktest = BudgetForecastBacktester.evaluate(
                    categories = categories,
                    expenses = forecastRows,
                    asOf = asOf,
                    firstStartDay = 9,
                    firstEndDay = 23
                )
                assertTrue(warmupBacktest.evaluatedPeriods >= 0)
                val forecastSamples = mutableListOf<Long>()
                var evaluatedPeriods = 0
                repeat(2) {
                    val started = SystemClock.elapsedRealtimeNanos()
                    val result = BudgetForecastBacktester.evaluate(
                        categories = categories,
                        expenses = forecastRows,
                        asOf = asOf,
                        firstStartDay = 9,
                        firstEndDay = 23
                    )
                    forecastSamples += SystemClock.elapsedRealtimeNanos() - started
                    evaluatedPeriods = result.evaluatedPeriods
                }

                val forecastStart = asOf.plusDays(1)
                val forecastEnd = forecastStart.plusDays(12)
                val warmupForecast = BudgetForecastCalculator.calculate(
                    categories = categories,
                    expenses = forecastRows,
                    asOf = asOf,
                    firstStartDay = 9,
                    firstEndDay = 23,
                    monthsToAnalyze = 6,
                    nextPeriodDays = 13,
                    calibration = warmupBacktest.calibration,
                    forecastStartDate = forecastStart,
                    forecastEndDate = forecastEnd
                )
                assertTrue(warmupForecast.totalPeriodForecast.isFinite())
                val forecastCalculationSamples = mutableListOf<Long>()
                repeat(3) {
                    val started = SystemClock.elapsedRealtimeNanos()
                    val result = BudgetForecastCalculator.calculate(
                        categories = categories,
                        expenses = forecastRows,
                        asOf = asOf,
                        firstStartDay = 9,
                        firstEndDay = 23,
                        monthsToAnalyze = 6,
                        nextPeriodDays = 13,
                        calibration = warmupBacktest.calibration,
                        forecastStartDate = forecastStart,
                        forecastEndDate = forecastEnd
                    )
                    forecastCalculationSamples += SystemClock.elapsedRealtimeNanos() - started
                    assertEquals(categories.size, result.categories.size)
                }

                Log.i(
                    TAG,
                    "rows=$rowCount " +
                        "roomSnapshotMedianMs=${medianMillis(readSamples)} " +
                        "forecastBacktestMedianMs=${medianMillis(forecastSamples)} " +
                        "forecastCalculationMedianMs=${medianMillis(forecastCalculationSamples)} " +
                        "evaluatedPeriods=$evaluatedPeriods"
                )
            }
        } finally {
            database.close()
        }
    }

    private fun medianMillis(samples: List<Long>): String {
        val medianNanos = samples.sorted()[samples.size / 2]
        return "%.2f".format(java.util.Locale.US, medianNanos / 1_000_000.0)
    }

    private companion object {
        const val TAG = "ThunBudgetPerfAudit"
    }
}
