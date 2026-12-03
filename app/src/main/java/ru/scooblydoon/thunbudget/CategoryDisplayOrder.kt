package ru.scooblydoon.thunbudget

import java.util.Locale

internal enum class OverviewCategorySortMode(
    val preferenceValue: String,
    val title: String,
    val description: String
) {
    MANUAL("manual", "Вручную", "Удерживай карточку и перемещай её на нужное место"),
    NAME("name", "По названию", "По алфавиту: от А до Я"),
    REMAINING("remaining", "По остатку", "Сначала категории с большим доступным остатком"),
    SPENT("spent", "По расходу", "Сначала категории с большими фактическими расходами");

    companion object {
        fun fromPreference(value: String?): OverviewCategorySortMode =
            values().firstOrNull { it.preferenceValue == value } ?: MANUAL
    }
}

/**
 * Pure ordering rules for category cards on Overview.
 *
 * The saved order contains category names only; it is deliberately separate
 * from the financial category records and therefore cannot change budgets.
 */
internal object CategoryDisplayOrder {
    fun merge(savedOrder: List<String>, currentNames: List<String>): List<String> {
        val current = currentNames.filter(String::isNotBlank).distinct()
        val currentSet = current.toSet()
        val retained = savedOrder.filter { it in currentSet }.distinct()
        return retained + current.filterNot(retained::contains)
    }

    fun move(order: List<String>, fromIndex: Int, toIndex: Int): List<String> {
        if (fromIndex !in order.indices || toIndex !in order.indices || fromIndex == toIndex) {
            return order
        }
        return order.toMutableList().apply {
            val item = removeAt(fromIndex)
            add(toIndex, item)
        }
    }

    fun sort(
        savedOrder: List<String>,
        currentNames: List<String>,
        mode: OverviewCategorySortMode,
        remainingByName: Map<String, Double> = emptyMap(),
        spentByName: Map<String, Double> = emptyMap()
    ): List<String> {
        val merged = merge(savedOrder, currentNames)
        return when (mode) {
            OverviewCategorySortMode.MANUAL -> merged
            OverviewCategorySortMode.NAME ->
                merged.sortedWith(compareBy<String> { it.lowercase(Locale.ROOT) })
            OverviewCategorySortMode.REMAINING ->
                merged.sortedWith(
                    compareByDescending<String> {
                        remainingByName[it] ?: Double.NEGATIVE_INFINITY
                    }.thenBy { it.lowercase(Locale.ROOT) }
                )
            OverviewCategorySortMode.SPENT ->
                merged.sortedWith(
                    compareByDescending<String> {
                        spentByName[it] ?: Double.NEGATIVE_INFINITY
                    }.thenBy { it.lowercase(Locale.ROOT) }
                )
        }
    }

    /**
     * Returns the insertion index after removing the dragged item.
     * Each other item's actual on-screen centre is compared with the pointer,
     * so a drop is resolved by target position rather than drag distance.
     */
    fun destinationIndexFromPointer(
        order: List<String>,
        draggedCategory: String,
        centerYByName: Map<String, Float>,
        pointerY: Float
    ): Int? {
        if (draggedCategory !in order || order.size < 2) return null
        val remaining = order.filterNot { it == draggedCategory }
        return remaining.count { name ->
            centerYByName[name]?.let { it < pointerY } ?: false
        }.coerceIn(0, order.lastIndex)
    }
}
