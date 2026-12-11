package com.projectx.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

object ExploreTools {
    private const val MAX_SCAN_BYTES = 16 * 1024 * 1024
    private const val MAX_COMPARE_BYTES = 1024 * 1024
    private const val DEFAULT_LIMIT = 100
    private const val DEFAULT_DIFF_LIMIT = 200
    private const val MAX_LIMIT = 10_000
    private const val WILDCARD = -1

    internal data class Diff(val offset: Int, val a: Byte, val b: Byte)

    fun register(server: Server): Int {
        server.tool(
            "scan_memory_region",
            "Searches one memory region for a byte pattern of space-separated hex bytes; ?? or ? matches any byte, 0x per " +
                "token is optional. Returns addr, size, pattern, matches, truncated and items {addr, offset_in_region}.",
            schema("address", "size", "pattern") {
                prop("address", "string", "Region start; base-relative unless prefixed abs:.")
                prop("size", "integer", "Region size in bytes, 1..$MAX_SCAN_BYTES.")
                prop("pattern", "string", "e.g. \"48 8B ?? 0x05\".")
                prop("limit", "integer", "Matches to return, default $DEFAULT_LIMIT, max $MAX_LIMIT.")
            },
        ) { args -> safeJsonCall("scan_memory_region") { scanPattern(args) } }
        server.tool(
            "scan_for_value",
            "Scans one memory region for an exact int, long or float (floats compare bit for bit). Returns addr, size, type, " +
                "value, stride, matches, truncated and items {addr, offset_in_region}.",
            schema("address", "size", "type", "value") {
                prop("address", "string", "Region start; base-relative unless prefixed abs:.")
                prop("size", "integer", "Region size in bytes, 1..$MAX_SCAN_BYTES.")
                prop("type", "string", "int, long or float.")
                prop("value", "number", "Value to find, as decimal text.")
                prop("limit", "integer", "Matches to return, default $DEFAULT_LIMIT, max $MAX_LIMIT.")
                prop("stride", "integer", "Step between candidates in bytes, default the type size, at least 1.")
            },
        ) { args -> safeJsonCall("scan_for_value") { scanValue(args) } }
        server.tool(
            "xref_pointer_to",
            "Finds the 8-byte-aligned slots of a region (stepping from its start) that hold a target pointer. Absolute heap " +
                "pointers need abs:. Returns target_addr, region_addr, size, matches, truncated and items.",
            schema("target", "region_address", "size") {
                prop("target", "string", "Pointer value to look for; base-relative unless prefixed abs:.")
                prop("region_address", "string", "Region start; base-relative unless prefixed abs:.")
                prop("size", "integer", "Region size in bytes, 1..$MAX_SCAN_BYTES.")
                prop("limit", "integer", "Matches to return, default $DEFAULT_LIMIT, max $MAX_LIMIT.")
            },
        ) { args -> safeJsonCall("xref_pointer_to") { xref(args) } }
        server.tool(
            "dump_struct_at",
            "Overlays a field list (take the layout from the offset tables) on an address and reads every field in one call. " +
                "Returns addr and fields {name, offset_hex, type, value | error}; one bad field does not fail the rest.",
            schema("address", "fields") {
                prop("address", "string", "Struct address; base-relative unless prefixed abs:.")
                array("fields", "object", "Each {name, offset (hex or decimal string), type}.")
            },
        ) { args -> safeJsonCall("dump_struct_at") { dumpStruct(args) } }
        server.tool(
            "compare_memory",
            "Byte-by-byte diff of two equal-size regions. Returns addr_a, addr_b, size, diff_count, identical, truncated " +
                "and items {offset, byte_a, byte_b}.",
            schema("addr_a", "addr_b", "size") {
                prop("addr_a", "string", "First region; base-relative unless prefixed abs:.")
                prop("addr_b", "string", "Second region; base-relative unless prefixed abs:.")
                prop("size", "integer", "Bytes to compare, 1..$MAX_COMPARE_BYTES.")
                prop("limit", "integer", "Differences to list, default $DEFAULT_DIFF_LIMIT, max $MAX_LIMIT.")
            },
        ) { args -> safeJsonCall("compare_memory") { compare(args) } }
        return 5
    }

    internal fun parsePattern(text: String): IntArray {
        val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) throw BadRequest("pattern is empty")
        return IntArray(tokens.size) { index ->
            val token = tokens[index]
            if (token == "??" || token == "?") return@IntArray WILDCARD
            val digits = token.removePrefix("0x").removePrefix("0X")
            digits.takeIf { it.length in 1..2 }?.toIntOrNull(16) ?: throw BadRequest("bad pattern byte '$token' at position $index")
        }
    }

    internal fun findPattern(bytes: ByteArray, pattern: IntArray, limit: Int): List<Int> {
        val hits = ArrayList<Int>()
        var start = 0
        while (start + pattern.size <= bytes.size && hits.size < limit) {
            if (pattern.indices.all { pattern[it] == WILDCARD || pattern[it] == (bytes[start + it].toInt() and 0xFF) }) hits += start
            start++
        }
        return hits
    }

    internal fun findValue(bytes: ByteArray, type: String, valueText: String, stride: Int, limit: Int): List<Int> {
        if (stride < 1) throw BadRequest("stride must be at least 1")
        val segment = MemorySegment.ofArray(bytes)
        val width = widthOf(type)
        val matches: (Long) -> Boolean = when (type) {
            "int" -> parse(valueText) { it.toInt() }.let { wanted -> { at -> segment.get(ValueLayout.JAVA_INT_UNALIGNED, at) == wanted } }
            "long" -> parse(valueText) { it.toLong() }.let { wanted -> { at -> segment.get(ValueLayout.JAVA_LONG_UNALIGNED, at) == wanted } }
            else -> parse(valueText) { it.toFloat().toRawBits() }.let { wanted ->
                { at -> segment.get(ValueLayout.JAVA_INT_UNALIGNED, at) == wanted }
            }
        }
        val hits = ArrayList<Int>()
        var offset = 0
        while (offset + width <= bytes.size && hits.size < limit) {
            if (matches(offset.toLong())) hits += offset
            offset += stride
        }
        return hits
    }

    internal fun diff(a: ByteArray, b: ByteArray): List<Diff> = a.indices.filter { a[it] != b[it] }.map { Diff(it, a[it], b[it]) }

    private fun widthOf(type: String): Int = when (type) {
        "int", "float" -> 4
        "long" -> 8
        else -> throw BadRequest("type must be int, long or float")
    }

    private fun <T> parse(text: String, convert: (String) -> T): T = try {
        convert(text.trim())
    } catch (_: NumberFormatException) {
        throw BadRequest("cannot parse value '$text'")
    }

    private fun region(args: JsonObject?, key: String, max: Int): Pair<Long, Int> {
        val address = address(args, key)
        val size = args.int("size") ?: throw BadRequest("missing or non-integer argument 'size'")
        if (size !in 1..max) throw BadRequest("size must be 1..$max")
        return address to size
    }

    private fun address(args: JsonObject?, key: String): Long {
        val raw = args.requireStr(key)
        return try {
            MemoryTools.resolveAddress(raw)
        } catch (_: NumberFormatException) {
            throw BadRequest("cannot parse $key '$raw'")
        }
    }

    private fun readRegion(address: Long, size: Int, what: String): ByteArray {
        requireMappedAddress(address, size.toLong(), what)
        val segment = MemoryTools.copy(address, size.toLong())
        return segment.toArray(ValueLayout.JAVA_BYTE)
    }

    private fun limit(args: JsonObject?, default: Int = DEFAULT_LIMIT): Int = (args.int("limit") ?: default).coerceIn(1, MAX_LIMIT)

    private fun JsonObjectBuilder.putMatches(base: Long, found: List<Int>, limit: Int) {
        val hits = found.take(limit)
        put("matches", hits.size)
        put("truncated", found.size > limit)
        putRows("items", hits.map { offset ->
            buildJsonObject {
                putHex("addr", base + offset)
                put("offset_in_region", offset)
            }
        })
    }

    private fun JsonObjectBuilder.scanPattern(args: JsonObject?) {
        val (address, size) = region(args, "address", MAX_SCAN_BYTES)
        val patternText = args.requireStr("pattern")
        val pattern = parsePattern(patternText)
        val limit = limit(args)
        val hits = findPattern(readRegion(address, size, "region"), pattern, limit + 1)
        putHex("addr", address)
        put("size", size)
        put("pattern", patternText)
        putMatches(address, hits, limit)
    }

    private fun JsonObjectBuilder.scanValue(args: JsonObject?) {
        val (address, size) = region(args, "address", MAX_SCAN_BYTES)
        val type = args.requireStr("type").lowercase()
        val width = widthOf(type)
        val valueText = args.requireStr("value")
        val stride = args.int("stride") ?: width
        val limit = limit(args)
        if (stride < 1) throw BadRequest("stride must be at least 1")
        val hits = findValue(readRegion(address, size, "region"), type, valueText, stride, limit + 1)
        putHex("addr", address)
        put("size", size)
        put("type", type)
        put("value", valueText)
        put("stride", stride)
        putMatches(address, hits, limit)
    }

    private fun JsonObjectBuilder.xref(args: JsonObject?) {
        val target = address(args, "target")
        val (address, size) = region(args, "region_address", MAX_SCAN_BYTES)
        val limit = limit(args)
        val hits = findValue(readRegion(address, size, "region"), "long", target.toString(), Long.SIZE_BYTES, limit + 1)
        putHex("target_addr", target)
        putHex("region_addr", address)
        put("size", size)
        putMatches(address, hits, limit)
    }

    private fun JsonObjectBuilder.dumpStruct(args: JsonObject?) {
        val address = address(args, "address")
        val specs = args?.get("fields") as? JsonArray ?: throw BadRequest("missing required argument 'fields'")
        putHex("addr", address)
        putRows("fields", specs.mapIndexed { index, element -> readField(address, index, element) })
    }

    private fun readField(base: Long, index: Int, element: JsonElement): JsonObject {
        val spec = element as? JsonObject ?: throw BadRequest("field $index must be an object {name, offset, type}")
        val name = spec.str("name") ?: throw BadRequest("field $index has no name")
        val offsetText = spec.str("offset") ?: throw BadRequest("field $index has no offset")
        val type = spec.str("type") ?: throw BadRequest("field $index has no type")
        val offset = try {
            MemoryTools.parseNumber(offsetText)
        } catch (_: NumberFormatException) {
            throw BadRequest("field $index has a bad offset '$offsetText'")
        }
        return buildJsonObject {
            put("name", name)
            putHex("offset_hex", offset)
            put("type", type)
            try {
                put("value", MemoryTools.readAt(base + offset, type))
            } catch (e: Exception) {
                put("error", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun JsonObjectBuilder.compare(args: JsonObject?) {
        val a = address(args, "addr_a")
        val (b, size) = region(args, "addr_b", MAX_COMPARE_BYTES)
        val limit = limit(args, DEFAULT_DIFF_LIMIT)
        val diffs = diff(readRegion(a, size, "region a"), readRegion(b, size, "region b"))
        putHex("addr_a", a)
        putHex("addr_b", b)
        put("size", size)
        put("diff_count", diffs.size)
        put("identical", diffs.isEmpty())
        put("truncated", diffs.size > limit)
        putRows("items", diffs.take(limit).map { diff ->
            buildJsonObject {
                put("offset", diff.offset)
                put("byte_a", byteHex(diff.a))
                put("byte_b", byteHex(diff.b))
            }
        })
    }

    private fun byteHex(value: Byte): String = "0x%02x".format(value.toInt() and 0xFF)
}
