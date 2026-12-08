package com.nascomic.reader.ui.shelf

import org.junit.Assert.assertEquals
import org.junit.Test

class ShelfScrollPositionTest {
    @Test
    fun midpointAccountsForFullWidthHeaderAndPartialLastRow() {
        val grid = ShelfScrollPosition(itemCount = 52, columns = 6, rowHeight = 100, headerHeight = 220, viewport = 300)
        assertEquals(0 to 0, grid.target(0f))
        assertEquals(7 to -90, grid.target(.5f))
        assertEquals(51 to 0, grid.target(1f))
        assertEquals(.5f, grid.fraction(7, 90), .001f)
        assertEquals(300f / 1120f, grid.visibleFraction, .001f)
    }

    @Test
    fun seriesGridTreatsFirstCardAsAnOrdinaryCell() {
        val grid = ShelfScrollPosition(itemCount = 10, columns = 3, rowHeight = 100, headerHeight = 0, viewport = 150)
        assertEquals(3 to -25, grid.target(.5f))
        assertEquals(.5f, grid.fraction(3, 25), .001f)
        assertEquals(9 to 0, grid.target(1f))
    }
}
