package com.projectx.mcp.tools

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExploreToolsTest {
    private val bytes = intArrayOf(0x48, 0x8B, 0x05, 0x10, 0x48, 0x8B, 0x0D, 0x20).map { it.toByte() }.toByteArray()

    @Test
    fun `patterns take bare hex, 0x tokens and wildcards`() {
        val pattern = ExploreTools.parsePattern("48 0x8B ?? 10")
        assertEquals(listOf(0), ExploreTools.findPattern(bytes, pattern, 10))
        assertEquals(listOf(0, 4), ExploreTools.findPattern(bytes, ExploreTools.parsePattern("48 8b ?"), 10))
        assertEquals(listOf(0), ExploreTools.findPattern(bytes, ExploreTools.parsePattern("48 8b ?"), 1))
    }

    @Test
    fun `a bad pattern token is a bad request`() {
        assertFailsWith<BadRequest> { ExploreTools.parsePattern("48 zz") }
        assertFailsWith<BadRequest> { ExploreTools.parsePattern("123") }
        assertFailsWith<BadRequest> { ExploreTools.parsePattern("   ") }
    }

    @Test
    fun `a stride below one is refused`() {
        assertFailsWith<BadRequest> { ExploreTools.findValue(ByteArray(16), "int", "0", 0, 10) }
        assertFailsWith<BadRequest> { ExploreTools.findValue(ByteArray(16), "int", "0", -4, 10) }
    }

    @Test
    fun `values of each type are found at their offsets`() {
        val region = ByteArray(64)
        val segment = MemorySegment.ofArray(region)
        segment.set(ValueLayout.JAVA_INT_UNALIGNED, 8, 123456)
        segment.set(ValueLayout.JAVA_LONG_UNALIGNED, 16, 0x1122334455667788L)
        segment.set(ValueLayout.JAVA_FLOAT_UNALIGNED, 32, 2.5f)
        assertEquals(listOf(8), ExploreTools.findValue(region, "int", "123456", 4, 10))
        assertEquals(listOf(16), ExploreTools.findValue(region, "long", "1234605616436508552", 8, 10))
        assertEquals(listOf(32), ExploreTools.findValue(region, "float", "2.5", 4, 10))
        assertEquals(listOf(8), ExploreTools.findValue(region, "int", "123456", 1, 10))
    }

    @Test
    fun `a value that does not parse is a bad request`() {
        assertFailsWith<BadRequest> { ExploreTools.findValue(ByteArray(16), "int", "abc", 4, 10) }
    }

    @Test
    fun `differences are reported with both bytes`() {
        val a = byteArrayOf(1, 2, 3, 4)
        val b = byteArrayOf(1, 9, 3, 7)
        assertEquals(listOf(ExploreTools.Diff(1, 2, 9), ExploreTools.Diff(3, 4, 7)), ExploreTools.diff(a, b))
        assertEquals(emptyList(), ExploreTools.diff(a, a.copyOf()))
    }
}
