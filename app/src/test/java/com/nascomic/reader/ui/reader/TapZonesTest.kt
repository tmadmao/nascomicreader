package com.nascomic.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class TapZonesTest {

    @Test
    fun `未锁三带中间带呼菜单`() {
        assertEquals(0, TapZones.target(1, 0.20f, upper = true, locked = false))
        assertEquals(-1, TapZones.target(1, 0.50f, upper = true, locked = false))
        assertEquals(1, TapZones.target(1, 0.80f, upper = true, locked = false))
    }

    @Test
    fun `未锁分区线固定在 0点35 与 0点65`() {
        assertEquals(0, TapZones.target(1, 0.349f, upper = false, locked = false))
        assertEquals(-1, TapZones.target(1, 0.351f, upper = false, locked = false))
        assertEquals(-1, TapZones.target(1, 0.649f, upper = false, locked = false))
        assertEquals(1, TapZones.target(1, 0.651f, upper = false, locked = false))
    }

    @Test
    fun `上锁后左右两区按 0点5 对半`() {
        assertEquals(0, TapZones.target(1, 0.20f, upper = true, locked = true))
        assertEquals(0, TapZones.target(1, 0.499f, upper = true, locked = true))
        assertEquals(1, TapZones.target(1, 0.50f, upper = true, locked = true))
        assertEquals(1, TapZones.target(1, 0.80f, upper = false, locked = true))
    }

    @Test
    fun `上锁后中央不再返回菜单`() {
        for (p in listOf(0.36f, 0.5f, 0.64f, 0.9f)) {
            assertEquals(true, TapZones.target(1, p, upper = false, locked = true) in 0..1)
        }
    }

    @Test
    fun `对角两档的左右与上下组合`() {
        // 2 = 左下 ↔ 右上：左下、右上是一侧；左上、右下是另一侧
        assertEquals(0, TapZones.target(2, 0.2f, upper = false, locked = false))
        assertEquals(0, TapZones.target(2, 0.8f, upper = true, locked = false))
        assertEquals(1, TapZones.target(2, 0.2f, upper = true, locked = false))
        assertEquals(1, TapZones.target(2, 0.8f, upper = false, locked = false))
        // 3 = 左上 ↔ 右下：左上、右下是一侧
        assertEquals(0, TapZones.target(3, 0.2f, upper = false, locked = false))
        assertEquals(1, TapZones.target(3, 0.2f, upper = true, locked = false))
    }

    @Test
    fun `对角两档上锁前后一致`() {
        for (mode in listOf(2, 3)) {
            for (upper in listOf(true, false)) {
                for (ratio in listOf(0.1f, 0.4f, 0.6f, 0.9f)) {
                    assertEquals(
                        TapZones.target(mode, ratio, upper, locked = false),
                        TapZones.target(mode, ratio, upper, locked = true),
                    )
                }
            }
        }
    }
}
