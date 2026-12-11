package com.projectx.pathfinder

import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.type.Tile

/** Open, loaded ground in [WorldCollision] around a centre tile; [forget] unloads every zone near it again. */
internal class ScratchGround(val x: Int, val y: Int, private val radius: Int = 16) {
    fun open(): ScratchGround {
        for (tileX in x - radius until x + radius) for (tileY in y - radius until y + radius) WorldCollision.setFlags(Tile(tileX, tileY, 0), 0)
        return this
    }

    fun block(dx: Int, dy: Int, flag: Int = CollisionFlag.OBJECT, plane: Int = 0) = WorldCollision.addFlag(Tile(x + dx, y + dy, plane), flag)

    fun forget() {
        val margin = radius + 72
        for (zoneX in ((x - margin) shr 3)..((x + margin) shr 3)) for (zoneY in ((y - margin) shr 3)..((y + margin) shr 3)) {
            for (plane in 0..3) WorldCollision.clearZone(zoneKey(zoneX, zoneY, plane))
        }
    }
}
