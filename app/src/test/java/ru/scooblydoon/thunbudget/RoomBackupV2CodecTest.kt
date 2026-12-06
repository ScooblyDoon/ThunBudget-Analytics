package ru.scooblydoon.thunbudget

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class RoomBackupV2CodecTest {

    @Test
    fun roundTripPreservesAllRoomTablesAndPortablePreferencesExactly() {
        val source = sampleSnapshot()
        val preferences = mapOf(
            "dark_theme" to true,
            "widget_hide_amounts" to false,
            "dashboard_order" to "[\"period\",\"budget\",\"income\"]",
            "assistant_memory_v1" to "{\"schemaVersion\":1}",
            "merchant_category_rules_v1" to "[{\"merchant\":\"Магнит\",\"category\":\"Продукты\"}]"
        )
        val createdAt = Instant.parse("2026-12-01T10:15:30Z")

        val json = RoomBackupV2Codec.encode(source, preferences, createdAt)
        val restored = RoomBackupV2Codec.decode(json)

        assertEquals(RoomBackupV2Codec.SCHEMA_VERSION, JSONObject(json).getInt("schemaVersion"))
        assertEquals(source, restored.snapshot)
        assertEquals(preferences, restored.retainedPreferences)
        assertEquals(createdAt.toString(), restored.createdAt)
    }

    @Test
    fun priorityCategoryMetadataIsIncludedInRoomBackupRoundTrip() {
        val source = sampleSnapshot().copy(
            categories = listOf(
                CategoryEntity(
                    "Продукты", 25.0, null,
                    priorityCategory = true,
                    minimumProtectedRemainingPercent = 35.0
                ),
                CategoryEntity(
                    "Транспорт", 10.0, false,
                    priorityCategory = false,
                    minimumProtectedRemainingPercent = 20.0
                )
            ),
            manualCategoryAllocations = listOf(
                ManualCategoryAllocationEntity(
                    "Продукты", 25.0, null,
                    priorityCategory = true,
                    minimumProtectedRemainingPercent = 35.0
                )
            )
        )
        val restored = RoomBackupV2Codec.decode(RoomBackupV2Codec.encode(source, emptyMap())).snapshot

        assertEquals(source.categories, restored.categories)
        assertEquals(source.manualCategoryAllocations, restored.manualCategoryAllocations)
    }

    @Test
    fun preservesLongMinorUnitValuesBeyondDoubleIntegerPrecision() {
        val largeAmount = 9_007_199_254_740_993L
        val source = sampleSnapshot().copy(
            // This test isolates a standalone expense amount; remove the sample
            // carryover row so no unrelated cross-table link is left dangling.
            expenses = listOf(
                ExpenseEntity(
                    id = 1L,
                    title = "Точная сумма",
                    categoryName = "Продукты",
                    amountMinorUnits = largeAmount,
                    dateIso = "2026-12-01"
                )
            ),
            incomeEntries = emptyList()
        )

        val restored = RoomBackupV2Codec.decode(RoomBackupV2Codec.encode(source, emptyMap()))

        assertEquals(largeAmount, restored.snapshot.expenses.single().amountMinorUnits)
    }

    @Test
    fun rejectsUnknownAndDeviceSpecificPreferences() {
        val source = sampleSnapshot()

        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(source, mapOf("unknown_preference" to "value"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source,
                mapOf("payment_notification_permission_requested" to true)
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(source, mapOf("dark_theme" to "true"))
        }
    }

    @Test
    fun capturesOnlyExplicitlySupportedPortablePreferences() {
        val captured = RoomBackupV2Codec.capturePortablePreferences(
            mapOf(
                "dark_theme" to true,
                "widget_hide_amounts" to false,
                "dashboard_order" to "[\"period\"]",
                "assistant_memory_v1" to "{\"schemaVersion\":1}",
                "merchant_category_rules_v1" to "[{\"merchant\":\"Магнит\",\"category\":\"Продукты\"}]",
                "payment_notification_permission_requested" to true,
                "external_backup_tree_uri" to "content://private-folder",
                "income" to "120000"
            )
        )

        assertEquals(
            mapOf(
                "dark_theme" to true,
                "widget_hide_amounts" to false,
                "dashboard_order" to "[\"period\"]",
                "assistant_memory_v1" to "{\"schemaVersion\":1}",
                "merchant_category_rules_v1" to "[{\"merchant\":\"Магнит\",\"category\":\"Продукты\"}]"
            ),
            captured
        )
        assertEquals(
            setOf("dark_theme", "widget_hide_amounts", "dashboard_order", "navigation_order",
                "assistant_memory_v1", "assistant_recognition_aliases_v1", "merchant_category_rules_v1"),
            RoomBackupV2Codec.portablePreferenceKeys()
        )
    }

    @Test
    fun rejectsKnownPortablePreferencesWithUnexpectedTypes() {
        val invalidPreferences = listOf(
            mapOf("dark_theme" to "true"),
            mapOf("dashboard_order" to false),
            mapOf("assistant_memory_v1" to 7)
        )

        invalidPreferences.forEach { preferences ->
            assertThrows(IllegalArgumentException::class.java) {
                RoomBackupV2Codec.capturePortablePreferences(preferences)
            }
        }
    }

    @Test
    fun rejectsMissingOrInvalidMigrationMarker() {
        val source = sampleSnapshot()

        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(source.copy(migrationMarkers = emptyList()), emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source.copy(
                    migrationMarkers = listOf(
                        LegacyMigrationMarkerEntity(
                            migrationKey = "shared_preferences_to_room_v1",
                            sourceFingerprint = "not-a-fingerprint",
                            completedAtEpochMillis = 1L
                        )
                    )
                ),
                emptyMap()
            )
        }
    }

    @Test
    fun rejectsTamperedPayloadEvenWhenJsonRemainsWellFormed() {
        val root = JSONObject(RoomBackupV2Codec.encode(sampleSnapshot(), emptyMap()))
        val data = root.getJSONObject("data")
        val expenses = data.getJSONArray("expenses")
        expenses.getJSONObject(0).put("amountMinorUnits", 999_999L)

        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.decode(root.toString())
        }
    }

    @Test
    fun rejectsRoomSnapshotsThatBreakDomainInvariants() {
        val source = sampleSnapshot()

        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(source.copy(budgetSettings = null), emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source.copy(
                    categories = listOf(
                        CategoryEntity("Продукты", 50.0, null),
                        CategoryEntity(" продукты ", 50.0, null)
                    )
                ),
                emptyMap()
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source.copy(
                    incomeEntries = listOf(
                        source.incomeEntries.single().copy(dateIso = "2026-12-20")
                    )
                ),
                emptyMap()
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source.copy(
                    flexiblePeriods = listOf(
                        FlexiblePeriodEntity("part-1", "Первый", "2026-12-01", "2026-12-05"),
                        FlexiblePeriodEntity("part-2", "Второй", "2026-12-07", "2026-12-10")
                    )
                ),
                emptyMap()
            )
        }
    }

    @Test
    fun rejectsCarryoverLinksWithMissingExpenseMismatchedAmountOrDuplicateTarget() {
        val source = sampleSnapshot()
        val linkedIncome = source.incomeEntries.single()

        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source.copy(incomeEntries = listOf(linkedIncome.copy(linkedExpenseId = 999L))),
                emptyMap()
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source.copy(incomeEntries = listOf(linkedIncome.copy(amountMinorUnits = 12_344L))),
                emptyMap()
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(
                source.copy(
                    incomeEntries = listOf(
                        linkedIncome,
                        linkedIncome.copy(id = "income-duplicate-link")
                    )
                ),
                emptyMap()
            )
        }
    }

    @Test
    fun rejectsDanglingRecurringPaymentCompletion() {
        val source = sampleSnapshot().copy(
            recurringPaymentCompletions = listOf(
                RecurringPaymentCompletionEntity(
                    paymentId = "missing-payment",
                    yearMonth = "2026-12"
                )
            )
        )

        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2Codec.encode(source, emptyMap())
        }
    }

    private fun sampleSnapshot(): RoomBudgetSnapshot = RoomBudgetSnapshot(
        expenses = listOf(
            ExpenseEntity(
                id = 42L,
                title = "Покупка",
                categoryName = "Продукты",
                amountMinorUnits = 12_345L,
                dateIso = "2026-12-01"
            )
        ),
        incomeEntries = listOf(
            IncomeEntryEntity(
                id = "income-1",
                title = "Перенос средств",
                amountMinorUnits = 12_345L,
                dateIso = "2026-12-01",
                periodStartIso = "2026-11-24",
                periodEndIso = "2026-12-08",
                isLegacyAggregate = false,
                isCarryover = true,
                isAdditional = false,
                linkedExpenseId = 42L
            )
        ),
        categories = listOf(
            CategoryEntity("Продукты", 60.0, true),
            CategoryEntity("Прочее", 40.0, null)
        ),
        periodCategoryPlans = listOf(
            PeriodCategoryPlanEntity("2026-11-24", "2026-12-08", "Продукты", 55.0)
        ),
        recurringPayments = listOf(
            RecurringPaymentEntity("rent", "Аренда", 25_000_00L, "Жильё", 5, true)
        ),
        recurringPaymentCompletions = listOf(
            RecurringPaymentCompletionEntity("rent", "2026-12")
        ),
        flexiblePeriods = listOf(
            FlexiblePeriodEntity("trip", "Поездка", "2026-12-01", "2026-12-10")
        ),
        manualCategoryAllocations = listOf(
            ManualCategoryAllocationEntity("Продукты", 60.0, true),
            ManualCategoryAllocationEntity("Прочее", 40.0, null)
        ),
        budgetRedistributionTransfers = listOf(
            BudgetRedistributionTransferEntity(
                id = "transfer-1",
                periodStartIso = "2026-11-24",
                periodEndIso = "2026-12-08",
                fromCategoryName = "Прочее",
                toCategoryName = "Продукты",
                amountMinorUnits = 1_500L,
                proposalFingerprint = "a".repeat(64),
                appliedAtIso = "2026-12-01T10:00:00Z"
            )
        ),
        budgetSettings = BudgetSettingsEntity(
            settingsId = BudgetSettingsEntity.SINGLETON_ID,
            baseIncomeMinorUnits = 12_000_000L,
            savingsGoalPercent = 10.0,
            reportingFirstStartDay = 9,
            reportingFirstEndDay = 23,
            currentPeriodStartIso = "2026-11-24",
            currentPeriodEndIso = "2026-12-08",
            selectedReportingPeriod = 0,
            autoRedistributionEnabled = true,
            analyticsAutoAllocationEnabled = false,
            manualCategoryAllocationSnapshotPresent = true
        ),
        migrationMarkers = listOf(
            LegacyMigrationMarkerEntity(
                migrationKey = "shared_preferences_to_room_v1",
                sourceFingerprint = "b".repeat(64),
                completedAtEpochMillis = 1_796_123_456_000L
            )
        )
    )
}
