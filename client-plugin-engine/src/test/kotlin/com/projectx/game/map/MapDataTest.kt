package com.projectx.game.map

import com.projectx.game.scene.CachedSceneObject
import com.projectx.pathfinder.RebuildRegionMap
import world.gregs.voidps.cache.type.data.MapSquareObject
import world.gregs.voidps.cache.type.data.MapSquareType
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.map.RenderFlag
import world.gregs.voidps.type.Tile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MapDataTest {
    private val squareId = (50 shl 8) or 50

    private fun square(build: MapSquareType.() -> Unit) = MapSquareType(squareId).apply(build)

    @Test
    fun `clipped floor blocks its tile, lowered under a bridge`() {
        val cache = square {
            surface.flags[0][1][2] = RenderFlag.CLIPPED.flag
            surface.flags[2][5][5] = RenderFlag.CLIPPED.flag
            surface.flags[1][5][5] = RenderFlag.LOWER_OBJECTS_TO_OVERRIDE_CLIPPING.flag
            surface.flags[0][9][9] = RenderFlag.CLIPPED.flag
            surface.flags[1][9][9] = RenderFlag.LOWER_OBJECTS_TO_OVERRIDE_CLIPPING.flag
        }
        val blocked = ArrayList<Tile>()
        assertTrue(MapSquare(squareId, load = false).loadFrom(cache, blocked::add) {})
        assertEquals(listOf(Tile(3201, 3202, 0), Tile(3205, 3205, 1)), blocked.sortedBy { it.x })
    }

    @Test
    fun `locs are placed and clipped, lowered under a bridge`() {
        val cache = square {
            surface.flags[1][4][4] = RenderFlag.LOWER_OBJECTS_TO_OVERRIDE_CLIPPING.flag
            objects.add(MapSquareObject(1276, 3, 3, 0, ObjectShape.SCENERY_INTERACT.id, 1))
            objects.add(MapSquareObject(1277, 4, 4, 1, ObjectShape.WALL_STRAIGHT.id, 2))
            objects.add(MapSquareObject(1278, 4, 4, 0, ObjectShape.WALL_STRAIGHT.id, 0))
        }
        val clipped = ArrayList<CachedSceneObject>()
        val square = MapSquare(squareId, load = false)
        assertTrue(square.loadFrom(cache, {}, clipped::add))
        assertEquals(listOf(1276, 1277), clipped.map { it.id })
        assertEquals(Tile(3204, 3204, 0), clipped[1].tile)
        assertEquals(2.toByte(), clipped[1].rotation)
        assertEquals(clipped, square.objectList)
        assertSame(clipped[0], square.objects!![0][3][3][ObjectShape.SCENERY_INTERACT.slot])
    }

    @Test
    fun `a missing square fails once and is not loaded again`() {
        val square = MapSquare(squareId, load = false)
        assertFalse(square.loadFrom(null, {}) {})
        assertFalse(square.load())
        assertNull(square.objectList)
    }

    @Test
    fun `loading twice does not clip twice`() {
        val square = MapSquare(squareId, load = false)
        val cache = square { objects.add(MapSquareObject(1276, 3, 3, 0, ObjectShape.SCENERY_INTERACT.id, 0)) }
        assertTrue(square.loadFrom(cache, {}) {})
        assertTrue(square.load())
        assertEquals(1, square.objectList!!.size)
    }

    @Test
    fun `overworld flags come from the tile's own square`() {
        val flags = Array(4) { Array(64) { IntArray(64) } }.also { it[1][10][20] = 0x11 }
        val squares = mapOf(squareId to flags)
        assertEquals(0x11, SceneRenderFlags.overworldFlags(3210, 3220, 1, squares::get))
        assertEquals(0, SceneRenderFlags.overworldFlags(3210, 3220, 0, squares::get))
        assertEquals(0, SceneRenderFlags.overworldFlags(0, 0, 0, squares::get))
    }

    @Test
    fun `instance flags undo the zone's rotation`() {
        val flags = Array(4) { Array(64) { IntArray(64) } }.also { it[2][3 * 8 + 1][4 * 8 + 2] = 0x5 }
        val squares = mapOf(squareId to flags)
        val expected = mapOf(0 to (1 to 2), 1 to (2 to 6), 2 to (6 to 5), 3 to (5 to 1))
        for ((rotation, position) in expected) {
            val entry = RebuildRegionMap.Source(50, 50, 3, 4, 2, rotation)
            val zoneX = 230
            val zoneY = 80
            for (vx in 0..7) for (vy in 0..7) {
                val flag = SceneRenderFlags.instanceFlags(zoneX * 8 + vx, zoneY * 8 + vy, 0, { _, _, _ -> entry }, squares::get)
                assertEquals(if (vx to vy == position) 0x5 else 0, flag, "rotation $rotation at ($vx, $vy)")
            }
        }
    }

    @Test
    fun `an instance zone without a source has no flags`() {
        assertEquals(0, SceneRenderFlags.instanceFlags(1840, 640, 0, { _, _, _ -> null }) { error("no square read") })
    }
}
