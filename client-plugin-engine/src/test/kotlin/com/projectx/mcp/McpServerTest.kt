package com.projectx.mcp

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class McpServerTest {
    private val catalogue = setOf(
        "read_memory", "read_struct_field", "deref_pointer", "dump_matrix", "eval_projection", "get_entity_info",
        "read_mesh_data", "get_game_state", "packetlog_find", "packetlog_window", "packetlog_fields", "validate_memory",
        "get_local_player", "get_player_position", "get_player_stats", "get_run_state", "list_npcs", "list_players",
        "list_ground_items", "list_locations", "list_projectiles", "list_spot_anims", "list_open_interfaces",
        "get_interface_tree", "get_interface_component", "find_components", "diff_open_interfaces", "get_varp",
        "get_varbit", "get_var_client", "list_varps", "list_varbits_for_varp", "get_inventory", "list_inventories",
        "get_equipment", "get_obj_var", "get_grand_exchange", "get_content_type", "list_content_type", "get_cs2_script",
        "search_cs2_scripts", "get_cs2_opcode_info", "find_cs2_callers", "cs2_executor_status", "cs2_trace", "walk_to",
        "find_closest_npc", "interact_npc", "find_closest_object", "interact_object", "interact_ground_item",
        "click_component", "continue_dialogue", "key_press", "type_text", "execute_cs2_script",
        "wait_for_interface_open", "wait_for_varbit_change", "scan_memory_region", "scan_for_value", "xref_pointer_to",
        "dump_struct_at", "compare_memory", "list_scripts", "reload_scripts", "start_script", "stop_script",
        "restart_script", "read_logs",
    )

    @AfterTest
    fun shutDown() {
        McpServer.stop()
    }

    private fun portFree(): Boolean = try {
        ServerSocket().use { it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), McpServer.PORT)) }
        true
    } catch (_: Exception) {
        false
    }

    @Test
    fun `the registered tools are exactly the catalogue`() {
        val names = McpServer.buildServer().tools.keys
        assertEquals(69, catalogue.size)
        assertEquals(catalogue, names)
    }

    @Test
    fun `write tools are marked as writes`() {
        val writes = setOf(
            "walk_to", "interact_npc", "interact_object", "interact_ground_item", "click_component", "continue_dialogue",
            "key_press", "type_text", "execute_cs2_script", "start_script", "stop_script", "restart_script",
        )
        val tools = McpServer.buildServer().tools
        for (name in writes) assertTrue(tools.getValue(name).tool.description!!.startsWith("[WRITE]"), name)
    }

    @Test
    fun `a port held by another client leaves the server in error until stopped`() {
        assumeTrue(portFree(), "port ${McpServer.PORT} is in use on this machine")
        ServerSocket().use { holder ->
            holder.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), McpServer.PORT))
            assertTrue(McpServer.start().isFailure)
            val state = assertIs<McpServer.State.Error>(McpServer.state)
            assertEquals("port 7882 in use by another client", state.message)
        }
        assertTrue(McpServer.stop().isSuccess)
        assertEquals(McpServer.State.Disabled, McpServer.state)
    }

    @Test
    fun `starting twice is harmless and stopping frees the port`() {
        assumeTrue(portFree(), "port ${McpServer.PORT} is in use on this machine")
        assertTrue(McpServer.start().isSuccess)
        assertTrue(McpServer.start().isSuccess)
        val listening = assertIs<McpServer.State.Listening>(McpServer.state)
        assertEquals(McpServer.PORT, listening.port)
        assertEquals(McpServer.buildServer().tools.size, listening.toolCount)
        assertTrue(McpServer.stop().isSuccess)
        assertEquals(McpServer.State.Disabled, McpServer.state)
        assertTrue(portFree())
    }

    @Test
    fun `states read as the overlay shows them`() {
        assertEquals("Disabled", McpServer.State.Disabled.toString())
        assertEquals("Starting...", McpServer.State.Starting.toString())
        assertEquals("Stopping...", McpServer.State.Stopping.toString())
        assertEquals("Listening on 127.0.0.1:7882 (69 tools)", McpServer.State.Listening(7882, 69).toString())
        assertEquals("Error: boom", McpServer.State.Error("boom").toString())
    }
}
