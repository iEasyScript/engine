package com.projectx.pathfinder

import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.collision.CollisionStrategies
import world.gregs.voidps.collision.CollisionStrategy
import world.gregs.voidps.path.PathFinder
import world.gregs.voidps.path.Route
import world.gregs.voidps.path.toTiles
import world.gregs.voidps.type.Tile

internal const val DEFAULT_MAX_TURNS = 25

internal fun routeToLoc(
    tile: Tile,
    locTile: Tile,
    shape: Int,
    rotation: Int,
    type: LocType,
    maxTurns: Int = DEFAULT_MAX_TURNS,
    collision: CollisionStrategy = CollisionStrategies.NORMAL,
): Route {
    val turned = rotation and 1 == 1
    return worldPathFinder(moveNear = false).findPath(
        srcX = tile.x,
        srcY = tile.y,
        destX = locTile.x,
        destY = locTile.y,
        z = tile.plane,
        destWidth = if (turned) type.sizeY else type.sizeX,
        destHeight = if (turned) type.sizeX else type.sizeY,
        objRot = rotation,
        objShape = shape,
        accessBitMask = rotateAccessMask(type.blockFlag, rotation),
        maxTurns = maxTurns,
        collision = collision,
    )
}

internal fun Route.lastTile(plane: Int): Tile? = toTiles(plane).lastOrNull()

/** The loc's approach-side mask turned clockwise with the loc; at rotation 0 it is passed through untouched. */
internal fun rotateAccessMask(blockFlag: Int, rotation: Int): Int {
    val turns = rotation and 3
    if (turns == 0) return blockFlag
    val sides = blockFlag and 0xF
    return ((sides shl turns) or (sides ushr (4 - turns))) and 0xF
}

internal fun worldPathFinder(moveNear: Boolean): PathFinder =
    PathFinder(flags = WorldCollision.allFlags, useRouteBlockerFlags = true, moveNear = moveNear)
