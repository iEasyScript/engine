package com.projectx.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import java.io.File
import java.io.RandomAccessFile

object LogTools {
    private const val TAIL_BYTES = 1L shl 20
    private const val DEFAULT_LINES = 100
    private const val MAX_LINES = 2000
    private val ERROR_MARKERS = listOf(
        "exception", "error", "sigsegv", "caused by", "<clinit>", "noclassdeffound", "fatal", "timed out", "failed",
    )
    private const val STACK_FRAME = "\tat "

    fun register(server: Server): Int {
        server.tool(
            "read_logs",
            "Tails the newest engine log (~/.projectx/logs/projectx-*.log), optionally filtered; the quickest way to spot " +
                "crashes, exception loops and stuck states. Returns file, size, returned and lines.",
            schema {
                prop("lines", "integer", "Lines to return from the end, default $DEFAULT_LINES, max $MAX_LINES.")
                prop("grep", "string", "Keep only lines containing this text (case-insensitive).")
                prop("errors_only", "boolean", "Keep only lines that look like errors or stack frames.")
            },
        ) { args -> safeJsonCallAsync("read_logs") { readLogs(args) } }
        return 1
    }

    internal fun logsDirectory(): File = File(File(System.getProperty("user.home"), ".projectx"), "logs")

    internal fun newestLog(directory: File): File? =
        directory.listFiles { file -> file.isFile && file.name.startsWith("projectx-") && file.name.endsWith(".log") }
            ?.maxByOrNull { it.lastModified() }

    internal fun tailLines(file: File, maxBytes: Long = TAIL_BYTES): List<String> = RandomAccessFile(file, "r").use { raf ->
        val start = (raf.length() - maxBytes).coerceAtLeast(0)
        val bytes = ByteArray((raf.length() - start).toInt())
        raf.seek(start)
        raf.readFully(bytes)
        val lines = String(bytes, Charsets.UTF_8).split('\n').map { it.removeSuffix("\r") }
        if (start > 0) lines.drop(1) else lines
    }

    internal fun select(lines: List<String>, grep: String?, errorsOnly: Boolean, keep: Int): List<String> =
        lines.asSequence()
            .filter { grep == null || it.contains(grep, ignoreCase = true) }
            .filter { !errorsOnly || looksLikeError(it) }
            .filter { it.isNotBlank() }
            .toList()
            .takeLast(keep)

    private fun looksLikeError(line: String): Boolean =
        line.startsWith(STACK_FRAME) || line.contains(STACK_FRAME) || ERROR_MARKERS.any { line.contains(it, ignoreCase = true) }

    private fun JsonObjectBuilder.readLogs(args: JsonObject?) {
        val keep = (args.int("lines") ?: DEFAULT_LINES).coerceIn(1, MAX_LINES)
        val log = newestLog(logsDirectory())
        if (log == null) {
            put("file", "")
            put("returned", 0)
            putStrings("lines", emptyList())
            return
        }
        val lines = select(tailLines(log), args.nonBlank("grep"), args.bool("errors_only") ?: false, keep)
        put("file", log.name)
        put("size", log.length())
        put("returned", lines.size)
        putStrings("lines", lines)
    }
}
