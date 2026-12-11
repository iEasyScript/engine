package com.projectx.mcp.tools

import com.projectx.game.nxt.Client
import com.projectx.game.nxt.ItemStackNode
import com.projectx.game.nxt.entity.SpotAnim
import com.projectx.game.nxt.entity.location.SceneObject
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.game.nxt.entity.player.Player
import com.projectx.game.spotAnimName
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.gameval.Gameval
import world.gregs.voidps.type.Tile

object WorldTools {
    private const val DEFAULT_SCAN_RANGE = 20
    private const val ANY_ANIMATION = -2

    internal class Entry<T>(val value: T, val addr: Long, val tile: Tile, val id: Int, val name: String?)

    internal data class Page<T>(val items: List<T>, val truncated: Boolean)

    fun register(server: Server): Int {
        server.tool(
            "list_npcs",
            "Lists loaded NPCs with addresses and identifying fields; the starting point for \"what NPCs are near me\". " +
                "Returns count, total (existing NPCs before filtering), truncated and items {addr, addr_rel, server_index, id, " +
                "type_id, name, tile, animation_id, animation_name, current_hp, max_hp, is_moving, is_interacting, " +
                "interaction_sid}; verbose adds is_combat_target, graph_node_addr, hidden_menuop_flags, render_anim, render_anim_name.",
            listSchema {
                prop("animation_id", "integer", "Exact current animation; -2 means any animation other than -1.")
                prop("is_moving", "boolean", "Only moving (true) or still (false) NPCs.")
                prop("is_interacting", "boolean", "Only NPCs interacting with something (true) or not (false).")
                prop("interaction_sid", "integer", "Only NPCs interacting with this server index, e.g. yours to find who targets you.")
                prop("hp_min", "integer", "Current health at least this.")
                prop("hp_max", "integer", "Current health at most this.")
                prop("hp_below_pct", "integer", "Current health below this percentage of max (NPCs without max health excluded).")
                prop("combat_target", "boolean", "Only the local player's current combat target.")
            },
        ) { args -> safeJsonCall("list_npcs") { listNpcs(args, it) } }
        server.tool(
            "list_players",
            "Lists loaded players, the local player included. Returns count, total, truncated and items {addr, addr_rel, " +
                "server_index, name, tile, animation_id, animation_name, is_moving, is_interacting, interaction_sid}; " +
                "verbose adds graph_node_addr, headbars_count. Sort id falls back to addr.",
            listSchema(),
        ) { args -> safeJsonCall("list_players") { listPlayers(args, it) } }
        server.tool(
            "list_ground_items",
            "Lists ground item stacks; each holds one or more items. id and name match any item of a stack. Returns count, " +
                "total, truncated and items {node_addr, stack_addr, tile, items {item_id, item_name, amount, name}}.",
            listSchema(),
        ) { args -> safeJsonCall("list_ground_items") { listGroundItems(args, it) } }
        server.tool(
            "list_locations",
            "Lists scenery objects (locs) of the loaded scene near the player; hidden or replaced loc sections are already " +
                "left out. within_tiles also sets the scan range (default $DEFAULT_SCAN_RANGE). Returns scan_range, count, " +
                "total, truncated and items {addr, addr_rel, id, name_gameval, type_id, type_name, name, tile, shape, rotation}; " +
                "verbose adds graph_node_addr.",
            listSchema(),
        ) { args -> safeJsonCall("list_locations") { listLocations(args, it) } }
        server.tool(
            "list_projectiles",
            "Lists active projectiles. Returns count, total, truncated and items {addr, addr_rel, id, spotanim_name, " +
                "locked_to_server_index, tile}.",
            listSchema(),
        ) { args -> safeJsonCall("list_projectiles") { listProjectiles(args, it) } }
        server.tool(
            "list_spot_anims",
            "Lists active spot animations (graphics on tiles, NPCs and players). Returns count, total, truncated and items " +
                "{addr, addr_rel, id, spotanim_name, tile, created_clientcycle, cycles_alive}.",
            listSchema(),
        ) { args -> safeJsonCall("list_spot_anims") { listSpotAnims(args, it) } }
        return 6
    }

    internal fun passesSpatial(filters: ListFilters, tile: Tile, player: Tile?): Boolean {
        if (filters.plane != null && filters.plane != tile.plane) return false
        if (player == null) return true
        if (filters.withinZone) return tile.plane == player.plane && tile.zoneX == player.zoneX && tile.zoneY == player.zoneY
        val radius = filters.withinTiles ?: return true
        return tile.plane == player.plane && tile.withinDistance(player, radius)
    }

    internal fun <T> page(entries: List<Entry<T>>, filters: ListFilters, player: Tile?): Page<Entry<T>> {
        val sorted = when (filters.sort) {
            "distance" -> if (player == null) entries else entries.sortedBy { it.tile.getDistance(player) }
            "id" -> entries.sortedBy { it.id }
            "name" -> entries.sortedBy { it.name.orEmpty().lowercase() }
            else -> entries.sortedBy { it.addr }
        }
        val items = sorted.drop(filters.offset).take(filters.limit)
        return Page(items, filters.offset + items.size < sorted.size)
    }

    private fun playerTile(client: Client): Tile? = try {
        client.loggedInPlayer.self.tile
    } catch (_: Exception) {
        null
    }

    private inline fun <T> collect(source: Iterable<T>, kind: String, warnings: WarningCollector, entry: (T) -> Entry<T>?): List<Entry<T>> =
        source.mapNotNull {
            try {
                entry(it)
            } catch (e: Exception) {
                warnings.add("$kind skip: ${e.message}")
                null
            }
        }

    private fun <T> JsonObjectBuilder.emitPage(
        all: List<Entry<T>>,
        total: Int,
        filters: ListFilters,
        player: Tile?,
        warnings: WarningCollector,
        row: JsonObjectBuilder.(Entry<T>) -> Unit,
    ) {
        val kept = all.filter { passesSpatial(filters, it.tile, player) }
        val result = page(kept, filters, player)
        val rows = result.items.map { entry -> project(buildJsonObject { tryPut(warnings, "row ${hex(entry.addr)}") { row(entry) } }, filters) }
        put("count", rows.size)
        put("total", total)
        put("truncated", result.truncated)
        putRows("items", rows)
    }

    private fun project(row: JsonObject, filters: ListFilters): JsonObject {
        val keep = filters.fields ?: return row
        return JsonObject(row.filterKeys { it in keep })
    }

    private fun JsonObjectBuilder.putEntityTile(tile: Tile) = putTile("tile", tile.x, tile.y, tile.plane)

    private fun JsonObjectBuilder.listNpcs(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val filters = parseListFilters(args)
        val player = playerTile(client)
        val lp = client.loggedInPlayer
        val targetIndex = runCatching { lp.targetIndex }.getOrDefault(-1)
        val existing = client.npcManager.indices.mapNotNull { index -> npcAt(client, index) }
        val extra = NpcFilters(args, targetIndex)
        val entries = collect(existing, "npc", warnings) { npc ->
            val typeId = npc.typeId
            val matchId = if (typeId == -1) npc.id else typeId
            val name = npc.name()
            if (filters.id != null && filters.id != matchId) return@collect null
            if (!filters.matchesName(name)) return@collect null
            if (!extra.accepts(npc)) return@collect null
            Entry(npc, npc.ptr.address(), npc.tile, npc.id, name)
        }
        emitPage(entries, existing.size, filters, player, warnings) { entry ->
            val npc = entry.value
            putAddr(entry.addr)
            put("server_index", npc.serverIndex)
            put("id", npc.id)
            put("type_id", npc.typeId)
            put("name", entry.name)
            putEntityTile(entry.tile)
            val animation = npc.animationId
            put("animation_id", animation)
            put("animation_name", Gameval.seq(animation) ?: "")
            put("current_hp", npc.currentHealth)
            put("max_hp", npc.maxHealth)
            put("is_moving", npc.isMoving)
            put("is_interacting", npc.isInteracting)
            put("interaction_sid", npc.interactionSid)
            if (filters.verbose) {
                put("is_combat_target", npc.serverIndex == targetIndex)
                putPtrField("graph_node", npc.graphNode.ptr.address())
                put("hidden_menuop_flags", npc.hiddenMenuOpFlags)
                val renderAnim = npc.renderAnim
                put("render_anim", renderAnim)
                put("render_anim_name", Gameval.seq(renderAnim) ?: "")
            }
        }
    }

    private fun npcAt(client: Client, index: Int): NPC? {
        if (index <= 0) return null
        val pointer = client.npcManager[index] ?: return null
        if (pointer.address() == 0L) return null
        return NPC(pointer).takeIf { it.exists() }
    }

    private class NpcFilters(args: JsonObject?, private val targetIndex: Int) {
        private val animation = args.int("animation_id")
        private val moving = args.bool("is_moving")
        private val interacting = args.bool("is_interacting")
        private val interactionSid = args.int("interaction_sid")
        private val hpMin = args.int("hp_min")
        private val hpMax = args.int("hp_max")
        private val hpBelowPct = args.int("hp_below_pct")
        private val combatTarget = args.bool("combat_target") == true

        fun accepts(npc: NPC): Boolean =
            check(animation) { wanted -> npc.animationId.let { if (wanted == ANY_ANIMATION) it != -1 else it == wanted } } &&
                check(moving) { npc.isMoving == it } &&
                check(interacting) { npc.isInteracting == it } &&
                check(interactionSid) { npc.interactionSid == it } &&
                check(hpMin) { npc.currentHealth >= it } &&
                check(hpMax) { npc.currentHealth <= it } &&
                check(hpBelowPct) { pct -> npc.maxHealth > 0 && npc.currentHealth * 100L < npc.maxHealth.toLong() * pct } &&
                (!combatTarget || npc.serverIndex == targetIndex)

        private inline fun <T> check(wanted: T?, test: (T) -> Boolean): Boolean = wanted == null || try {
            test(wanted)
        } catch (_: Exception) {
            false
        }
    }

    private fun JsonObjectBuilder.listPlayers(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val filters = parseListFilters(args)
        val player = playerTile(client)
        val all = client.playerManager.filter { it.address() != 0L }.map(::Player)
        val entries = collect(all, "player", warnings) { other ->
            val name = other.name
            if (!filters.matchesName(name)) return@collect null
            Entry(other, other.ptr.address(), other.tile, other.serverIndex, name)
        }
        val byAddressForId = if (filters.sort == "id") filters.copy(sort = "addr") else filters
        emitPage(entries, all.size, byAddressForId, player, warnings) { entry ->
            val other = entry.value
            putAddr(entry.addr)
            put("server_index", other.serverIndex)
            put("name", entry.name)
            putEntityTile(entry.tile)
            val animation = other.animationId
            put("animation_id", animation)
            put("animation_name", Gameval.seq(animation) ?: "")
            put("is_moving", other.isMoving)
            put("is_interacting", other.interactionSid != -1)
            put("interaction_sid", other.interactionSid)
            if (filters.verbose) {
                putPtrField("graph_node", other.graphNode.ptr.address())
                put("headbars_count", other.hitmarksAndHeadbars?.headbars?.size ?: 0)
            }
        }
    }

    private fun JsonObjectBuilder.listGroundItems(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val filters = parseListFilters(args)
        val player = playerTile(client)
        val nodes = client.itemStackList.toList()
        val entries = collect(nodes.map(::ItemStackNode), "ground item", warnings) { node ->
            val items = node.itemStack.groundItems
            if (filters.id != null && items.none { it.id == filters.id }) return@collect null
            if (filters.name != null && items.none { filters.matchesName(cacheName(it.id)) }) return@collect null
            Entry(node, node.ptr.address(), node.tile, items.firstOrNull()?.id ?: -1, items.firstOrNull()?.let { cacheName(it.id) })
        }
        val byAddress = if (filters.sort == "distance") filters else filters.copy(sort = "addr")
        emitPage(entries, nodes.size, byAddress, player, warnings) { entry ->
            val stack = entry.value.itemStack
            putPtrField("node", entry.addr)
            putPtrField("stack", stack.ptr.address())
            putEntityTile(entry.tile)
            putRows("items", stack.groundItems.map { item ->
                buildJsonObject {
                    put("item_id", item.id)
                    put("item_name", Gameval.obj(item.id) ?: "")
                    put("amount", item.amount)
                    cacheName(item.id)?.let { put("name", it) }
                }
            })
        }
    }

    private fun cacheName(id: Int): String? = try {
        Cache.obj(id)?.name
    } catch (_: Exception) {
        null
    }

    private fun JsonObjectBuilder.listLocations(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val filters = parseListFilters(args)
        val player = playerTile(client) ?: throw EngineState("no local player tile")
        val range = filters.withinTiles ?: DEFAULT_SCAN_RANGE
        val scanned = try {
            client.sceneManager.getAllObjectsWithinRange(player, range)
        } catch (e: Exception) {
            throw EngineState("scene scan failed: ${e.message}")
        }
        val entries = collect(scanned, "loc", warnings) { loc ->
            val name = loc.name()
            if (filters.id != null && filters.id != loc.visibleTypeId && filters.id != loc.id) return@collect null
            if (!filters.matchesName(name)) return@collect null
            Entry(loc, loc.memPointer.address(), loc.tile, loc.id, name)
        }
        put("scan_range", range)
        emitPage(entries, scanned.size, filters, player, warnings) { entry -> putLocation(entry.value, filters.verbose) }
    }

    private fun JsonObjectBuilder.putLocation(loc: SceneObject, verbose: Boolean) {
        putAddr(loc.memPointer.address())
        put("id", loc.id)
        put("name_gameval", Gameval.loc(loc.id) ?: "")
        val typeId = loc.visibleTypeId
        put("type_id", typeId)
        put("type_name", Gameval.loc(typeId) ?: "")
        put("name", loc.name())
        putEntityTile(loc.tile)
        put("shape", loc.shape.name)
        put("rotation", loc.rotation.toInt())
        if (verbose) put("graph_node_addr", fmtAddr(loc.graphNode?.ptr?.address() ?: 0L))
    }

    private fun JsonObjectBuilder.listProjectiles(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val filters = parseListFilters(args)
        val player = playerTile(client)
        val all = client.projectileList.toList()
        val entries = collect(all, "projectile", warnings) { projectile ->
            if (filters.id != null && filters.id != projectile.id) return@collect null
            Entry(projectile, projectile.ptr.address(), projectile.tile, projectile.id, null)
        }
        emitPage(entries, all.size, filters.withoutNameSort(), player, warnings) { entry ->
            val projectile = entry.value
            putAddr(entry.addr)
            put("id", projectile.id)
            put("spotanim_name", spotAnimName(projectile.id) ?: "")
            put("locked_to_server_index", projectile.lockedToServerIndex)
            putEntityTile(entry.tile)
        }
    }

    private fun JsonObjectBuilder.listSpotAnims(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val filters = parseListFilters(args)
        val player = playerTile(client)
        val cycle = client.clientCycle
        val all = client.spotAnimManager.map(::SpotAnim)
        val entries = collect(all, "spot anim", warnings) { anim ->
            if (filters.id != null && filters.id != anim.id) return@collect null
            Entry(anim, anim.ptr.address(), anim.tile, anim.id, null)
        }
        emitPage(entries, all.size, filters.withoutNameSort(), player, warnings) { entry ->
            val anim = entry.value
            putAddr(entry.addr)
            put("id", anim.id)
            put("spotanim_name", spotAnimName(anim.id) ?: "")
            putEntityTile(entry.tile)
            val created = anim.createdClientcycle
            put("created_clientcycle", created)
            put("cycles_alive", cycle - created)
        }
    }

    private fun ListFilters.withoutNameSort(): ListFilters = if (sort == "name") copy(sort = "addr") else this
}
