package com.projectx.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import world.gregs.voidps.cache.Cache
import java.util.IdentityHashMap
import kotlin.reflect.KProperty1
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties

object ContentTools {
    private const val MAX_DEPTH = 8

    internal class Kind(val lookup: (Int) -> Any?, val count: (() -> Int)?)

    internal val KINDS: Map<String, Kind> = mapOf(
        "npc" to Kind(Cache::npc) { Cache.npcs.size },
        "item" to Kind(Cache::obj) { Cache.objs.size },
        "obj" to Kind(Cache::loc) { Cache.locs.size },
        "loc" to Kind(Cache::loc) { Cache.locs.size },
        "enum" to Kind(Cache::enum) { Cache.enums.size },
        "struct" to Kind(Cache::struct) { Cache.structs.size },
        "param" to Kind(Cache::param) { Cache.params.size },
        "varbit" to Kind(Cache::varbit) { Cache.varbits.size },
        "seq" to Kind(Cache::seq) { Cache.animations.size },
        "bas" to Kind(Cache::bas) { Cache.bas.size },
        "inv" to Kind(Cache::inv) { Cache.invs.size },
        "quest" to Kind(Cache::quest) { Cache.quests.size },
        "varp" to Kind(Cache::varPlayer) { Cache.varPlayers.size },
        "varc" to Kind(Cache::varc) { Cache.varcs.size },
        "varnpc" to Kind(Cache::varNpc) { Cache.varNpcs.size },
        "varclan" to Kind(Cache::varClan) { Cache.varClans.size },
        "varclansetting" to Kind(Cache::varClanSetting) { Cache.varClanSettings.size },
        "vargroup" to Kind(Cache::varGroup) { Cache.varGroups.size },
        "achievement" to Kind(Cache::achievement) { Cache.achievements.size },
        "dbrow" to Kind(Cache::dbRow, null),
        "dbtable" to Kind(Cache::dbTable, null),
        "dbtableindex" to Kind(Cache::dbTableIndex) { Cache.dbTableIndexes.size },
    )

    fun register(server: Server): Int {
        server.tool(
            "get_content_type",
            "Decodes any cache-defined content type by kind and id: ${KINDS.keys.joinToString(", ")}. Returns kind, id and " +
                "fields (every public property; default-valued ones dropped unless verbose).",
            schema("kind", "id") {
                prop("kind", "string", "Content kind, case-insensitive.")
                prop("id", "integer", "Content id.")
                prop("verbose", "boolean", "Keep default-valued fields (null, 0, -1, false, empty).")
            },
        ) { args -> safeJsonCall("get_content_type") { getContent(args) } }
        server.tool(
            "list_content_type",
            "Scans one content kind by id, starting at offset (a start id, not a row count), with an optional name filter. " +
                "dbrow and dbtable cannot be scanned. Returns kind, max_id, count, scanned, truncated and items {id, name} " +
                "or, verbose, {id, fields}.",
            listSchema { prop("kind", "string", "Content kind, case-insensitive (required).") },
        ) { args -> safeJsonCallAsync("list_content_type") { listContent(args) } }
        return 2
    }

    internal fun kindOf(raw: String): Kind = KINDS[raw.lowercase()] ?: throw BadRequest("unknown kind '$raw'; known: ${KINDS.keys.joinToString(", ")}")

    private fun lookup(kind: Kind, id: Int): Any? = try {
        kind.lookup(id)
    } catch (_: Exception) {
        null
    }

    private fun JsonObjectBuilder.getContent(args: JsonObject?) {
        val kindName = args.requireStr("kind")
        val id = args.requireInt("id")
        val decoded = lookup(kindOf(kindName), id) ?: throw EngineState("cache has no ${kindName.lowercase()} $id")
        put("kind", kindName.lowercase())
        put("id", id)
        put("fields", reflect(decoded, args.bool("verbose") ?: false))
    }

    private fun JsonObjectBuilder.listContent(args: JsonObject?) {
        val kindName = args.requireStr("kind")
        val kind = kindOf(kindName)
        val filters = parseListFilters(args)
        val maxId = maxId(kindName.lowercase(), kind)
        val rows = ArrayList<JsonObject>()
        var scanned = 0
        var id = filters.offset
        while (id <= maxId && rows.size < filters.limit) {
            val decoded = lookup(kind, id)
            if (decoded != null) {
                scanned++
                if (matches(decoded, id, filters)) rows += row(decoded, id, filters.verbose)
            }
            id++
        }
        put("kind", kindName.lowercase())
        put("max_id", maxId)
        put("count", rows.size)
        put("scanned", scanned)
        put("truncated", rows.size == filters.limit && id <= maxId)
        putRows("items", rows)
    }

    private fun maxId(name: String, kind: Kind): Int {
        val count = kind.count ?: throw EngineState("$name cannot be scanned: the cache has no whole list of it")
        return try {
            count() - 1
        } catch (e: Exception) {
            throw EngineState("cannot size $name: ${e.message}")
        }
    }

    private fun matches(decoded: Any, id: Int, filters: ListFilters): Boolean {
        if (filters.id != null && filters.id != id) return false
        if (filters.name == null) return true
        return filters.matchesName(nameOf(decoded))
    }

    private fun row(decoded: Any, id: Int, verbose: Boolean): JsonObject = buildJsonObject {
        put("id", id)
        if (verbose) {
            put("fields", reflect(decoded, verbose = true))
        } else {
            nameOf(decoded)?.let { put("name", it) }
        }
    }

    internal fun nameOf(decoded: Any): String? =
        publicProperties(decoded).firstOrNull { it.name == "name" }?.let { runCatching { it.getter.call(decoded) }.getOrNull() as? String }

    internal fun reflect(value: Any, verbose: Boolean): JsonElement = Reflector(verbose).element(value, 0)

    private fun publicProperties(value: Any): List<KProperty1<out Any, *>> = try {
        value::class.memberProperties.filter { it.visibility == KVisibility.PUBLIC }
    } catch (_: Throwable) {
        emptyList()
    }

    private class Reflector(private val verbose: Boolean) {
        private val path = IdentityHashMap<Any, Unit>()

        fun element(value: Any?, depth: Int): JsonElement = when (value) {
            null -> JsonNull
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            is Char -> JsonPrimitive(value.toString())
            is Enum<*> -> JsonPrimitive(value.name)
            is ByteArray -> JsonPrimitive("ByteArray(${value.size})")
            is ShortArray -> array(value.toList(), depth)
            is IntArray -> array(value.toList(), depth)
            is LongArray -> array(value.toList(), depth)
            is FloatArray -> array(value.toList(), depth)
            is DoubleArray -> array(value.toList(), depth)
            is BooleanArray -> array(value.toList(), depth)
            is CharArray -> array(value.toList(), depth)
            is Array<*> -> array(value.toList(), depth)
            is Collection<*> -> array(value, depth)
            is Map<*, *> -> nested(value, depth) { map(value, depth) }
            else -> nested(value, depth) { obj(value, depth) }
        }

        private fun array(values: Iterable<*>, depth: Int) = JsonArray(values.map { element(it, depth + 1) })

        private fun map(value: Map<*, *>, depth: Int) = JsonObject(
            value.entries.filter { it.key != null }.associate { it.key.toString() to element(it.value, depth + 1) },
        )

        private fun obj(value: Any, depth: Int): JsonElement {
            val properties = publicProperties(value)
            if (properties.isEmpty()) return JsonPrimitive("(unserializable ${value.javaClass.simpleName})")
            val fields = LinkedHashMap<String, JsonElement>()
            for (property in properties) {
                val read = try {
                    property.getter.call(value)
                } catch (_: Throwable) {
                    continue
                }
                val json = element(read, depth + 1)
                if (verbose || !isDefault(json)) fields[property.name] = json
            }
            return JsonObject(fields)
        }

        private inline fun nested(value: Any, depth: Int, build: () -> JsonElement): JsonElement {
            if (depth >= MAX_DEPTH || path.containsKey(value)) return JsonPrimitive("(unserializable ${value.javaClass.simpleName})")
            path[value] = Unit
            try {
                return build()
            } finally {
                path.remove(value)
            }
        }
    }

    internal fun isDefault(json: JsonElement): Boolean = when (json) {
        is JsonNull -> true
        is JsonArray -> json.isEmpty()
        is JsonObject -> json.isEmpty()
        is JsonPrimitive -> json.isString && json.content.isEmpty() ||
            !json.isString && json.content in setOf("0", "-1", "0.0", "false")
    }
}
