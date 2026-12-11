package com.projectx.mcp.tools

import com.projectx.game.cs2.CS2Executor
import com.projectx.game.cs2.CS2Trace
import com.projectx.game.nxt.OFunctions
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import world.gregs.voidps.gameval.Gameval
import java.io.File
import java.util.regex.PatternSyntaxException

object Cs2Tools {
    private const val DUMPS_ENV = "PROJECTX_DUMPS_DIR"
    private const val DUMP_FOLDER = "cs2-dump"
    private const val SCRIPT_PREFIX = "clientscript-"
    private const val SCRIPT_SUFFIX = ".ts"
    private const val OPCODE_TABLE = "re-resources/symbols/cs2_opcode_handlers.txt"
    private const val DEFAULT_LIMIT = 50
    private const val MAX_LIMIT = 500
    private const val TRACE_ACTIONS = "enable, disable, clear, read, blacklist, unblacklist"
    private val CALLER_KINDS = listOf("varbit", "varp", "interface", "script", "enum", "struct", "dbrow")

    data class OpcodeRow(val opcode: Int, val hex: String, val handlerAddr: Long, val ghidraName: String)

    internal data class Hit(val scriptId: Int, val line: Int, val text: String, val before: List<String>, val after: List<String>)

    @Volatile
    private var dumpDirectory: File? = null

    @Volatile
    private var opcodeRows: List<OpcodeRow>? = null

    fun register(server: Server): Int {
        server.tool(
            "get_cs2_script",
            "Reads the decompiled source of one client script from the local cs2-dump, whole or sliced (head > tail > " +
                "line_range). Returns script_id, path, exists and, when it exists, lines, size_bytes (characters) and source.",
            schema("id") {
                prop("id", "integer", "Client script id.")
                prop("line_range", "string", "\"start-end\", 1-based and inclusive.")
                prop("head", "integer", "First N lines.")
                prop("tail", "integer", "Last N lines.")
            },
        ) { args -> safeJsonCallAsync("get_cs2_script") { getScript(args) } }
        server.tool(
            "search_cs2_scripts",
            "Greps every decompiled client script for a substring or regex, with optional context lines. Returns query, " +
                "regex, case_sensitive, total_files_scanned, count, truncated and items {script_id, line, text, context_before, context_after}.",
            schema("query") {
                prop("query", "string", "Text or regex to find.")
                prop("regex", "boolean", "Treat query as a regex, default false.")
                prop("case_sensitive", "boolean", "Default false.")
                prop("before", "integer", "Context lines before each hit, default 0.")
                prop("after", "integer", "Context lines after each hit, default 0.")
                prop("limit", "integer", "Hits to return, default $DEFAULT_LIMIT, max $MAX_LIMIT.")
            },
        ) { args -> safeJsonCallAsync("search_cs2_scripts") { search(args) } }
        server.tool(
            "get_cs2_opcode_info",
            "Looks up a CS2 opcode in the symbol table and reports its Ghidra handler name. Handler addresses live only in " +
                "the Ghidra database and are not reported. Returns opcode, hex, exists and ghidra_name.",
            schema {
                prop("opcode", "integer", "Opcode number.")
                prop("hex", "string", "Opcode in hex, used when opcode is absent.")
            },
        ) { args -> safeJsonCallAsync("get_cs2_opcode_info") { opcodeInfo(args) } }
        server.tool(
            "find_cs2_callers",
            "Finds client scripts that reference a content id of a kind (${CALLER_KINDS.joinToString(", ")}), by raw id and " +
                "by its gameval name as our decompiler writes it. Returns kind, target_id, patterns, count, truncated and " +
                "items {script_id, line, text}.",
            schema("target_kind", "target_id") {
                prop("target_kind", "string", CALLER_KINDS.joinToString(", "))
                prop("target_id", "integer", "Content id.")
                prop("limit", "integer", "Hits to return, default $DEFAULT_LIMIT, max $MAX_LIMIT.")
            },
        ) { args -> safeJsonCallAsync("find_cs2_callers") { findCallers(args) } }
        server.tool(
            "cs2_executor_status",
            "Whether the engine's CS2 executor is ready (the client has run a script since injection), its queue depth, and " +
                "the execute-hook function address for disassembly. Returns is_ready, pending_count, execute_hook_inner_addr " +
                "and execute_hook_inner_rel.",
        ) { safeJsonCall("cs2_executor_status") { executorStatus() } }
        server.tool(
            "cs2_trace",
            "Controls and reads the CS2 interceptor, a ring of the last script executions with arguments and return values " +
                "(also in Developer > CS2 Trace). Actions: $TRACE_ACTIONS. Returns enabled, action, blacklisted, buffer_size " +
                "and, for read, entries newest first.",
            schema {
                prop("action", "string", "$TRACE_ACTIONS; default read.")
                prop("script_id", "integer", "Filter for read; target for blacklist/unblacklist.")
                prop("limit", "integer", "Entries to return, default $DEFAULT_LIMIT, max $MAX_LIMIT.")
            },
        ) { args -> safeJsonCall("cs2_trace") { trace(args) } }
        return 6
    }

    internal fun dumpCandidates(env: String?, userDir: String): List<File> {
        val here = File(userDir)
        return listOfNotNull(env?.takeIf { it.isNotBlank() }?.let(::File), File(here, DUMP_FOLDER), here.parentFile?.let { File(it, DUMP_FOLDER) })
    }

    private fun requireDumpDirectory(): File {
        dumpDirectory?.let { return it }
        val found = dumpCandidates(System.getenv(DUMPS_ENV), System.getProperty("user.dir")).firstOrNull { it.isDirectory }
            ?: throw EngineState(
                "no decompiled CS2 dump found; run gradlew :tools:cs2 -Pargs=\"decompile-all $DUMP_FOLDER\" or set $DUMPS_ENV",
            )
        dumpDirectory = found
        return found
    }

    internal fun scriptFile(directory: File, id: Int) = File(directory, "$SCRIPT_PREFIX$id$SCRIPT_SUFFIX")

    internal fun scriptFiles(directory: File): List<File> =
        directory.listFiles { file -> file.name.startsWith(SCRIPT_PREFIX) && file.name.endsWith(SCRIPT_SUFFIX) }?.toList().orEmpty()

    internal fun scriptIdOf(file: File): Int = file.name.removePrefix(SCRIPT_PREFIX).removeSuffix(SCRIPT_SUFFIX).toIntOrNull() ?: -1

    internal fun slice(lines: List<String>, head: Int?, tail: Int?, range: String?): List<String> = when {
        head != null -> lines.take(head.coerceAtLeast(0))
        tail != null -> lines.takeLast(tail.coerceAtLeast(0))
        range != null -> {
            val start = range.substringBefore('-').trim().toIntOrNull() ?: 1
            val end = range.substringAfter('-', "").trim().toIntOrNull() ?: lines.size
            if (start > lines.size) throw BadRequest("line_range starts at $start but the script has ${lines.size} lines")
            lines.subList((start - 1).coerceAtLeast(0), end.coerceIn(start.coerceAtLeast(1), lines.size))
        }
        else -> lines
    }

    internal fun search(files: List<File>, pattern: Regex, before: Int, after: Int, limit: Int): List<Hit> {
        val hits = ArrayList<Hit>()
        for (file in files) {
            if (hits.size >= limit) break
            val text = file.readText(Charsets.UTF_8)
            if (!pattern.containsMatchIn(text)) continue
            val lines = text.split('\n').map { it.removeSuffix("\r") }
            for ((index, line) in lines.withIndex()) {
                if (hits.size >= limit) break
                if (!pattern.containsMatchIn(line)) continue
                hits += Hit(
                    scriptIdOf(file), index + 1, line,
                    lines.subList((index - before).coerceAtLeast(0), index),
                    lines.subList(index + 1, (index + 1 + after).coerceAtMost(lines.size)),
                )
            }
        }
        return hits
    }

    internal fun parseOpcodeTable(lines: List<String>): List<OpcodeRow> = lines.mapNotNull { raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
        val parts = line.split('|').map { it.trim() }
        if (parts.size < 4) return@mapNotNull null
        val opcode = parts[0].toIntOrNull() ?: return@mapNotNull null
        val address = parts[2].removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: return@mapNotNull null
        OpcodeRow(opcode, parts[1], address, parts[3])
    }

    internal fun callerPatterns(kind: String, id: Int, gamevalName: String?): List<Regex> {
        val n = Regex.escape(id.toString())
        val first = "\\s*$n\\b"
        val second = "[^,()]*,\\s*$n\\b"
        val raw = when (kind) {
            "varbit" -> listOf("\\bvarbit_$n\\b", "\\b(?:getvarbit|setvarbit)\\($first", "\\bvarbitId\\($first")
            "varp" -> listOf("\\bvarplayer_$n\\b", "\\bvarclient_$n\\b", "\\b(?:getvar|setvar)\\($first")
            "interface" -> listOf("\\binterface_$n\\b", "\\bif_set\\w*\\($second", "\\binterfaceId\\($first", "\\bcomponent\\($first")
            "script" -> listOf("\\bscript$n\\b", "\\b(?:gosub_with_params|gosub)\\($first", "\\bscriptId\\($first")
            "enum" -> listOf("\\b(?:enum_getoutputvalue|enum_getoutputs)\\($first", "\\benumId\\($first")
            "struct" -> listOf("\\bstruct_getparam\\($first", "\\bgetparam\\($second", "\\bstruct\\($first")
            "dbrow" -> listOf("\\bdbrow_getfield\\($first", "\\b$n as dbrow\\b")
            else -> throw BadRequest("target_kind must be one of ${CALLER_KINDS.joinToString(", ")}")
        }
        val named = gamevalName?.takeIf { it.isNotBlank() }?.let { listOf("(?<![\\w])${Regex.escape(it)}(?![\\w])") }.orEmpty()
        return (raw + named).map { Regex(it) }
    }

    private fun gamevalName(kind: String, id: Int): String? = when (kind) {
        "varbit" -> Gameval.varbit(id)
        "varp" -> Gameval.varp(id)
        "interface" -> Gameval.interfaceName(id)
        "script" -> Gameval.name(Gameval.CLIENTSCRIPT, id)?.substringAfterLast(',')?.removeSuffix("]")
        "enum" -> Gameval.enum(id)
        "struct" -> Gameval.struct(id)
        "dbrow" -> Gameval.name(Gameval.DBROW, id)
        else -> null
    }

    private fun limit(args: JsonObject?): Int = (args.int("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

    private fun JsonObjectBuilder.getScript(args: JsonObject?) {
        val id = args.requireInt("id")
        val file = scriptFile(requireDumpDirectory(), id)
        put("script_id", id)
        put("path", file.absolutePath)
        put("exists", file.isFile)
        if (!file.isFile) return
        val text = file.readText(Charsets.UTF_8)
        val lines = text.split('\n')
        put("lines", lines.size)
        put("size_bytes", text.length)
        put("source", slice(lines, args.int("head"), args.int("tail"), args.str("line_range")).joinToString("\n"))
    }

    private fun JsonObjectBuilder.search(args: JsonObject?) {
        val query = args.requireStr("query")
        val isRegex = args.bool("regex") ?: false
        val caseSensitive = args.bool("case_sensitive") ?: false
        val before = (args.int("before") ?: 0).coerceAtLeast(0)
        val after = (args.int("after") ?: 0).coerceAtLeast(0)
        val limit = limit(args)
        val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val pattern = try {
            Regex(if (isRegex) query else Regex.escape(query), options)
        } catch (e: PatternSyntaxException) {
            throw BadRequest("bad regex: ${e.description}")
        }
        val files = scriptFiles(requireDumpDirectory())
        val hits = search(files, pattern, before, after, limit)
        put("query", query)
        put("regex", isRegex)
        put("case_sensitive", caseSensitive)
        put("total_files_scanned", files.size)
        putRows("items", hits.map { hit ->
            buildJsonObject {
                put("script_id", hit.scriptId)
                put("line", hit.line)
                put("text", hit.text)
                if (before > 0) putStrings("context_before", hit.before)
                if (after > 0) putStrings("context_after", hit.after)
            }
        })
        put("count", hits.size)
        put("truncated", hits.size == limit)
    }

    private fun opcodeTable(): List<OpcodeRow> {
        opcodeRows?.let { return it }
        val userDir = File(System.getProperty("user.dir"))
        val tried = listOfNotNull(File(userDir, OPCODE_TABLE), userDir.parentFile?.let { File(it, OPCODE_TABLE) })
        val file = tried.firstOrNull { it.isFile }
            ?: throw EngineState("no CS2 opcode table; tried ${tried.joinToString { it.absolutePath }}")
        return parseOpcodeTable(file.readLines(Charsets.UTF_8)).also { opcodeRows = it }
    }

    private fun JsonObjectBuilder.opcodeInfo(args: JsonObject?) {
        val opcode = args.int("opcode") ?: args.str("hex")?.let { hex ->
            hex.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: throw BadRequest("bad hex opcode '$hex'")
        } ?: throw BadRequest("give opcode or hex")
        val row = opcodeTable().firstOrNull { it.opcode == opcode }
        put("opcode", opcode)
        put("hex", "0x%04x".format(opcode))
        put("exists", row != null)
        row?.let { put("ghidra_name", it.ghidraName) }
    }

    private fun JsonObjectBuilder.findCallers(args: JsonObject?) {
        val kind = args.requireStr("target_kind").lowercase()
        val id = args.requireInt("target_id")
        val limit = limit(args)
        val patterns = callerPatterns(kind, id, gamevalName(kind, id))
        val combined = Regex(patterns.joinToString("|") { "(?:${it.pattern})" })
        val hits = search(scriptFiles(requireDumpDirectory()), combined, 0, 0, limit)
        put("kind", kind)
        put("target_id", id)
        putStrings("patterns", patterns.map { it.pattern })
        put("count", hits.size)
        put("truncated", hits.size == limit)
        putRows("items", hits.map { hit ->
            buildJsonObject {
                put("script_id", hit.scriptId)
                put("line", hit.line)
                put("text", hit.text)
            }
        })
    }

    private fun JsonObjectBuilder.executorStatus() {
        put("is_ready", CS2Executor.isReady())
        put("pending_count", CS2Executor.pendingCount())
        val relative = OFunctions.SCRIPTRUNNER_EXECUTEHOOKINNER
        putHex("execute_hook_inner_addr", processBase() + relative)
        putHex("execute_hook_inner_rel", relative)
    }

    private fun JsonObjectBuilder.trace(args: JsonObject?) {
        val action = (args.str("action") ?: "read").lowercase()
        val scriptId = args.int("script_id")
        when (action) {
            "enable" -> CS2Trace.enabled = true
            "disable" -> CS2Trace.enabled = false
            "clear" -> CS2Trace.clear()
            "read" -> Unit
            "blacklist" -> CS2Trace.addBlacklist(scriptId ?: throw BadRequest("blacklist needs script_id"))
            "unblacklist" -> CS2Trace.removeBlacklist(scriptId ?: throw BadRequest("unblacklist needs script_id"))
            else -> throw BadRequest("unknown action '$action'; one of $TRACE_ACTIONS")
        }
        val entries = CS2Trace.snapshot()
        put("enabled", CS2Trace.enabled)
        put("action", action)
        putInts("blacklisted", CS2Trace.blacklistedIds().sorted())
        put("buffer_size", entries.size)
        if (action != "read") return
        val shown = entries.asReversed().asSequence().filter { scriptId == null || it.scriptId == scriptId }.take(limit(args)).toList()
        putRows("entries", shown.map { entry ->
            buildJsonObject {
                put("seq", entry.seq)
                put("script_id", entry.scriptId)
                putInts("arg_ints", entry.argInts.toList())
                putLongs("arg_longs", entry.argLongs.toList())
                putStrings("arg_strings", entry.argStrings.toList())
                putInts("ret_ints", entry.retInts.toList())
                putLongs("ret_longs", entry.retLongs.toList())
                putStrings("ret_strings", entry.retStrings.toList())
            }
        })
    }
}
