package com.projectx.mcp.tools

import com.projectx.game.nxt.Client
import com.projectx.game.nxt.interfaces.InterfaceComponent
import com.projectx.game.nxt.interfaces.InterfaceParent
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.regex.PatternSyntaxException

object InterfaceTools {
    private const val DEFAULT_CHILDREN = 200
    private const val MAX_CHILDREN = 5000
    private const val DEFAULT_FIND_LIMIT = 50
    private const val MAX_FIND_LIMIT = 500

    fun register(server: Server): Int {
        server.tool(
            "list_open_interfaces",
            "Raw list of every loaded parent interface (no engine \"is open\" judgement), to spot new dialogs and HUDs. " +
                "Returns interface_list_size, count, total and items {parent_id, addr, addr_rel, visible, component_0_addr, " +
                "comp0_w, comp0_h, comp0_screen_rect}; verbose adds comp0_text, comp0_item_id, comp0_parent_layer_id.",
            schema {
                prop("verbose", "boolean", "Include component 0's text, item and parent layer.")
                prop("include_invisible", "boolean", "Include parents whose component 0 is hidden, default true.")
            },
        ) { args -> safeJsonCall("list_open_interfaces") { listOpen(args, it) } }
        server.tool(
            "get_interface_component",
            "Every known field of one component, optionally with its script-created children and their ops. Returns " +
                "parent_addr and addr, addr_rel, interface_id, component_id, slot_id, parent_layer_id, visible, parent_rel_x, " +
                "parent_rel_y, screen_width, screen_height, screen_rect, text, item_id, stack_size, graphic_id, kind " +
                "(verbose adds raw_width, raw_height, x_origin_offset, y_origin_offset, parent_component_addr); with children, " +
                "created_children_count and created_children.",
            schema("interface_id", "component_id") {
                prop("interface_id", "integer", "Parent interface id.")
                prop("component_id", "integer", "Component id within the interface.")
                prop("verbose", "boolean", "Include layout and parent fields.")
                prop("children", "boolean", "Include script-created children.")
                prop("children_limit", "integer", "Children to list, default $DEFAULT_CHILDREN, max $MAX_CHILDREN.")
            },
        ) { args -> safeJsonCall("get_interface_component") { component(args, it) } }
        server.tool(
            "get_interface_tree",
            "Flat dump of every component of a parent interface with parent_component_id, so nesting can be rebuilt. " +
                "component_id, max_depth and max_children_per_node are accepted and ignored. Returns parent_id, parent_addr, " +
                "interface_list_size, component_count and components.",
            schema("interface_id") {
                prop("interface_id", "integer", "Parent interface id.")
                prop("component_id", "integer", "Accepted for compatibility; ignored.")
                prop("max_depth", "integer", "Accepted for compatibility; ignored.")
                prop("max_children_per_node", "integer", "Accepted for compatibility; ignored.")
                prop("verbose", "boolean", "Include layout and parent fields.")
            },
        ) { args -> safeJsonCall("get_interface_tree") { tree(args, it) } }
        server.tool(
            "find_components",
            "Searches every component of every open parent (or one parent) with filters on text, parent layer, item and " +
                "graphic. Returns count, scanned, parents_scanned, truncated and items {interface_id, component_id, addr, " +
                "addr_rel, parent_layer_id, visible, screen_rect, text, item_id, graphic_id}.",
            schema {
                prop("text", "string", "Case-insensitive substring, or regex with text_regex.")
                prop("text_regex", "boolean", "Treat text as a case-insensitive regex, default false.")
                prop("interface_id", "integer", "Only this parent.")
                prop("visible_only", "boolean", "Only visible components, default true.")
                prop("has_text", "boolean", "Only components with text; default true when text is given.")
                prop("parent_layer_id", "integer", "Exact parent layer.")
                prop("item_id", "integer", "Exact item id.")
                prop("graphic_id", "integer", "Exact graphic id.")
                prop("limit", "integer", "Hits to return, default $DEFAULT_FIND_LIMIT, max $MAX_FIND_LIMIT.")
                prop("include_invisible_parents", "boolean", "Also search parents whose component 0 is hidden, default false.")
            },
        ) { args -> safeJsonCall("find_components") { find(args, it) } }
        server.tool(
            "diff_open_interfaces",
            "Compares a baseline set of parent interface ids with the live set. Returns opened, closed, persisted, current " +
                "(all sorted), opened_count and closed_count.",
            schema("before_ids") {
                array("before_ids", "integer", "Parent ids from an earlier list_open_interfaces.")
                prop("include_invisible", "boolean", "Count parents whose component 0 is hidden as open, default true.")
            },
        ) { args -> safeJsonCall("diff_open_interfaces") { diff(args) } }
        return 5
    }

    private fun parents(client: Client): Sequence<Pair<Int, InterfaceParent>> {
        val list = client.interfaceList
        return (0 until list.size.toInt()).asSequence().mapNotNull { id -> list.getRaw(id)?.let { id to it } }
    }

    private fun InterfaceParent.componentZeroVisible(): Boolean = this[0]?.visible == true

    internal fun openParentIds(client: Client, includeInvisible: Boolean): List<Int> =
        parents(client).filter { (_, parent) -> includeInvisible || parent.componentZeroVisible() }.map { it.first }.toList()

    private fun JsonObjectBuilder.putRect(key: String, component: InterfaceComponent) {
        val rect = component.screenRect ?: return
        putJsonObject(key) {
            put("x", rect.x)
            put("y", rect.y)
            put("w", rect.width)
            put("h", rect.height)
        }
    }

    private fun JsonObjectBuilder.putComponent(component: InterfaceComponent, verbose: Boolean, warnings: WarningCollector) {
        putAddr(component.ptr.address())
        put("interface_id", component.interfaceId)
        put("component_id", component.componentId)
        put("slot_id", component.slotId)
        put("parent_layer_id", component.parentLayerId)
        put("visible", component.visible)
        tryPut(warnings, "parent_rel") {
            put("parent_rel_x", component.parentRelX)
            put("parent_rel_y", component.parentRelY)
        }
        tryPut(warnings, "screen size") {
            put("screen_width", component.screenWidth)
            put("screen_height", component.screenHeight)
        }
        tryPut(warnings, "screen_rect") { putRect("screen_rect", component) }
        tryPut(warnings, "text") { component.text?.takeIf { it.isNotEmpty() }?.let { put("text", it) } }
        tryPut(warnings, "item") {
            put("item_id", component.itemId)
            put("stack_size", component.stackSize)
        }
        tryPut(warnings, "graphic_id") { put("graphic_id", component.graphicId) }
        tryPut(warnings, "kind") { put("kind", component.kind.toString()) }
        if (!verbose) return
        tryPut(warnings, "raw size") {
            put("raw_width", component.rawWidth)
            put("raw_height", component.rawHeight)
        }
        tryPut(warnings, "origin offsets") {
            put("x_origin_offset", component.xOriginOffset)
            put("y_origin_offset", component.yOriginOffset)
        }
        tryPut(warnings, "parent_component_addr") { putPtrField("parent_component", component.parent?.ptr?.address() ?: 0L) }
    }

    private fun requireParent(client: Client, id: Int): InterfaceParent =
        client.interfaceList.getRaw(id) ?: throw EngineState("interface $id is not loaded")

    private fun JsonObjectBuilder.listOpen(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val verbose = args.bool("verbose") ?: false
        val includeInvisible = args.bool("include_invisible") ?: true
        val list = client.interfaceList
        val rows = ArrayList<JsonObject>()
        var total = 0
        for (id in 0 until list.size.toInt()) {
            try {
                val parent = list.getRaw(id) ?: continue
                total++
                val zero = parent[0]
                if (!includeInvisible && zero?.visible != true) continue
                rows += buildJsonObject {
                    put("parent_id", id)
                    putAddr(parent.ptr.address())
                    put("visible", zero?.visible == true)
                    put("component_0_addr", fmtAddr(zero?.ptr?.address() ?: 0L))
                    if (zero != null) {
                        put("comp0_w", zero.screenWidth)
                        put("comp0_h", zero.screenHeight)
                        putRect("comp0_screen_rect", zero)
                        if (verbose) {
                            put("comp0_text", zero.text ?: "")
                            put("comp0_item_id", zero.itemId)
                            put("comp0_parent_layer_id", zero.parentLayerId)
                        }
                    }
                }
            } catch (e: Exception) {
                warnings.add("parent $id skip: ${e.message}")
            }
        }
        put("interface_list_size", list.size)
        put("count", rows.size)
        put("total", total)
        putRows("items", rows)
    }

    private fun JsonObjectBuilder.component(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val interfaceId = args.requireInt("interface_id")
        val componentId = args.requireInt("component_id")
        val verbose = args.bool("verbose") ?: false
        val parent = requireParent(client, interfaceId)
        val component = parent[componentId] ?: throw EngineState("interface $interfaceId has no component $componentId")
        put("parent_addr", fmtAddr(parent.ptr.address()))
        putComponent(component, verbose, warnings)
        if (args.bool("children") != true) return
        val limit = (args.int("children_limit") ?: DEFAULT_CHILDREN).coerceIn(1, MAX_CHILDREN)
        val children = component.createdChildren
        put("created_children_count", children.size)
        putRows("created_children", children.take(limit).map { child ->
            buildJsonObject {
                putComponent(child, verbose, warnings)
                tryPut(warnings, "ops") { putStrings("ops", child.ops) }
            }
        })
    }

    private fun JsonObjectBuilder.tree(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val interfaceId = args.requireInt("interface_id")
        val verbose = args.bool("verbose") ?: false
        val parent = requireParent(client, interfaceId)
        val count = parent.size
        put("parent_id", interfaceId)
        put("parent_addr", fmtAddr(parent.ptr.address()))
        put("interface_list_size", client.interfaceList.size)
        put("component_count", count)
        putRows("components", (0 until count).mapNotNull { id ->
            val component = parent[id] ?: return@mapNotNull null
            buildJsonObject {
                putComponent(component, verbose, warnings)
                put("parent_component_id", component.parent?.componentId ?: -1)
            }
        })
    }

    private class ComponentQuery(args: JsonObject?) {
        val text = args.str("text")?.takeIf { it.isNotEmpty() }
        val regex = if (args.bool("text_regex") == true && text != null) compile(text) else null
        val interfaceId = args.int("interface_id")
        val visibleOnly = args.bool("visible_only") ?: true
        val hasText = args.bool("has_text") ?: (text != null)
        val parentLayerId = args.int("parent_layer_id")
        val itemId = args.int("item_id")
        val graphicId = args.int("graphic_id")
        val limit = (args.int("limit") ?: DEFAULT_FIND_LIMIT).coerceIn(1, MAX_FIND_LIMIT)
        val includeInvisibleParents = args.bool("include_invisible_parents") ?: false

        fun accepts(component: InterfaceComponent): Boolean {
            if (visibleOnly && !component.visible) return false
            val content = component.text.orEmpty()
            if (hasText && content.isEmpty()) return false
            if (text != null && !(regex?.containsMatchIn(content) ?: content.contains(text, ignoreCase = true))) return false
            return exact(parentLayerId) { component.parentLayerId } && exact(itemId) { component.itemId } && exact(graphicId) { component.graphicId }
        }

        private inline fun exact(wanted: Int?, read: () -> Int): Boolean = wanted == null || try {
            read() == wanted
        } catch (_: Exception) {
            false
        }

        private fun compile(pattern: String): Regex = try {
            Regex(pattern, RegexOption.IGNORE_CASE)
        } catch (e: PatternSyntaxException) {
            throw BadRequest("bad text regex: ${e.description}")
        }
    }

    private fun JsonObjectBuilder.find(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val query = ComponentQuery(args)
        val list = client.interfaceList
        val ids = query.interfaceId?.let(::listOf) ?: (0 until list.size.toInt()).toList()
        val hits = ArrayList<JsonObject>()
        var scanned = 0
        var parentsScanned = 0
        loop@ for (id in ids) {
            val parent = list.getRaw(id) ?: continue
            if (query.visibleOnly && !query.includeInvisibleParents && !parent.componentZeroVisible()) continue
            parentsScanned++
            for (componentId in 0 until parent.size) {
                val component = parent[componentId] ?: continue
                scanned++
                if (!query.accepts(component)) continue
                hits += buildJsonObject {
                    put("interface_id", id)
                    put("component_id", componentId)
                    putAddr(component.ptr.address())
                    put("parent_layer_id", component.parentLayerId)
                    put("visible", component.visible)
                    tryPut(warnings, "screen_rect") { putRect("screen_rect", component) }
                    component.text?.takeIf { it.isNotEmpty() }?.let { put("text", it) }
                    put("item_id", component.itemId)
                    put("graphic_id", component.graphicId)
                }
                if (hits.size >= query.limit) break@loop
            }
        }
        put("count", hits.size)
        put("scanned", scanned)
        put("parents_scanned", parentsScanned)
        put("truncated", hits.size == query.limit)
        putRows("items", hits)
    }

    private fun JsonObjectBuilder.diff(args: JsonObject?) {
        val client = requireLoggedIn()
        val before = args.intList("before_ids")?.toSortedSet() ?: throw BadRequest("missing required argument 'before_ids'")
        val current = openParentIds(client, args.bool("include_invisible") ?: true).toSortedSet()
        val opened = current - before
        val closed = before - current
        putInts("opened", opened.sorted())
        putInts("closed", closed.sorted())
        putInts("persisted", current.intersect(before).sorted())
        putInts("current", current.toList())
        put("opened_count", opened.size)
        put("closed_count", closed.size)
    }
}
