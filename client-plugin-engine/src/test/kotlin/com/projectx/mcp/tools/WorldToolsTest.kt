package com.projectx.mcp.tools

import world.gregs.voidps.type.Tile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorldToolsTest {
    private val player = Tile(3200, 3200, 0)

    @Test
    fun `a plane filter rejects other planes`() {
        assertFalse(WorldTools.passesSpatial(ListFilters(plane = 1), Tile(3200, 3200, 0), player))
        assertTrue(WorldTools.passesSpatial(ListFilters(plane = 0), Tile(3200, 3200, 0), player))
    }

    @Test
    fun `the zone filter keeps only the player's zone and plane`() {
        val zone = ListFilters(withinZone = true, withinTiles = 100)
        assertTrue(WorldTools.passesSpatial(zone, Tile(3207, 3207, 0), player))
        assertFalse(WorldTools.passesSpatial(zone, Tile(3208, 3200, 0), player))
        assertFalse(WorldTools.passesSpatial(zone, Tile(3200, 3200, 1), player))
    }

    @Test
    fun `the radius is inclusive and same plane only`() {
        val radius = ListFilters(withinTiles = 5)
        assertTrue(WorldTools.passesSpatial(radius, Tile(3205, 3195, 0), player))
        assertFalse(WorldTools.passesSpatial(radius, Tile(3206, 3200, 0), player))
        assertFalse(WorldTools.passesSpatial(radius, Tile(3201, 3200, 1), player))
    }

    @Test
    fun `an unknown player tile ignores zone and radius but not plane`() {
        assertTrue(WorldTools.passesSpatial(ListFilters(withinZone = true), Tile(0, 0, 0), null))
        assertTrue(WorldTools.passesSpatial(ListFilters(withinTiles = 1), Tile(0, 0, 0), null))
        assertFalse(WorldTools.passesSpatial(ListFilters(plane = 2), Tile(0, 0, 0), null))
    }

    private fun entries(count: Int) = (1..count).map { WorldTools.Entry(it, it * 16L, Tile(3200 + it, 3200, 0), 100 - it, "n$it") }

    @Test
    fun `a page exactly filling the last of the matches is not truncated`() {
        val page = WorldTools.page(entries(4), ListFilters(limit = 2, offset = 2), player)
        assertEquals(listOf(3, 4), page.items.map { it.value })
        assertFalse(page.truncated)
        assertTrue(WorldTools.page(entries(5), ListFilters(limit = 2, offset = 2), player).truncated)
    }

    @Test
    fun `sorting by id, distance and address`() {
        val list = entries(3).reversed()
        assertEquals(listOf(3, 2, 1), WorldTools.page(list, ListFilters(sort = "id"), player).items.map { it.value })
        assertEquals(listOf(1, 2, 3), WorldTools.page(list, ListFilters(sort = "distance"), player).items.map { it.value })
        assertEquals(listOf(1, 2, 3), WorldTools.page(list, ListFilters(), player).items.map { it.value })
        assertEquals(listOf(3, 2, 1), WorldTools.page(list, ListFilters(sort = "distance"), null).items.map { it.value })
    }
}
