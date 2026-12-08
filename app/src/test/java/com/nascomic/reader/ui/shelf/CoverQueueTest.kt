package com.nascomic.reader.ui.shelf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoverQueueTest {
    @Test
    fun viewportTakesPriorityAfterConsecutiveScrolls() {
        val queue = CoverQueue()
        queue.replace(1L..12L)
        assertEquals(1L, queue.take())
        queue.replace(6L..16L)
        queue.replace(11L..21L)
        assertEquals(11L, queue.take())
        queue.replace(listOf(22L, 23L, 11L, 24L))
        assertEquals(listOf(22L, 23L, 24L), List(3) { queue.take() })
        assertNull(queue.take())
    }

    @Test
    fun returningToABookDoesNotStartAnotherCopyOfItsRunningRequest() {
        val queue = CoverQueue()
        queue.replace(listOf(7L, 8L))
        assertEquals(7L, queue.take())
        queue.replace(listOf(20L))
        assertEquals(20L, queue.take())
        queue.replace(listOf(7L, 8L, 20L, 8L))
        queue.finish(20L)
        assertEquals(8L, queue.take())
        assertNull(queue.take())
        queue.finish(7L)
        queue.replace(listOf(7L))
        assertEquals(7L, queue.take())
    }
}
