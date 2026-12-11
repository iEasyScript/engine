package com.projectx.pathfinder

import com.projectx.game.collision.NavpathTiles
import com.projectx.game.scene.CachedSceneObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.assertThrows
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.ClientCacheDirs
import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.type.Tile
import java.lang.foreign.MemorySegment
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorldCollisionTest {
    private val ground = ScratchGround(6000, 3000).open()
    private val x = ground.x
    private val y = ground.y

    @AfterTest
    fun forget() = ground.forget()

    private fun flagsAround(): List<Int> = (-2..2).flatMap { dx -> (-2..2).map { dy -> WorldCollision.getFlags(x + dx, y + dy, 0) } }

    @Test
    fun `a square is clipped once, and a failed clip leaves it to be tried again`() {
        val square = 0x7E7E
        var runs = 0
        assertThrows<IllegalStateException> { WorldCollision.loadMapSquareOnce(square) { error("cache miss") } }
        assertTrue(WorldCollision.loadMapSquareOnce(square) { runs++ })
        assertFalse(WorldCollision.loadMapSquareOnce(square) { runs++ })
        assertEquals(1, runs)
    }

    @Test
    fun `a square the overworld loader has loaded is not clipped again`() {
        assumeTrue(ClientCacheDirs.resolve() != null, "no game cache on this machine")
        NavpathTiles.openClientCache()
        val lumbridge = (50 shl 8) + 50
        WorldCollision.checkLoadMapSquare(lumbridge)
        assertFalse(WorldCollision.loadMapSquareOnce(lumbridge) { error("must not run") })
    }

    @Test
    fun `a scene object with no id clips nothing`() {
        val before = flagsAround()
        WorldCollision.clip(CachedSceneObject(MemorySegment.NULL, -1, -1, Tile(x, y, 0), ObjectShape.WALL_STRAIGHT, 0))
        assertEquals(before, flagsAround())
    }

    @Test
    fun `placing then removing a wall restores the flags`() {
        ground.block(0, 0, CollisionFlag.BLOCK_NPCS)
        val before = flagsAround()
        val wall = PlacedLoc(Tile(x, y, 0), ObjectShape.WALL_STRAIGHT, 1, LocType(id = 1))
        WorldCollision.place(wall)
        assertTrue(WorldCollision.getFlags(x, y, 0) and CollisionFlag.WALL_NORTH != 0)
        assertTrue(WorldCollision.getFlags(x, y + 1, 0) and CollisionFlag.WALL_SOUTH != 0)
        WorldCollision.unplace(wall)
        assertEquals(before, flagsAround())
    }

    @Test
    fun `clipping then unclipping a cache wall restores the flags`() {
        assumeTrue(ClientCacheDirs.resolve() != null, "no game cache on this machine")
        NavpathTiles.openClientCache()
        val wallId = Cache.mapSquare((50 shl 8) + 50)!!.objects.first {
            it.shape == ObjectShape.WALL_STRAIGHT.id && (Cache.loc(it.id)?.clipType ?: 0) != 0
        }.id
        val before = flagsAround()
        val wall = CachedSceneObject(MemorySegment.NULL, wallId, wallId, Tile(x, y, 0), ObjectShape.WALL_STRAIGHT, 2)
        WorldCollision.clip(wall)
        assertTrue(WorldCollision.getFlags(x, y, 0) and CollisionFlag.WALL_EAST != 0)
        WorldCollision.unclip(wall)
        assertEquals(before, flagsAround())
    }

    @Test
    fun `an unwritten zone reads unknown, and so does a cleared one`() {
        assertEquals(-1, WorldCollision.getFlags(x + 200, y, 0))
        assertEquals(-1, WorldCollision.getFlags(Tile(x + 200, y, 0)))
        assertEquals(0, WorldCollision.getFlags(x, y, 0))
        WorldCollision.clearZone(getZoneIndex(x, y, 0))
        assertEquals(-1, WorldCollision.getFlags(x, y, 0))
    }

    @Test
    fun `the zone index is the key collision stores zones under`() {
        val tile = Tile(x + 3, y + 5, 2)
        assertEquals(tile.zoneId, getZoneIndex(tile.x, tile.y, tile.plane))
        assertEquals(tile.zoneId, zoneKey(tile.zoneX, tile.zoneY, 2))
        assertEquals(tile.zoneX, zoneXOf(tile.zoneId))
        assertEquals(tile.zoneY, zoneYOf(tile.zoneId))
        assertEquals(2, planeOf(tile.zoneId))
        assertEquals(3 or (5 shl 3), getIndexInZone(tile.x, tile.y))
    }
}
