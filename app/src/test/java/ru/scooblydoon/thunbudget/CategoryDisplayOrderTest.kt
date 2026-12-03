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
}
