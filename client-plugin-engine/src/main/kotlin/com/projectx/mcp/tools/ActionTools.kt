package com.projectx.mcp.tools

import com.projectx.game.cs2.CS2Executor
import com.projectx.game.input.Key
import com.projectx.game.input.action.ActionInput
import com.projectx.game.interfaces.IFSlot
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.script.api.KeyTiming
import com.projectx.script.api.Keystroke
import com.projectx.script.api.continueDialogueContaining
import com.projectx.script.api.dialogueOptions
import com.projectx.script.api.findClosestNPC
import com.projectx.script.api.findClosestObjectToTile
import com.projectx.script.api.interactClosestReachableObject
import com.projectx.script.api.walkTo
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.type.data.VarDomain
import world.gregs.voidps.type.Tile

object ActionTools {
    private const val WRITE = "[WRITE] "
    private const val DEFAULT_RANGE = 20
    private const val WALK_LIMIT_TILES = 40
    private const val DEFAULT_HOLD_MS = 30
    private const val MAX_HOLD_MS = 1000
    private const val DEFAULT_WAIT_MS = 3000
    private const val MIN_WAIT_MS = 50
    private const val MAX_WAIT_MS = 30_000
    private const val DEFAULT_POLL_MS = 50
    private const val MIN_POLL_MS = 20

    fun register(server: Server): Int {
        registerMovement(server)
        registerInteraction(server)
        registerInput(server)
        registerWaits(server)
        return 13
    }

    private fun registerMovement(server: Server) {
        server.tool(
            "walk_to",
            "${WRITE}Walks to a tile through the script API's walkTo, which only clicks tiles within $WALK_LIMIT_TILES of the " +
                "player and silently does nothing beyond. Returns called, ok, tile, player_tile and validation {in_range_40, distance}.",
            schema("x", "y") {
                prop("x", "integer", "Tile x.")
                prop("y", "integer", "Tile y.")
                prop("plane", "integer", "Plane, default the player's.")
                prop("minimap", "boolean", "Click the minimap instead of the world, default false.")
            },
        ) { args -> safeJsonCall("walk_to") { walk(args) } }
        server.tool(
            "find_closest_npc",
            "Read-only: the nearest NPC by name and/or id, optionally only reachable ones. Returns ok, found and, when found, " +
                "addr, addr_rel, server_index, id, type_id, name, tile and distance.",
            schema {
                prop("name", "string", "Case-insensitive substring of the NPC name.")
                prop("id", "integer", "NPC type id (or id when the type id is -1).")
                prop("range", "integer", "Search radius in tiles, default $DEFAULT_RANGE.")
                prop("reachable", "boolean", "Only NPCs the player can reach, default false.")
            },
        ) { args -> safeJsonCall("find_closest_npc") { closestNpc(args) } }
        server.tool(
            "find_closest_object",
            "Read-only: the nearest loc by name and/or id, optionally around a given tile. Returns ok, found and, when found, " +
                "addr, addr_rel, id, type_id, name, tile and distance (from the centre).",
            schema {
                prop("name", "string", "Case-insensitive substring of the loc name.")
                prop("id", "integer", "Loc id (visible type or base id).")
                prop("range", "integer", "Search radius in tiles, default $DEFAULT_RANGE.")
                prop("from_x", "integer", "Centre x; used with from_y.")
                prop("from_y", "integer", "Centre y; used with from_x.")
                prop("from_plane", "integer", "Centre plane, default the player's.")
            },
        ) { args -> safeJsonCall("find_closest_object") { closestObject(args) } }
    }

    private fun registerInteraction(server: Server) {
        server.tool(
            "interact_npc",
            "${WRITE}Fires a menu option on an NPC chosen by server_index (preferred) or by name/id within range. One of them is " +
                "required. Returns addr, addr_rel, server_index, type_id, name, ok, called, option_used and validation {exists, op_name}.",
            schema("option") {
                prop("option", "string", "Option name (case-sensitive) or an index as digits.")
                prop("server_index", "integer", "Exact NPC server index.")
                prop("name", "string", "Case-insensitive substring of the NPC name.")
                prop("id", "integer", "NPC type id.")
                prop("range", "integer", "Search radius for name/id, default $DEFAULT_RANGE.")
            },
        ) { args -> safeJsonCall("interact_npc") { interactNpc(args) } }
        server.tool(
            "interact_object",
            "${WRITE}Clicks an option on the nearest reachable loc matching id (wins) or name. Returns ok, called, option, " +
                "target_id, target_name and range.",
            schema("option") {
                prop("option", "string", "Option name.")
                prop("id", "integer", "Loc id.")
                prop("name", "string", "Loc name.")
                prop("range", "integer", "Search radius, default $DEFAULT_RANGE.")
            },
        ) { args -> safeJsonCall("interact_object") { interactObject(args) } }
        server.tool(
            "interact_ground_item",
            "${WRITE}Clicks an option on the nearest ground item with an id, optionally on a given tile; the item enforces its " +
                "own range. Returns ok, called, item_id, option, tile and distance.",
            schema("id") {
                prop("id", "integer", "Item id.")
                prop("option", "string", "Option name or index as digits, default \"0\".")
                prop("tile_x", "integer", "Only stacks on this x.")
                prop("tile_y", "integer", "Only stacks on this y.")
                prop("tile_plane", "integer", "Only stacks on this plane.")
            },
        ) { args -> safeJsonCall("interact_ground_item") { interactGroundItem(args) } }
        server.tool(
            "click_component",
            "${WRITE}Clicks an option of an interface component (or one slot of it); the component must be on screen. Returns " +
                "ok, called, interface_id, component_id, slot_id and option.",
            schema("interface_id", "component_id") {
                prop("interface_id", "integer", "Interface id.")
                prop("component_id", "integer", "Component id.")
                prop("slot_id", "integer", "Slot, default -1.")
                prop("option", "integer", "Option, 1-based, default 1.")
            },
        ) { args -> safeJsonCall("click_component") { clickComponent(args) } }
        server.tool(
            "continue_dialogue",
            "${WRITE}Advances a dialogue by option text (contains) or by a direct component (both ids, which win). Returns ok, " +
                "mode (by_component | by_text), called and, by text, matched_text and available_options.",
            schema {
                prop("contains", "string", "Text the option must contain (case-sensitive).")
                prop("interface_id", "integer", "Dialogue interface id.")
                prop("component_id", "integer", "Dialogue component id.")
            },
        ) { args -> safeJsonCall("continue_dialogue") { continueDialogue(args) } }
        server.tool(
            "execute_cs2_script",
            "${WRITE}Runs a client script, queued (fire and forget) or, with want_result, synchronously returning its stacks. " +
                "Arguments are strings, integers, or {type: int|long|string, value}; at most ${CS2Executor.MAX_ARGS}. Returns ok, " +
                "script_id, called and either result {ints, longs, strings} or queued, pending_count and args.",
            schema("script_id") {
                prop("script_id", "integer", "Client script id.")
                array("args", "object", "Script arguments.")
                prop("want_result", "boolean", "Run now on the game thread and return the stacks.")
            },
        ) { args -> safeJsonCall("execute_cs2_script") { executeScript(args) } }
    }

    private fun registerInput(server: Server) {
        server.tool(
            "key_press",
            "${WRITE}Presses and releases one key by name (a Key constant such as SPACE, ESCAPE, A, NUM1). Returns ok, key_name, " +
                "key_code and called.",
            schema("key") {
                prop("key", "string", "Key name.")
                prop("hold_ms", "integer", "Hold time, default $DEFAULT_HOLD_MS, max $MAX_HOLD_MS.")
            },
        ) { args -> safeJsonCallAsync("key_press") { keyPress(args) } }
        server.tool(
            "type_text",
            "${WRITE}Types text into the focused field like a keyboard: key down, character, a human hold, key up, shift for " +
                "capitals, typing gaps. Fails before pressing anything if a character cannot be typed. Returns ok, typed, strokes, elapsed_ms.",
            schema("text") { prop("text", "string", "Letters, digits, space, tab, newline and backspace.") },
        ) { args -> safeJsonCallAsync("type_text") { typeText(args) } }
    }

    private fun registerWaits(server: Server) {
        server.tool(
            "wait_for_interface_open",
            "Polls the raw open-parent set until a parent not in exclude_ids appears. Returns ok, timed_out, elapsed_ms, " +
                "opened, current and exclude_ids.",
            schema("exclude_ids") {
                array("exclude_ids", "integer", "Parent ids open before the action, e.g. from list_open_interfaces.")
                prop("timeout_ms", "integer", "Default $DEFAULT_WAIT_MS, $MIN_WAIT_MS..$MAX_WAIT_MS.")
                prop("poll_interval_ms", "integer", "Default $DEFAULT_POLL_MS, at least $MIN_POLL_MS.")
            },
        ) { args -> safeJsonCallAsync("wait_for_interface_open") { waitForInterface(args) } }
        server.tool(
            "wait_for_varbit_change",
            "Polls a varbit (player or client domain) until it differs from a baseline. Returns ok, changed, timed_out, " +
                "elapsed_ms, varbit_id, baseline, new_value and observed_at_cycle.",
            schema("varbit_id", "baseline") {
                prop("varbit_id", "integer", "Varbit id.")
                prop("baseline", "integer", "Value before the action.")
                prop("timeout_ms", "integer", "Default $DEFAULT_WAIT_MS, $MIN_WAIT_MS..$MAX_WAIT_MS.")
                prop("poll_interval_ms", "integer", "Default $DEFAULT_POLL_MS, at least $MIN_POLL_MS.")
            },
        ) { args -> safeJsonCallAsync("wait_for_varbit_change") { waitForVarbit(args) } }
    }

    private fun playerTile(): Tile = requireLoggedIn().loggedInPlayer.self.tile

    private fun optionIndex(option: String): Int? = option.trim().toIntOrNull()

    private fun JsonObjectBuilder.walk(args: JsonObject?) {
        val player = playerTile()
        val x = args.requireInt("x")
        val y = args.requireInt("y")
        val plane = args.int("plane") ?: player.plane
        val minimap = args.bool("minimap") ?: false
        val target = Tile(x, y, plane)
        val ok = walkTo(target, minimap)
        put("called", "walkTo(Tile($x, $y, $plane), minimap=$minimap)")
        put("ok", ok)
        putTile("tile", x, y, plane)
        putTile("player_tile", player.x, player.y, player.plane)
        putJsonObject("validation") {
            put("in_range_40", target.withinDistance(player, WALK_LIMIT_TILES))
            put("distance", player.getDistance(target))
        }
    }

    private fun npcMatcher(name: String?, id: Int?): (NPC) -> Boolean = { npc ->
        val typeId = npc.typeId
        (id == null || id == (if (typeId == -1) npc.id else typeId)) && (name == null || npc.name().contains(name, ignoreCase = true))
    }

    private fun JsonObjectBuilder.closestNpc(args: JsonObject?) {
        val player = playerTile()
        val name = args.nonBlank("name")
        val id = args.int("id")
        if (name == null && id == null) throw BadRequest("give name or id")
        val npc = findClosestNPC(args.int("range") ?: DEFAULT_RANGE, args.bool("reachable") ?: false, npcMatcher(name, id))
        put("ok", true)
        put("found", npc != null)
        npc ?: return
        putAddr(npc.ptr.address())
        put("server_index", npc.serverIndex)
        put("id", npc.id)
        put("type_id", npc.typeId)
        put("name", npc.name())
        npc.tile.let { putTile("tile", it.x, it.y, it.plane) }
        put("distance", player.getDistance(npc.tile))
    }

    private fun JsonObjectBuilder.closestObject(args: JsonObject?) {
        val player = playerTile()
        val name = args.nonBlank("name")
        val id = args.int("id")
        if (name == null && id == null) throw BadRequest("give name or id")
        val fromX = args.str("from_x")?.let { it.trim().toIntOrNull() ?: throw BadRequest("from_x must be an integer") }
        val fromY = args.str("from_y")?.let { it.trim().toIntOrNull() ?: throw BadRequest("from_y must be an integer") }
        val centre = if (fromX != null && fromY != null) Tile(fromX, fromY, args.int("from_plane") ?: player.plane) else player
        val loc = findClosestObjectToTile(centre, args.int("range") ?: DEFAULT_RANGE) { candidate ->
            (id == null || id == candidate.visibleTypeId || id == candidate.id) && (name == null || candidate.name().contains(name, ignoreCase = true))
        }
        put("ok", true)
        put("found", loc != null)
        loc ?: return
        putAddr(loc.memPointer.address())
        put("id", loc.id)
        put("type_id", loc.visibleTypeId)
        put("name", loc.name())
        loc.tile.let { putTile("tile", it.x, it.y, it.plane) }
        put("distance", centre.getDistance(loc.tile))
    }

    private fun JsonObjectBuilder.interactNpc(args: JsonObject?) {
        val client = requireLoggedIn()
        val option = args.requireStr("option")
        val serverIndex = args.int("server_index")
        val name = args.nonBlank("name")
        val id = args.int("id")
        if (serverIndex == null && name == null && id == null) throw BadRequest("give server_index, name or id")
        val npc = if (serverIndex != null) {
            val pointer = client.npcManager[serverIndex]?.takeIf { it.address() != 0L } ?: throw EngineState("no NPC at server index $serverIndex")
            NPC(pointer).takeIf { it.exists() } ?: throw EngineState("NPC at server index $serverIndex no longer exists")
        } else {
            findClosestNPC(args.int("range") ?: DEFAULT_RANGE, false, npcMatcher(name, id))
                ?: throw EngineState("no NPC matches name=$name id=$id within range")
        }
        val index = optionIndex(option)
        val ok = if (index != null) npc.interact(index) else npc.interact(option)
        putAddr(npc.ptr.address())
        put("server_index", npc.serverIndex)
        put("type_id", npc.typeId)
        put("name", npc.name())
        put("ok", ok)
        put("called", "NPC(${npc.serverIndex}).interact(${index ?: "\"$option\""})")
        put("option_used", option)
        putJsonObject("validation") {
            put("exists", npc.exists())
            put("op_name", if (index != null) runCatching { npc.getDef().options.getOrNull(index) }.getOrNull() ?: "(unknown)" else option)
        }
    }

    private fun JsonObjectBuilder.interactObject(args: JsonObject?) {
        requireLoggedIn()
        val option = args.requireStr("option")
        val id = args.int("id")
        val name = args.nonBlank("name")
        val range = args.int("range") ?: DEFAULT_RANGE
        val ok = when {
            id != null -> interactClosestReachableObject(id, option, range)
            name != null -> interactClosestReachableObject(name, option, range)
            else -> throw BadRequest("give id or name")
        }
        put("ok", ok)
        put("called", "interactClosestReachableObject(${id ?: "\"$name\""}, \"$option\", $range)")
        put("option", option)
        put("target_id", id ?: -1)
        put("target_name", name ?: "")
        put("range", range)
    }

    private fun JsonObjectBuilder.interactGroundItem(args: JsonObject?) {
        val client = requireLoggedIn()
        val player = client.loggedInPlayer.self.tile
        val id = args.requireInt("id")
        val option = args.str("option") ?: "0"
        val x = args.int("tile_x")
        val y = args.int("tile_y")
        val plane = args.int("tile_plane")
        val item = client.itemStackList.allGroundItems
            .filter { it.id == id && (x == null || it.tile.x == x) && (y == null || it.tile.y == y) && (plane == null || it.tile.plane == plane) }
            .minByOrNull { it.tile.getDistance(player) }
            ?: throw EngineState("no ground item $id matches")
        val index = optionIndex(option)
        val ok = if (index != null) item.interact(index) else item.interact(option)
        put("ok", ok)
        put("called", "GroundItem($id).interact(${index ?: "\"$option\""})")
        put("item_id", id)
        put("option", option)
        item.tile.let { putTile("tile", it.x, it.y, it.plane) }
        put("distance", player.getDistance(item.tile))
    }

    private fun JsonObjectBuilder.clickComponent(args: JsonObject?) {
        requireLoggedIn()
        val interfaceId = args.requireInt("interface_id")
        val componentId = args.requireInt("component_id")
        val slotId = args.int("slot_id") ?: -1
        val option = args.int("option") ?: 1
        val ok = IFSlot(interfaceId, componentId, slotId).click(option)
        put("ok", ok)
        put("called", "IFSlot($interfaceId, $componentId, $slotId).click($option)")
        put("interface_id", interfaceId)
        put("component_id", componentId)
        put("slot_id", slotId)
        put("option", option)
    }

    private fun JsonObjectBuilder.continueDialogue(args: JsonObject?) {
        requireLoggedIn()
        val interfaceId = args.int("interface_id")
        val componentId = args.int("component_id")
        if (interfaceId != null && componentId != null) {
            put("ok", IFSlot(interfaceId, componentId, -1).dialogueContinue())
            put("mode", "by_component")
            put("called", "IFSlot($interfaceId, $componentId, -1).dialogueContinue()")
            put("interface_id", interfaceId)
            put("component_id", componentId)
            return
        }
        val contains = args.str("contains") ?: throw BadRequest("give contains, or interface_id with component_id")
        val options = dialogueOptions.keys.toList()
        put("ok", continueDialogueContaining(contains))
        put("mode", "by_text")
        put("called", "continueDialogueContaining(\"$contains\")")
        put("matched_text", options.firstOrNull { it.contains(contains) } ?: "(no match)")
        putStrings("available_options", options)
    }

    internal fun coerceArgs(raw: JsonArray?): List<Any> {
        val elements = raw.orEmpty()
        if (elements.size > CS2Executor.MAX_ARGS) throw BadRequest("at most ${CS2Executor.MAX_ARGS} arguments, got ${elements.size}")
        return elements.mapIndexed { index, element -> coerceArg(index, element) }.onEachIndexed { index, value ->
            if (value is String) CS2Executor.stringArgProblem(value)?.let { throw BadRequest("argument $index: $it") }
        }
    }

    private fun coerceArg(index: Int, element: JsonElement): Any = when (element) {
        is JsonNull -> throw BadRequest("argument $index is null")
        is JsonPrimitive -> when {
            element.isString -> element.content
            else -> element.longOrNull?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it }
                ?: throw BadRequest("argument $index must be a string or an integer, not ${element.content}")
        }
        is JsonObject -> typedArg(index, element)
        is JsonArray -> throw BadRequest("argument $index must be a string, an integer or {type, value}")
    }

    private fun typedArg(index: Int, spec: JsonObject): Any {
        val type = spec.str("type") ?: throw BadRequest("argument $index has no type")
        val value = spec.str("value") ?: throw BadRequest("argument $index has no value")
        return when (type.lowercase()) {
            "int" -> value.trim().toIntOrNull() ?: throw BadRequest("argument $index: '$value' is not an int")
            "long" -> value.trim().toLongOrNull() ?: throw BadRequest("argument $index: '$value' is not a long")
            "string" -> value
            else -> throw BadRequest("argument $index: unknown type '$type' (int, long or string)")
        }
    }

    private fun typeName(value: Any): String = when (value) {
        is Int -> "int"
        is Long -> "long"
        else -> "string"
    }

    private fun JsonObjectBuilder.executeScript(args: JsonObject?) {
        val scriptId = args.requireInt("script_id")
        val scriptArgs = coerceArgs(args?.get("args") as? JsonArray)
        if (!CS2Executor.isReady()) throw EngineState("CS2 executor not ready: the client has not run a script since injection")
        val called = "script $scriptId(${scriptArgs.joinToString { if (it is String) "\"$it\"" else it.toString() }})"
        if (args.bool("want_result") == true) {
            val result = CS2Executor.executeScriptForResultSync(scriptId, scriptArgs)
                ?: throw EngineState("no result: the script runner is not captured or the client deferred the script")
            put("ok", true)
            put("script_id", scriptId)
            put("called", called)
            putJsonObject("result") {
                putInts("ints", result.ints.asList())
                putLongs("longs", result.longs.asList())
                putStrings("strings", result.strings)
            }
            return
        }
        CS2Executor.executeScript(scriptId, *scriptArgs.toTypedArray())
        put("ok", true)
        put("queued", true)
        put("script_id", scriptId)
        put("pending_count", CS2Executor.pendingCount())
        put("called", called)
        putRows("args", scriptArgs.map { value ->
            buildJsonObject {
                put("type", typeName(value))
                put("value", value.toString())
            }
        })
    }

    internal fun keyNamed(name: String): Key {
        val upper = name.trim().uppercase()
        return Key.entries.firstOrNull { it.name == upper }
            ?: throw BadRequest("unknown key '$name'; one of ${Key.entries.joinToString(", ") { it.name }}")
    }

    private class HeldKeys : AutoCloseable {
        private val held = ArrayDeque<Int>()

        fun down(code: Int) {
            onGameTick {
                requireLoggedIn()
                ActionInput.keyDown(code)
            }
            held.addLast(code)
        }

        fun up(code: Int) {
            held.remove(code)
            onGameTick { ActionInput.keyUp(code) }
        }

        override fun close() {
            while (held.isNotEmpty()) {
                val code = held.removeLast()
                runCatching { onGameTick { ActionInput.keyUp(code) } }
            }
        }
    }

    private fun JsonObjectBuilder.keyPress(args: JsonObject?) {
        val key = keyNamed(args.requireStr("key"))
        val hold = (args.int("hold_ms") ?: DEFAULT_HOLD_MS).coerceIn(1, MAX_HOLD_MS)
        HeldKeys().use { keys ->
            keys.down(key.native)
            Thread.sleep(hold.toLong())
            keys.up(key.native)
        }
        put("ok", true)
        put("key_name", key.name)
        put("key_code", key.native)
        put("called", "keyDown(${key.name}); sleep(${hold}ms); keyUp(${key.name})")
    }

    private fun JsonObjectBuilder.typeText(args: JsonObject?) {
        val text = args.requireStr("text")
        val strokes = text.mapIndexed { index, char ->
            Keystroke.of(char) ?: throw BadRequest("character ${index + 1} ('$char') cannot be typed")
        }
        val started = System.currentTimeMillis()
        HeldKeys().use { keys ->
            strokes.forEachIndexed { index, stroke ->
                if (index > 0) Thread.sleep(KeyTiming.gapMillis().toLong())
                if (stroke.shift) {
                    keys.down(Keystroke.SHIFT)
                    Thread.sleep(KeyTiming.modifierLeadMillis().toLong())
                }
                keys.down(stroke.key)
                stroke.char?.let { char -> onGameTick { ActionInput.keyChar(char) } }
                Thread.sleep(KeyTiming.holdMillis().toLong())
                keys.up(stroke.key)
                if (stroke.shift) {
                    Thread.sleep(KeyTiming.modifierTrailMillis().toLong())
                    keys.up(Keystroke.SHIFT)
                }
            }
        }
        put("ok", true)
        put("typed", text)
        put("strokes", strokes.size)
        put("elapsed_ms", System.currentTimeMillis() - started)
    }

    private class WaitSettings(args: JsonObject?) {
        val timeoutMs = (args.int("timeout_ms") ?: DEFAULT_WAIT_MS).coerceIn(MIN_WAIT_MS, MAX_WAIT_MS).toLong()
        val pollMs = (args.int("poll_interval_ms") ?: DEFAULT_POLL_MS).coerceAtLeast(MIN_POLL_MS).toLong()
    }

    private inline fun <T> poll(settings: WaitSettings, read: () -> T, done: (T) -> Boolean): Pair<T, Long> {
        val started = System.currentTimeMillis()
        while (true) {
            val value = read()
            val elapsed = System.currentTimeMillis() - started
            if (done(value) || elapsed >= settings.timeoutMs) return value to elapsed
            Thread.sleep(minOf(settings.pollMs, settings.timeoutMs - elapsed))
        }
    }

    private fun JsonObjectBuilder.waitForInterface(args: JsonObject?) {
        val excluded = args.intList("exclude_ids")?.toSortedSet() ?: throw BadRequest("missing required argument 'exclude_ids'")
        val settings = WaitSettings(args)
        val (current, elapsed) = poll(settings, { onGameTick { InterfaceTools.openParentIds(requireLoggedIn(), includeInvisible = true) } }) { ids ->
            ids.any { it !in excluded }
        }
        val opened = current.filter { it !in excluded }
        put("ok", true)
        put("timed_out", opened.isEmpty())
        put("elapsed_ms", elapsed)
        putInts("opened", opened)
        putInts("current", current.sorted())
        putInts("exclude_ids", excluded.toList())
    }

    private class VarbitReading(val value: Int, val cycle: Int)

    private fun JsonObjectBuilder.waitForVarbit(args: JsonObject?) {
        val varbitId = args.requireInt("varbit_id")
        val baseline = args.requireInt("baseline")
        val settings = WaitSettings(args)
        val clientDomain = runCatching { Cache.varbit(varbitId)?.domain }.getOrNull() == VarDomain.CLIENT
        val (last, elapsed) = poll(settings, {
            onGameTick {
                val client = requireLoggedIn()
                val value = if (clientDomain) client.clientVarDomain.getVarBit(varbitId) else client.playerVarDomain.getVarBit(varbitId)
                VarbitReading(value, client.clientCycle)
            }
        }) { it.value != baseline }
        val changed = last.value != baseline
        put("ok", true)
        put("changed", changed)
        put("timed_out", !changed)
        put("elapsed_ms", elapsed)
        put("varbit_id", varbitId)
        put("baseline", baseline)
        put("new_value", last.value)
        put("observed_at_cycle", last.cycle)
    }
}
