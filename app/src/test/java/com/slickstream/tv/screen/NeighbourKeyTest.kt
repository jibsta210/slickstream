package com.slickstream.tv.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NeighbourKeyTest {

    @Test
    fun `focus moves to the next row, or the previous one from the end`() {
        val keys = listOf("a", "b", "c")
        assertEquals("b", neighbourKey(keys, "a"))
        assertEquals("c", neighbourKey(keys, "b"))
        assertEquals("b", neighbourKey(keys, "c"))
    }

    @Test
    fun `deleting the only row leaves nothing to focus`() {
        assertNull(neighbourKey(listOf("a"), "a"))
    }
}
