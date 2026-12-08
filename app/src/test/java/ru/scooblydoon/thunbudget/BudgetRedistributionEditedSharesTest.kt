package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetRedistributionEditedSharesTest {

    @Test
    fun singleCategoryEditRoundTripsVisiblePercentWhenIncomeBasesDiffer() {
        val visiblePeriodBudget = 36_895.0
        val categoryPlanIncomeBasis = 38_200.0
        val previousLedgerAdjustment = -85.50
        val requestedVisiblePercent = 4.6

        val storedBasePercent = BudgetRedistributionCalculator.planPercentForEditedEffectivePercent(
            editedEffectivePercent = requestedVisiblePercent,
            redistributionAdjustment = previousLedgerAdjustment,
            totalPeriodBudget = visiblePeriodBudget,
            categoryPlanIncomeBasis = categoryPlanIncomeBasis
        )
        val rebuiltCategoryAmount =
            categoryPlanIncomeBasis * storedBasePercent / 100.0 + previousLedgerAdjustment
        val rebuiltVisiblePercent = rebuiltCategoryAmount / visiblePeriodBudget * 100.0

        assertEquals(requestedVisiblePercent, rebuiltVisiblePercent, 0.0000001)
    }

    @Test
    fun singleCategoryEditPreservesOtherSharesAndManualReserveWithoutNormalization() {
        val original = listOf(
            "Продукты" to 30.7,
            "Транспорт" to 11.4,
            "Жильё и ЖКХ" to 4.9,
            "Кафе и развлечения" to 15.1,
            BudgetAllocationCalculator.RESERVE_CATEGORY to 4.9
        )
        val edited = original.map { (name, percent) ->
            name to if (name == "Жильё и ЖКХ") 4.6 else percent
        }

        val result = BudgetAllocationCalculator.withReservePreservingShares(edited).toMap()

        assertEquals(30.7, result["Продукты"]!!, 0.0000001)
        assertEquals(11.4, result["Транспорт"]!!, 0.0000001)
        assertEquals(4.6, result["Жильё и ЖКХ"]!!, 0.0000001)
        assertEquals(15.1, result["Кафе и развлечения"]!!, 0.0000001)
        assertEquals(4.9, result[BudgetAllocationCalculator.RESERVE_CATEGORY]!!, 0.0000001)
        assertEquals(66.7, result.values.sum(), 0.0000001)
        assertEquals(33.3, BudgetAllocationCalculator.reservePercent(result.values.toList()), 0.0000001)
    }

    @Test
    fun singleCategoryEditRejectsOverflowInsteadOfSilentlyRescalingOtherCategories() {
        val invalid = listOf(
            "Продукты" to 60.0,
            "Транспорт" to 35.0,
            "Жильё и ЖКХ" to 5.1
        )
        val error = runCatching {
            BudgetAllocationCalculator.withReservePreservingShares(invalid)
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun screenshotSharePlanLeavesEightPointFourPercentInVirtualBuffer() {
        val editedShares = linkedMapOf(
            "Личные расходы" to 6.0,
            "Здоровье" to 10.8,
            "Непредвиденные расходы" to 12.2,
            "Ремонт" to 0.0,
            "Накопления" to 0.0,
            "Другое" to 0.0,
            "Продукты" to 31.0,
            "Транспорт" to 11.5,
            "Жильё и ЖКХ" to 5.0,
            "Кафе и развлечения" to 15.1
        )

        val result = BudgetRedistributionCalculator.planPercentsForEditedEffectiveShares(
            editedRegularShares = editedShares,
            redistributionAdjustments = emptyMap(),
            totalPeriodBudget = 36_895.0
        )

        assertEquals(0.0, result[BudgetAllocationCalculator.RESERVE_CATEGORY] ?: 0.0, 0.0001)
        assertEquals(91.6, result.values.sum(), 0.0001)
        assertEquals(8.4, BudgetAllocationCalculator.reservePercent(result.values.toList()), 0.0001)
    }

    @Test
    fun fullyAllocatedPlanHasNoUnallocatedBuffer() {
        val editedShares = linkedMapOf(
            "Личные расходы" to 14.4,
            "Здоровье" to 10.8,
            "Непредвиденные расходы" to 12.2,
            "Ремонт" to 0.0,
            "Накопления" to 0.0,
            "Другое" to 0.0,
            "Продукты" to 31.0,
            "Транспорт" to 11.5,
            "Жильё и ЖКХ" to 5.0,
            "Кафе и развлечения" to 15.1
        )

        val result = BudgetRedistributionCalculator.planPercentsForEditedEffectiveShares(
            editedRegularShares = editedShares,
            redistributionAdjustments = emptyMap(),
            totalPeriodBudget = 36_895.0
        )

        assertEquals(0.0, result[BudgetAllocationCalculator.RESERVE_CATEGORY] ?: 0.0, 0.0001)
        assertEquals(100.0, result.values.sum(), 0.0001)
        assertEquals(0.0, BudgetAllocationCalculator.reservePercent(result.values.toList()), 0.0001)
    }

    @Test
    fun recipientCannotMakeTheStoredBasePlanExceedOneHundredAfterAnAppliedTransfer() {
        // The user edits the visible plan to 0% for a recipient that already
        // received 20% of this period's budget. The donor already gave away 20%.
        // A literal reverse-conversion would produce -20% and 120%; clamping only
        // the negative value would make Room reject the 120% base plan.
        val editedShares = linkedMapOf(
            "Получатель" to 0.0,
            "Донор" to 100.0
        )
        val adjustments = mapOf(
            "Получатель" to 2_000.0,
            "Донор" to -2_000.0
        )

        val result = BudgetRedistributionCalculator.planPercentsForEditedEffectiveShares(
            editedRegularShares = editedShares,
            redistributionAdjustments = adjustments,
            totalPeriodBudget = 10_000.0
        )

        assertEquals(0.0, result["Получатель"]!!, 0.0001)
        assertEquals(100.0, result["Донор"]!!, 0.0001)
        assertEquals(0.0, result[BudgetAllocationCalculator.RESERVE_CATEGORY] ?: 0.0, 0.0001)
        assertEquals(100.0, result.values.sum(), 0.0001)

        val effectiveAfterApplyingLedger = result.mapValues { (name, percent) ->
            percent + (adjustments[name] ?: 0.0) / 10_000.0 * 100.0
        }
        assertEquals(20.0, effectiveAfterApplyingLedger["Получатель"]!!, 0.0001)
        assertEquals(80.0, effectiveAfterApplyingLedger["Донор"]!!, 0.0001)
        assertEquals(100.0, effectiveAfterApplyingLedger.values.sum(), 0.0001)

        // Exercise the same category validation gate that is used before Room writes.
        val entities = RoomBudgetDomainMapper.toCategoryEntities(
            result.map { (name, percent) -> BudgetCategory(name, percent) }
        )
        assertEquals(100.0, entities.sumOf { it.percent }, 0.0001)
        assertTrue(entities.all { it.percent >= 0.0 })
    }

    @Test
    fun multipleAppliedTransfersAreReconciledWithoutNegativeAdjustedBudgets() {
        val editedShares = linkedMapOf(
            "Получатель" to 0.0,
            "Донор А" to 60.0,
            "Донор Б" to 40.0
        )
        val adjustments = mapOf(
            "Получатель" to 2_000.0,
            "Донор А" to -1_500.0,
            "Донор Б" to -500.0
        )

        val result = BudgetRedistributionCalculator.planPercentsForEditedEffectiveShares(
            editedRegularShares = editedShares,
            redistributionAdjustments = adjustments,
            totalPeriodBudget = 10_000.0
        )

        assertEquals(100.0, result.values.sum(), 0.0001)
        assertTrue(result.values.all { it >= 0.0 })
        val effectiveAfterApplyingLedger = result.mapValues { (name, percent) ->
            percent + (adjustments[name] ?: 0.0) / 10_000.0 * 100.0
        }
        assertEquals(100.0, effectiveAfterApplyingLedger.values.sum(), 0.0001)
        assertTrue(effectiveAfterApplyingLedger.values.all { it >= -0.0001 })
        val entities = RoomBudgetDomainMapper.toCategoryEntities(
            result.map { (name, percent) -> BudgetCategory(name, percent) }
        )
        assertEquals(100.0, entities.sumOf { it.percent }, 0.0001)
    }
}
