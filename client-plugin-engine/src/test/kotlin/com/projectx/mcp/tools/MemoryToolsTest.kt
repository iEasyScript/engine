package com.projectx.mcp.tools

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MemoryToolsTest {
    @Test
    fun `numbers parse as decimal or unsigned hex`() {
        assertEquals(42L, MemoryTools.parseNumber(" 42 "))
        assertEquals(-7L, MemoryTools.parseNumber("-7"))
        assertEquals(0x1fL, MemoryTools.parseNumber("0x1f"))
        assertEquals(0x1fL, MemoryTools.parseNumber("0X1F"))
        assertEquals(-1L, MemoryTools.parseNumber("0xffffffffffffffff"))
        assertFailsWith<NumberFormatException> { MemoryTools.parseNumber("zz") }
        assertFailsWith<NumberFormatException> { MemoryTools.parseNumber("0xg1") }
    }

    @Test
    fun `an abs prefix gives the address as written`() {
        assertEquals(0x7ff000L, MemoryTools.resolveAddress("abs:0x7ff000"))
        assertEquals(0x10L, MemoryTools.resolveAddress("  ABS:16"))
    }

    @Test
    fun `type sizes follow the table`() {
        val sizes = mapOf("byte" to 1L, "short" to 2L, "int" to 4L, "float" to 4L, "long" to 8L, "double" to 8L, "pointer" to 8L, "ptr" to 8L, "string" to 256L, "other" to 8L)
        sizes.forEach { (type, size) -> assertEquals(size, MemoryTools.typeSize(type), type) }
        assertEquals(4L, MemoryTools.typeSize("INT"))
    }

    @Test
    fun `typed reads format each type`() {
        val segment = MemorySegment.ofArray(ByteArray(32))
        segment.set(ValueLayout.JAVA_BYTE, 0, -1)
        assertEquals("-1 (0xff)", MemoryTools.readTyped(segment, 0, "byte"))
        segment.set(ValueLayout.JAVA_SHORT_UNALIGNED, 1, -2)
        assertEquals("-2 (0xfffe)", MemoryTools.readTyped(segment, 1, "short"))
        segment.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 300)
        assertEquals("300 (0x12c)", MemoryTools.readTyped(segment, 4, "INT"))
        segment.set(ValueLayout.JAVA_LONG_UNALIGNED, 8, -1L)
        assertEquals("-1 (0xffffffffffffffff)", MemoryTools.readTyped(segment, 8, "long"))
        segment.set(ValueLayout.JAVA_FLOAT_UNALIGNED, 16, 1.5f)
        assertEquals("1.5", MemoryTools.readTyped(segment, 16, "float"))
        segment.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 24, 2.25)
        assertEquals("2.25", MemoryTools.readTyped(segment, 24, "double"))
        assertEquals("0xffffffffffffffff", MemoryTools.readTyped(segment, 8, "pointer"))
    }

    @Test
    fun `a zero pointer is marked NULL`() {
        assertEquals("0x0 (NULL)", MemoryTools.readTyped(MemorySegment.ofArray(ByteArray(8)), 0, "ptr"))
    }

    @Test
    fun `a string longer than the read window is cut at 256 bytes and never fails`() {
        val bytes = ByteArray(300) { 'a'.code.toByte() }
        val text = MemoryTools.readTyped(MemorySegment.ofArray(bytes), 0, "string")
        assertTrue(text.endsWith("(256 chars)"), text)
        val short = "hi".toByteArray() + 0 + "ignored".toByteArray()
        assertEquals("\"hi\" (2 chars)", MemoryTools.readTyped(MemorySegment.ofArray(short), 0, "string"))
        assertEquals("\"\" (0 chars)", MemoryTools.readTyped(MemorySegment.ofArray(ByteArray(4)), 4, "string"))
    }

    @Test
    fun `an unknown type is refused with the supported list`() {
        val error = assertFailsWith<IllegalStateException> { MemoryTools.readTyped(MemorySegment.ofArray(ByteArray(8)), 0, "quad") }
        assertTrue(error.message!!.contains("pointer"))
    }

    @Test
    fun `null and negative addresses are refused`() {
        assertFailsWith<IllegalStateException> { MemoryTools.validateAddress(0, 8) }
        assertFailsWith<IllegalStateException> { MemoryTools.validateAddress(-16, 8) }
    }

    @Test
    fun `mapped native memory validates and copies`() {
        Arena.ofConfined().use { arena ->
            val segment = arena.allocate(64)
            segment.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0x1234)
            MemoryTools.validateAddress(segment.address(), 64)
            assertEquals(0x1234, MemoryTools.copy(segment.address(), 64).get(ValueLayout.JAVA_INT_UNALIGNED, 4))
            assertEquals("4660 (0x1234)", MemoryTools.readAt(segment.address() + 4, "int"))
        }
    }

    @Test
    fun `strings are copied up to their terminator`() {
        Arena.ofConfined().use { arena ->
            val segment = arena.allocate(16)
            "abc".toByteArray().forEachIndexed { i, b -> segment.set(ValueLayout.JAVA_BYTE, i.toLong(), b) }
            assertEquals("\"abc\" (3 chars)", MemoryTools.readAt(segment.address(), "string"))
        }
    }

    @Test
    fun `matrices print column-major rows`() {
        val text = MemoryTools.matrixText(FloatArray(16) { it.toFloat() })
        val firstRow = text.lines().first().trim().split(Regex("\\s+"))
        assertEquals(listOf("0.000000", "4.000000", "8.000000", "12.000000"), firstRow)
        assertEquals(4, text.lines().size)
    }
}
