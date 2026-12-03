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
    fun dragDestinationUsesActualPointerPositionAmongOtherCards() {
        val order = listOf("A", "B", "C", "D")
        val centers = mapOf("A" to 100f, "B" to 200f, "C" to 300f, "D" to 400f)

        assertEquals(2, CategoryDisplayOrder.destinationIndexFromPointer(order, "A", centers, 350f))
        assertEquals(3, CategoryDisplayOrder.destinationIndexFromPointer(order, "A", centers, 450f))
        assertEquals(0, CategoryDisplayOrder.destinationIndexFromPointer(order, "D", centers, 50f))
        assertEquals(1, CategoryDisplayOrder.destinationIndexFromPointer(order, "B", centers, 250f))
    }
}
