package com.projectx.mcp.tools

import com.projectx.script.ConfigurableScript
import com.projectx.script.Script
import com.projectx.script.ScriptConfigStore
import com.projectx.script.ScriptExecutor
import com.projectx.script.ScriptMetadata
import com.projectx.store.RunEnd
import com.projectx.store.RunReports
import com.projectx.store.StartRefusal
import com.projectx.store.StoreNotices
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object ScriptTools {
    private const val STORE_WAIT_MS = 10_000L
    private const val POLL_MS = 100L
    private const val LOCAL_SUFFIX = "(local)"
    private const val STORE_SUFFIX = "(store)"

    internal enum class StartVerdict { KEEP_WAITING, START_AGAIN, REFUSED }

    internal data class Candidate<T>(val item: T, val name: String, val className: String, val local: Boolean)

    private class Snapshot(val running: Boolean, val refusal: StartRefusal?)

    fun register(server: Server): Int {
        server.tool(
            "list_scripts",
            "Every discovered script with whether it is a local developer build, its version, author, running state and runtime.",
        ) { safeJsonCall("list_scripts") { listScripts() } }
        server.tool(
            "reload_scripts",
            "Re-scans store installs (~/.projectx/scripts), the developer folder (~/.projectx/scripts/dev) and the classpath " +
                "without re-injecting. Running scripts keep their old code until restarted: stop, reload, start.",
        ) { safeJsonCall("reload_scripts") { reloadScripts() } }
        server.tool(
            "start_script",
            "[WRITE] Starts a script by name with its saved settings, waiting up to 10 s while the store confirms access or an " +
                "instance is claimed. Result: already_running, started, pending or refused: <reason>.",
            nameSchema(),
        ) { args -> safeJsonCallAsync("start_script") { start(args, restart = false) } }
        server.tool(
            "stop_script",
            "[WRITE] Stops a running script and its children. Result: stopped or not_running.",
            nameSchema(),
        ) { args -> safeJsonCall("stop_script") { stop(args) } }
        server.tool(
            "restart_script",
            "[WRITE] Stops a script and starts a fresh instance so new code and settings take effect, waiting for the store " +
                "like start_script. Result: restarted, pending or refused: <reason>.",
            nameSchema(),
        ) { args -> safeJsonCallAsync("restart_script") { start(args, restart = true) } }
        return 5
    }

    fun findMeta(query: String): ScriptMetadata? {
        val candidates = ScriptExecutor.scripts.values.map {
            Candidate(it, it.name, it.scriptClass.simpleName, ScriptExecutor.isLocal(it.scriptClass))
        }
        return matchScript(query, candidates)
    }

    internal fun <T> matchScript(query: String, candidates: List<Candidate<T>>): T? {
        var text = query.trim()
        var wantLocal: Boolean? = null
        when {
            text.endsWith(LOCAL_SUFFIX, ignoreCase = true) -> wantLocal = true
            text.endsWith(STORE_SUFFIX, ignoreCase = true) -> wantLocal = false
        }
        if (wantLocal != null) text = text.substringBeforeLast('(').trim()
        val pool = candidates.filter { wantLocal == null || it.local == wantLocal }.sortedByDescending { it.local }
        return (
            pool.firstOrNull { it.name.equals(text, ignoreCase = true) }
                ?: pool.firstOrNull { it.className.equals(text, ignoreCase = true) }
                ?: pool.firstOrNull { it.name.contains(text, ignoreCase = true) }
            )?.item
    }

    internal fun verdict(reason: StartRefusal.Reason): StartVerdict = when (reason) {
        StartRefusal.Reason.CHECKING, StartRefusal.Reason.INSTANCE_CHECKING -> StartVerdict.KEEP_WAITING
        StartRefusal.Reason.CONFIRMED, StartRefusal.Reason.INSTANCE_READY -> StartVerdict.START_AGAIN
        else -> StartVerdict.REFUSED
    }

    private fun nameSchema() = schema("name") {
        prop("name", "string", "Display name, simple class name or a substring; suffix (local) or (store) to pick that copy.")
    }

    private fun requireMeta(args: JsonObject?): ScriptMetadata {
        val name = args.str("name")?.takeIf { it.isNotBlank() } ?: throw BadRequest("missing required argument 'name'")
        return onGameTick { findMeta(name) } ?: throw BadRequest("no script matches '$name'")
    }

    private fun running(meta: ScriptMetadata): Boolean = ScriptExecutor.isScriptRunning(meta.scriptClass)

    private fun runtime(meta: ScriptMetadata): String = ScriptExecutor.getScriptRuntimeFormatted(meta.scriptClass) ?: ""

    private fun startFresh(meta: ScriptMetadata) {
        val instance: Script = meta.scriptClass.getDeclaredConstructor().newInstance()
        if (instance is ConfigurableScript) ScriptConfigStore.applyTo(instance)
        ScriptExecutor.activate(instance)
    }

    private fun JsonObjectBuilder.putOutcome(meta: ScriptMetadata, result: String) {
        val (isRunning, runtime) = onGameTick { running(meta) to runtime(meta) }
        put("name", meta.name)
        put("class", meta.scriptClass.name)
        put("result", result)
        put("running", isRunning)
        put("runtime", runtime)
    }

    private fun JsonObjectBuilder.listScripts() {
        val metas = ScriptExecutor.scripts.values.sortedBy { it.name.lowercase() }
        putRows("items", metas.map { meta ->
            buildJsonObject {
                put("name", meta.name)
                put("class", meta.scriptClass.name)
                put("local", ScriptExecutor.isLocal(meta.scriptClass))
                put("version", meta.version)
                put("author", meta.author)
                put("running", running(meta))
                put("runtime", runtime(meta))
            }
        })
    }

    private fun JsonObjectBuilder.reloadScripts() {
        ScriptExecutor.loadScripts()
        val metas = ScriptExecutor.scripts.values.sortedBy { it.name.lowercase() }
        put("count", metas.size)
        putRows("items", metas.map { meta ->
            buildJsonObject {
                put("name", meta.name)
                put("local", ScriptExecutor.isLocal(meta.scriptClass))
                put("running", running(meta))
            }
        })
    }

    private fun JsonObjectBuilder.stop(args: JsonObject?) {
        val meta = requireMeta(args)
        val result = if (!running(meta)) {
            "not_running"
        } else {
            RunReports.markStop(meta.scriptClass, RunEnd.MANUAL)
            ScriptExecutor.getScriptInstance(meta.scriptClass)?.stop()
            "stopped"
        }
        putOutcome(meta, result)
    }

    private fun JsonObjectBuilder.start(args: JsonObject?, restart: Boolean) {
        val meta = requireMeta(args)
        val success = if (restart) "restarted" else "started"
        val first = onGameTick {
            if (!restart && running(meta)) return@onGameTick "already_running" to null
            if (restart && running(meta)) {
                RunReports.markStop(meta.scriptClass, RunEnd.MANUAL)
                ScriptExecutor.getScriptInstance(meta.scriptClass)?.stop()
            }
            val baseline = StoreNotices.refusal
            startFresh(meta)
            (if (running(meta)) success else null) to baseline
        }
        val result = first.first ?: awaitStore(meta, first.second, success)
        putOutcome(meta, result)
    }

    private fun awaitStore(meta: ScriptMetadata, initialRefusal: StartRefusal?, success: String): String {
        var seen = initialRefusal
        var retried = false
        val deadline = System.currentTimeMillis() + STORE_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
            val now = onGameTick { Snapshot(running(meta), StoreNotices.refusal) }
            if (now.running) return success
            val refusal = now.refusal
            if (refusal == null || refusal === seen || !names(refusal, meta)) continue
            seen = refusal
            when (verdict(refusal.reason)) {
                StartVerdict.KEEP_WAITING -> Unit
                StartVerdict.START_AGAIN -> if (!retried) {
                    retried = true
                    onGameTick { if (!running(meta)) startFresh(meta) }
                }
                StartVerdict.REFUSED -> return "refused: ${refusal.reason.name.lowercase()}"
            }
        }
        return "pending"
    }

    private fun names(refusal: StartRefusal, meta: ScriptMetadata): Boolean =
        refusal.script.equals(meta.name, ignoreCase = true) || refusal.script == meta.scriptClass.name ||
            refusal.script.equals(meta.scriptClass.simpleName, ignoreCase = true)
}
