package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomBudgetRepositoryMapperTest {

    @Test
    fun legacyExpenseAmountsBecomeExactKopecksAndRoundTrip() {
        val rows = RoomBudgetDomainMapper.toExpenseEntities(
            listOf(
                Expense(10L, "Продукты", "Продукты", 0.1 + 0.2, "2026-11-30"),
                Expense(11L, "Проезд", "Транспорт", 15.55, "2026-11-29")
            )
        )

        assertEquals(30L, rows.single { it.id == 10L }.amountMinorUnits)
        assertEquals(1555L, rows.single { it.id == 11L }.amountMinorUnits)
        val restored = RoomBudgetDomainMapper.toDomainExpenses(rows)
        assertEquals(0.30, restored.single { it.id == 10L }.amount, 0.0000001)
        assertEquals("2026-11-30", restored.first().date)
    }

    @Test
    fun incomeLedgerKeepsAllClassificationAndLinkFields() {
        val original = IncomeEntry(
            id = "carryover-17",
            title = "Перенос остатка",
            amount = 1250.75,
            date = "2026-11-24",
            periodStart = "2026-11-24",
            periodEnd = "2026-12-08",
            isLegacyAggregate = false,
            isCarryover = true,
            linkedExpenseId = 917L,
            isAdditional = false
        )

        val entity = RoomBudgetDomainMapper.toIncomeEntities(listOf(original)).single()
        val restored = RoomBudgetDomainMapper.toDomainIncomeEntries(listOf(entity)).single()

        assertEquals(125075L, entity.amountMinorUnits)
        assertEquals(original.id, restored.id)
        assertEquals(original.isCarryover, restored.isCarryover)
        assertEquals(original.linkedExpenseId, restored.linkedExpenseId)
        assertEquals(original.isAdditional, restored.isAdditional)
        assertEquals(original.periodStart, restored.periodStart)
        assertEquals(original.periodEnd, restored.periodEnd)
    }

    @Test
    fun reportingPeriodPlansRetainTheirOwnDatesAndPercentages() {
        val plans = mapOf(
            ("2026-11-09" to "2026-11-23") to mapOf("Продукты" to 25.0, "Транспорт" to 10.0),
            ("2026-11-24" to "2026-12-08") to mapOf("Продукты" to 30.0, "Транспорт" to 8.0)
        )

        val rows = RoomBudgetDomainMapper.toPeriodCategoryPlanEntities(plans)
        val restored = RoomBudgetDomainMapper.toDomainPeriodCategoryPlans(rows)

        assertEquals(4, rows.size)
        assertEquals(plans, restored)
        assertNotEquals(
            restored["2026-11-09" to "2026-11-23"]?.get("Продукты"),
            restored["2026-11-24" to "2026-12-08"]?.get("Продукты")
        )
    }

    @Test
    fun recurringPaymentCompletionsAreSplitAndRestoredWithoutLosingMonths() {
        val original = listOf(
            RecurringPayment(
                id = "rent-1",
                title = "Аренда",
                amount = 25000.0,
                category = "Жильё",
                dayOfMonth = 10,
                active = true,
                completedMonths = setOf("2026-10", "2026-11")
            ),
            RecurringPayment(
                id = "internet-1",
                title = "Интернет",
                amount = 700.0,
                category = "Связь",
                dayOfMonth = 15,
                active = false,
                completedMonths = emptySet()
            )
        )

        val (payments, completions) = RoomBudgetDomainMapper.toRecurringPaymentTables(original)
        val restored = RoomBudgetDomainMapper.toDomainRecurringPayments(payments, completions)

        assertEquals(2, payments.size)
        assertEquals(2, completions.size)
        assertEquals(original.toSet(), restored.toSet())
    }

    @Test
    fun manualAllocationDistinguishesMissingSnapshotFromSavedEmptySnapshot() {
        assertTrue(RoomBudgetDomainMapper.toManualAllocationEntities(null).isEmpty())
        assertNull(RoomBudgetDomainMapper.toDomainManualAllocations(emptyList(), snapshotPresent = false))
        assertEquals(
            emptyList<BudgetCategory>(),
            RoomBudgetDomainMapper.toDomainManualAllocations(emptyList(), snapshotPresent = true)
        )
        assertFalse(
            RoomBudgetDomainMapper.toDomainManualAllocations(
                emptyList(),
                snapshotPresent = true
            ) == null
        )
    }

    @Test
    fun categoryPrioritySettingsSurviveRoomEntityRoundTrip() {
        val categories = listOf(
            BudgetCategory(
                "Продукты", 25.0, null,
                priorityCategory = true,
                minimumProtectedRemainingPercent = 35.0
            ),
            BudgetCategory(
                "ЖКХ", 15.0, true,
                priorityCategory = false,
                minimumProtectedRemainingPercent = 20.0
            )
        )
        val categoryRows = RoomBudgetDomainMapper.toCategoryEntities(categories)
        assertEquals(categories, RoomBudgetDomainMapper.toDomainCategories(categoryRows))

        val manualRows = RoomBudgetDomainMapper.toManualAllocationEntities(categories)
        assertEquals(
            categories,
            RoomBudgetDomainMapper.toDomainManualAllocations(manualRows, snapshotPresent = true)
        )
    }

    @Test
    fun flexiblePeriodsPreserveTheirDefinitions() {
        val periods = listOf(
            FlexiblePeriodDefinition(
                id = "period-a",
                name = "Первая половина",
                start = LocalDate.parse("2026-11-01"),
                end = LocalDate.parse("2026-11-15")
            ),
            FlexiblePeriodDefinition(
                id = "period-b",
                name = "Вторая половина",
                start = LocalDate.parse("2026-11-16"),
                end = LocalDate.parse("2026-11-30")
            )
        )

        val rows = RoomBudgetDomainMapper.toFlexiblePeriodEntities(periods)
        val restored = RoomBudgetDomainMapper.toDomainFlexiblePeriods(rows)

        assertEquals(periods, restored)
    }

    @Test
    fun redistributionLedgerUsesStableIdsAndExactKopecks() {
        val transfer = AppliedBudgetRedistributionTransfer(
            periodStart = LocalDate.parse("2026-11-09"),
            periodEnd = LocalDate.parse("2026-11-23"),
            fromCategory = "Транспорт",
            toCategory = "Продукты",
            amount = 10.1 + 0.2,
            proposalFingerprint = "a".repeat(64),
            appliedAt = "2026-11-15T12:00:00Z"
        )

        val first = RoomBudgetDomainMapper.toBudgetRedistributionTransferEntities(listOf(transfer)).single()
        val second = RoomBudgetDomainMapper.toBudgetRedistributionTransferEntities(listOf(transfer)).single()
        val restored = RoomBudgetDomainMapper.toDomainBudgetRedistributionTransfers(listOf(first)).single()

        assertEquals(1030L, first.amountMinorUnits)
        assertEquals(first.id, second.id)
        assertEquals(transfer.fromCategory, restored.fromCategory)
        assertEquals(transfer.toCategory, restored.toCategory)
        assertEquals(10.3, restored.amount, 0.0000001)
    }

    @Test
    fun redistributionProposalAllowsMultipleTransfersWithSameFingerprintAndTimestamp() {
        val fingerprint = "b".repeat(64)
        val appliedAt = "2026-11-15T12:00:00Z"
        val transfers = listOf(
            AppliedBudgetRedistributionTransfer(
                periodStart = LocalDate.parse("2026-11-09"),
                periodEnd = LocalDate.parse("2026-11-23"),
                fromCategory = "Транспорт",
                toCategory = "Продукты",
                amount = 1000.0,
                proposalFingerprint = fingerprint,
                appliedAt = appliedAt
            ),
            AppliedBudgetRedistributionTransfer(
                periodStart = LocalDate.parse("2026-11-09"),
                periodEnd = LocalDate.parse("2026-11-23"),
                fromCategory = "Кафе и развлечения",
                toCategory = "Продукты",
                amount = 500.0,
                proposalFingerprint = fingerprint,
                appliedAt = appliedAt
            )
        )

        val rows = RoomBudgetDomainMapper.toBudgetRedistributionTransferEntities(transfers)

        assertEquals(2, rows.size)
        assertEquals(2, rows.map { it.id }.distinct().size)
        assertEquals(setOf("Транспорт", "Кафе и развлечения"), rows.map { it.fromCategoryName }.toSet())
        assertTrue(rows.all { it.proposalFingerprint == fingerprint && it.appliedAtIso == appliedAt })
    }

    @Test
    fun redistributionMapperRejectsAnExactDuplicateTransfer() {
        val transfer = AppliedBudgetRedistributionTransfer(
            periodStart = LocalDate.parse("2026-11-09"),
            periodEnd = LocalDate.parse("2026-11-23"),
            fromCategory = "Транспорт",
            toCategory = "Продукты",
            amount = 1000.0,
            proposalFingerprint = "c".repeat(64),
            appliedAt = "2026-11-15T12:00:00Z"
        )

        assertThrows(IllegalArgumentException::class.java) {
            RoomBudgetDomainMapper.toBudgetRedistributionTransferEntities(
                listOf(transfer, transfer.copy())
            )
        }
    }

    @Test
    fun rejectsDuplicateExpenseIdsAndSubKopeckMoneyValues() {
        assertThrows(IllegalArgumentException::class.java) {
            RoomBudgetDomainMapper.toExpenseEntities(
                listOf(
                    Expense(1L, "A", "A", 10.0, "2026-11-01"),
                    Expense(1L, "B", "B", 20.0, "2026-11-02")
                )
            )
        }

        assertThrows(IllegalArgumentException::class.java) {
            RoomBudgetDomainMapper.toExpenseEntities(
                listOf(Expense(2L, "A", "A", 0.001, "2026-11-01"))
            )
        }
    }

    @Test
    fun rejectsIncomeLinkedToAnUnrelatedTransactionOrOutsideItsPeriod() {
        assertThrows(IllegalArgumentException::class.java) {
            RoomBudgetDomainMapper.toIncomeEntities(
                listOf(
                    IncomeEntry(
                        id = "bad-link",
                        title = "Доход",
                        amount = 100.0,
                        date = "2026-11-10",
                        periodStart = "2026-11-09",
                        periodEnd = "2026-11-23",
                        linkedExpenseId = 5L
                    )
                )
            )
        }

        assertThrows(IllegalArgumentException::class.java) {
            RoomBudgetDomainMapper.toIncomeEntities(
                listOf(
                    IncomeEntry(
                        id = "wrong-date",
                        title = "Доход",
                        amount = 100.0,
                        date = "2026-11-24",
                        periodStart = "2026-11-09",
                        periodEnd = "2026-11-23"
                    )
                )
            )
        }
    }
}
