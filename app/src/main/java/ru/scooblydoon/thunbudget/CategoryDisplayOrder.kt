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
     * Resolves the final insertion point from the actual vertical bounds of
     * the cards. The dragged item is excluded before finding a drop target.
     * Dropping in the upper half inserts before a target; the lower half
     * inserts after it. If the pointer is in a gap, the nearest card is used.
     */
    fun destinationIndexFromPointer(
        order: List<String>,
        draggedCategory: String,
        topByName: Map<String, Float>,
        bottomByName: Map<String, Float>,
        pointerY: Float
    ): Int? {
        if (draggedCategory !in order || order.size < 2 || !pointerY.isFinite()) return null

        val remaining = order.filterNot { it == draggedCategory }
        val candidates = remaining.mapNotNull { name ->
            val top = topByName[name] ?: return@mapNotNull null
            val bottom = bottomByName[name] ?: return@mapNotNull null
            if (!top.isFinite() || !bottom.isFinite() || bottom < top) return@mapNotNull null

            val distance = when {
                pointerY < top -> top - pointerY
                pointerY > bottom -> pointerY - bottom
                else -> 0f
            }
            Triple(name, (top + bottom) / 2f, distance)
        }
        val target = candidates.minWithOrNull(
            compareBy<Triple<String, Float, Float>> { it.third }
                .thenBy { remaining.indexOf(it.first) }
        ) ?: return null

        val targetIndex = remaining.indexOf(target.first)
        val insertAfter = pointerY >= target.second
        return (targetIndex + if (insertAfter) 1 else 0).coerceIn(0, remaining.size)
    }
}
