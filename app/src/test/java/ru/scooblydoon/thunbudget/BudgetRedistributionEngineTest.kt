package ru.scooblydoon.thunbudget

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetRedistributionEngineTest {
    private val start = LocalDate.parse("2026-11-09")
    private val end = LocalDate.parse("2026-11-23")

    private fun category(
        name: String,
        planned: Double,
        actual: Double = 0.0,
        future: Double = 0.0,
        recurring: Double = 0.0,
        variable: Double = 0.0,
        variableUpper: Double = variable,
        evidence: Boolean = true,
        protected: Boolean? = false,
        priority: Boolean = false,
        minimumRemainingPercent: Double = 20.0
    ) = RedistributionCategoryInput(
        name = name,
        plannedAmount = planned,
        actualToDate = actual,
        knownFutureExpenses = future,
        unpaidRecurringPayments = recurring,
        variableForecast = variable,
        variableForecastUpper = variableUpper,
        hasEvidence = evidence,
        protectedFromRedistribution = protected,
        priorityCategory = priority,
        minimumProtectedRemainingPercent = minimumRemainingPercent
    )

    @Test
    fun screenshotOverspendIsCoveredFromActuallyFreeCategoryBudget() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 20_000.0,
            listOf(
                category("Транспорт", 2_582.0, actual = 3_528.0),
                category("Продукты", 5_000.0, actual = 1_000.0)
            )
        )

        assertEquals(946.0, proposal.transfers.sumOf { it.amount }, 0.001)
        assertEquals("Продукты", proposal.transfers.single().fromCategory)
        assertEquals("Транспорт", proposal.transfers.single().toCategory)
        assertEquals(0.0, proposal.uncoveredByCategory.values.sum(), 0.001)
    }

    @Test
    fun screenshotOverspendIsCoveredFromAvailableHousingBalanceAndPriorityRecipientStillReceives() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 36_884.0,
            listOf(
                category("Продукты", 9_999.0, actual = 10_637.0, priority = true),
                category("Транспорт", 4_056.0, actual = 4_056.0),
                category("Жильё и ЖКХ", 3_276.0, actual = 789.0, future = 1_000.0, protected = null),
                category("Кафе и развлечения", 5_555.0, actual = 5_555.0),
                category("Личные расходы", 2_877.0, actual = 2_139.0),
                category("Здоровье", 3_990.0, actual = 3_989.0),
                category("Непредвиденные расходы", 4_500.0, actual = 4_500.0),
                category("Резервные средства", 2_631.0, actual = 3_000.0),
                category("Накопления", 0.0, protected = false)
            )
        )

        // The 2,225 ₽ housing and personal balances are both valid donors.
        // They are in the same 20%+ priority band and share each recipient deficit
        // proportionally; protected savings and the manual reserve are never donors.
        assertEquals(1_007.0, proposal.totalTransferred, 0.001)
        assertEquals(638.0, proposal.transfers.filter { it.toCategory == "Продукты" }.sumOf { it.amount }, 0.001)
        assertEquals(369.0, proposal.transfers.filter { it.toCategory == "Резервные средства" }.sumOf { it.amount }, 0.001)
        assertEquals(
            setOf("Жильё и ЖКХ", "Личные расходы"),
            proposal.transfers.map { it.fromCategory }.toSet()
        )
        assertTrue(proposal.transfers.none { it.fromCategory == "Накопления" })
        assertEquals(0.0, proposal.totalUncovered, 0.001)
    }

    @Test
    fun screenshotSmallRemaindersAcrossManyCategoriesJointlyCoverThe316RublesDeficit() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 36_895.0,
            listOf(
                category("Личные расходы", 2_196.0, actual = 2_512.0),
                category("Продукты", 11_548.0, actual = 11_164.0),
                category("Транспорт", 4_243.0, actual = 4_150.0),
                category("Жильё и ЖКХ", 1_808.0, actual = 1_789.0),
                category("Кафе и развлечения", 5_569.0, actual = 5_555.0),
                category("Здоровье", 4_022.0, actual = 3_989.0),
                category("Непредвиденные расходы", 4_500.0, actual = 4_500.0),
                category("Другие обязательства", 3_009.0, actual = 3_009.0),
                category(BudgetAllocationCalculator.RESERVE_CATEGORY, 0.0, evidence = false),
                category(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 0.0, evidence = false)
            )
        )

        assertEquals(316.0, proposal.totalTransferred, 0.001)
        assertEquals(0.0, proposal.totalUncovered, 0.001)
        assertEquals(5, proposal.transfers.map { it.fromCategory }.distinct().size)
        assertEquals(
            setOf("Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения", "Здоровье"),
            proposal.transfers.map { it.fromCategory }.toSet()
        )
        assertTrue(proposal.transfers.all { it.amount > 0.0 })
        assertTrue(proposal.transfers.none {
            it.fromCategory == BudgetAllocationCalculator.RESERVE_CATEGORY ||
                it.fromCategory == BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY
        })
        assertEquals(227.0, 543.0 - proposal.totalTransferred, 0.001)
    }

    @Test
    fun newPooledDonorAlgorithmCanRetryRemainderAfterLegacyPartialTransfer() {
        // This is the exact SHA-256 fingerprint format used before the pooled-donor
        // engine version was added. A previous 100 ₽ transfer was recorded against it.
        val legacyFingerprint = "a282f6003673c507ee397d2004bcdb57504fee611e2f9f1bf56969070eab0e69"
        val previousTransfer = AppliedBudgetRedistributionTransfer(
            periodStart = start,
            periodEnd = end,
            fromCategory = "Донор",
            toCategory = "Получатель",
            amount = 100.0,
            proposalFingerprint = legacyFingerprint,
            appliedAt = "2026-11-16T08:00:00Z"
        )
        val currentInputs = listOf(
            category("Получатель", planned = 200.0, actual = 500.0),
            category("Донор", planned = 900.0, actual = 300.0)
        )
        val baseFingerprintInputs = listOf(
            category("Получатель", planned = 100.0, actual = 500.0),
            category("Донор", planned = 1_000.0, actual = 300.0)
        )
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            categories = currentInputs,
            fingerprintCategories = baseFingerprintInputs
        )

        assertEquals(300.0, proposal.totalTransferred, 0.001)
        assertEquals("Донор", proposal.transfers.single().fromCategory)
        assertEquals("Получатель", proposal.transfers.single().toCategory)
        assertTrue(proposal.fingerprint != legacyFingerprint)
        assertTrue(
            BudgetRedistributionCalculator.shouldApplyAutomatically(
                enabled = true,
                proposal = proposal,
                existingLedger = listOf(previousTransfer)
            )
        )
        val updatedLedger = BudgetRedistributionCalculator.appendAppliedTransfers(
            proposal, listOf(previousTransfer), "2026-11-16T08:01:00Z"
        )
        assertEquals(2, updatedLedger.size)
        assertEquals(400.0, updatedLedger.sumOf { it.amount }, 0.001)
    }

    @Test
    fun currentActualSpendingCanEstablishDonorEvidenceWithoutHistoricalForecast() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 600.0,
            listOf(
                category("Получатель", 100.0, actual = 500.0),
                category("Новая категория", 500.0, actual = 200.0, evidence = false)
            )
        )

        assertEquals(1, proposal.transfers.size)
        assertEquals("Новая категория", proposal.transfers.single().fromCategory)
        assertEquals(300.0, proposal.transfers.single().amount, 0.001)
        assertEquals(100.0, proposal.totalUncovered, 0.001)
    }

    @Test
    fun priorityDonorKeepsItsConfiguredMinimumRemainingBudget() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Получатель", 100.0, actual = 500.0),
                category("Приоритетная категория", 1_000.0, actual = 700.0, priority = true)
            )
        )

        val transfer = proposal.transfers.single()
        assertEquals("Приоритетная категория", transfer.fromCategory)
        assertEquals(100.0, transfer.amount, 0.001)
        assertEquals(30.0, transfer.donorFreePercent, 0.001)
        assertEquals(300.0, proposal.uncoveredByCategory["Получатель"]!!, 0.001)
    }

    @Test
    fun priorityDonorMinimumIsRoundedUpToWholeKopecks() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Получатель", 100.0, actual = 500.0),
                category(
                    "Приоритетная категория", 1_000.0, actual = 700.0,
                    priority = true, minimumRemainingPercent = 20.0005
                )
            )
        )

        // 20.0005% of 1,000 ₽ is 200.005 ₽ and must be rounded up to 200.01 ₽.
        // The remaining transferable balance is 99.99 ₽.
        assertEquals(99.99, proposal.transfers.single().amount, 0.001)
        assertEquals(300.01, proposal.uncoveredByCategory["Получатель"]!!, 0.001)
    }

    @Test
    fun priorityDonorBelowItsMinimumRemainingPercentIsNotUsed() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Получатель", 100.0, actual = 500.0),
                category("Приоритетная категория", 1_000.0, actual = 850.0, priority = true)
            )
        )

        assertTrue(proposal.transfers.isEmpty())
        assertEquals(400.0, proposal.totalUncovered, 0.001)
    }

    @Test
    fun actualOverspendingIsCompensatedFromCurrentUnusedCategoryBalances() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 31_000.0,
            listOf(
                category("Транспорт", 2_582.0, actual = 3_528.0),
                category("Непредвиденные расходы", 3_319.0, actual = 4_500.0),
                category("Кафе и развлечения", 7_376.0),
                category("Личные расходы", 7_376.0, actual = 824.0),
                category("Здоровье", 5_532.0, actual = 3_640.0),
                category("Накопления", 369.0, protected = false),
                category("Жильё и ЖКХ", 2_582.0, protected = true)
            )
        )

        assertEquals(2_127.0, proposal.totalTransferred, 0.001)
        assertEquals(946.0, proposal.transfers.filter { it.toCategory == "Транспорт" }.sumOf { it.amount }, 0.001)
        assertEquals(1_181.0, proposal.transfers.filter { it.toCategory == "Непредвиденные расходы" }.sumOf { it.amount }, 0.001)
        assertTrue(proposal.transfers.none { it.fromCategory.equals("Накопления", true) })
        assertTrue(proposal.transfers.none { it.fromCategory.equals("Жильё и ЖКХ", true) })
        assertEquals(0.0, proposal.totalUncovered, 0.001)
    }

    @Test
    fun unallocatedBufferIsUsedBeforeOrdinaryDonorsAndManualReserveIsProtected() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 10_000.0,
            listOf(
                category("Обычная категория", 3_000.0, actual = 500.0),
                category("Транспорт", 100.0, actual = 1_000.0),
                category("Резервные средства", 150.0, evidence = false),
                category(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 500.0, evidence = false)
            )
        )

        assertEquals(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, proposal.transfers.first().fromCategory)
        assertTrue(proposal.transfers.any { it.fromCategory == "Обычная категория" })
        assertTrue(proposal.transfers.none { it.fromCategory == BudgetAllocationCalculator.RESERVE_CATEGORY })
    }

    @Test
    fun ordinaryDonorsAreOrderedByFreePercentBands() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Донор 10", 2_000.0, actual = 1_760.0),
                category("Донор 5", 2_000.0, actual = 1_850.0),
                category("Донор 20", 2_000.0, actual = 1_560.0),
                category("Получатель", 100.0, actual = 5_000.0),
                category("Донор 15", 2_000.0, actual = 1_660.0)
            )
        )

        assertEquals(
            listOf("Донор 20", "Донор 15", "Донор 10", "Донор 5"),
            proposal.transfers.map { it.fromCategory }.distinct()
        )
    }

    @Test
    fun protectedAndNoHistoryCategoriesAreNeverOrdinaryDonors() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Транспорт", 100.0, actual = 1_000.0),
                category("Жильё", 3_000.0, evidence = true, protected = true),
                category("Новая категория", 3_000.0, evidence = false),
                category("Развлечения", 2_000.0, actual = 500.0)
            )
        )

        assertTrue(proposal.transfers.isNotEmpty())
        assertTrue(proposal.transfers.all { it.fromCategory == "Развлечения" })
    }

    @Test
    fun conservativeUpperForecastProtectsDonorFunds() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Транспорт", 100.0, actual = 500.0),
                category("Здоровье", 2_000.0, actual = 1_000.0, variable = 100.0, variableUpper = 1_100.0)
            )
        )

        assertTrue(proposal.transfers.isEmpty())
        assertTrue(proposal.uncoveredByCategory["Транспорт"]!! > 0.0)
    }

    @Test
    fun samePriorityDonorsShareTheRequiredAmountProportionallyWithoutDoubleReservingIncome() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 10_000.0,
            listOf(
                category("Получатель", 100.0, actual = 5_000.0),
                category("Донор А", 1_000.0),
                category("Донор Б", 1_000.0)
            )
        )

        assertEquals(2_000.0, proposal.totalTransferred, 0.001)
        assertEquals(1_000.0, proposal.transfers.single { it.fromCategory == "Донор А" }.amount, 0.001)
        assertEquals(1_000.0, proposal.transfers.single { it.fromCategory == "Донор Б" }.amount, 0.001)
    }

    @Test
    fun partialCoverageShowsTheUncoveredRemainder() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Транспорт", 100.0, actual = 600.0),
                category(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 300.0, evidence = false)
            )
        )

        assertEquals(300.0, proposal.transfers.sumOf { it.amount }, 0.001)
        assertEquals(200.0, proposal.uncoveredByCategory["Транспорт"]!!, 0.001)
    }

    @Test
    fun definedZeroIncomeNeverCreatesDonorBudget() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 0.0,
            listOf(
                category("Транспорт", 0.0, actual = 600.0),
                category("Продукты", 0.0)
            )
        )

        assertTrue(proposal.transfers.isEmpty())
        assertFalse(proposal.deficits.isEmpty())
        assertEquals(600.0, proposal.uncoveredByCategory["Транспорт"]!!, 0.001)
    }

    @Test
    fun transferAmountsAreRoundedToKopecks() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Транспорт", 100.0, actual = 110.125),
                category(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 50.0, evidence = false)
            )
        )

        assertEquals(10.13, proposal.transfers.single().amount, 0.001)
    }

    @Test
    fun fingerprintIsDeterministicAndIndependentOfInputOrdering() {
        val first = listOf(category("Транспорт", 100.0, actual = 140.0), category("Продукты", 500.0, actual = 30.0))
        val second = first.reversed()

        val a = BudgetRedistributionCalculator.calculate(start, end, 1_000.0, first)
        val b = BudgetRedistributionCalculator.calculate(start, end, 1_000.0, second)

        assertEquals(a.fingerprint, b.fingerprint)
        assertEquals(64, a.fingerprint.length)
    }

    @Test
    fun sameProposalFingerprintCannotBeAppliedTwice() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(category("Транспорт", 100.0, actual = 300.0), category(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 500.0, evidence = false))
        )
        val firstApplication = BudgetRedistributionCalculator.appendAppliedTransfers(
            proposal, emptyList(), "2026-11-27T12:00:00Z"
        )

        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            BudgetRedistributionCalculator.appendAppliedTransfers(
                proposal, firstApplication, "2026-11-27T12:01:00Z"
            )
        }
    }





    @Test
    fun manualReserveTransferCreatesUndoableLedgerProposalToSelectedCategory() {
        val proposal = BudgetRedistributionCalculator.manualReserveTransferProposal(
            periodStart = start,
            periodEnd = end,
            destinationCategory = "Личные расходы",
            amount = 125.505,
            createdAt = "2026-12-07T18:00:00Z"
        )

        val transfer = proposal.transfers.single()
        assertEquals(BudgetAllocationCalculator.RESERVE_CATEGORY, transfer.fromCategory)
        assertEquals("Личные расходы", transfer.toCategory)
        assertEquals(125.51, transfer.amount, 0.001)
        assertEquals(64, proposal.fingerprint.length)

        val ledger = BudgetRedistributionCalculator.appendAppliedTransfers(
            proposal, emptyList(), "2026-12-07T18:00:00Z"
        )
        assertEquals(1, ledger.size)
        assertEquals(BudgetAllocationCalculator.RESERVE_CATEGORY, ledger.single().fromCategory)
        assertEquals("Личные расходы", ledger.single().toCategory)
        assertEquals(125.51, ledger.single().amount, 0.001)

        val secondAction = BudgetRedistributionCalculator.manualReserveTransferProposal(
            periodStart = start,
            periodEnd = end,
            destinationCategory = "Личные расходы",
            amount = 125.51,
            createdAt = "2026-12-07T18:00:01Z"
        )
        assertTrue(secondAction.fingerprint != proposal.fingerprint)
    }

    @Test
    fun manualReserveTransferCannotTargetSystemOrReserveCategories() {
        listOf(
            BudgetAllocationCalculator.RESERVE_CATEGORY,
            BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY,
            "Перенос средств"
        ).forEach { destination ->
            val error = runCatching {
                BudgetRedistributionCalculator.manualReserveTransferProposal(
                    periodStart = start,
                    periodEnd = end,
                    destinationCategory = destination,
                    amount = 100.0,
                    createdAt = "2026-12-07T18:00:00Z"
                )
            }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
        }
    }

    @Test
    fun automaticApplyRequiresEnabledSwitchAndAnUnappliedTransferProposal() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(
                category("Транспорт", 100.0, actual = 300.0),
                category(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 500.0, evidence = false)
            )
        )
        assertTrue(proposal.transfers.isNotEmpty())
        assertFalse(BudgetRedistributionCalculator.shouldApplyAutomatically(false, proposal, emptyList()))
        assertTrue(BudgetRedistributionCalculator.shouldApplyAutomatically(true, proposal, emptyList()))

        val applied = BudgetRedistributionCalculator.appendAppliedTransfers(
            proposal, emptyList(), "2026-11-28T10:00:00Z"
        )
        assertFalse(BudgetRedistributionCalculator.shouldApplyAutomatically(true, proposal, applied))

        val noTransferProposal = BudgetRedistributionCalculator.calculate(
            start, end, 1_000.0,
            listOf(category("Продукты", 500.0, actual = 100.0))
        )
        assertTrue(noTransferProposal.transfers.isEmpty())
        assertFalse(BudgetRedistributionCalculator.shouldApplyAutomatically(true, noTransferProposal, emptyList()))
    }

    @Test
    fun appliedTransferFingerprintRemainsStableWhenAdjustedPlanIsRecalculated() {
        val baseInputs = listOf(
            category("Транспорт", 100.0, actual = 300.0),
            category(BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY, 500.0, evidence = false)
        )
        val first = BudgetRedistributionCalculator.calculate(start, end, 1_000.0, baseInputs)
        val ledger = BudgetRedistributionCalculator.appendAppliedTransfers(
            first, emptyList(), "2026-11-28T10:00:00Z"
        )
        val adjustments = BudgetRedistributionCalculator.netAdjustments(start, end, ledger)
        val adjustedInputs = baseInputs.map { input ->
            input.copy(plannedAmount = input.plannedAmount + (adjustments[input.name] ?: 0.0))
        }
        val recalculated = BudgetRedistributionCalculator.calculate(
            start,
            end,
            1_000.0,
            adjustedInputs,
            fingerprintCategories = baseInputs
        )

        assertEquals(first.fingerprint, recalculated.fingerprint)
        assertFalse(
            BudgetRedistributionCalculator.shouldApplyAutomatically(
                enabled = true,
                proposal = recalculated,
                existingLedger = ledger
            )
        )
    }

    @Test
    fun proposalExposesFullDonorBalanceAfterActualSpendAndCommitments() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 10_000.0,
            listOf(
                category("Продукты", 1_000.0, actual = 1_200.0),
                category("Покупки", 2_000.0, actual = 1_400.0)
            )
        )
        val transfer = proposal.transfers.single()
        assertEquals("Покупки", transfer.fromCategory)
        assertEquals("Продукты", transfer.toCategory)
        assertEquals(200.0, transfer.amount, 0.001)
        assertEquals(600.0, transfer.availableBeforeTransfer, 0.001)
        assertEquals(30.0, transfer.donorFreePercent, 0.001)
    }

    @Test
    fun displayedCategoryPercentReflectsTransferredPlanWithoutChangingSavedShares() {
        assertEquals(17.0, BudgetRedistributionCalculator.effectiveCategoryPercent(1_700.0, 10_000.0, 20.0), 0.001)
        assertEquals(13.0, BudgetRedistributionCalculator.effectiveCategoryPercent(1_300.0, 10_000.0, 20.0), 0.001)
        assertEquals(20.0, BudgetRedistributionCalculator.effectiveCategoryPercent(0.0, 0.0, 20.0), 0.001)
        assertEquals(100.0, listOf(1_700.0, 1_300.0, 7_000.0).sumOf {
            BudgetRedistributionCalculator.effectiveCategoryPercent(it, 10_000.0, 0.0)
        }, 0.001)
    }

    @Test
    fun netAdjustmentsForReportingCycleIncludeOnlyItsExactTwoPeriods() {
        val secondStart = end.plusDays(1)
        val secondEnd = secondStart.plusDays(14)
        val transfers = listOf(
            AppliedBudgetRedistributionTransfer(start, end, "Продукты", "Транспорт", 250.0, "a".repeat(64), "2026-11-27T12:00:00Z"),
            AppliedBudgetRedistributionTransfer(secondStart, secondEnd, "Продукты", "Здоровье", 100.0, "b".repeat(64), "2026-11-27T12:00:00Z"),
            AppliedBudgetRedistributionTransfer(secondEnd.plusDays(1), secondEnd.plusDays(15), "Продукты", "Покупки", 75.0, "c".repeat(64), "2026-11-27T12:00:00Z")
        )
        val selected = BudgetRedistributionCalculator.netAdjustmentsForPeriods(
            listOf(start to end, secondStart to secondEnd), transfers
        )
        assertEquals(-350.0, selected["Продукты"]!!, 0.001)
        assertEquals(250.0, selected["Транспорт"]!!, 0.001)
        assertEquals(100.0, selected["Здоровье"]!!, 0.001)
        assertFalse(selected.containsKey("Покупки"))
    }

    @Test
    fun explicitProtectionStillBlocksHousingDonorButSavingsRemainAlwaysProtected() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 10_000.0,
            listOf(
                category("Транспорт", 100.0, actual = 500.0),
                category("Жильё и ЖКХ", 2_000.0, protected = true),
                category("Накопления", 3_000.0, protected = false),
                category("Покупки", 1_000.0, actual = 200.0)
            )
        )
        assertTrue(proposal.transfers.isNotEmpty())
        assertTrue(proposal.transfers.none { it.fromCategory == "Накопления" })
        assertTrue(proposal.transfers.none { it.fromCategory == "Жильё и ЖКХ" })
        assertTrue(proposal.transfers.any { it.fromCategory == "Покупки" })
    }

    @Test
    fun housingAndUtilitiesAreEligibleByDefaultButDebtAndInsuranceCategoriesStayProtected() {
        val proposal = BudgetRedistributionCalculator.calculate(
            start, end, 10_000.0,
            listOf(
                category("Получатель", 100.0, actual = 4_000.0),
                category("Жильё и ЖКХ", 2_000.0, protected = null),
                category("ЖКХ", 1_000.0, protected = null),
                category("Ипотека", 2_000.0, protected = null),
                category("Кредит", 2_000.0, protected = null),
                category("Страхование", 1_000.0, protected = null)
            )
        )

        assertTrue(proposal.transfers.any { it.fromCategory == "Жильё и ЖКХ" })
        assertTrue(proposal.transfers.any { it.fromCategory == "ЖКХ" })
        assertTrue(proposal.transfers.none { it.fromCategory == "Ипотека" })
        assertTrue(proposal.transfers.none { it.fromCategory == "Кредит" })
        assertTrue(proposal.transfers.none { it.fromCategory == "Страхование" })
    }

    @Test
    fun overviewEditorConvertsDisplayedRecipientPercentBackToBasePlanWithoutDoubleApplyingTransfer() {
        // A +2,931 ₽ redistribution equals +3 percentage points on a 97,700 ₽ period.
        assertEquals(
            8.0,
            BudgetRedistributionCalculator.planPercentForEditedEffectivePercent(
                editedEffectivePercent = 11.0,
                redistributionAdjustment = 2_931.0,
                totalPeriodBudget = 97_700.0
            ),
            0.001
        )
    }

    @Test
    fun overviewEditorConvertsDisplayedDonorPercentBackToBasePlanWithoutDoubleApplyingTransfer() {
        // A -586.20 ₽ redistribution equals -0.6 percentage points on a 97,700 ₽ period.
        assertEquals(
            5.1,
            BudgetRedistributionCalculator.planPercentForEditedEffectivePercent(
                editedEffectivePercent = 4.5,
                redistributionAdjustment = -586.2,
                totalPeriodBudget = 97_700.0
            ),
            0.001
        )
    }

    @Test
    fun overviewEditorClampsStoredPlanPercentToValidRange() {
        assertEquals(
            0.0,
            BudgetRedistributionCalculator.planPercentForEditedEffectivePercent(
                editedEffectivePercent = 0.0,
                redistributionAdjustment = 500.0,
                totalPeriodBudget = 10_000.0
            ),
            0.001
        )
        assertEquals(
            100.0,
            BudgetRedistributionCalculator.planPercentForEditedEffectivePercent(
                editedEffectivePercent = 100.0,
                redistributionAdjustment = -500.0,
                totalPeriodBudget = 10_000.0
            ),
            0.001
        )
    }

    @Test
    fun batchOverviewShareEditorPreservesManualReserveAndVirtualRemainder() {
        val result = BudgetRedistributionCalculator.planPercentsForEditedEffectiveShares(
            editedRegularShares = mapOf(
                "Продукты" to 31.0,
                "Транспорт" to 11.5,
                BudgetAllocationCalculator.RESERVE_CATEGORY to 4.0
            ),
            redistributionAdjustments = mapOf(
                "Продукты" to 977.0,
                "Транспорт" to -488.5,
                BudgetAllocationCalculator.UNALLOCATED_BUFFER_CATEGORY to -488.5
            ),
            totalPeriodBudget = 97_700.0
        )

        assertEquals(30.0, result["Продукты"]!!, 0.001)
        assertEquals(12.0, result["Транспорт"]!!, 0.001)
        assertEquals(4.0, result[BudgetAllocationCalculator.RESERVE_CATEGORY]!!, 0.001)
        assertEquals(46.0, result.values.sum(), 0.001)
        assertEquals(54.0, BudgetAllocationCalculator.reservePercent(result.values.toList()), 0.001)
    }

    @Test
    fun batchOverviewShareEditorRejectsRegularSharesAboveOneHundredPercent() {
        try {
            BudgetRedistributionCalculator.planPercentsForEditedEffectiveShares(
                editedRegularShares = mapOf("Продукты" to 70.0, "Транспорт" to 35.0),
                redistributionAdjustments = emptyMap(),
                totalPeriodBudget = 10_000.0
            )
            throw AssertionError("Regular shares above 100% must be rejected.")
        } catch (_: IllegalArgumentException) {
            // Expected: explicitly assigned category shares cannot exceed 100%.
        }
    }

    @Test
    fun netAdjustmentsAreIsolatedToExactReportingPeriod() {
        val transfers = listOf(
            AppliedBudgetRedistributionTransfer(start, end, "Продукты", "Транспорт", 250.0, "a".repeat(64), "2026-11-27T12:00:00Z"),
            AppliedBudgetRedistributionTransfer(start.plusDays(15), end.plusDays(15), "Продукты", "Здоровье", 100.0, "b".repeat(64), "2026-11-27T12:00:00Z")
        )

        val selected = BudgetRedistributionCalculator.netAdjustments(start, end, transfers)

        assertEquals(-250.0, selected["Продукты"]!!, 0.001)
        assertEquals(250.0, selected["Транспорт"]!!, 0.001)
        assertFalse(selected.containsKey("Здоровье"))
    }
}
