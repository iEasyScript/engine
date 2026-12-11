package com.projectx.mcp.tools

import com.projectx.game.nxt.Client
import com.projectx.game.nxt.entity.player.Player
import com.projectx.script.api.healthCurrent
import com.projectx.script.api.healthMax
import com.projectx.script.api.prayerPoints
import com.projectx.script.api.varps
import com.projectx.util.FeatureIds
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.projectx.core.game.skill.Skill
import world.gregs.voidps.gameval.Gameval

object PlayerTools {
    private val runVar = FeatureIds("PlayerTools") { Gameval.requireId(Gameval.VAR_PLAYER, "option_run") }

    fun register(server: Server): Int {
        server.tool(
            "get_local_player",
            "Snapshot of the logged-in player: identity, tile, world-fine position, animation, movement, interaction, " +
                "target, prayer and health, with its entity address for raw memory work. Returns addr, addr_rel, " +
                "server_index, name, player_rights, tile, world_fine, animation_id, animation_name, is_moving, " +
                "is_interacting, interaction_sid, target_index, target_type, prayer_points, health_current, health_max; " +
                "verbose adds graph_node_addr, route_waypoint_manager_addr, hitmarks_and_headbars_addr, plane, size_tiles.",
            schema { prop("verbose", "boolean", "Include addresses of the player's sub-structures.") },
        ) { args -> safeJsonCall("get_local_player") { localPlayer(args, it) } }
        server.tool(
            "get_player_stats",
            "Current level, base level and XP of every skill (or one), with each stat entry's address. Returns " +
                "stat_table_addr, count and items {addr, addr_rel, skill, ordinal, current_level, real_level, xp}.",
            schema { prop("skill", "string", "One skill by name, e.g. ATTACK; omit for all.") },
        ) { args -> safeJsonCall("get_player_stats") { stats(args, it) } }
        server.tool(
            "get_player_position",
            "Light position snapshot of the local player: tile, world-fine position, map square, zone and hashes. Returns " +
                "addr, addr_rel, tile, world_fine, mapSquare_x, mapSquare_y, mapSquare_id, zone_x, zone_y, zone_id, " +
                "mapSquare_hash, tile_hash.",
        ) { safeJsonCall("get_player_position") { position() } }
        server.tool(
            "get_run_state",
            "Movement and routing state: run toggle, moving, route manager and interaction. Run energy is not reported. " +
                "Returns addr, addr_rel, is_running, is_moving, route_waypoint_manager_addr, interaction_sid.",
        ) { safeJsonCall("get_run_state") { runState(it) } }
        return 4
    }

    private fun self(client: Client): Player {
        val player = try {
            client.loggedInPlayer.self
        } catch (e: Exception) {
            throw EngineState("local player not available: ${e.message}")
        }
        if (player.ptr.address() == 0L) throw EngineState("local player entity pointer is NULL")
        return player
    }

    private fun JsonObjectBuilder.localPlayer(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val lp = client.loggedInPlayer
        val player = self(client)
        putAddr(player.ptr.address())
        tryPut(warnings, "server_index") { put("server_index", player.serverIndex) }
        tryPut(warnings, "name") { put("name", lp.getPlayerName()) }
        tryPut(warnings, "player_rights") { put("player_rights", lp.playerRights) }
        tryPut(warnings, "tile") { player.tile.let { putTile("tile", it.x, it.y, it.plane) } }
        tryPut(warnings, "world_fine") { putFine(player) }
        tryPut(warnings, "animation") {
            val animation = player.animationId
            put("animation_id", animation)
            put("animation_name", Gameval.seq(animation) ?: "")
        }
        tryPut(warnings, "is_moving") { put("is_moving", player.isMoving) }
        tryPut(warnings, "interaction") {
            val sid = player.interactionSid
            put("is_interacting", sid != -1)
            put("interaction_sid", sid)
        }
        tryPut(warnings, "target") {
            put("target_index", lp.targetIndex)
            put("target_type", lp.targetType.name)
        }
        tryPut(warnings, "prayer/health") {
            put("prayer_points", prayerPoints)
            put("health_current", healthCurrent)
            put("health_max", healthMax)
        }
        if (args.bool("verbose") != true) return
        tryPut(warnings, "graph_node_addr") { putPtrField("graph_node", player.graphNode.ptr.address()) }
        tryPut(warnings, "route_waypoint_manager_addr") { putPtrField("route_waypoint_manager", player.routeWaypointManager.address()) }
        tryPut(warnings, "hitmarks_and_headbars_addr") { putPtrField("hitmarks_and_headbars", player.hitmarksAndHeadbars?.ptr?.address() ?: 0L) }
        tryPut(warnings, "plane") { put("plane", player.plane) }
        tryPut(warnings, "size_tiles") { put("size_tiles", player.size) }
    }

    private fun JsonObjectBuilder.putFine(player: Player) {
        val fine = player.graphNode.tileFine
        putJsonObject("world_fine") {
            put("x", fine.x)
            put("y", fine.y)
            put("z", fine.z)
        }
    }

    private fun JsonObjectBuilder.stats(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val wanted = args.str("skill")?.let { name ->
            val upper = name.trim().uppercase()
            Skill.entries.firstOrNull { it.name == upper }
                ?: throw BadRequest("unknown skill '$name'; one of ${Skill.entries.joinToString(", ") { it.name }}")
        }
        val skills = wanted?.let(::listOf) ?: Skill.entries
        val table = client.mainLogicManager.statTable
        put("stat_table_addr", fmtAddr(table.ptr.address()))
        val rows = skills.mapNotNull { skill ->
            try {
                val stat = table[skill]
                buildJsonObject {
                    putAddr(stat.ptr.address())
                    put("skill", skill.name)
                    put("ordinal", skill.ordinal)
                    put("current_level", stat.currentLevel)
                    put("real_level", stat.realLevel)
                    put("xp", stat.xp)
                }
            } catch (e: Exception) {
                warnings.add("${skill.name}: ${e.message}")
                null
            }
        }
        put("count", skills.size)
        putRows("items", rows)
    }

    private fun JsonObjectBuilder.position() {
        val player = self(requireLoggedIn())
        val tile = player.tile
        putAddr(player.ptr.address())
        putTile("tile", tile.x, tile.y, tile.plane)
        putFine(player)
        put("mapSquare_x", tile.mapSquareX)
        put("mapSquare_y", tile.mapSquareY)
        put("mapSquare_id", tile.mapSquareId)
        put("zone_x", tile.zoneX)
        put("zone_y", tile.zoneY)
        put("zone_id", tile.zoneId)
        put("mapSquare_hash", tile.mapSquareHash)
        put("tile_hash", tile.tileHash)
    }

    private fun JsonObjectBuilder.runState(warnings: WarningCollector) {
        val player = self(requireLoggedIn())
        putAddr(player.ptr.address())
        val id = runVar.get()
        if (id == null) {
            warnings.add("var_player option_run is not in the gamevals; is_running unknown")
        } else {
            tryPut(warnings, "is_running") { put("is_running", varps.getVar(id) == 1) }
        }
        tryPut(warnings, "is_moving") { put("is_moving", player.isMoving) }
        tryPut(warnings, "route_waypoint_manager_addr") { putPtrField("route_waypoint_manager", player.routeWaypointManager.address()) }
        tryPut(warnings, "interaction_sid") { put("interaction_sid", player.interactionSid) }
    }
}
