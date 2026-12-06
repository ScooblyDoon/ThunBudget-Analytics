package ru.scooblydoon.thunbudget

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class LegacyBackupV1RoomAdapterTest {

    @Test
    fun convertsAllPortableV1RowsAndReconcilesLegacyIncomeWithoutDoubleCounting() {
        val data = baseData()
            .put(
                "expenses",
                JSONArray().put(
                    JSONObject()
                        .put("id", 41L)
                        .put("title", "Кофе")
                        .put("category", "Кафе")
                        .put("amount", 125.50)
                        .put("date", "2026-11-10")
                ).toString()
            )
            .put(
                "categories",
                JSONArray()
                    .put(JSONObject().put("name", "Продукты").put("percent", 60.0))
                    .put(JSONObject().put("name", "Жильё").put("percent", 40.0)
                        .put("protectedFromRedistribution", true)
                        .put("priorityCategory", true)
                        .put("minimumProtectedRemainingPercent", 30.0))
                    .toString()
            )
            .put(
                "income_entries",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "salary-1")
                            .put("title", "Зарплата")
                            .put("amount", 8_000.0)
                            .put("date", "2026-11-23")
                            .put("periodStart", "2026-11-09")
                            .put("periodEnd", "2026-11-23")
                    )
                    // Old builds used the title to identify extra receipts.
                    .put(
                        JSONObject()
                            .put("id", "voice-1")
                            .put("title", "Голосовой доход")
                            .put("amount", 2_000.0)
                            .put("date", "2026-11-20")
                            .put("periodStart", "2026-11-09")
                            .put("periodEnd", "2026-11-23")
                    )
                    .toString()
            )
            .put(
                "period_incomes",
                JSONArray().put(
                    JSONObject()
                        .put("start", "2026-11-09")
                        .put("end", "2026-11-23")
                        .put("amount", 11_000.0)
                        .put("earnedAmount", 10_000.0)
                        .put("carryoverAmount", 1_000.0)
                        .put("additionalAmount", 2_000.0)
                ).toString()
            )
            .put(
                "recurring_payments_v1",
                JSONArray().put(
                    JSONObject()
                        .put("id", "rent")
                        .put("title", "Аренда")
                        .put("amount", 500.0)
                        .put("category", "Жильё")
                        .put("dayOfMonth", 15)
                        .put("active", false)
                        .put("completedMonths", JSONArray().put("2026-11"))
                ).toString()
            )
            .put(
                "flexible_periods_v1",
                JSONArray().put(
                    JSONObject()
                        .put("id", "flex-1")
                        .put("name", "Рабочий цикл")
                        .put("start", "2026-11-09")
                        .put("end", "2026-11-23")
                ).toString()
            )
            .put(
                "reporting_period_category_plans_v1",
                JSONArray().put(
                    JSONObject()
                        .put("start", "2026-11-09")
                        .put("end", "2026-11-23")
                        .put(
                            "shares",
                            JSONArray()
                                .put(JSONObject().put("name", "Продукты").put("percent", 60.0))
                                .put(JSONObject().put("name", "Жильё").put("percent", 40.0))
                        )
                ).toString()
            )
            .put(
                "analytics_manual_allocation_snapshot",
                JSONArray()
                    .put(JSONObject().put("name", "Продукты").put("percent", 55.0))
                    .put(JSONObject().put("name", "Жильё").put("percent", 45.0)
                        .put("priorityCategory", true)
                        .put("minimumProtectedRemainingPercent", 40.0))
                    .toString()
            )
            .put("budget_redistribution_ledger_v1", BudgetRedistributionLedgerCodec.encode(emptyList()))
            .put("income_ledger_migration_v1", false)
            .put("budget_auto_redistribution_enabled", true)
            .put("analytics_auto_allocation", true)
            .put("dark_theme", true)
            .put("widget_hide_amounts", false)
            .put("assistant_memory_v1", """{"facts":["локальная работа"]}""")
            .put("payment_notification_permission_requested", true)

        val payload = LegacyBackupV1RoomAdapter.decode(backup(data))
        val batch = payload.batch

        assertEquals(1, batch.expenses.size)
        assertEquals(12_550L, batch.expenses.single().amountMinorUnits)
        assertEquals(2, batch.incomeEntries.count { !it.isCarryover })
        assertEquals(1, batch.incomeEntries.count { it.isCarryover })
        assertEquals(100_000L, batch.incomeEntries.single { it.isCarryover }.amountMinorUnits)
        assertEquals(200_000L, batch.incomeEntries.single { it.isAdditional }.amountMinorUnits)
        assertEquals(2, batch.categories.size)
        val standardCategory = batch.categories.single { it.name == "Продукты" }
        assertFalse(standardCategory.priorityCategory)
        assertEquals(20.0, standardCategory.minimumProtectedRemainingPercent, 0.001)
        val priorityCategory = batch.categories.single { it.name == "Жильё" }
        assertTrue(priorityCategory.priorityCategory)
        assertEquals(30.0, priorityCategory.minimumProtectedRemainingPercent, 0.001)
        val manualPriorityCategory = batch.manualCategoryAllocations.single { it.categoryName == "Жильё" }
        assertTrue(manualPriorityCategory.priorityCategory)
        assertEquals(40.0, manualPriorityCategory.minimumProtectedRemainingPercent, 0.001)
        val standardManual = batch.manualCategoryAllocations.single { it.categoryName == "Продукты" }
        assertFalse(standardManual.priorityCategory)
        assertEquals(20.0, standardManual.minimumProtectedRemainingPercent, 0.001)
        assertEquals(2, batch.periodCategoryPlans.size)
        assertEquals(1, batch.recurringPayments.size)
        assertEquals(1, batch.recurringPaymentCompletions.size)
        assertEquals("2026-11", batch.recurringPaymentCompletions.single().yearMonth)
        assertEquals(1, batch.flexiblePeriods.size)
        assertEquals(2, batch.manualCategoryAllocations.size)
        assertTrue(batch.budgetSettings.manualCategoryAllocationSnapshotPresent)
        assertEquals(5_000_000L, batch.budgetSettings.baseIncomeMinorUnits)
        assertTrue(batch.budgetSettings.autoRedistributionEnabled == true)
        assertTrue(batch.budgetSettings.analyticsAutoAllocationEnabled == true)

        assertEquals(true, payload.retainedPreferences["dark_theme"])
        assertEquals(false, payload.retainedPreferences["widget_hide_amounts"])
        assertNotNull(payload.retainedPreferences["assistant_memory_v1"])
        assertFalse(payload.retainedPreferences.containsKey("payment_notification_permission_requested"))
    }

    @Test
    fun convertsValidatedV1ArchiveIntoCompleteRoomV2Document() {
        val data = baseData().put(
            "expenses",
            JSONArray().put(
                JSONObject()
                    .put("id", 99L)
                    .put("title", "Обед")
                    .put("category", "Продукты")
                    .put("amount", 350.75)
                    .put("date", "2026-11-12")
            ).toString()
        ).put("dark_theme", true)
            .put("payment_notification_permission_requested", true)

        val createdAt = Instant.parse("2026-12-01T10:45:00Z")
        val converted = LegacyBackupV1RoomAdapter.convertToRoomBackupV2(
            backup(data),
            createdAt
        )
        val payload = RoomBackupV2Codec.decode(converted)

        assertEquals(35075L, payload.snapshot.expenses.single().amountMinorUnits)
        assertEquals(5_000_000L, payload.snapshot.budgetSettings?.baseIncomeMinorUnits)
        assertEquals(1, payload.snapshot.migrationMarkers.size)
        assertEquals(createdAt.toString(), payload.createdAt)
        assertEquals(true, payload.retainedPreferences["dark_theme"])
        assertFalse(payload.retainedPreferences.containsKey("payment_notification_permission_requested"))
    }

    @Test
    fun importsAnOlderV1ArchiveThatContainsOnlyPeriodIncomeSummaries() {
        val data = baseData().put(
            "period_incomes",
            JSONArray().put(
                JSONObject()
                    .put("start", "2026-10-24")
                    .put("end", "2026-11-08")
                    .put("amount", 75_000.0)
            ).toString()
        )

        val payload = LegacyBackupV1RoomAdapter.decode(backup(data))
        val income = payload.batch.incomeEntries.single()

        assertEquals("legacy-2026-10-24-2026-11-08-0", income.id)
        assertEquals(7_500_000L, income.amountMinorUnits)
        assertTrue(income.isLegacyAggregate)
        assertFalse(income.isCarryover)
        assertFalse(income.isAdditional)
    }

    @Test
    fun rejectsAnUnknownFieldInsteadOfSilentlyDroppingIt() {
        val data = baseData().put("unknown_financial_field", "100")
        assertThrows(IllegalArgumentException::class.java) {
            LegacyBackupV1RoomAdapter.decode(backup(data))
        }
    }

    @Test
    fun rejectsLegacySummaryThatWouldConflictWithCanonicalIncome() {
        val data = baseData()
            .put(
                "income_entries",
                JSONArray().put(
                    JSONObject()
                        .put("id", "salary-1")
                        .put("title", "Зарплата")
                        .put("amount", 50_000.0)
                        .put("date", "2026-11-08")
                        .put("periodStart", "2026-10-24")
                        .put("periodEnd", "2026-11-08")
                ).toString()
            )
            .put(
                "period_incomes",
                JSONArray().put(
                    JSONObject()
                        .put("start", "2026-10-24")
                        .put("end", "2026-11-08")
                        .put("amount", 40_000.0)
                ).toString()
            )

        assertThrows(IllegalArgumentException::class.java) {
            LegacyBackupV1RoomAdapter.decode(backup(data))
        }
    }

    @Test
    fun rejectsWrongTypeForADeviceLocalFlagAndMalformedLedgerRows() {
        val wrongFlag = baseData().put("payment_notification_permission_requested", "true")
        assertThrows(IllegalArgumentException::class.java) {
            LegacyBackupV1RoomAdapter.decode(backup(wrongFlag))
        }

        val malformedIncome = baseData().put(
            "income_entries",
            JSONArray().put(
                JSONObject()
                    .put("id", "bad")
                    .put("title", "Поступление")
                    .put("amount", -10.0)
                    .put("date", "2026-11-23")
                    .put("periodStart", "2026-11-09")
                    .put("periodEnd", "2026-11-23")
            ).toString()
        )
        assertThrows(IllegalArgumentException::class.java) {
            LegacyBackupV1RoomAdapter.decode(backup(malformedIncome))
        }
    }

    private fun baseData(): JSONObject = JSONObject()
        .put("expenses", JSONArray().toString())
        .put(
            "categories",
            JSONArray().put(JSONObject().put("name", "Продукты").put("percent", 100.0)).toString()
        )
        .put("income", "50000")
        .put("savings", "10")
        .put("period_incomes", JSONArray().toString())
        .put("reporting_first_start_day", "9")
        .put("reporting_first_end_day", "23")
        .put("period_start", "2026-11-09")
        .put("period_end", "2026-11-23")
        .put("selected_reporting_period", 0)

    private fun backup(data: JSONObject): String = JSONObject()
        .put("app", "ThunBudget")
        .put("schemaVersion", 1)
        .put("createdAt", "2026-12-01T10:00:00Z")
        .put("data", data)
        .toString()
}
