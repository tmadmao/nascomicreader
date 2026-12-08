package com.nascomic.reader.ui.shelf

import kotlin.math.roundToLong

/** 用同一套内容坐标读写滚动位置：满行的列表头单独计算，之后每行按列数换算。 */
internal class ShelfScrollPosition(
    private val itemCount: Int,
    private val columns: Int,
    private val rowHeight: Int,
    private val headerHeight: Int,
    viewport: Int,
) {
    private val firstCell = if (headerHeight > 0) 1 else 0
    private val rows = (itemCount.toLong() - firstCell + columns - 1) / columns
    private val totalHeight = headerHeight + rows * rowHeight
    private val distance = (totalHeight - viewport).coerceAtLeast(0)

    val visibleFraction: Float = (viewport.toDouble() / totalHeight.coerceAtLeast(1)).coerceIn(0.0, 1.0).toFloat()

    fun fraction(firstVisible: Int, scrolledInRow: Int): Float {
        if (distance == 0L) return 0f
        val rowTop = if (firstVisible < firstCell) 0 else
            headerHeight + ((firstVisible - firstCell) / columns).toLong() * rowHeight
        return ((rowTop + scrolledInRow).toDouble() / distance).coerceIn(0.0, 1.0).toFloat()
    }

    /** 返回行首位置和布局偏移；两端固定锚到列表首尾，由网格贴齐边界。 */
    fun target(fraction: Float): Pair<Int, Int> {
        if (fraction <= 0f) return 0 to 0
        if (fraction >= 1f) return (itemCount - 1).coerceAtLeast(0) to 0
        val scroll = (fraction.toDouble() * distance).roundToLong()
        if (scroll < headerHeight) return 0 to -scroll.toInt()
        val body = scroll - headerHeight
        val position = (firstCell + body / rowHeight * columns).coerceAtMost((itemCount - 1).toLong())
        return position.toInt() to -(body % rowHeight).toInt()
    }
}
