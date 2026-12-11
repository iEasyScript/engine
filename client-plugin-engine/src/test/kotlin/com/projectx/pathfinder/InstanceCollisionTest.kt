package com.projectx.pathfinder

import com.projectx.pathfinder.RebuildRegionMap.ZoneEntry
import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.type.Tile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InstanceCollisionTest {
    private val cache = FakeTemplateCache()
    private val entries = HashMap<Int, ZoneEntry>()
    private val instance = InstanceCollision(ZoneTemplates(cache)) { x, y, plane -> entries[zoneKey(x, y, plane)] }
    private val scene = FakeScene()

    private class FakeScene : InstanceScene {
        override val extent = SquareExtent(SQUARE_X, SQUARE_Y, SQUARE_X, SQUARE_Y)
        val live = ArrayList<PlacedLoc>()
        var reads = 0

        override fun locs(squareX: Int, squareY: Int): List<PlacedLoc>? {
            if (squareX != SQUARE_X || squareY != SQUARE_Y) return null
            reads++
            return live.toList()
        }
    }

    @AfterTest
    fun forget() = instance.clear()

    private fun load() = instance.load { scene }

    private fun settle() = repeat(6) { load() }

    private fun tile(zoneX: Int, zoneY: Int, localX: Int = 0, localY: Int = 0, plane: Int = 0) =
        Tile(zoneX * 8 + localX, zoneY * 8 + localY, plane)

    private fun has(tile: Tile, flag: Int): Boolean {
        val flags = WorldCollision.getFlags(tile)
        return flags != -1 && flags and flag != 0
    }

    private fun liveScenery(at: Tile, size: Int = 1) =
        PlacedLoc(at, ObjectShape.SCENERY_INTERACT, 0, LocType(id = 20, sizeX = size, sizeY = size))

    private fun reclip(at: Tile) {
        instance.markZoneDirty(at.x, at.y, at.plane)
        load()
    }

    @Test
    fun `a full rebuild lays every template and the live locs on top`() {
        entries[zoneKey(ZONE_X, ZONE_Y, 0)] = RebuildRegionMap.Void
        scene.live += liveScenery(tile(ZONE_X + 1, ZONE_Y, 4, 4))
        load()
        assertTrue(has(tile(ZONE_X, ZONE_Y, 7, 7), CollisionFlag.FLOOR))
        assertTrue(has(tile(ZONE_X + 1, ZONE_Y, 4, 4), CollisionFlag.OBJECT))
        assertEquals(-1, WorldCollision.getFlags(tile(ZONE_X + 2, ZONE_Y, 4, 4)))
    }

    @Test
    fun `re-clipping a zone keeps a large template loc anchored in the zone beside it`() {
        cache.loc(30, LocType(id = 30, sizeX = 3, sizeY = 3), 0, 6, 6, ObjectShape.SCENERY_INTERACT, 0)
        entries[zoneKey(ZONE_X, ZONE_Y, 0)] = FakeTemplateCache.source()
        load()
        settle()
        val overhang = tile(ZONE_X + 1, ZONE_Y + 1)
        assertTrue(has(overhang, CollisionFlag.OBJECT))
        reclip(overhang)
        assertTrue(has(overhang, CollisionFlag.OBJECT))
    }

    @Test
    fun `re-clipping a zone keeps the floor lowered into it from the plane above`() {
        cache.clipped(1, 8 + 2, 3)
        cache.bridge(8 + 2, 3)
        entries[zoneKey(ZONE_X + 2, ZONE_Y, 1)] = FakeTemplateCache.source(localZoneX = 1, level = 1)
        load()
        settle()
        val lowered = tile(ZONE_X + 2, ZONE_Y, 2, 3)
        assertTrue(has(lowered, CollisionFlag.FLOOR))
        reclip(lowered)
        assertTrue(has(lowered, CollisionFlag.FLOOR))
    }

    @Test
    fun `re-clipping a zone keeps a large live loc anchored in the zone beside it`() {
        scene.live += liveScenery(tile(ZONE_X + 3, ZONE_Y, 7, 7), size = 2)
        load()
        settle()
        val overhang = tile(ZONE_X + 4, ZONE_Y + 1)
        assertTrue(has(overhang, CollisionFlag.OBJECT))
        reclip(overhang)
        assertTrue(has(overhang, CollisionFlag.OBJECT))
    }

    @Test
    fun `re-clipping a zone drops a live loc that has gone and adds one that has come`() {
        val door = liveScenery(tile(ZONE_X + 5, ZONE_Y, 3, 3))
        scene.live += door
        load()
        settle()
        scene.live.clear()
        val debris = liveScenery(tile(ZONE_X + 5, ZONE_Y, 5, 5))
        scene.live += debris
        reclip(door.tile)
        assertFalse(has(door.tile, CollisionFlag.OBJECT))
        assertTrue(has(debris.tile, CollisionFlag.OBJECT))
    }

    @Test
    fun `a settled rebuild stops until the scene is marked dirty again`() {
        load()
        settle()
        val late = liveScenery(tile(ZONE_X + 6, ZONE_Y, 1, 1))
        scene.live += late
        load()
        assertFalse(has(late.tile, CollisionFlag.OBJECT))
        instance.markDirty()
        load()
        assertTrue(has(late.tile, CollisionFlag.OBJECT))
    }

    @Test
    fun `a dirty zone is re-clipped on four consecutive calls, then left alone`() {
        load()
        settle()
        instance.markZoneDirty(tile(ZONE_X, ZONE_Y).x, tile(ZONE_X, ZONE_Y).y, 0)
        val readsBefore = scene.reads
        repeat(6) { load() }
        assertEquals(4, scene.reads - readsBefore)
    }

    @Test
    fun `a zone on no plane of the map is not marked`() {
        load()
        settle()
        instance.markZoneDirty(tile(ZONE_X, ZONE_Y).x, tile(ZONE_X, ZONE_Y).y, 4)
        val readsBefore = scene.reads
        load()
        assertEquals(readsBefore, scene.reads)
    }

    @Test
    fun `leaving the instance unloads every zone written`() {
        entries[zoneKey(ZONE_X, ZONE_Y, 0)] = RebuildRegionMap.Void
        load()
        instance.clear()
        assertEquals(-1, WorldCollision.getFlags(tile(ZONE_X, ZONE_Y)))
        assertEquals(-1, WorldCollision.getFlags(tile(ZONE_X + 7, ZONE_Y + 7, plane = 3)))
    }

    @Test
    fun `an implausible build area is refused`() {
        assertEquals(null, SquareExtent.of(110, 110, 109, 112))
        assertEquals(null, SquareExtent.of(100, 100, 141, 101))
        assertEquals(SquareExtent(100, 100, 140, 100), SquareExtent.of(100, 100, 140, 100))
    }

    private companion object {
        const val SQUARE_X = 115
        const val SQUARE_Y = 113
        const val ZONE_X = SQUARE_X * 8
        const val ZONE_Y = SQUARE_Y * 8
    }
}
