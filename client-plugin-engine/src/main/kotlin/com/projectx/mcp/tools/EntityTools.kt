package com.projectx.mcp.tools

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.nxt.OEntity
import com.projectx.game.nxt.OMeshComponent
import com.projectx.game.nxt.OMeshData
import com.projectx.game.nxt.ORenderModel
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.game.nxt.extent
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import world.gregs.voidps.gameval.Gameval
import java.lang.foreign.ValueLayout
import java.util.Locale

object EntityTools {
    private const val DEFAULT_MAX_VERTICES = 5
    private const val MAX_MESHES = 32
    private const val MAX_INDEX_COUNT = 1000
    private const val POINTER_BYTES = Long.SIZE_BYTES.toLong()
    private const val INDEX_BYTES = Short.SIZE_BYTES.toLong()
    private const val SKINNED_VERTEX_BYTES = 8L
    private const val FLOAT_VERTEX_BYTES = 16L

    fun register(server: Server): Int {
        server.tool(
            "get_entity_info",
            "Diagnostic text dump of one NPC found by server_index (wins) or a case-insensitive name substring: address, ids, " +
                "tile, world-fine position, graph-node flags and bounds, pick and screen data, render-model pointer, animation, health.",
            schema {
                prop("server_index", "integer", "Exact NPC server index.")
                prop("name", "string", "Case-insensitive substring of the NPC name.")
            },
        ) { args -> MemoryTools.safeCall { entityInfo(args) } }
        server.tool(
            "read_mesh_data",
            "Text dump of an NPC's mesh projection inputs: render model, world transform, mesh components, vertex data " +
                "(skinned or float) and index buffers. Stops with a note at the first NULL pointer in the chain.",
            schema {
                prop("server_index", "integer", "Exact NPC server index.")
                prop("name", "string", "Case-insensitive substring of the NPC name.")
                prop("max_vertices", "integer", "Vertices printed per mesh, default $DEFAULT_MAX_VERTICES.")
            },
        ) { args -> MemoryTools.safeCall { meshData(args) } }
        return 2
    }

    private sealed interface Lookup {
        class Found(val npc: NPC) : Lookup
        class Missing(val text: String) : Lookup
    }

    private fun findNpc(args: JsonObject?): Lookup {
        val serverIndex = args.int("server_index")
        val name = args.nonBlank("name")
        if (serverIndex == null && name == null) throw BadRequest("give server_index or name")
        val manager = Bootstrap.client.npcManager
        val npc = manager.indices.asSequence()
            .filter { it > 0 }
            .mapNotNull { index -> manager[index]?.takeIf { it.address() != 0L }?.let(::NPC) }
            .filter { it.exists() }
            .firstOrNull { npc -> if (serverIndex != null) npc.serverIndex == serverIndex else npc.name().contains(name!!, ignoreCase = true) }
        return npc?.let(Lookup::Found) ?: Lookup.Missing("NPC not found (server_index=$serverIndex, name=$name)")
    }

    private fun StringBuilder.section(label: String, read: () -> String) {
        val value = try {
            read()
        } catch (e: Exception) {
            "ERROR (${e.message})"
        }
        appendLine("$label: $value")
    }

    private fun pointerAt(address: Long): Long = MemoryTools.copy(address, POINTER_BYTES).get(ValueLayout.JAVA_LONG_UNALIGNED, 0)

    private fun pointerText(pointer: Long): String = if (pointer == 0L) "NULL" else hex(pointer)

    private fun entityInfo(args: JsonObject?): String {
        val npc = when (val lookup = findNpc(args)) {
            is Lookup.Missing -> return lookup.text
            is Lookup.Found -> lookup.npc
        }
        val address = npc.ptr.address()
        return buildString {
            appendLine("NPC at ${hex(address)}")
            section("server_index") { npc.serverIndex.toString() }
            section("name") { npc.name() }
            section("id") { Gameval.npcLabel(npc.id) }
            section("type_id") { Gameval.npcLabel(npc.typeId) }
            section("tile") { npc.tile.let { "(${it.x}, ${it.y}, ${it.plane})" } }
            section("world_fine") { npc.graphNode.tileFine.let { (x, y, z) -> "($x, $y, $z)" } }
            section("graph_node_flags") { hex(npc.graphNode.flags.toLong() and 0xFFFFFFFFL) }
            section("bounds") { boundsText(npc) }
            section("pick_type") { npc.pickType.toString() }
            section("screen_center") { "(${npc.screenCenterX}, ${npc.screenCenterY})" }
            section("point_radius") { npc.pointRadius.toString() }
            section("render_model") { pointerText(pointerAt(address + OEntity.RENDER_MODEL)) }
            section("animation_id") { Gameval.seqLabel(npc.animationId) }
            section("animation") { npc.animation?.let { "id ${it.id}, frame ${it.currentFrame}" } ?: "none" }
            section("health") { "${npc.currentHealth}/${npc.maxHealth}" }
        }.trimEnd()
    }

    private fun boundsText(npc: NPC): String {
        val node = npc.graphNode
        if (!node.hasBounds) return "no bounds"
        val (minX, minY, minZ) = node.boundsMin
        val (maxX, maxY, maxZ) = node.boundsMax
        return "min ($minX, $minY, $minZ) max ($maxX, $maxY, $maxZ)"
    }

    private class MeshDump(val maxVertices: Int) {
        val out = StringBuilder()

        fun line(text: String) {
            out.appendLine(text)
        }
    }

    private fun meshData(args: JsonObject?): String {
        val npc = when (val lookup = findNpc(args)) {
            is Lookup.Missing -> return lookup.text
            is Lookup.Found -> lookup.npc
        }
        val dump = MeshDump((args.int("max_vertices") ?: DEFAULT_MAX_VERTICES).coerceAtLeast(0))
        dump.renderModel(npc.ptr.address())
        return dump.out.toString().trimEnd()
    }

    private fun MeshDump.renderModel(entity: Long) {
        line("entity: ${hex(entity)}")
        val model = pointerAt(entity + OEntity.RENDER_MODEL)
        line("render_model: ${pointerText(model)}")
        if (model == 0L) return line("no render model; stopping")
        MemoryTools.validateAddress(model, ORenderModel.extent)
        line("world_transform:")
        line(MemoryTools.matrixText(MemoryTools.readMatrix(model + ORenderModel.WORLD_TRANSFORM)))
        val components = pointerAt(model + ORenderModel.MESH_COMPONENTS)
        line("mesh_components: ${pointerText(components)}")
        if (components == 0L) return line("no mesh components; stopping")
        val container = pointerAt(components)
        line("container: ${pointerText(container)}")
        if (container == 0L) return line("no component container; stopping")
        val begin = pointerAt(container + POINTER_BYTES)
        val end = pointerAt(container + 2 * POINTER_BYTES)
        if (begin == 0L || end <= begin) return line("invalid component vector (begin ${hex(begin)}, end ${hex(end)}); stopping")
        val total = (end - begin) / POINTER_BYTES
        val count = total.coerceAtMost(MAX_MESHES.toLong()).toInt()
        line("meshes: $total${if (total > count) " (showing $count)" else ""}")
        repeat(count) { index -> mesh(index, pointerAt(begin + index * POINTER_BYTES)) }
    }

    private fun MeshDump.mesh(index: Int, component: Long) {
        line("mesh[$index] component: ${pointerText(component)}")
        if (component == 0L) return
        MemoryTools.validateAddress(component, OMeshComponent.extent)
        val data = pointerAt(component + OMeshComponent.MESH_DATA)
        line("  mesh_data: ${pointerText(data)}")
        if (data == 0L) return
        MemoryTools.validateAddress(data, OMeshData.extent)
        val indexBegin = pointerAt(data + OMeshData.INDEX_BUFFER)
        val indexEnd = pointerAt(data + OMeshData.INDEX_BUFFER_END)
        val indexCount = if (indexBegin != 0L && indexEnd > indexBegin) (indexEnd - indexBegin) / INDEX_BYTES else 0L
        val skinning = pointerAt(data + OMeshData.SKINNING_DATA)
        val scale = MemoryTools.copy(data + OMeshData.VERTEX_SCALE, Float.SIZE_BYTES.toLong()).get(ValueLayout.JAVA_FLOAT_UNALIGNED, 0)
        line("  index_buffer: ${pointerText(indexBegin)}..${pointerText(indexEnd)} ($indexCount indices)")
        line("  skinned: ${skinning != 0L} (${pointerText(skinning)})")
        line("  vertex_scale: $scale")
        val shown = if (indexCount > 0) minOf(maxVertices.toLong(), indexCount.coerceAtMost(MAX_INDEX_COUNT.toLong())).toInt() else maxVertices
        if (skinning != 0L) skinnedVertices(pointerAt(data + OMeshData.SKINNED_VERTEX_DATA), shown, scale) else floatVertices(pointerAt(data + OMeshData.VERTEX_POSITIONS), shown)
    }

    private fun MeshDump.skinnedVertices(base: Long, count: Int, scale: Float) {
        line("  skinned_vertices: ${pointerText(base)}")
        if (base == 0L || count == 0) return
        val region = MemoryTools.copy(base, count * SKINNED_VERTEX_BYTES)
        repeat(count) { i ->
            val raw = (0 until 3).map { region.get(ValueLayout.JAVA_SHORT_UNALIGNED, i * SKINNED_VERTEX_BYTES + it * Short.SIZE_BYTES.toLong()) }
            val scaled = raw.joinToString(", ") { "%.4f".format(Locale.ROOT, it * scale) }
            line("    [$i] raw (${raw.joinToString(", ")}) scaled ($scaled)")
        }
    }

    private fun MeshDump.floatVertices(base: Long, count: Int) {
        line("  vertex_positions: ${pointerText(base)}")
        if (base == 0L || count == 0) return
        val region = MemoryTools.copy(base, count * FLOAT_VERTEX_BYTES)
        repeat(count) { i ->
            val xyz = (0 until 3).joinToString(", ") { "%.4f".format(Locale.ROOT, region.get(ValueLayout.JAVA_FLOAT_UNALIGNED, i * FLOAT_VERTEX_BYTES + it * Float.SIZE_BYTES.toLong())) }
            line("    [$i] ($xyz)")
        }
    }
}
