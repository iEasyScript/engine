package com.projectx.pathfinder

import com.projectx.pathfinder.RebuildRegionMap.Source
import com.projectx.pathfinder.RebuildRegionMap.Void
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RebuildRegionMapDecodeTest {
    @AfterTest
    fun reset() = RebuildRegionMap.clear()

    private class Copy(val level: Int, val sourceZoneX: Int, val sourceZoneY: Int, val rotation: Int)

    /** A region body: the 14-byte header, then one bit per zone (plane, x, y order) and 26 more for each copy. */
    private fun body(baseZoneX: Int, baseZoneY: Int, width: Int, height: Int, zones: List<Copy?>, trailing: Int = 0): ByteArray {
        val header = ByteArrayOutputStream()
        repeat(8) { header.write(0xAB) }
        header.write(baseZoneX shr 8); header.write(baseZoneX and 0xFF)
        header.write(baseZoneY shr 8); header.write(baseZoneY and 0xFF)
        header.write(width); header.write(height)
        val bits = StringBuilder()
        for (zone in zones) {
            if (zone == null) {
                bits.append('0')
                continue
            }
            val packed = (zone.level shl 24) or (zone.sourceZoneX shl 14) or (zone.sourceZoneY shl 3) or (zone.rotation shl 1)
            bits.append('1').append(packed.toString(2).padStart(26, '0'))
        }
        while (bits.length % 8 != 0) bits.append('0')
        val grid = bits.chunked(8).map { it.toInt(2).toByte() }.toByteArray()
        return header.toByteArray() + grid + ByteArray(trailing) { 0x55 }
    }

    private fun source(copy: Copy) = Source(
        copy.sourceZoneX shr 3, copy.sourceZoneY shr 3, copy.sourceZoneX and 7, copy.sourceZoneY and 7,
        level = copy.level, rotation = copy.rotation,
    )

    @Test
    fun `a one-zone region decodes a copy on plane zero and void above`() {
        for (copy in listOf(Copy(0, 0, 0, 0), Copy(3, 1023, 2047, 3), Copy(2, 677, 241, 1), Copy(1, 512, 1024, 2))) {
            RebuildRegionMap.clear()
            RebuildRegionMap.decode(body(900, 1000, 1, 1, listOf(copy, null, null, null)))
            assertEquals(source(copy), RebuildRegionMap.entryOf(900, 1000, 0))
            for (plane in 1..3) assertEquals(Void, RebuildRegionMap.entryOf(900, 1000, plane))
            assertNull(RebuildRegionMap.entryOf(901, 1000, 0))
            assertNull(RebuildRegionMap.entryOf(900, 1001, 0))
        }
    }

    @Test
    fun `the zone grid runs plane by plane, x by x, with y fastest`() {
        val zones = (0 until 4 * 2 * 3).map { Copy(level = it / 6, sourceZoneX = it, sourceZoneY = 100 + it, rotation = it and 3) }
        RebuildRegionMap.decode(body(50, 60, 2, 3, zones))
        for (plane in 0 until 4) for (dx in 0 until 2) for (dy in 0 until 3) {
            assertEquals(source(zones[plane * 6 + dx * 3 + dy]), RebuildRegionMap.entryOf(50 + dx, 60 + dy, plane))
        }
    }

    @Test
    fun `an empty region or a short header stores nothing`() {
        RebuildRegionMap.decode(body(900, 1000, 0, 1, emptyList(), trailing = 8))
        RebuildRegionMap.decode(body(900, 1000, 1, 0, emptyList(), trailing = 8))
        RebuildRegionMap.decode(body(900, 1000, 1, 1, listOf(null, null, null, null)).copyOf(13))
        assertNull(RebuildRegionMap.entryOf(900, 1000, 0))
    }

    @Test
    fun `a body cut inside a copy stores nothing, not even the zones before the cut`() {
        val full = body(900, 1000, 1, 1, listOf(null, null, Copy(1, 300, 300, 2), null))
        RebuildRegionMap.decode(full.copyOf(full.size - 2))
        for (plane in 0 until 4) assertNull(RebuildRegionMap.entryOf(900, 1000, plane))
    }

    @Test
    fun `a later region keeps zones it does not mention and overwrites those it does`() {
        RebuildRegionMap.decode(body(900, 1000, 1, 1, listOf(Copy(0, 10, 20, 0), null, null, null)))
        RebuildRegionMap.decode(body(950, 1000, 1, 1, listOf(Copy(0, 30, 40, 1), null, null, null)))
        assertEquals(source(Copy(0, 10, 20, 0)), RebuildRegionMap.entryOf(900, 1000, 0))
        assertEquals(source(Copy(0, 30, 40, 1)), RebuildRegionMap.entryOf(950, 1000, 0))

        RebuildRegionMap.decode(body(900, 1000, 1, 1, listOf(null, Copy(1, 11, 21, 3), null, null)))
        assertEquals(Void, RebuildRegionMap.entryOf(900, 1000, 0))
        assertEquals(source(Copy(1, 11, 21, 3)), RebuildRegionMap.entryOf(900, 1000, 1))
    }

    @Test
    fun `bytes after a complete grid are ignored`() {
        RebuildRegionMap.decode(body(900, 1000, 1, 1, listOf(Copy(2, 5, 6, 1), null, null, null), trailing = 32))
        assertEquals(source(Copy(2, 5, 6, 1)), RebuildRegionMap.entryOf(900, 1000, 0))
    }

    @Test
    fun `the bit reader reads most significant bit first from its start byte`() {
        val reader = RebuildRegionMap.BitReader(byteArrayOf(0x7F, 0b1011_0010.toByte(), 0x0F), 1)
        assertEquals(1, reader.readBit())
        assertEquals(0b011, reader.readBits(3))
        assertEquals(0b0010_0000, reader.readBits(8))
        assertEquals(0b1111, reader.readBits(4))
        assertThrows<IllegalStateException> { reader.readBit() }
    }
}
