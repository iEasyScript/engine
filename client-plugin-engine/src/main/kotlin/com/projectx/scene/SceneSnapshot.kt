package com.projectx.scene

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.math.Vector3f
import com.projectx.game.nxt.MainState
import com.projectx.game.nxt.entity.SpotAnim
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.game.nxt.HeightMap
import com.projectx.script.api.getAllObjectsWithinRange
import com.projectx.script.api.groundItems
import com.projectx.script.api.localPlayer
import com.projectx.script.api.npcs
import world.gregs.voidps.type.Tile

/** Everything near the player, read live for the debug entity overlay and the hover inspector. */
object SceneSnapshot {
    private const val FINE_PER_TILE = 512
    private const val FINE_HALF_TILE = 256

    data class FineCoord(val x: Float, val y: Float, val z: Float)

    data class NpcView(
        val ptrAddr: Long,
        val serverIndex: Int,
        val id: Int,
        val typeId: Int,
        val name: String,
        val tileX: Int,
        val tileY: Int,
        val plane: Int,
        val fine: FineCoord,
        val currentHealth: Int,
        val maxHealth: Int,
        val animationId: Int,
        val hiddenMenuOpFlags: Int,
    )

    data class ObjectView(
        val ptrAddr: Long,
        val id: Int,
        val typeId: Int,
        val name: String,
        val shape: String,
        val tileX: Int,
        val tileY: Int,
        val plane: Int,
        val fine: FineCoord,
    )

    data class SimpleView(val ptrAddr: Long, val id: Int, val tileX: Int, val tileY: Int, val plane: Int, val fine: FineCoord)

    data class ItemView(val id: Int, val name: String, val amount: Int, val tileX: Int, val tileY: Int, val plane: Int, val fine: FineCoord)

    data class Scene(
        val playerTileX: Int,
        val playerTileY: Int,
        val playerPlane: Int,
        val npcs: List<NpcView>,
        val objects: List<ObjectView>,
        val spotAnims: List<SimpleView>,
        val projectiles: List<SimpleView>,
        val items: List<ItemView>,
    ) {
        companion object {
            val EMPTY = Scene(0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
    }

    fun collect(range: Int): Scene {
        if (Bootstrap.client.mainState != MainState.LOGGED_IN) return Scene.EMPTY
        val here = localPlayer.tile
        val near = { tile: Tile -> inRange(here, tile, range) }
        return Scene(
            playerTileX = here.x,
            playerTileY = here.y,
            playerPlane = here.plane,
            npcs = gather { npcViews(near, it) },
            objects = gather { objectViews(here, range, it) },
            spotAnims = gather { spotAnimViews(near, it) },
            projectiles = gather { projectileViews(near, it) },
            items = gather { itemViews(near, it) },
        )
    }

    internal fun inRange(player: Tile, tile: Tile, range: Int): Boolean = tile.plane == player.plane && player.getDistance(tile) <= range

    private inline fun <T> gather(fill: (MutableList<T>) -> Unit): List<T> {
        val views = ArrayList<T>()
        try {
            fill(views)
        } catch (_: Exception) {
        }
        return views
    }

    private fun npcViews(near: (Tile) -> Boolean, into: MutableList<NpcView>) {
        for ((index, npc) in npcs) {
            if (index <= 0 || !npc.exists() || !near(npc.tile)) continue
            into += npcView(npc)
        }
    }

    private fun npcView(npc: NPC): NpcView {
        val tile = npc.tile
        return NpcView(
            ptrAddr = npc.ptr.address(),
            serverIndex = npc.serverIndex,
            id = npc.id,
            typeId = npc.typeId,
            name = npc.name(),
            tileX = tile.x,
            tileY = tile.y,
            plane = tile.plane,
            fine = npc.graphNode.tileFine.toFine(),
            currentHealth = npc.currentHealth,
            maxHealth = npc.maxHealth,
            animationId = npc.animationId,
            hiddenMenuOpFlags = npc.hiddenMenuOpFlags,
        )
    }

    private fun objectViews(here: Tile, range: Int, into: MutableList<ObjectView>) {
        for (obj in getAllObjectsWithinRange(range)) {
            if (!inRange(here, obj.tile, range)) continue
            val name = obj.name()
            val node = obj.graphNode ?: continue
            if (name.isBlank()) continue
            val tile = obj.tile
            into += ObjectView(
                ptrAddr = obj.memPointer.address(),
                id = obj.id,
                typeId = obj.visibleTypeId,
                name = name,
                shape = obj.shape.name,
                tileX = tile.x,
                tileY = tile.y,
                plane = tile.plane,
                fine = node.tileFine.toFine(),
            )
        }
    }

    private fun spotAnimViews(near: (Tile) -> Boolean, into: MutableList<SimpleView>) {
        for (pointer in Bootstrap.client.spotAnimManager) {
            val anim = SpotAnim(pointer)
            val tile = anim.tile
            if (near(tile)) into += SimpleView(pointer.address(), anim.id, tile.x, tile.y, tile.plane, anim.graphNode.tileFine.toFine())
        }
    }

    private fun projectileViews(near: (Tile) -> Boolean, into: MutableList<SimpleView>) {
        for (projectile in Bootstrap.client.projectileList) {
            val tile = projectile.tile
            if (near(tile)) {
                into += SimpleView(projectile.ptr.address(), projectile.id, tile.x, tile.y, tile.plane, projectile.graphNode.tileFine.toFine())
            }
        }
    }

    private fun itemViews(near: (Tile) -> Boolean, into: MutableList<ItemView>) {
        for (item in groundItems) {
            val tile = item.tile
            if (near(tile)) into += ItemView(item.id, item.name, item.amount, tile.x, tile.y, tile.plane, groundFine(tile))
        }
    }

    internal fun groundFine(tile: Tile, heightOf: (Int, Int, Int) -> Int? = HeightMap::fineHeight): FineCoord {
        val fineX = tile.x * FINE_PER_TILE + FINE_HALF_TILE
        val fineY = tile.y * FINE_PER_TILE + FINE_HALF_TILE
        return FineCoord(fineX.toFloat(), fineY.toFloat(), (heightOf(tile.plane, fineX, fineY) ?: 0).toFloat())
    }

    private fun Vector3f.toFine() = FineCoord(x, y, z)
}
