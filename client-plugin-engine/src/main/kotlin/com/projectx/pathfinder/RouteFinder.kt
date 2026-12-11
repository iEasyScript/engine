package com.projectx.pathfinder

import com.projectx.game.nxt.entity.location.SceneObject
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.script.api.DangerZone
import com.projectx.script.api.TileArea
import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.collision.CollisionStrategies
import world.gregs.voidps.collision.CollisionStrategy
import world.gregs.voidps.path.LineValidator
import world.gregs.voidps.path.PathFinder
import world.gregs.voidps.path.Route
import world.gregs.voidps.path.toTiles
import world.gregs.voidps.type.Tile
import kotlin.math.abs

private const val DEFAULT_MAX_TURNS = 25
private const val DEFAULT_SRC_SIZE = 1
private const val DEFAULT_MOVE_NEAR = false
private const val DEFAULT_SAFE_RADIUS = 10
private const val SEARCH_WINDOW = 128

fun routeToObject(tile: Tile, obj: SceneObject, maxTurns: Int = DEFAULT_MAX_TURNS, collision: CollisionStrategy = CollisionStrategies.NORMAL): Route =
    routeToLoc(tile, obj.tile, obj.shape.id, obj.rotation.toInt(), obj.defs, maxTurns, collision)

fun routedDestination(tile: Tile, obj: SceneObject, maxTurns: Int = DEFAULT_MAX_TURNS, collision: CollisionStrategy = CollisionStrategies.NORMAL): Tile? =
    routeToObject(tile, obj, maxTurns, collision).lastTile(tile.plane)

fun routeToTile(tile: Tile, destination: Tile, srcSize: Int = DEFAULT_SRC_SIZE, maxTurns: Int = DEFAULT_MAX_TURNS, moveNear: Boolean = DEFAULT_MOVE_NEAR): Route =
    worldPathFinder(moveNear).findPath(
        srcX = tile.x,
        srcY = tile.y,
        destX = destination.x,
        destY = destination.y,
        z = tile.plane,
        srcSize = srcSize,
        maxTurns = maxTurns,
    )

fun routeToNPC(tile: Tile, npc: NPC, maxTurns: Int = DEFAULT_MAX_TURNS): Route {
    val target = npc.tile
    val size = npc.getDef().size
    return worldPathFinder(moveNear = false).findPath(
        srcX = tile.x,
        srcY = tile.y,
        destX = target.x,
        destY = target.y,
        z = tile.plane,
        destWidth = size,
        destHeight = size,
        maxTurns = maxTurns,
    )
}

fun hasLineOfSight(src: Tile, srcSize: Int, dst: Tile, dstSize: Int): Boolean {
    if (src.plane != dst.plane) return false
    return LineValidator(searchMapSize = SEARCH_WINDOW, flags = WorldCollision.allFlags)
        .hasLineOfSight(src.x, src.y, src.plane, dst.x, dst.y, srcSize, dstSize, dstSize)
}

@JvmOverloads
fun routeToObject(x: Int, y: Int, plane: Int, obj: SceneObject, maxTurns: Int = DEFAULT_MAX_TURNS, collision: CollisionStrategy = CollisionStrategies.NORMAL): Route =
    routeToObject(Tile.of(x, y, plane), obj, maxTurns, collision)

@JvmOverloads
@JvmName("routedDestination")
fun routedDestination(x: Int, y: Int, plane: Int, obj: SceneObject, maxTurns: Int = DEFAULT_MAX_TURNS, collision: CollisionStrategy = CollisionStrategies.NORMAL): Tile? =
    routedDestination(Tile.of(x, y, plane), obj, maxTurns, collision)

@JvmOverloads
fun routeToTile(fromX: Int, fromY: Int, plane: Int, toX: Int, toY: Int, srcSize: Int = DEFAULT_SRC_SIZE, maxTurns: Int = DEFAULT_MAX_TURNS, moveNear: Boolean = DEFAULT_MOVE_NEAR): Route =
    routeToTile(Tile.of(fromX, fromY, plane), Tile.of(toX, toY, plane), srcSize, maxTurns, moveNear)

@JvmOverloads
fun routeToNPC(x: Int, y: Int, plane: Int, npc: NPC, maxTurns: Int = DEFAULT_MAX_TURNS): Route =
    routeToNPC(Tile.of(x, y, plane), npc, maxTurns)

fun hasLineOfSight(srcX: Int, srcY: Int, plane: Int, srcSize: Int, dstX: Int, dstY: Int, dstSize: Int): Boolean =
    hasLineOfSight(Tile.of(srcX, srcY, plane), srcSize, Tile.of(dstX, dstY, plane), dstSize)

/** The reachable tile nearest by walking that lies outside every danger zone, preferring tiles near [targetArea]. */
fun findClosestSafeTile(
    srcX: Int,
    srcY: Int,
    z: Int,
    dangerZones: List<DangerZone>,
    targetArea: TileArea,
    maxRadius: Int = DEFAULT_SAFE_RADIUS,
    srcSize: Int = DEFAULT_SRC_SIZE,
    collision: CollisionStrategy = CollisionStrategies.NORMAL,
): Tile? = SafeTileSearch(WorldCollision.allFlags).find(srcX, srcY, z, dangerZones, targetArea, srcSize, maxRadius, collision)

internal fun getZoneIndex(x: Int, y: Int, z: Int): Int = (y shr 3) or ((x shr 3) shl 11) or (z shl 22)

internal fun getIndexInZone(x: Int, y: Int): Int = (x and 7) or ((y and 7) shl 3)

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

private fun worldPathFinder(moveNear: Boolean): PathFinder =
    PathFinder(flags = WorldCollision.allFlags, useRouteBlockerFlags = true, moveNear = moveNear)

private class DangerCircle(val centerX: Int, val centerY: Int, val radius: Int)

private class TargetRect(private val x: Int, private val y: Int, sizeX: Int, sizeY: Int) {
    private val lastX = x + sizeX - 1
    private val lastY = y + sizeY - 1

    fun distanceSquared(tileX: Int, tileY: Int): Int {
        val dx = gap(tileX, x, lastX)
        val dy = gap(tileY, y, lastY)
        return dx * dx + dy * dy
    }

    private fun gap(value: Int, low: Int, high: Int): Int = when {
        value < low -> low - value
        value > high -> value - high
        else -> 0
    }
}

/** Finds the reachable tile nearest by walking that lies outside every danger zone, preferring tiles near the target. */
class SafeTileSearch(private val flags: Array<IntArray?>) {

    fun find(
        srcX: Int,
        srcY: Int,
        z: Int,
        dangerZones: List<DangerZone>,
        targetArea: TileArea,
        srcSize: Int,
        maxRadius: Int,
        collision: CollisionStrategy,
    ): Tile? {
        val target = TargetRect(targetArea.tile.x, targetArea.tile.y, targetArea.sizeX, targetArea.sizeY)
        val zones = dangerZones.map { DangerCircle(it.center.x, it.center.y, it.radius) }
        return Search(srcX, srcY, z, srcSize, maxRadius, collision, StepValidator(flags)).run(zones, target)
    }

    /**
     * Breadth-first over a 128-tile window centred on the source, eight-way with size-1 steps; diagonals cost one step.
     * Score is ten times `steps + 0.1 * distance²` so ties compare exactly.
     */
    private class Search(
        private val srcX: Int,
        private val srcY: Int,
        private val plane: Int,
        srcSize: Int,
        private val maxRadius: Int,
        private val collision: CollisionStrategy,
        private val steps: StepValidator,
    ) {
        private val baseX = srcX - SEARCH_WINDOW / 2
        private val baseY = srcY - SEARCH_WINDOW / 2
        private val lastLocal = SEARCH_WINDOW - srcSize
        private val dangerous = BooleanArray(SEARCH_WINDOW * SEARCH_WINDOW)
        private val discovered = BooleanArray(SEARCH_WINDOW * SEARCH_WINDOW)
        private val depth = IntArray(SEARCH_WINDOW * SEARCH_WINDOW)
        private val queue = IntArray(QUEUE_CAPACITY)
        private var head = 0
        private var tail = 0

        fun run(zones: List<DangerCircle>, target: TargetRect): Tile? {
            zones.forEach(::markDanger)
            val source = cell(SEARCH_WINDOW / 2, SEARCH_WINDOW / 2)
            discovered[source] = true
            enqueue(source)
            var best = -1
            var bestScore = Int.MAX_VALUE
            while (head != tail) {
                val current = dequeue()
                val x = baseX + current / SEARCH_WINDOW
                val y = baseY + current % SEARCH_WINDOW
                if (maxOf(abs(x - srcX), abs(y - srcY)) > maxRadius) continue
                if (!dangerous[current]) {
                    val distanceSquared = target.distanceSquared(x, y)
                    val score = depth[current] * 10 + distanceSquared
                    if (score < bestScore) {
                        best = current
                        bestScore = score
                        if (depth[current] <= CLOSE_ENOUGH_STEPS && distanceSquared <= CLOSE_ENOUGH_DISTANCE_SQUARED) break
                    }
                }
                expand(current, x, y)
            }
            return if (best == -1) null else Tile(baseX + best / SEARCH_WINDOW, baseY + best % SEARCH_WINDOW, plane)
        }

        private fun expand(current: Int, x: Int, y: Int) {
            for (direction in Steps.SERVER_ORDER) {
                val dx = direction.delta.x
                val dy = direction.delta.y
                val localX = x + dx - baseX
                val localY = y + dy - baseY
                if (localX !in 0..lastLocal || localY !in 0..lastLocal) continue
                val next = cell(localX, localY)
                if (discovered[next]) continue
                if (!steps.canTravel(plane, x, y, dx, dy, extraFlag = 0, collision = collision)) continue
                discovered[next] = true
                depth[next] = depth[current] + 1
                enqueue(next)
            }
        }

        private fun markDanger(zone: DangerCircle) {
            val radiusSquared = zone.radius * zone.radius
            val fromX = maxOf(zone.centerX - zone.radius - baseX, 0)
            val toX = minOf(zone.centerX + zone.radius - baseX, SEARCH_WINDOW - 1)
            val fromY = maxOf(zone.centerY - zone.radius - baseY, 0)
            val toY = minOf(zone.centerY + zone.radius - baseY, SEARCH_WINDOW - 1)
            for (localX in fromX..toX) {
                for (localY in fromY..toY) {
                    val dx = baseX + localX - zone.centerX
                    val dy = baseY + localY - zone.centerY
                    if (dx * dx + dy * dy <= radiusSquared) dangerous[cell(localX, localY)] = true
                }
            }
        }

        private fun cell(localX: Int, localY: Int): Int = localX * SEARCH_WINDOW + localY

        private fun enqueue(cell: Int) {
            queue[tail] = cell
            tail = (tail + 1) and (QUEUE_CAPACITY - 1)
        }

        private fun dequeue(): Int {
            val cell = queue[head]
            head = (head + 1) and (QUEUE_CAPACITY - 1)
            return cell
        }
    }

    private companion object {
        const val QUEUE_CAPACITY = 4096
        const val CLOSE_ENOUGH_STEPS = 2
        const val CLOSE_ENOUGH_DISTANCE_SQUARED = 4
    }
}
