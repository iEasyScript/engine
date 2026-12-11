package com.projectx.mcp.tools

import kotlin.test.Test
import kotlin.test.assertEquals

class VarToolsTest {
    @Test
    fun `the mask width comes from end minus start`() {
        assertEquals(0x1, VarTools.maskFor(5, 5))
        assertEquals(0xF, VarTools.maskFor(4, 7))
        assertEquals(Int.MAX_VALUE, VarTools.maskFor(0, 30))
        assertEquals(-1, VarTools.maskFor(0, 31))
    }

    @Test
    fun `known raw values decode`() {
        assertEquals(0xA, VarTools.decode(0xA0L, 4, 7))
        assertEquals(1, VarTools.decode(0b100L, 2, 2))
        assertEquals(0, VarTools.decode(0b011L, 2, 2))
        assertEquals(-1, VarTools.decode(0xFFFF_FFFFL, 0, 31))
    }

    @Test
    fun `bits above 31 of a long var decode`() {
        assertEquals(0x3, VarTools.decode(0x3L shl 40, 40, 41))
    }
}
