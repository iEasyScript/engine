package com.projectx.mcp.tools

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.nxt.Client
import com.projectx.game.nxt.MainState
import com.projectx.util.FeatureIds
import io.modelcontextprotocol.kotlin.sdk.server.Server
import world.gregs.voidps.gameval.Gameval

object GameStateTools {
    internal val VIEWPORT_VARCS = listOf("x", "y", "width", "height").map { "toplevel_v2_visible_window_1_$it" }

    private val viewportIds = FeatureIds("GameStateTools") { VIEWPORT_VARCS.map { Gameval.requireId(Gameval.VAR_CLIENT, it) } }

    fun register(server: Server): Int {
        server.tool(
            "get_game_state",
            "Text overview that works at any main state: process base, main state, client cycle, local player identity and " +
                "position, viewport, NPC and player counts, and whether a projection matrix is available.",
        ) { MemoryTools.safeCall { gameState() } }
        return 1
    }

    private fun StringBuilder.section(label: String, read: () -> String) {
        val value = try {
            read()
        } catch (e: Exception) {
            "ERROR (${e.message})"
        }
        appendLine("$label: $value")
    }

    internal fun viewport(client: Client): List<Int> {
        val ids = viewportIds.get() ?: error("viewport client vars missing from gamevals")
        return ids.map { client.clientVarDomain.getVar(it) }
    }

    private fun gameState(): String {
        val client = Bootstrap.client
        return buildString {
            section("process_base") { hex(processBase()) }
            section("main_state") { client.mainState.let { "$it ${mainStateName(it)}" } }
            section("client_cycle") { client.clientCycle.toString() }
            section("player") { playerIdentity(client) }
            if (client.mainState == MainState.LOGGED_IN) {
                section("player_tile") { client.loggedInPlayer.self.tile.let { "(${it.x}, ${it.y}, ${it.plane})" } }
                section("player_world_fine") { client.loggedInPlayer.self.graphNode.tileFine.let { (x, y, z) -> "($x, $y, $z)" } }
            }
            section("viewport") { viewport(client).let { (x, y, width, height) -> "x=$x y=$y width=$width height=$height" } }
            section("projection_matrix") {
                client.sceneManager.currentWorld?.projectionMatrix?.let { "available (${it.size} elements)" } ?: "unavailable (no current world)"
            }
            section("npc_count") { client.npcManager.indices.count { it > 0 }.toString() }
            section("player_count") { client.playerManager.count { it.address() != 0L }.toString() }
        }.trimEnd()
    }

    private fun playerIdentity(client: Client): String {
        val player = client.loggedInPlayer
        val name = player.getPlayerName() ?: "(null)"
        return "name=$name server_index=${player.self.serverIndex} rights=${player.playerRights}"
    }
}
