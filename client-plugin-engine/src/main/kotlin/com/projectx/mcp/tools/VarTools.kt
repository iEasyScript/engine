package com.projectx.mcp.tools

import com.projectx.game.nxt.Client
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.type.data.VarBitType
import world.gregs.voidps.cache.type.data.VarDomain
import world.gregs.voidps.gameval.Gameval
import java.lang.foreign.MemorySegment

object VarTools {
    private const val MAX_LISTED_VARPS = 50_000

    fun register(server: Server): Int {
        server.tool(
            "get_varp",
            "Value of one player var and the address of its hash-table node. Returns varp_id, varp_name, domain, long, value " +
                "(0 when the var has no node) and node_addr.",
            schema("id") { prop("id", "integer", "Player var id.") },
        ) { args -> safeJsonCall("get_varp") { getVarp(args) } }
        server.tool(
            "get_varbit",
            "Decodes one varbit from its base var (PLAYER and CLIENT domains; 64-bit base vars read whole). Returns varbit_id, " +
                "varbit_name, base_varp, start_bit, end_bit, domain, mask, raw_varp_value, node_addr and decoded_value.",
            schema("id") { prop("id", "integer", "Varbit id.") },
        ) { args -> safeJsonCall("get_varbit") { getVarbit(args, it) } }
        server.tool(
            "get_var_client",
            "Value of one client var and the address of its hash-table node. Returns varc_id, varc_name, domain, long, value " +
                "and node_addr.",
            schema("id") { prop("id", "integer", "Client var id.") },
        ) { args -> safeJsonCall("get_var_client") { getVarc(args) } }
        server.tool(
            "list_varps",
            "Every player var that currently has a node in the hash table. Only id, sort (id or addr, the default), limit and " +
                "offset apply. Returns element_count, bucket_count, count, total, truncated and items {varp_id, varp_name, value, node_addr}.",
            listSchema(),
        ) { args -> safeJsonCall("list_varps") { listVarps(args, it) } }
        server.tool(
            "list_varbits_for_varp",
            "Every varbit defined on a base var, with its current decoded value. Returns base_varp, domain, raw_varp_value, " +
                "count and items {varbit_id, varbit_name, start_bit, end_bit, mask, decoded_value, domain}.",
            schema("base_varp") {
                prop("base_varp", "integer", "Base var id.")
                prop("domain", "string", "Var domain name, default PLAYER (${VarDomain.entries.joinToString(", ")}).")
            },
        ) { args -> safeJsonCall("list_varbits_for_varp") { varbitsFor(args, it) } }
        return 5
    }

    internal fun maskFor(startBit: Int, endBit: Int): Int = VarBitType.BIT_MASKS[(endBit - startBit).coerceIn(0, 31)]

    internal fun decode(raw: Long, startBit: Int, endBit: Int): Int = ((raw shr startBit) and maskFor(startBit, endBit).toLong()).toInt()

    private class DomainReader(val node: (Int) -> MemorySegment?, val int: (Int) -> Int, val long: (Int) -> Long)

    private fun reader(client: Client, domain: VarDomain): DomainReader? = when (domain) {
        VarDomain.PLAYER -> client.playerVarDomain.let { vars ->
            DomainReader({ vars.hashTable.get(it) }, { vars.getVar(it) }, { vars.getVarLong(it) })
        }
        VarDomain.CLIENT -> client.clientVarDomain.let { vars ->
            DomainReader({ vars.hashTable.get(it) }, { vars.getVar(it) }, { vars.getVarLong(it) })
        }
        else -> null
    }

    private fun JsonObjectBuilder.putVar(reader: DomainReader, id: Int, isLong: Boolean) {
        val node = reader.node(id)?.takeIf { it.address() != 0L }
        put("long", isLong)
        put("value", if (node == null) 0L else if (isLong) reader.long(id) else reader.int(id).toLong())
        put("node_addr", fmtAddr(node?.address() ?: 0L))
    }

    private fun isLongVarp(id: Int): Boolean = runCatching { Cache.varPlayer(id)?.long }.getOrNull() == true

    private fun JsonObjectBuilder.getVarp(args: JsonObject?) {
        val client = requireLoggedIn()
        val id = args.requireInt("id")
        put("varp_id", id)
        put("varp_name", Gameval.varp(id) ?: "")
        put("domain", "PLAYER")
        putVar(reader(client, VarDomain.PLAYER)!!, id, isLongVarp(id))
    }

    private fun JsonObjectBuilder.getVarc(args: JsonObject?) {
        val client = requireLoggedIn()
        val id = args.requireInt("id")
        put("varc_id", id)
        put("varc_name", Gameval.varc(id) ?: "")
        put("domain", "CLIENT")
        putVar(reader(client, VarDomain.CLIENT)!!, id, runCatching { Cache.varc(id)?.long }.getOrNull() == true)
    }

    private fun rawBase(reader: DomainReader, domain: VarDomain, baseVar: Int): Long {
        val isLong = when (domain) {
            VarDomain.PLAYER -> isLongVarp(baseVar)
            else -> runCatching { Cache.varc(baseVar)?.long }.getOrNull() == true
        }
        return if (isLong) reader.long(baseVar) else reader.int(baseVar).toLong()
    }

    private fun JsonObjectBuilder.getVarbit(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val id = args.requireInt("id")
        val type = Cache.varbit(id) ?: throw BadRequest("varbit $id is not defined in the cache")
        val domain = type.domain
        val reader = domain?.let { reader(client, it) }
        put("varbit_id", id)
        put("varbit_name", Gameval.varbit(id) ?: "")
        put("base_varp", type.baseVar)
        put("start_bit", type.startBit)
        put("end_bit", type.endBit)
        put("domain", domain?.name ?: "UNKNOWN")
        put("mask", maskFor(type.startBit, type.endBit))
        if (reader == null) {
            warnings.add("only PLAYER and CLIENT varbits can be read")
            put("raw_varp_value", 0)
            put("node_addr", fmtAddr(0L))
            put("decoded_value", 0)
            return
        }
        val node = reader.node(type.baseVar)?.takeIf { it.address() != 0L }
        val raw = if (node == null) 0L else rawBase(reader, domain, type.baseVar)
        put("raw_varp_value", raw)
        put("node_addr", fmtAddr(node?.address() ?: 0L))
        put("decoded_value", decode(raw, type.startBit, type.endBit))
    }

    private fun JsonObjectBuilder.listVarps(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val filters = parseListFilters(args)
        val vars = client.playerVarDomain
        val table = vars.hashTable
        put("element_count", table.elementCount)
        put("bucket_count", table.bucketCount)
        val defined = runCatching { Cache.varPlayers.size }.getOrElse { throw EngineState("cannot size the player var list: ${it.message}") }
        val rows = ArrayList<Triple<Int, Long, Long>>()
        for (id in 0 until minOf(defined, MAX_LISTED_VARPS)) {
            if (filters.id != null && filters.id != id) continue
            try {
                val node = table.get(id)?.takeIf { it.address() != 0L } ?: continue
                val value = if (isLongVarp(id)) vars.getVarLong(id) else vars.getVar(id).toLong()
                rows += Triple(id, value, node.address())
            } catch (e: Exception) {
                warnings.add("varp $id: ${e.message}")
            }
        }
        val sorted = when (filters.sort) {
            "id" -> rows.sortedBy { it.first }
            "addr" -> rows.sortedBy { it.third }
            else -> rows
        }
        val page = sorted.drop(filters.offset).take(filters.limit)
        put("count", page.size)
        put("total", rows.size)
        put("truncated", filters.offset + page.size < rows.size)
        putRows("items", page.map { (id, value, node) ->
            buildJsonObject {
                put("varp_id", id)
                put("varp_name", Gameval.varp(id) ?: "")
                put("value", value)
                put("node_addr", fmtAddr(node))
            }
        })
    }

    private fun JsonObjectBuilder.varbitsFor(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val baseVar = args.requireInt("base_varp")
        val domainName = (args.str("domain") ?: "PLAYER").uppercase()
        val domain = VarDomain.entries.firstOrNull { it.name == domainName }
            ?: throw BadRequest("unknown domain '$domainName'; one of ${VarDomain.entries.joinToString(", ")}")
        val reader = reader(client, domain)
        val raw = if (reader == null) {
            warnings.add("only PLAYER and CLIENT vars can be read; raw_varp_value is 0")
            0L
        } else {
            rawBase(reader, domain, baseVar)
        }
        val bits = VarBitType.baseVarMap[domain]?.get(baseVar).orEmpty().sortedBy { it.id }
        put("base_varp", baseVar)
        put("domain", domain.name)
        put("raw_varp_value", raw)
        put("count", bits.size)
        putRows("items", bits.map { bit ->
            buildJsonObject {
                put("varbit_id", bit.id)
                put("varbit_name", Gameval.varbit(bit.id) ?: "")
                put("start_bit", bit.startBit)
                put("end_bit", bit.endBit)
                put("mask", maskFor(bit.startBit, bit.endBit))
                put("decoded_value", decode(raw, bit.startBit, bit.endBit))
                put("domain", domain.name)
            }
        })
    }
}
