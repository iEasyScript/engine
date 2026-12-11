package com.projectx.pathfinder

import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.collision.AccessBitFlag
import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.type.Tile
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteFinderTest {
    private val ground = ScratchGround(5000, 5000).open()
    private val x = ground.x
    private val y = ground.y
    private val source = Tile(x, y, 0)

    @AfterTest
    fun forget() = ground.forget()

    private fun at(dx: Int, dy: Int) = Tile(x + dx, y + dy, 0)

    private fun scenery(sizeX: Int = 1, sizeY: Int = 1, blockFlag: Int = 0) = LocType(id = 1, sizeX = sizeX, sizeY = sizeY, blockFlag = blockFlag)

    private fun placeScenery(tile: Tile, rotation: Int, type: LocType) =
        WorldCollision.place(PlacedLoc(tile, ObjectShape.SCENERY_INTERACT, rotation, type))

    private fun routeTo(from: Tile, locTile: Tile, rotation: Int, type: LocType) =
        routeToLoc(from, locTile, ObjectShape.SCENERY_INTERACT.id, rotation, type)

    @Test
    fun `open ground is crossed straight, its distance following the longest axis`() {
        val route = routeToTile(source, at(5, 3))
        assertTrue(route.success)
        assertFalse(route.alternative)
        assertEquals(at(5, 3), route.lastTile(0))
        assertEquals(routeToTile(source, at(5, 0)).distance, route.distance)
        assertEquals(routeToTile(source, at(6, 0)).distance - 1, route.distance)
    }

    @Test
    fun `a wall line forces a detour`() {
        val straight = routeToTile(source, at(5, 0)).distance
        for (dy in -6..6) ground.block(2, dy, WALL_OF_SCENERY)
        val route = routeToTile(source, at(5, 0))
        assertTrue(route.success)
        assertTrue(route.distance > straight, "distance ${route.distance} against $straight")
    }

    @Test
    fun `an unloaded destination fails, or with move-near gives the closest approach`() {
        val far = at(20, 0)
        assertFalse(routeToTile(source, far).success)
        val near = routeToTile(source, far, moveNear = true)
        assertTrue(near.alternative)
    }

    @Test
    fun `the coordinate forms answer as the tile forms do`() {
        assertEquals(routeToTile(source, at(4, 4)).distance, routeToTile(x, y, 0, x + 4, y + 4).distance)
        assertEquals(hasLineOfSight(source, 1, at(5, 5), 1), hasLineOfSight(x, y, 0, 1, x + 5, y + 5, 1))
    }

    @Test
    fun `a loc already in reach needs no walk, one further off is walked up to`() {
        val loc = at(3, 0)
        val type = scenery()
        placeScenery(loc, 0, type)
        assertNull(routeTo(at(2, 0), loc, 0, type).lastTile(0))
        assertEquals(at(2, 0), routeTo(source, loc, 0, type).lastTile(0))
    }

    @Test
    fun `a two by one loc turned once is reached beside its one by two footprint`() {
        val loc = at(3, 0)
        val type = scenery(sizeX = 2)
        placeScenery(loc, 1, type)
        val footprint = setOf(at(3, 0), at(3, 1))
        for (from in listOf(at(3, 4), at(6, 1), at(0, 1), at(3, -3))) {
            val end = assertNotNull(routeTo(from, loc, 1, type).lastTile(0), "from $from")
            assertFalse(end in footprint)
            assertTrue(footprint.any { abs(it.x - end.x) + abs(it.y - end.y) == 1 }, "$end from $from is beside the footprint")
        }
        assertEquals(at(3, 2), routeTo(at(3, 4), loc, 1, type).lastTile(0))
    }

    @Test
    fun `a loc open only to the south faces west once turned clockwise`() {
        val southOnly = AccessBitFlag.BLOCK_NORTH or AccessBitFlag.BLOCK_EAST or AccessBitFlag.BLOCK_WEST
        val loc = at(3, 0)
        val type = scenery(blockFlag = southOnly)
        placeScenery(loc, 1, type)
        assertEquals(at(2, 0), routeTo(at(6, 0), loc, 1, type).lastTile(0))
        assertEquals(at(3, -1), routeTo(at(6, 0), loc, 0, type).lastTile(0))
    }

    @Test
    fun `the access mask turns within its four sides`() {
        assertEquals(0b0010, rotateAccessMask(0b0001, 1))
        assertEquals(0b0001, rotateAccessMask(0b1000, 1))
        assertEquals(0b0011, rotateAccessMask(0b1100, 2))
        assertEquals(0x1F, rotateAccessMask(0x1F, 0))
    }

    @Test
    fun `line of sight needs one plane and no projectile blocker between`() {
        assertFalse(hasLineOfSight(source, 1, Tile(x + 5, y, 1), 1))
        assertTrue(hasLineOfSight(source, 1, at(5, 0), 1))
        ground.block(2, 0, CollisionFlag.OBJECT_PROJECTILE_BLOCKER)
        assertFalse(hasLineOfSight(source, 1, at(5, 0), 1))
    }

    private companion object {
        const val WALL_OF_SCENERY = CollisionFlag.OBJECT or CollisionFlag.OBJECT_ROUTE_BLOCKER
    }
}
