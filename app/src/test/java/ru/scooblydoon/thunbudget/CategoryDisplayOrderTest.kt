package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CategoryDisplayOrderTest {
    @Test
    fun mergeKeepsSavedOrderAndAppendsNewCategories() {
        assertEquals(
            listOf("Транспорт", "Продукты", "Здоровье", "Жильё"),
            CategoryDisplayOrder.merge(
                savedOrder = listOf("Транспорт", "Продукты", "Удалённая категория", "Транспорт"),
                currentNames = listOf("Продукты", "Здоровье", "Транспорт", "Жильё")
            )
        )
    }

    @Test
    fun moveReordersOnlyTheRequestedItem() {
        assertEquals(
            listOf("Жильё", "Продукты", "Транспорт"),
            CategoryDisplayOrder.move(
                order = listOf("Продукты", "Транспорт", "Жильё"),
                fromIndex = 2,
                toIndex = 0
            )
        )
    }

    @Test
    fun invalidMoveLeavesOriginalOrderUntouched() {
        val original = listOf("Продукты", "Транспорт")
        assertSame(original, CategoryDisplayOrder.move(original, -1, 1))
        assertSame(original, CategoryDisplayOrder.move(original, 0, 4))
        assertSame(original, CategoryDisplayOrder.move(original, 1, 1))
    }

    @Test
    fun sortByNameUsesAlphabeticalOrder() {
        assertEquals(
            listOf("Кафе", "Продукты", "Транспорт"),
            CategoryDisplayOrder.sort(
                savedOrder = listOf("Транспорт", "Продукты", "Кафе"),
                currentNames = listOf("Кафе", "Продукты", "Транспорт"),
                mode = OverviewCategorySortMode.NAME
            )
        )
    }

    @Test
    fun sortByRemainingPutsLargestAvailableBalanceFirst() {
        assertEquals(
            listOf("Продукты", "Транспорт", "Жильё"),
            CategoryDisplayOrder.sort(
                savedOrder = listOf("Жильё", "Транспорт", "Продукты"),
                currentNames = listOf("Продукты", "Транспорт", "Жильё"),
                mode = OverviewCategorySortMode.REMAINING,
                remainingByName = mapOf("Жильё" to -300.0, "Транспорт" to 700.0, "Продукты" to 1200.0)
            )
        )
    }

    @Test
    fun sortBySpentPutsLargestActualExpenseFirst() {
        assertEquals(
            listOf("Жильё", "Продукты", "Транспорт"),
            CategoryDisplayOrder.sort(
                savedOrder = listOf("Транспорт", "Продукты", "Жильё"),
                currentNames = listOf("Продукты", "Транспорт", "Жильё"),
                mode = OverviewCategorySortMode.SPENT,
                spentByName = mapOf("Жильё" to 900.0, "Транспорт" to 100.0, "Продукты" to 450.0)
            )
        )
    }

    @Test
    fun dragIntoUpperHalfOfTargetInsertsImmediatelyBeforeThatCard() {
        val order = listOf("A", "B", "C", "D")
        val tops = mapOf("A" to 100f, "B" to 220f, "C" to 340f, "D" to 460f)
        val bottoms = tops.mapValues { it.value + 80f }

        val insertionIndex = CategoryDisplayOrder.destinationIndexFromPointer(
            order, "D", tops, bottoms, 235f
        )

        assertEquals(1, insertionIndex)
        assertEquals(listOf("A", "D", "B", "C"), CategoryDisplayOrder.move(order, 3, insertionIndex!!))
    }

    @Test
    fun dragIntoLowerHalfOfTargetInsertsImmediatelyAfterThatCard() {
        val order = listOf("A", "B", "C", "D")
        val tops = mapOf("A" to 100f, "B" to 220f, "C" to 340f, "D" to 460f)
        val bottoms = tops.mapValues { it.value + 80f }

        val insertionIndex = CategoryDisplayOrder.destinationIndexFromPointer(
            order, "A", tops, bottoms, 275f
        )

        assertEquals(1, insertionIndex)
        assertEquals(listOf("B", "A", "C", "D"), CategoryDisplayOrder.move(order, 0, insertionIndex!!))
    }

    @Test
    fun dragAcrossSeveralCardsUsesTheCardAtTheDropPointRatherThanDistance() {
        val order = listOf("A", "B", "C", "D", "E")
        val tops = mapOf("A" to 100f, "B" to 220f, "C" to 340f, "D" to 460f, "E" to 580f)
        val bottoms = tops.mapValues { it.value + 80f }

        val insertionIndex = CategoryDisplayOrder.destinationIndexFromPointer(
            order, "A", tops, bottoms, 615f
        )

        assertEquals(4, insertionIndex)
        assertEquals(listOf("B", "C", "D", "E", "A"), CategoryDisplayOrder.move(order, 0, insertionIndex!!))
    }

    @Test
    fun dragInGapUsesNearestCardAndInvalidMeasurementsDoNotMoveAnything() {
        val order = listOf("A", "B", "C")
        val tops = mapOf("A" to 100f, "B" to 220f, "C" to 340f)
        val bottoms = tops.mapValues { it.value + 80f }

        assertEquals(
            1,
            CategoryDisplayOrder.destinationIndexFromPointer(order, "A", tops, bottoms, 310f)
        )
        assertEquals(
            null,
            CategoryDisplayOrder.destinationIndexFromPointer(order, "A", emptyMap(), emptyMap(), 200f)
        )
        assertEquals(
            null,
            CategoryDisplayOrder.destinationIndexFromPointer(order, "missing", tops, bottoms, 200f)
        )
    }

    @Test
    fun dragDestinationIsClampedAtFirstAndLastInsertionPositions() {
        val order = listOf("A", "B", "C", "D")
        val tops = mapOf("A" to 100f, "B" to 220f, "C" to 340f, "D" to 460f)
        val bottoms = tops.mapValues { it.value + 80f }

        assertEquals(0, CategoryDisplayOrder.destinationIndexFromPointer(order, "D", tops, bottoms, -200f))
        assertEquals(3, CategoryDisplayOrder.destinationIndexFromPointer(order, "A", tops, bottoms, 1000f))
    }
}
