package com.projectx.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

object MetaTools {
    fun register(server: Server): Int {
        server.tool(
            "validate_memory",
            "Says whether an address, and optionally a byte range from it, is mapped in the client process, using the " +
                "platform's fault-tolerant reader. Mapped does not mean the bytes are what you expect. " +
                "Returns addr, size, mapped and, when not mapped, reason. Use abs:0 to test a NULL pointer.",
            schema("address") {
                prop("address", "string", "Hex or decimal; base-relative unless prefixed abs:.")
                prop("size", "integer", "Bytes from the address that must be mapped, default 1.")
            },
        ) { args -> safeJsonCall("validate_memory") { validate(args) } }
        return 1
    }

    private fun JsonObjectBuilder.validate(args: JsonObject?) {
        val raw = args.str("address") ?: throw BadRequest("missing required argument 'address'")
        val address = try {
            MemoryTools.resolveAddress(raw)
        } catch (_: NumberFormatException) {
            throw BadRequest("cannot parse address '$raw'")
        }
        val size = (args.long("size") ?: 1L).coerceAtLeast(1L)
        putHex("addr", address)
        put("size", size)
        val reason = when {
            address == 0L -> "NULL pointer"
            address < 0L -> "negative address"
            else -> try {
                MemoryTools.validateAddress(address, size)
                null
            } catch (e: IllegalStateException) {
                e.message
            }
        }
        put("mapped", reason == null)
        reason?.let { put("reason", it) }
    }
}
