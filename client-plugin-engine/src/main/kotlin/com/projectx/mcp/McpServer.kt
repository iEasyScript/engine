package com.projectx.mcp

import com.projectx.mcp.tools.ActionTools
import com.projectx.mcp.tools.ContentTools
import com.projectx.mcp.tools.Cs2Tools
import com.projectx.mcp.tools.EntityTools
import com.projectx.mcp.tools.ExploreTools
import com.projectx.mcp.tools.GameStateTools
import com.projectx.mcp.tools.GrandExchangeTools
import com.projectx.mcp.tools.InterfaceTools
import com.projectx.mcp.tools.InventoryTools
import com.projectx.mcp.tools.LogTools
import com.projectx.mcp.tools.MemoryTools
import com.projectx.mcp.tools.MetaTools
import com.projectx.mcp.tools.PacketLogTools
import com.projectx.mcp.tools.PlayerTools
import com.projectx.mcp.tools.ProjectionTools
import com.projectx.mcp.tools.ScriptTools
import com.projectx.mcp.tools.VarTools
import com.projectx.mcp.tools.WorldTools
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcp
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch

/** The local MCP debug server the overlay switches on and off; agents reach the game through its tools. */
object McpServer {
    const val PORT = 7882

    private const val HOST = "127.0.0.1"
    private const val THREAD_NAME = "mcp-debug-server"
    private const val GRACE_MS = 1_000L
    private const val STOP_TIMEOUT_MS = 5_000L
    private const val JOIN_TIMEOUT_MS = 6_000L

    sealed class State {
        data object Disabled : State() {
            override fun toString() = "Disabled"
        }

        data object Starting : State() {
            override fun toString() = "Starting..."
        }

        data class Listening(val port: Int, val toolCount: Int) : State() {
            override fun toString() = "Listening on $HOST:$port ($toolCount tools)"
        }

        data object Stopping : State() {
            override fun toString() = "Stopping..."
        }

        data class Error(val message: String) : State() {
            override fun toString() = "Error: $message"
        }
    }

    @Volatile
    var state: State = State.Disabled
        private set

    private val lock = Any()
    private var engine: EmbeddedServer<*, *>? = null
    private var serverThread: Thread? = null
    private var stopped: CountDownLatch? = null

    private val toolSets: List<(Server) -> Int> = listOf(
        MemoryTools::register, ProjectionTools::register, EntityTools::register, GameStateTools::register,
        PacketLogTools::register, MetaTools::register, PlayerTools::register, WorldTools::register,
        InterfaceTools::register, VarTools::register, InventoryTools::register, GrandExchangeTools::register,
        ContentTools::register, Cs2Tools::register, ActionTools::register, ExploreTools::register,
        ScriptTools::register, LogTools::register,
    )

    fun start(): Result<Unit> = synchronized(lock) {
        when (state) {
            is State.Listening -> Result.success(Unit)
            State.Starting, State.Stopping -> Result.failure(IllegalStateException("MCP server transition in progress ($state)"))
            State.Disabled, is State.Error -> launch()
        }
    }

    fun stop(): Result<Unit> = synchronized(lock) {
        when (state) {
            State.Disabled -> Result.success(Unit)
            State.Starting, State.Stopping -> Result.failure(IllegalStateException("MCP server transition in progress ($state)"))
            is State.Listening, is State.Error -> shutDown()
        }
    }

    internal fun buildServer(): Server {
        val server = Server(
            Implementation(name = "projectx-debug", version = "1.0.0"),
            ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
        )
        toolSets.forEach { it(server) }
        return server
    }

    private fun launch(): Result<Unit> {
        state = State.Starting
        portInUse()?.let { cause ->
            state = State.Error("port $PORT in use by another client")
            return Result.failure(cause)
        }
        return try {
            val server = buildServer()
            val embedded = embeddedServer(CIO, port = PORT, host = HOST) { mcp { server } }
            embedded.start(wait = false)
            engine = embedded
            val latch = CountDownLatch(1)
            stopped = latch
            serverThread = Thread({ awaitShutdown(latch) }, THREAD_NAME).apply {
                isDaemon = true
                start()
            }
            state = State.Listening(PORT, server.tools.size)
            println("[MCP] debug server listening on $HOST:$PORT with ${server.tools.size} tools")
            Result.success(Unit)
        } catch (t: Throwable) {
            engine?.runCatching { stop(0, 0) }
            engine = null
            state = State.Error("start failed: ${t.message}")
            Result.failure(t)
        }
    }

    private fun awaitShutdown(stopped: CountDownLatch) {
        try {
            stopped.await()
        } catch (_: InterruptedException) {
        }
    }

    private fun portInUse(): Exception? = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(InetAddress.getByName(HOST), PORT))
        }
        null
    } catch (e: Exception) {
        e
    }

    private fun shutDown(): Result<Unit> {
        state = State.Stopping
        return try {
            engine?.stop(GRACE_MS, STOP_TIMEOUT_MS)
            stopped?.countDown()
            serverThread?.join(JOIN_TIMEOUT_MS)
            stopped = null
            engine = null
            serverThread = null
            state = State.Disabled
            println("[MCP] debug server stopped; port $PORT released")
            Result.success(Unit)
        } catch (t: Throwable) {
            state = State.Error("stop failed: ${t.message}")
            Result.failure(t)
        }
    }
}
