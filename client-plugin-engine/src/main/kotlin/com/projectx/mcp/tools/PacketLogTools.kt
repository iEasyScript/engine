package com.projectx.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import org.projectx.packetlog.query.PacketQuery
import java.io.File

object PacketLogTools {
    private const val FIND_DEFAULT_LIMIT = 20
    private const val WINDOW_DEFAULT_LIMIT = 300
    private const val MAX_FIELDS = 400
    private const val COVERAGE_ROWS = 30

    fun register(server: Server): Int {
        server.tool(
            "packetlog_find",
            "Finds captured packets by any decoded field (varp, component, script, npc ...) and returns the ticks around " +
                "the first match, to see what the server did when something happened. Works without a client. " +
                "Returns matches, events (up to limit), and anchor/before/after around the first match.",
            schema {
                prop("path", "string", "Decoded field name, e.g. a varp, component, script or npc field.")
                prop("value", "integer", "Value the field must hold.")
                prop("prot", "string", "Prot name to narrow the search.")
                prop("session", "integer", "Capture session id.")
                prop("ticks_after", "integer", "Ticks after the first match to include, default 3.")
                prop("ticks_before", "integer", "Ticks before the first match to include, default 0.")
                prop("limit", "integer", "Matches to return, default $FIND_DEFAULT_LIMIT.")
            },
        ) { args -> safeJsonCallAsync("packetlog_find") { warnings -> find(args, warnings) } }
        server.tool(
            "packetlog_window",
            "Every captured packet in an inclusive tick range of one session, decoded, in order. Returns returned and events.",
            schema("session", "from", "to") {
                prop("session", "integer", "Capture session id.")
                prop("from", "integer", "First tick.")
                prop("to", "integer", "Last tick.")
                prop("prot", "string", "Comma-separated prot names to keep.")
                prop("limit", "integer", "Events to return, default $WINDOW_DEFAULT_LIMIT.")
            },
        ) { args -> safeJsonCallAsync("packetlog_window") { warnings -> window(args, warnings) } }
        server.tool(
            "packetlog_fields",
            "Lists what can be queried: each decoded field with its reference domain and whether it is indexed, plus " +
                "per-prot decode coverage and the captured sessions. Returns sessions, fields, coverage.",
            schema {
                prop("prot", "string", "Only fields of this prot.")
                prop("ref", "string", "Only fields of this reference domain, e.g. VARP, COMPONENT, NPC.")
            },
        ) { args -> safeJsonCallAsync("packetlog_fields") { warnings -> fields(args, warnings) } }
        return 3
    }

    internal fun indexFile(): File = File(File(System.getProperty("user.home"), ".projectx/packetlog"), "query.db")

    private fun <T> withQuery(warnings: WarningCollector, hint: String = "", use: (PacketQuery) -> T): T? {
        val file = indexFile()
        if (!file.isFile) {
            warnings.add("no packet index at ${file.absolutePath}$hint")
            return null
        }
        return PacketQuery(file).use(use)
    }

    private fun JsonObjectBuilder.find(args: JsonObject?, warnings: WarningCollector) {
        val hint = "; build one with the :packetlog packetQuery index task"
        val result = withQuery(warnings, hint) { query ->
            val matches = query.find(
                path = args.nonBlank("path"),
                value = args.long("value"),
                prot = args.nonBlank("prot"),
                sessionId = args.long("session"),
                limit = args.int("limit") ?: FIND_DEFAULT_LIMIT,
            )
            val around = matches.firstOrNull()?.let {
                query.investigate(it, ticksBefore = args.int("ticks_before") ?: 0, ticksAfter = args.int("ticks_after") ?: 3)
            }
            matches to around
        }
        val (matches, around) = result ?: (emptyList<PacketQuery.Event>() to null)
        put("matches", matches.size)
        putStrings("events", matches.map { it.toString() })
        if (around != null) {
            put("anchor", around.anchor.toString())
            putStrings("before", around.before.map { it.toString() })
            putStrings("after", around.after.map { it.toString() })
        }
    }

    private fun JsonObjectBuilder.window(args: JsonObject?, warnings: WarningCollector) {
        val session = args.long("session") ?: throw BadRequest("missing or non-integer argument 'session'")
        val from = args.requireInt("from")
        val to = args.requireInt("to")
        val prots = args.str("prot")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val events = withQuery(warnings) { it.window(session, from, to, prots, limit = args.int("limit") ?: WINDOW_DEFAULT_LIMIT) }.orEmpty()
        put("returned", events.size)
        putStrings("events", events.map { it.toString() })
    }

    private fun JsonObjectBuilder.fields(args: JsonObject?, warnings: WarningCollector) {
        withQuery(warnings) { query ->
            putStrings("sessions", query.sessions())
            putStrings("fields", query.fields(args.nonBlank("prot"), args.nonBlank("ref")).take(MAX_FIELDS).map(::describe))
            putStrings("coverage", query.coverage(COVERAGE_ROWS))
        }
    }

    private fun describe(field: PacketQuery.FieldRef): String =
        "${field.protName}.${field.path} [${field.refDomain}]" + if (field.indexed) " indexed" else ""
}
