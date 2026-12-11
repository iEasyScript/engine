package com.projectx.pathfinder

import com.projectx.pathfinder.RebuildRegionMap.Source
import com.projectx.pathfinder.RebuildRegionMap.Void
import com.projectx.pathfinder.RebuildRegionMap.ZoneEntry
import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.cache.type.data.MapSquareObject
import world.gregs.voidps.cache.type.data.MapSquareType
import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.map.RenderFlag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A hand-made source square for instance templates: square [SQUARE_X], [SQUARE_Y] and its loc types. */
internal class FakeTemplateCache : TemplateCache {
    val square = MapSquareType((SQUARE_X shl 8) or SQUARE_Y)
    val types = HashMap<Int, LocType>()

    override fun mapSquare(id: Int): MapSquareType? = square.takeIf { id == square.id }
    override fun loc(id: Int): LocType? = types[id]

    fun clipped(level: Int, x: Int, y: Int) {
        square.surface.flags[level][x][y] = square.surface.flags[level][x][y] or RenderFlag.CLIPPED.flag
    }

    fun bridge(x: Int, y: Int) {
        square.surface.flags[1][x][y] = square.surface.flags[1][x][y] or RenderFlag.LOWER_OBJECTS_TO_OVERRIDE_CLIPPING.flag
    }

    fun loc(id: Int, type: LocType, level: Int, x: Int, y: Int, shape: ObjectShape, rotation: Int) {
        types[id] = type
        square.objects += MapSquareObject(id, x, y, level, shape.id, rotation)
    }

    companion object {
        const val SQUARE_X = 50
        const val SQUARE_Y = 50

        fun source(localZoneX: Int = 0, localZoneY: Int = 0, level: Int = 0, rotation: Int = 0) =
            Source(SQUARE_X, SQUARE_Y, localZoneX, localZoneY, level = level, rotation = rotation)
    }
}

class InstanceTemplateTest {
    private val cache = FakeTemplateCache()
    private val templates = ZoneTemplates(cache)
    private val touched = HashSet<Int>()

    @AfterTest
    fun forget() {
        for (zoneX in ZONE_X - 2..ZONE_X + 2) for (zoneY in ZONE_Y - 2..ZONE_Y + 2) for (plane in 0..3) {
            WorldCollision.clearZone(zoneKey(zoneX, zoneY, plane))
        }
    }

    private fun apply(entry: ZoneEntry?, plane: Int = 0) = templates.apply(entry, ZONE_X, ZONE_Y, plane) { touched += it }

    private fun flags(localX: Int, localY: Int, plane: Int = 0) = WorldCollision.getFlags(ORIGIN_X + localX, ORIGIN_Y + localY, plane)

    private fun tilesWith(flag: Int, plane: Int = 0): Set<Pair<Int, Int>> {
        val out = HashSet<Pair<Int, Int>>()
        for (x in -8 until 16) for (y in -8 until 16) {
            val value = flags(x, y, plane)
            if (value != -1 && value and flag != 0) out += x to y
        }
        return out
    }

    private fun reset() {
        forget()
        templates.clear()
    }

    @Test
    fun `a clipped source tile lands where the zone's turn puts it`() {
        cache.clipped(0, 1, 2)
        val expected = listOf(1 to 2, 2 to 6, 6 to 5, 5 to 1)
        for (rotation in 0..3) {
            reset()
            apply(FakeTemplateCache.source(rotation = rotation))
            assertEquals(setOf(expected[rotation]), tilesWith(CollisionFlag.FLOOR), "rotation $rotation")
        }
    }

    @Test
    fun `a two by one loc lands on the south-west corner of its turned footprint`() {
        cache.loc(10, LocType(id = 10, sizeX = 2, sizeY = 1), 0, 1, 2, ObjectShape.SCENERY_INTERACT, 0)
        val expected = listOf(
            setOf(1 to 2, 2 to 2),
            setOf(2 to 5, 2 to 6),
            setOf(5 to 5, 6 to 5),
            setOf(5 to 1, 5 to 2),
        )
        for (rotation in 0..3) {
            reset()
            apply(FakeTemplateCache.source(rotation = rotation))
            assertEquals(expected[rotation], tilesWith(CollisionFlag.OBJECT), "rotation $rotation")
        }
    }

    @Test
    fun `a loc keeps its own turn plus the zone's`() {
        cache.loc(11, LocType(id = 11), 0, 1, 2, ObjectShape.WALL_STRAIGHT, 0)
        for (rotation in 0..3) {
            reset()
            apply(FakeTemplateCache.source(rotation = rotation))
            val tile = listOf(1 to 2, 2 to 6, 6 to 5, 5 to 1)[rotation]
            val side = listOf(CollisionFlag.WALL_WEST, CollisionFlag.WALL_NORTH, CollisionFlag.WALL_EAST, CollisionFlag.WALL_SOUTH)[rotation]
            assertEquals(setOf(tile), tilesWith(side), "rotation $rotation")
        }
    }

    @Test
    fun `a loc already turned once and turned again by the zone lies east to west`() {
        cache.loc(12, LocType(id = 12, sizeX = 2, sizeY = 1), 0, 1, 2, ObjectShape.SCENERY_INTERACT, 1)
        apply(FakeTemplateCache.source(rotation = 1))
        assertEquals(setOf(2 to 6, 3 to 6), tilesWith(CollisionFlag.OBJECT))
    }

    @Test
    fun `only locs of the source zone and level are copied`() {
        cache.loc(13, LocType(id = 13), 0, 9, 2, ObjectShape.SCENERY_INTERACT, 0)
        cache.loc(14, LocType(id = 14), 1, 3, 3, ObjectShape.SCENERY_INTERACT, 0)
        cache.loc(15, LocType(id = 15), 0, 4, 4, ObjectShape.SCENERY_INTERACT, 0)
        apply(FakeTemplateCache.source())
        assertEquals(setOf(4 to 4), tilesWith(CollisionFlag.OBJECT))
    }

    @Test
    fun `a void zone blocks all of its tiles and an undescribed one writes nothing`() {
        apply(Void, plane = 2)
        assertEquals(64, tilesWith(CollisionFlag.FLOOR, plane = 2).size)
        assertTrue(tilesWith(CollisionFlag.FLOOR, plane = 2).all { (x, y) -> x in 0..7 && y in 0..7 })
        apply(null, plane = 1)
        assertEquals(-1, flags(3, 3, plane = 1))
        assertEquals(setOf(zoneKey(ZONE_X, ZONE_Y, 2)), touched)
    }

    @Test
    fun `a missing source square writes nothing`() {
        apply(Source(51, 50, 0, 0, level = 0, rotation = 0))
        assertEquals(-1, flags(0, 0))
        assertTrue(touched.isEmpty())
    }

    @Test
    fun `the bridge flag lowers floor and locs one plane, and off plane zero they are dropped`() {
        cache.clipped(1, 2, 3)
        cache.bridge(2, 3)
        cache.loc(16, LocType(id = 16), 1, 5, 5, ObjectShape.SCENERY_INTERACT, 0)
        cache.bridge(5, 5)
        apply(FakeTemplateCache.source(level = 1), plane = 1)
        assertEquals(setOf(2 to 3), tilesWith(CollisionFlag.FLOOR, plane = 0))
        assertEquals(setOf(5 to 5), tilesWith(CollisionFlag.OBJECT, plane = 0))
        assertEquals(-1, flags(2, 3, plane = 1))

        reset()
        touched.clear()
        apply(FakeTemplateCache.source(level = 1), plane = 0)
        assertEquals(-1, flags(2, 3, plane = 0))
        assertTrue(touched.isEmpty())
    }

    @Test
    fun `the zone turn sends the four corners round clockwise`() {
        val corners = listOf(0 to 0, 7 to 0, 7 to 7, 0 to 7)
        for (rotation in 0..3) for ((i, corner) in corners.withIndex()) {
            val expected = corners[(i + 4 - rotation) % 4]
            assertEquals(expected, turnedX(corner.first, corner.second, rotation) to turnedY(corner.first, corner.second, rotation))
        }
    }

    private companion object {
        const val ZONE_X = 900
        const val ZONE_Y = 904
        const val ORIGIN_X = ZONE_X * 8
        const val ORIGIN_Y = ZONE_Y * 8
    }
}
