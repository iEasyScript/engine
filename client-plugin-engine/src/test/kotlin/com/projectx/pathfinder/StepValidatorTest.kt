package com.projectx.pathfinder

import org.junit.jupiter.api.assertThrows
import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.collision.CollisionMap
import world.gregs.voidps.collision.CollisionStrategies
import world.gregs.voidps.type.Tile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StepValidatorTest {
    private val validator = StepValidator(map.allFlags)

    @BeforeTest
    fun openGround() {
        for (x in X - 16 until X + 16) for (y in Y - 16 until Y + 16) map.setFlags(Tile(x, y, 0), 0)
    }

    @AfterTest
    fun forgetGround() {
        for (zoneX in ((X - 24) shr 3)..((X + 24) shr 3)) for (zoneY in ((Y - 24) shr 3)..((Y + 24) shr 3)) {
            map.clearZone(zoneKey(zoneX, zoneY, 0))
        }
    }

    private fun canStep(dx: Int, dy: Int, size: Int = 1, x: Int = X, y: Int = Y, extraFlag: Int = 0) =
        validator.canTravel(0, x, y, dx, dy, size, extraFlag = extraFlag)

    private fun block(x: Int, y: Int, flag: Int = CollisionFlag.OBJECT) = map.addFlag(Tile(x, y, 0), flag)

    @Test
    fun `open ground allows every direction for sizes one to three`() {
        for (size in 1..3) for ((dx, dy) in DIRECTIONS) assertTrue(canStep(dx, dy, size), "size $size step ($dx, $dy)")
    }

    @Test
    fun `a wall on the near side of the neighbour blocks a cardinal step`() {
        block(X - 1, Y, CollisionFlag.WALL_EAST)
        block(X + 1, Y, CollisionFlag.WALL_WEST)
        assertFalse(canStep(-1, 0))
        assertFalse(canStep(1, 0))
        assertTrue(canStep(0, 1))
    }

    @Test
    fun `a solid or floor-blocked destination blocks every direction`() {
        for (flag in listOf(CollisionFlag.OBJECT, CollisionFlag.FLOOR)) for ((dx, dy) in DIRECTIONS) {
            block(X + dx, Y + dy, flag)
            assertFalse(canStep(dx, dy), "flag $flag on ($dx, $dy)")
            map.setFlags(Tile(X + dx, Y + dy, 0), 0)
        }
    }

    @Test
    fun `a diagonal needs both of its cardinal halves open`() {
        block(X + 1, Y)
        assertFalse(canStep(1, 1))
        map.setFlags(Tile(X + 1, Y, 0), 0)
        block(X, Y + 1)
        assertFalse(canStep(1, 1))
        map.setFlags(Tile(X, Y + 1, 0), 0)
        block(X + 1, Y, CollisionFlag.WALL_WEST)
        assertFalse(canStep(1, 1))
        map.setFlags(Tile(X + 1, Y, 0), 0)
        assertTrue(canStep(1, 1))
    }

    @Test
    fun `an unloaded destination blocks under the normal strategy only`() {
        val x = (X + 64) and 7.inv()
        map.setFlags(Tile(x, Y, 0), 0)
        assertFalse(validator.canTravel(0, x, Y, -1, 0, extraFlag = 0))
        assertTrue(validator.canTravel(0, x, Y, -1, 0, extraFlag = 0, collision = CollisionStrategies.NOCLIP))
        map.clearZone(zoneKey(x shr 3, Y shr 3, 0))
    }

    @Test
    fun `the extra flag joins every mask`() {
        block(X + 1, Y, CollisionFlag.BLOCK_NPCS)
        assertTrue(canStep(1, 0, extraFlag = 0))
        assertFalse(canStep(1, 0, extraFlag = CollisionFlag.BLOCK_NPCS))
    }

    @Test
    fun `a large mover stepping south is blocked by anything in the row it steps into`() {
        for (size in 2..3) {
            for (x in X until X + size) {
                block(x, Y - 1)
                assertFalse(canStep(0, -1, size), "size $size, object at x+${x - X}")
                map.setFlags(Tile(x, Y - 1, 0), 0)
            }
            for (x in listOf(X - 1, X + size)) {
                block(x, Y - 1)
                assertTrue(canStep(0, -1, size), "size $size, object beside the row at x${x - X}")
                map.setFlags(Tile(x, Y - 1, 0), 0)
            }
        }
    }

    @Test
    fun `a large mover stepping south-west tests its new column, new row and corner`() {
        for ((x, y, blocks) in listOf(Triple(X - 1, Y + 1, true), Triple(X + 1, Y - 1, true), Triple(X - 1, Y - 1, true), Triple(X - 1, Y + 2, false))) {
            block(x, y)
            if (blocks) assertFalse(canStep(-1, -1, 3), "object at (${x - X}, ${y - Y})")
            else assertTrue(canStep(-1, -1, 3), "object at (${x - X}, ${y - Y})")
            map.setFlags(Tile(x, y, 0), 0)
        }
    }

    @Test
    fun `a large mover is stopped by a wall facing it across the line it enters`() {
        block(X + 1, Y + 3, CollisionFlag.WALL_SOUTH)
        assertFalse(canStep(0, 1, 3))
        assertTrue(canStep(0, -1, 3))
    }

    @Test
    fun `an offset that is not one step throws`() {
        assertThrows<IllegalStateException> { canStep(0, 0) }
        assertThrows<IllegalStateException> { canStep(2, 0) }
        assertThrows<IllegalStateException> { canStep(1, 2) }
    }

    private companion object {
        const val X = 3200
        const val Y = 3200
        val map = CollisionMap()
        val DIRECTIONS = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1, -1 to -1, 1 to -1, -1 to 1, 1 to 1)
    }
}
