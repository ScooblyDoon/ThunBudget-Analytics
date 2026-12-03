package ru.scooblydoon.thunbudget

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
}
