package com.projectx.pathfinder

import com.projectx.script.api.DangerZone
import com.projectx.script.api.TileArea
import world.gregs.voidps.collision.CollisionStrategies
import world.gregs.voidps.type.Tile
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafeTileSearchTest {
    private val ground = ScratchGround(4000, 4000).open()
    private val x = ground.x
    private val y = ground.y

    @AfterTest
    fun forget() = ground.forget()

    private fun danger(dx: Int, dy: Int, radius: Int) = DangerZone(x + dx, y + dy, 0, radius)

    private fun target(dx: Int, dy: Int, sizeX: Int = 1, sizeY: Int = 1) = TileArea(x + dx, y + dy, 0, sizeX, sizeY)

    private fun search(zones: List<DangerZone>, area: TileArea = target(0, 0), maxRadius: Int = 10) =
        findClosestSafeTile(x, y, 0, zones, area, maxRadius)

    @Test
    fun `with nothing dangerous and the target underfoot the source is the answer`() {
        assertEquals(Tile(x, y, 0), search(emptyList()))
    }

    @Test
    fun `out of a circle the nearest safe tile by steps is taken, ties in discovery order`() {
        val safe = assertNotNull(search(listOf(danger(0, 0, 2))))
        val dx = safe.x - x
        val dy = safe.y - y
        assertTrue(dx * dx + dy * dy > 4, "outside the circle")
        assertTrue(maxOf(abs(dx), abs(dy)) in 2..3)
        assertEquals(Tile(x - 2, y - 1, 0), safe, "west is tried first, then its south-west")
    }

    @Test
    fun `a walled-in source in danger has no answer, a safe one is its own`() {
        for (dx in -1..1) for (dy in -1..1) if (dx != 0 || dy != 0) ground.block(dx, dy)
        assertNull(search(listOf(danger(0, 0, 0))))
        assertEquals(Tile(x, y, 0), search(emptyList()))
    }

    @Test
    fun `nothing beyond the radius is offered`() {
        assertNull(search(listOf(danger(0, 0, 2)), maxRadius = 1))
        assertNull(search(listOf(danger(0, 0, 0)), maxRadius = 0))
    }

    @Test
    fun `the walk may cross danger to reach safety`() {
        for (dx in -1..8) {
            ground.block(dx, 1)
            ground.block(dx, -1)
        }
        ground.block(-1, 0)
        assertEquals(Tile(x + 5, y, 0), search(listOf(danger(0, 0, 4))))
    }

    @Test
    fun `of two tiles as many steps away the one nearer the target wins`() {
        assertEquals(Tile(x + 1, y, 0), search(listOf(danger(0, 0, 0)), target(5, 0)))
        assertEquals(Tile(x, y + 1, 0), search(listOf(danger(0, 0, 0)), target(-1, 4, sizeX = 3)))
    }

    @Test
    fun `the search class answers as the top-level call does`() {
        val zones = listOf(danger(0, 0, 2))
        assertEquals(
            search(zones),
            SafeTileSearch(WorldCollision.allFlags).find(x, y, 0, zones, target(0, 0), 1, 10, CollisionStrategies.NORMAL),
        )
    }
}
