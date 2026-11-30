package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Test

class BudgetWidgetSizingTest {
    @Test fun horizontalVariantStartsAtTwoByOne() {
        assertEquals(
            BudgetWidgetLayout.COMPACT_HORIZONTAL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 130f, 51f)
        )
    }

    @Test fun verticalVariantStartsAtOneByTwo() {
        assertEquals(
            BudgetWidgetLayout.COMPACT_VERTICAL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.VERTICAL, 57f, 117f)
        )
    }

    @Test fun horizontalTwoByTwoRevealsAdditionalMetrics() {
        assertEquals(
            BudgetWidgetLayout.COMPACT_DETAILS,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 130f, 117f)
        )
    }

    @Test fun narrowVerticalWidgetRevealsMoreInformationWhenExpandedDownward() {
        assertEquals(
            BudgetWidgetLayout.VERTICAL_TALL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.VERTICAL, 57f, 190f)
        )
    }

    @Test fun widerWidgetGrowsIntoMediumLayout() {
        assertEquals(
            BudgetWidgetLayout.MEDIUM,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 220f, 110f)
        )
    }

    @Test fun narrowerWidgetGrowsDownIntoTallLayout() {
        assertEquals(
            BudgetWidgetLayout.TALL,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 150f, 220f)
        )
    }

    @Test fun widgetGrowsIntoLargeLayoutWhenBothAxesAreExpanded() {
        assertEquals(
            BudgetWidgetLayout.LARGE,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.HORIZONTAL, 260f, 220f)
        )
    }

    @Test fun expandedVerticalVariantCanRevealFullLayout() {
        assertEquals(
            BudgetWidgetLayout.LARGE,
            BudgetWidgetLayoutSelector.select(BudgetWidgetAxis.VERTICAL, 260f, 240f)
        )
    }
}
