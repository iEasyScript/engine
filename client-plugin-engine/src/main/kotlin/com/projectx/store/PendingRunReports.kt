package com.projectx.store

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.projectx.util.JsonFileManager
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.time.Duration
import java.util.UUID
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Run reports waiting for the website, one file each so several clients can share the folder. Claiming renames the
 * file, so no report is sent twice; a client's unfinished runs wait in `open-<pid>.json` until that client is gone.
 */
internal class PendingRunReports(private val dir: Path) {
    class Claimed(val file: Path, val body: JsonObject)

    fun add(body: JsonObject): Path {
        Files.createDirectories(dir)
        val file = dir.resolve("$REPORT_PREFIX${UUID.randomUUID()}$JSON")
        JsonFileManager.writeAtomically(file, body.toString())
        return file
    }

    fun pending(): List<Path> = files { it.startsWith(REPORT_PREFIX) && it.endsWith(JSON) }

    fun claimAll(): List<Claimed> = pending().mapNotNull(::claim)

    fun claim(file: Path): Claimed? {
        val claimed = file.resolveSibling(file.name + SENDING)
        try {
            Files.move(file, claimed, ATOMIC_MOVE)
        } catch (_: IOException) {
            return null
        }
        val body = readObject(claimed)
        if (body == null) {
            Files.deleteIfExists(claimed)
            return null
        }
        return Claimed(claimed, body)
    }

    fun done(claimed: Claimed) {
        Files.deleteIfExists(claimed.file)
    }

    fun giveBack(claimed: Claimed) {
        release(claimed.file)
    }

    fun recoverStaleClaims(now: Long) {
        files { it.startsWith(REPORT_PREFIX) && it.endsWith(SENDING) }
            .filter { now - lastModified(it) > STALE_CLAIM.toMillis() }
            .forEach(::release)
    }

    fun checkpoint(pid: Long, runs: List<JsonObject>) {
        val file = openFile(pid)
        if (runs.isEmpty()) {
            Files.deleteIfExists(file)
            return
        }
        Files.createDirectories(dir)
        val array = JsonArray().apply { runs.forEach { add(it) } }
        JsonFileManager.writeAtomically(file, array.toString())
    }

    fun recoverOpenRuns(selfPid: Long, now: Long, alive: (Long) -> Boolean): Int {
        var recovered = 0
        for (file in files { OPEN.matches(it) }) {
            val pid = OPEN.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull() ?: continue
            val abandoned = pid == selfPid || !alive(pid) || now - lastModified(file) > STALE_OPEN.toMillis()
            if (!abandoned) continue
            for (run in readRuns(file)) {
                add(run)
                recovered++
            }
            Files.deleteIfExists(file)
        }
        return recovered
    }

    private fun files(named: (String) -> Boolean): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { entries -> entries.filter { it.isRegularFile() && named(it.name) }.toList() }
    }

    private fun release(claimedFile: Path) {
        try {
            Files.move(claimedFile, claimedFile.resolveSibling(claimedFile.name.removeSuffix(SENDING)), ATOMIC_MOVE)
        } catch (_: IOException) {
        }
    }

    private fun openFile(pid: Long): Path = dir.resolve("open-$pid$JSON")

    private fun lastModified(file: Path): Long = try {
        Files.getLastModifiedTime(file).toMillis()
    } catch (_: IOException) {
        0L
    }

    private fun readObject(file: Path): JsonObject? = try {
        JsonParser.parseString(Files.readString(file)).takeIf { it.isJsonObject }?.asJsonObject
    } catch (_: Exception) {
        null
    }

    private fun readRuns(file: Path): List<JsonObject> = try {
        JsonParser.parseString(Files.readString(file)).takeIf { it.isJsonArray }?.asJsonArray
            ?.filter { it.isJsonObject }?.map { it.asJsonObject }.orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    private companion object {
        const val REPORT_PREFIX = "run-"
        const val JSON = ".json"
        const val SENDING = ".sending"
        val OPEN = Regex("""open-(\d+)\.json""")
        val STALE_CLAIM: Duration = Duration.ofMinutes(2)
        val STALE_OPEN: Duration = Duration.ofMinutes(5)
    }
}
