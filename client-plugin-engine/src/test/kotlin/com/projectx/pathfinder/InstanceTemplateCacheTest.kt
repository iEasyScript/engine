package com.projectx.pathfinder

import com.projectx.game.collision.NavpathTiles
import com.projectx.pathfinder.RebuildRegionMap.Source
import com.projectx.pathfinder.RebuildRegionMap.Void
import com.projectx.script.api.tileFlags
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.ClientCacheDirs
import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.cache.type.data.MapSquareType
import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.map.RenderFlag
import java.util.HexFormat
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InstanceTemplateCacheTest {
    @BeforeAll
    fun openCache() {
        assumeTrue(ClientCacheDirs.resolve() != null, "no game cache on this machine")
        NavpathTiles.openClientCache()
    }

    @AfterTest
    fun leaveInstance() {
        for (zoneX in BASE_X - 2 until BASE_X + SIZE + 2) for (zoneY in BASE_Y - 2 until BASE_Y + SIZE + 2) for (plane in 0..3) {
            WorldCollision.clearZone(zoneKey(zoneX, zoneY, plane))
        }
        WorldCollision.inDynamic = false
        RebuildRegionMap.clear()
    }

    @Test
    fun `every copied zone blocks the floor the game's own render flags call clipped`() {
        RebuildRegionMap.decode(HexFormat.of().parseHex(javaClass.getResource("/packets/instance-layout-951.txt")!!.readText().trim()))
        WorldCollision.inDynamic = true
        val templates = ZoneTemplates(object : TemplateCache {
            override fun mapSquare(id: Int): MapSquareType? = Cache.mapSquare(id)
            override fun loc(id: Int): LocType? = Cache.loc(id)
        })
        forEachZone { zoneX, zoneY, plane -> templates.apply(RebuildRegionMap.entryOf(zoneX, zoneY, plane), zoneX, zoneY, plane) {} }

        var floored = 0
        forEachZone { zoneX, zoneY, plane ->
            for (localX in 0..7) for (localY in 0..7) {
                val x = zoneX * 8 + localX
                val y = zoneY * 8 + localY
                val expected = ownFloor(x, y, plane, localX, localY) || floorFromAbove(x, y, plane, localX, localY)
                val flags = WorldCollision.getFlags(x, y, plane)
                val actual = flags != -1 && flags and CollisionFlag.FLOOR != 0
                assertEquals(expected, actual, "tile ($x, $y, $plane)")
                if (actual) floored++
            }
        }
        assertTrue(floored > 0)
    }

    private fun ownFloor(x: Int, y: Int, plane: Int, localX: Int, localY: Int): Boolean =
        when (val entry = RebuildRegionMap.entryOf(x shr 3, y shr 3, plane)) {
            Void -> true
            is Source -> clipped(x, y, plane) && !bridged(entry, localX, localY)
            null -> false
        }

    private fun floorFromAbove(x: Int, y: Int, plane: Int, localX: Int, localY: Int): Boolean {
        if (plane == 3) return false
        val above = RebuildRegionMap.entryOf(x shr 3, y shr 3, plane + 1) as? Source ?: return false
        return clipped(x, y, plane + 1) && bridged(above, localX, localY)
    }

    private fun clipped(x: Int, y: Int, plane: Int) = tileFlags(x, y, plane) and RenderFlag.CLIPPED.flag != 0

    /** The level-1 byte of the source tile a turned zone's local tile was copied from. */
    private fun bridged(source: Source, localX: Int, localY: Int): Boolean {
        val square = Cache.mapSquare((source.sourceMapSquareX shl 8) or source.sourceMapSquareY) ?: return false
        val (sourceX, sourceY) = when (source.rotation) {
            0 -> localX to localY
            1 -> 7 - localY to localX
            2 -> 7 - localX to 7 - localY
            else -> localY to 7 - localX
        }
        val flags = square.surface.flags[1][source.sourceLocalZoneX * 8 + sourceX][source.sourceLocalZoneY * 8 + sourceY]
        return flags and RenderFlag.LOWER_OBJECTS_TO_OVERRIDE_CLIPPING.flag != 0
    }

    private inline fun forEachZone(action: (Int, Int, Int) -> Unit) {
        for (plane in 0..3) for (zoneX in BASE_X until BASE_X + SIZE) for (zoneY in BASE_Y until BASE_Y + SIZE) action(zoneX, zoneY, plane)
    }

    private companion object {
        const val BASE_X = 1568
        const val BASE_Y = 192
        const val SIZE = 24
    }
}
