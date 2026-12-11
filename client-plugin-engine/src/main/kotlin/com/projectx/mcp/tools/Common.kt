package com.projectx.mcp.tools

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.bootstrap.GameThread
import com.projectx.game.memory.NativeAccess
import com.projectx.game.nxt.Client
import com.projectx.game.nxt.MainState
import com.projectx.mcp.MainLogicTickQueue
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class BadRequest(message: String) : RuntimeException(message)

class EngineState(message: String, val mainStateName: String? = null) : RuntimeException(message)

class WarningCollector {
    private val messages = ArrayList<String>()

    fun add(message: String) {
        synchronized(messages) { messages += message }
    }

    fun emit(builder: JsonObjectBuilder) {
        val snapshot = synchronized(messages) { messages.toList() }
        if (snapshot.isEmpty()) return
        builder.putJsonArray("warnings") { snapshot.forEach { add(JsonPrimitive(it)) } }
    }
}

data class ListFilters(
    val id: Int? = null,
    val name: String? = null,
    val kind: String? = null,
    val withinTiles: Int? = null,
    val withinZone: Boolean = false,
    val plane: Int? = null,
    val limit: Int = 50,
    val offset: Int = 0,
    val fields: Set<String>? = null,
    val verbose: Boolean = false,
    val sort: String = "addr",
) {
    fun matchesName(target: String?): Boolean {
        val wanted = name ?: return true
        return target != null && target.contains(wanted, ignoreCase = true)
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal val JSON_PRETTY: Json = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
    encodeDefaults = false
}

private const val DEFAULT_TICK_TIMEOUT_MS = 5_000L
private const val STATE_PROBE_TIMEOUT_MS = 250L
private const val UNSIGNED_HEX_PREFIX = "0x"

fun <T> onGameTick(timeoutMs: Long = DEFAULT_TICK_TIMEOUT_MS, block: () -> T): T {
    if (MainLogicTickQueue.isOnGameThread() || GameThread.isCurrent()) return block()
    val task = FutureTask(block)
    if (!MainLogicTickQueue.enqueue(task)) {
        throw EngineState(
            "tick_queue_full: ${MainLogicTickQueue.CAPACITY} tasks allowed, ${MainLogicTickQueue.pendingCount()} pending; is the game frozen?",
        )
    }
    return try {
        task.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        if (task.cancel(false)) throw EngineState("tick_timeout after ${timeoutMs}ms: the game thread did not run the request, which is cancelled")
        task.resultOf()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}

private fun <T> FutureTask<T>.resultOf(): T = try {
    get()
} catch (e: ExecutionException) {
    throw e.cause ?: e
}

internal fun hex(value: Long): String = UNSIGNED_HEX_PREFIX + value.toULong().toString(16)

internal fun processBase(): Long = NativeAccess.BASE_ADDR.address()

fun fmtAddr(addr: Long): JsonElement = if (addr == 0L) JsonNull else JsonPrimitive(hex(addr))

fun fmtAddrRel(addr: Long): JsonElement = if (addr == 0L) JsonNull else JsonPrimitive(hex(addr - processBase()))

fun JsonObjectBuilder.putAddr(addr: Long) {
    put("addr", fmtAddr(addr))
    put("addr_rel", fmtAddrRel(addr))
}

fun JsonObjectBuilder.putPtrField(key: String, addr: Long) {
    put("${key}_addr", fmtAddr(addr))
}

fun JsonObjectBuilder.putHex(key: String, value: Long) {
    put(key, hex(value))
}

fun jsonResult(obj: JsonObject): CallToolResult = textResult(JSON_PRETTY.encodeToString(JsonObject.serializer(), obj), isError = false)

internal fun textResult(text: String, isError: Boolean): CallToolResult =
    CallToolResult(content = listOf(TextContent(text = text)), isError = isError)

fun mainStateName(state: Int): String = when (state) {
    MainState.INITIALIZING -> "INITIALIZING"
    MainState.LOGIN_SCREEN -> "LOGIN_SCREEN"
    MainState.LOBBY_SCREEN -> "LOBBY_SCREEN"
    MainState.ACCOUNT_CREATION -> "ACCOUNT_CREATION"
    MainState.LOGGED_IN -> "LOGGED_IN"
    MainState.ATTEMPTING_TO_REESTABLISH_NOTIFICATION -> "ATTEMPTING_TO_REESTABLISH"
    MainState.RECONNECTING_TO_SERVER -> "RECONNECTING"
    MainState.LOADING_NOTIFICATION -> "LOADING_NOTIFICATION"
    else -> "UNKNOWN($state)"
}

fun safeJsonCall(toolName: String, block: JsonObjectBuilder.(WarningCollector) -> Unit): CallToolResult =
    envelope(toolName) {
        onGameTick {
            buildJsonObject {
                put("tool", toolName)
                putClientHeader()
                body(block)
            }
        }
    }

fun safeJsonCallAsync(toolName: String, block: JsonObjectBuilder.(WarningCollector) -> Unit): CallToolResult =
    envelope(toolName) {
        buildJsonObject {
            put("tool", toolName)
            body(block)
        }
    }

private fun JsonObjectBuilder.body(block: JsonObjectBuilder.(WarningCollector) -> Unit) {
    val warnings = WarningCollector()
    block(warnings)
    warnings.emit(this)
}

private fun envelope(toolName: String, build: () -> JsonObject): CallToolResult = try {
    jsonResult(build())
} catch (e: BadRequest) {
    errorResult(toolName, "bad_request", e.message)
} catch (e: EngineState) {
    errorResult(toolName, "engine_state", e.message) {
        (e.mainStateName ?: currentStateName(e))?.let { put("main_state", it) }
    }
} catch (t: Throwable) {
    errorResult(toolName, "internal", "${t.javaClass.simpleName}: ${t.message}") {
        put("stack", t.stackTraceToString())
    }
}

private fun errorResult(toolName: String, kind: String, message: String?, extra: JsonObjectBuilder.() -> Unit = {}): CallToolResult {
    val obj = buildJsonObject {
        put("tool", toolName)
        put("error", kind)
        put("message", message ?: "(no message)")
        extra()
    }
    return textResult(JSON_PRETTY.encodeToString(JsonObject.serializer(), obj), isError = true)
}

private fun currentStateName(cause: EngineState): String? {
    if (cause.message.orEmpty().startsWith("tick_")) return null
    return try {
        onGameTick(STATE_PROBE_TIMEOUT_MS) { mainStateName(Bootstrap.client.mainState) }
    } catch (_: Throwable) {
        null
    }
}

private fun JsonObjectBuilder.putClientHeader() {
    try {
        putHex("base_addr", processBase())
    } catch (_: Throwable) {
    }
    try {
        val client = Bootstrap.client
        val cycle = client.clientCycle
        val state = client.mainState
        put("client_cycle", cycle)
        put("main_state", mainStateName(state))
    } catch (_: Throwable) {
    }
}

fun requireLoggedIn(): Client {
    val client = Bootstrap.client
    val state = client.mainState
    if (state != MainState.LOGGED_IN) {
        val name = mainStateName(state)
        throw EngineState("not logged in (main_state=$name)", name)
    }
    return client
}

fun requireMappedAddress(addr: Long, size: Long, what: String) {
    if (addr == 0L) throw EngineState("$what is a NULL pointer")
    try {
        MemoryTools.validateAddress(addr, size)
    } catch (e: Exception) {
        throw EngineState("$what at ${hex(addr)} is unmapped: ${e.message}")
    }
}

fun parseListFilters(args: JsonObject?): ListFilters {
    if (args == null) return ListFilters()
    return ListFilters(
        id = args.int("id"),
        name = args.str("name"),
        kind = args.str("kind"),
        withinTiles = args.int("within_tiles"),
        withinZone = args.bool("within_zone") ?: false,
        plane = args.int("plane"),
        limit = (args.int("limit") ?: 50).coerceIn(1, 500),
        offset = (args.int("offset") ?: 0).coerceAtLeast(0),
        fields = (args["fields"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content }?.toSet(),
        verbose = args.bool("verbose") ?: false,
        sort = args.str("sort") ?: "addr",
    )
}

fun listSchema(extra: JsonObjectBuilder.() -> Unit = {}): ToolSchema = schema {
    prop("id", "integer", "Exact content id (NPC/loc/item/projectile/spot anim type id).")
    prop("name", "string", "Case-insensitive substring of the resolved name.")
    prop("kind", "string", "Tool-specific subtype; accepted for every list tool, ignored by those without subtypes.")
    prop("within_tiles", "integer", "Only entries within this many tiles (Chebyshev) of the local player, same plane.")
    prop("within_zone", "boolean", "Only entries in the local player's 8x8 zone; wins over within_tiles.")
    prop("plane", "integer", "Only entries on this plane (0-3).")
    prop("limit", "integer", "Page size, default 50, max 500.")
    prop("offset", "integer", "Entries to skip before the page, default 0.")
    array("fields", "string", "Whitelist of item keys to keep in each row.")
    prop("verbose", "boolean", "Include every field of each row.")
    prop("sort", "string", "addr (default), distance, id or name.")
    extra()
}

internal fun schema(vararg required: String, properties: JsonObjectBuilder.() -> Unit = {}): ToolSchema =
    ToolSchema(properties = buildJsonObject(properties), required = required.toList().ifEmpty { null })

internal fun JsonObjectBuilder.prop(name: String, type: String, description: String) {
    putJsonObject(name) {
        put("type", type)
        put("description", description)
    }
}

internal fun JsonObjectBuilder.array(name: String, itemType: String, description: String) {
    putJsonObject(name) {
        put("type", "array")
        putJsonObject("items") { put("type", itemType) }
        put("description", description)
    }
}

internal fun Server.tool(name: String, description: String, inputSchema: ToolSchema = schema(), handler: (JsonObject?) -> CallToolResult) {
    addTool(name = name, description = description, inputSchema = inputSchema) { request ->
        withContext(Dispatchers.IO) { handler(request.arguments) }
    }
}

internal fun JsonObject?.str(key: String): String? {
    val element = this?.get(key) ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: throw BadRequest("'$key' must be a single value, not ${element::class.simpleName}")
    return primitive.content
}

internal fun JsonObject?.nonBlank(key: String): String? = str(key)?.takeIf { it.isNotBlank() }

internal fun JsonObject?.int(key: String): Int? = str(key)?.trim()?.toIntOrNull()

internal fun JsonObject?.long(key: String): Long? = str(key)?.trim()?.toLongOrNull()

internal fun JsonObject?.double(key: String): Double? = str(key)?.trim()?.toDoubleOrNull()

internal fun JsonObject?.bool(key: String): Boolean? = when (str(key)) {
    "true" -> true
    "false" -> false
    else -> null
}

internal fun JsonObject?.requireStr(key: String): String = str(key) ?: throw BadRequest("missing required argument '$key'")

internal fun JsonObject?.requireInt(key: String): Int = int(key) ?: throw BadRequest("missing or non-integer argument '$key'")

internal fun JsonObject?.intList(key: String): List<Int>? {
    val array = this?.get(key) as? JsonArray ?: return null
    return array.mapNotNull { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content?.trim()?.toIntOrNull() }
}

internal fun JsonObjectBuilder.putTile(key: String, x: Int, y: Int, plane: Int) {
    putJsonObject(key) {
        put("x", x)
        put("y", y)
        put("plane", plane)
    }
}

internal fun JsonObjectBuilder.putInts(key: String, values: Iterable<Int>) {
    putJsonArray(key) { values.forEach { add(JsonPrimitive(it)) } }
}

internal fun JsonObjectBuilder.putLongs(key: String, values: Iterable<Long>) {
    putJsonArray(key) { values.forEach { add(JsonPrimitive(it)) } }
}

internal fun JsonObjectBuilder.putStrings(key: String, values: Iterable<String>) {
    putJsonArray(key) { values.forEach { add(JsonPrimitive(it)) } }
}

internal fun JsonObjectBuilder.putRows(key: String, rows: Iterable<JsonObject>) {
    putJsonArray(key) { rows.forEach { add(it) } }
}

internal inline fun JsonObjectBuilder.tryPut(warnings: WarningCollector, what: String, put: JsonObjectBuilder.() -> Unit) {
    try {
        put()
    } catch (e: Exception) {
        warnings.add("$what: ${e.message ?: e.javaClass.simpleName}")
    }
}
