package com.nascomic.reader.ui.reader

/**
 * 点击翻页的落区判定。左右两区模式的分区线固定在 0.35W / 0.65W，
 * 中间带是菜单入口；锁定态把中间带取消，按 0.5W 对半分给两侧。
 * 对角两档本来就没有菜单入口，两种状态相同。
 * 返回值：0 = 上一页方向区，1 = 下一页方向区（方向还要结合阅读方向与互换再定），-1 = 菜单。
 */
object TapZones {
    const val LEFT = 0.35f
    const val RIGHT = 0.65f
    const val LOCKED_SPLIT = 0.5f

    fun target(mode: Int, ratio: Float, upper: Boolean, locked: Boolean): Int {
        when (mode) {
            2 -> return if (upper == (ratio > 0.5f)) 0 else 1 // 左下 ↔ 右上
            3 -> return if (upper == (ratio < 0.5f)) 1 else 0 // 左上 ↔ 右下
        }
        if (locked) return if (ratio < LOCKED_SPLIT) 0 else 1
        return when {
            ratio < LEFT -> 0
            ratio > RIGHT -> 1
            else -> -1
        }
    }
}
