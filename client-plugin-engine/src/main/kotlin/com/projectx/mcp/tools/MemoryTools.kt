package com.projectx.mcp.tools

import com.projectx.game.memory.NativeAccess
import com.projectx.game.platform.MemoryReadException
import com.projectx.game.platform.PlatformMemory
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Locale

object MemoryTools {
    private const val STRING_BYTES = 256
    private const val MATRIX_BYTES = 64L
    private const val MAX_COUNT = 1024
    private const val ABSOLUTE_PREFIX = "abs:"
    private val TYPES = listOf("byte", "short", "int", "long", "float", "double", "pointer", "string")

    fun register(server: Server): Int {
        server.tool(
            "read_memory",
            "Reads count consecutive typed values (byte, short, int, long, float, double, pointer, string) at an address. " +
                "Addresses are relative to the process image base unless prefixed abs:, so paste an absolute addr from another tool as abs:0x...",
            schema("address", "type") {
                prop("address", "string", "Hex (0x...) or decimal; base-relative unless prefixed abs:.")
                prop("type", "string", TYPES.joinToString(", "))
                prop("count", "integer", "Values to read, default 1, max $MAX_COUNT.")
            },
        ) { args -> safeCall { readMemory(args) } }
        server.tool(
            "read_struct_field",
            "Reads one typed value at base + offset, for checking a single struct field from the offset tables.",
            schema("base_address", "offset", "type") {
                prop("base_address", "string", "Struct address; base-relative unless prefixed abs:.")
                prop("offset", "string", "Field offset, hex or decimal.")
                prop("type", "string", TYPES.joinToString(", "))
            },
        ) { args -> safeCall { readStructField(args) } }
        server.tool(
            "deref_pointer",
            "Follows a pointer chain: every offset but the last is applied after reading the pointer at the current address; " +
                "the last is added and the result read as final_type. Reports each hop.",
            schema("address", "offsets") {
                prop("address", "string", "Start address; base-relative unless prefixed abs:.")
                array("offsets", "string", "Offsets, hex or decimal, applied in order.")
                prop("final_type", "string", "Type read at the end of the chain, default pointer.")
            },
        ) { args -> safeCall { derefPointer(args) } }
        server.tool(
            "dump_matrix",
            "Shows 16 floats at an address as a column-major 4x4 matrix (rows hold elements r, r+4, r+8, r+12).",
            schema("address") { prop("address", "string", "Matrix address; base-relative unless prefixed abs:.") },
        ) { args -> safeCall { dumpMatrix(resolveAddress(args.requireStr("address"))) } }
        return 4
    }

    fun validateAddress(addr: Long, size: Long) {
        check(addr != 0L) { "address is a NULL pointer" }
        check(addr > 0L) { "address ${hex(addr)} is negative" }
        probe(addr, size)
        if (size > 1) probe(addr + size - 1, size)
    }

    private fun probe(at: Long, size: Long) {
        try {
            check(PlatformMemory.read(at, ByteArray(1), 1)) { "read of ${hex(at)} refused" }
        } catch (e: MemoryReadException) {
            throw IllegalStateException(
                "${hex(at)} ($size bytes) is not mapped; the client may have been re-injected, check get_game_state",
                e,
            )
        }
    }

    fun resolveAddress(raw: String): Long {
        val text = raw.trim()
        if (text.startsWith(ABSOLUTE_PREFIX, ignoreCase = true)) return parseNumber(text.substring(ABSOLUTE_PREFIX.length))
        return NativeAccess.BASE_ADDR.address() + parseNumber(text)
    }

    fun parseNumber(s: String): Long {
        val text = s.trim()
        return if (text.startsWith("0x") || text.startsWith("0X")) text.substring(2).toULong(16).toLong() else text.toLong()
    }

    fun readTyped(seg: MemorySegment, offset: Long, type: String): String = when (type.lowercase()) {
        "byte" -> signedAndHex(seg.get(ValueLayout.JAVA_BYTE, offset).toLong(), 0xFFL)
        "short" -> signedAndHex(seg.get(ValueLayout.JAVA_SHORT_UNALIGNED, offset).toLong(), 0xFFFFL)
        "int" -> signedAndHex(seg.get(ValueLayout.JAVA_INT_UNALIGNED, offset).toLong(), 0xFFFF_FFFFL)
        "long" -> signedAndHex(seg.get(ValueLayout.JAVA_LONG_UNALIGNED, offset), -1L)
        "float" -> seg.get(ValueLayout.JAVA_FLOAT_UNALIGNED, offset).toString()
        "double" -> seg.get(ValueLayout.JAVA_DOUBLE_UNALIGNED, offset).toString()
        "pointer", "ptr" -> pointerText(seg.get(ValueLayout.JAVA_LONG_UNALIGNED, offset))
        "string" -> stringText(seg, offset)
        else -> throw IllegalStateException("unknown type '$type'; supported: ${TYPES.joinToString(", ")}")
    }

    fun typeSize(type: String): Long = when (type.lowercase()) {
        "byte" -> 1
        "short" -> 2
        "int", "float" -> 4
        "string" -> STRING_BYTES.toLong()
        else -> 8
    }

    fun safeCall(block: () -> String): CallToolResult = try {
        textResult(onGameTick(block = block), isError = false)
    } catch (t: Throwable) {
        textResult("ERROR: ${t.javaClass.simpleName}: ${t.message}", isError = true)
    }

    internal fun copy(addr: Long, size: Long): MemorySegment {
        validateAddress(addr, size)
        val bytes = ByteArray(size.toInt())
        check(PlatformMemory.read(addr, bytes, bytes.size)) { "read of ${hex(addr)} ($size bytes) refused" }
        return MemorySegment.ofArray(bytes)
    }

    /** A string may end just before a page that is not mapped, so it is copied up to the first byte that cannot be read. */
    internal fun copyString(addr: Long): MemorySegment {
        validateAddress(addr, 1)
        val bytes = ByteArray(STRING_BYTES)
        val one = ByteArray(1)
        var length = 0
        while (length < STRING_BYTES && readableByte(addr + length, one)) {
            bytes[length++] = one[0]
            if (one[0] == 0.toByte()) break
        }
        return MemorySegment.ofArray(bytes.copyOf(length))
    }

    private fun readableByte(at: Long, into: ByteArray): Boolean = try {
        PlatformMemory.read(at, into, 1)
    } catch (_: MemoryReadException) {
        false
    }

    internal fun readAt(addr: Long, type: String): String {
        val normalized = requireType(type)
        val segment = if (normalized == "string") copyString(addr) else copy(addr, typeSize(normalized))
        return readTyped(segment, 0, normalized)
    }

    private fun requireType(type: String): String {
        val normalized = type.lowercase().let { if (it == "ptr") "pointer" else it }
        if (normalized !in TYPES) throw IllegalStateException("unknown type '$type'; supported: ${TYPES.joinToString(", ")}")
        return normalized
    }

    private fun readMemory(args: JsonObject?): String {
        val address = resolveAddress(args.requireStr("address"))
        val type = requireType(args.requireStr("type"))
        val count = args.int("count") ?: 1
        if (count !in 1..MAX_COUNT) throw BadRequest("count must be 1..$MAX_COUNT")
        val stride = typeSize(type)
        val values = if (type == "string") {
            (0 until count).map { readTyped(copyString(address + it * stride), 0, type) }
        } else {
            val region = copy(address, stride * count)
            (0 until count).map { readTyped(region, it * stride, type) }
        }
        return buildString {
            appendLine("read_memory: $count x $type at ${hex(address)}")
            values.forEachIndexed { index, value -> appendLine(if (count > 1) "[$index] $value" else value) }
        }.trimEnd()
    }

    private fun readStructField(args: JsonObject?): String {
        val base = resolveAddress(args.requireStr("base_address"))
        val offset = parseNumber(args.requireStr("offset"))
        val type = args.requireStr("type")
        val address = base + offset
        return "base ${hex(base)} + offset ${hex(offset)} = ${hex(address)}\n$type: ${readAt(address, type)}"
    }

    private fun derefPointer(args: JsonObject?): String {
        var current = resolveAddress(args.requireStr("address"))
        val offsets = (args?.get("offsets") as? JsonArray ?: throw BadRequest("missing required argument 'offsets'"))
            .map { element -> parseNumber((element as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content ?: throw BadRequest("offsets must be strings")) }
        val finalType = args.str("final_type") ?: "pointer"
        val lines = mutableListOf("start ${hex(current)}")
        offsets.forEachIndexed { index, offset ->
            if (index < offsets.lastIndex) {
                val pointer = copy(current, Long.SIZE_BYTES.toLong()).get(ValueLayout.JAVA_LONG_UNALIGNED, 0)
                lines += "[${hex(current)}] -> ${hex(pointer)}"
                current = pointer + offset
                lines += "  + ${hex(offset)} = ${hex(current)}"
            } else {
                val final = current + offset
                lines += "final ${hex(current)} + ${hex(offset)} = ${hex(final)}"
                lines += "$finalType: ${readAt(final, finalType)}"
            }
        }
        return lines.joinToString("\n")
    }

    internal fun dumpMatrix(address: Long): String = "matrix at ${hex(address)}\n" + matrixText(readMatrix(address))

    internal fun readMatrix(address: Long): FloatArray {
        val segment = copy(address, MATRIX_BYTES)
        return FloatArray(16) { segment.get(ValueLayout.JAVA_FLOAT_UNALIGNED, it * 4L) }
    }

    internal fun matrixText(matrix: FloatArray): String = (0 until 4).joinToString("\n") { row ->
        (0 until 4).joinToString(" ") { col -> "%14.6f".format(Locale.ROOT, matrix[col * 4 + row]) }
    }

    private fun signedAndHex(value: Long, mask: Long): String = "$value (${hex(value and mask)})"

    private fun pointerText(value: Long): String = if (value == 0L) "0x0 (NULL)" else hex(value)

    private fun stringText(seg: MemorySegment, offset: Long): String {
        val available = (seg.byteSize() - offset).coerceIn(0, STRING_BYTES.toLong()).toInt()
        val text = buildString {
            for (i in 0 until available) {
                val byte = seg.get(ValueLayout.JAVA_BYTE, offset + i)
                if (byte == 0.toByte()) break
                append((byte.toInt() and 0xFF).toChar())
            }
        }
        return "\"$text\" (${text.length} chars)"
    }
}
