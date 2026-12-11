package com.projectx.game

import com.projectx.game.nxt.DoActionOpcode
import com.projectx.pathfinder.WorldCollision
import com.projectx.profiling.PlayerProfiles
import com.projectx.script.api.localPlayer
import world.gregs.voidps.type.Tile

private const val MAP_SQUARE_SIZE = 64
private const val TARGET_RANGE = 20

data class LocalTile(val x: Short, val y: Short)

fun tileOfLocal(localX: Int, localY: Int, plane: Int): Tile = tileInSquareOf(localPlayer.tile, localX, localY, plane)

fun tileOfSceneLocal(sceneLocalX: Int, sceneLocalY: Int, plane: Int): Tile? =
    WorldCollision.sceneBase?.let { tileFromScene(it, sceneLocalX, sceneLocalY, plane) }

fun Tile.localizeScene(): LocalTile? = WorldCollision.sceneBase?.let { localizeAgainst(it) }

/** Uses the current selection (item, spell, ability) on this tile. */
fun Tile.target(): Boolean {
    if (!inTargetRange(localPlayer.tile, this)) return false
    DoActionOpcode.SELECT_TILE.fire(0, x, y)
    return true
}

fun Tile.withinInteractionRange(other: Tile): Boolean = withinDistance(other, PlayerProfiles.get().interactDistanceRange)

internal fun tileInSquareOf(anchor: Tile, localX: Int, localY: Int, plane: Int): Tile =
    Tile(anchor.mapSquareX * MAP_SQUARE_SIZE + localX, anchor.mapSquareY * MAP_SQUARE_SIZE + localY, plane)

internal fun tileFromScene(base: Tile, sceneLocalX: Int, sceneLocalY: Int, plane: Int): Tile =
    Tile(base.x + sceneLocalX, base.y + sceneLocalY, plane)

internal fun Tile.localizeAgainst(base: Tile): LocalTile = LocalTile((x - base.x).toShort(), (y - base.y).toShort())

internal fun inTargetRange(player: Tile, tile: Tile): Boolean = player.withinDistance(tile, TARGET_RANGE)
