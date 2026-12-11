package com.projectx.mcp

import com.projectx.mcp.tools.EngineState
import com.projectx.mcp.tools.onGameTick
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MainLogicTickQueueTest {
    @BeforeTest
    fun emptyTheQueue() {
        while (MainLogicTickQueue.pendingCount() > 0) MainLogicTickQueue.drain()
    }

    @Test
    fun `the queue accepts exactly its capacity and then refuses`() {
        repeat(MainLogicTickQueue.CAPACITY) { assertTrue(MainLogicTickQueue.enqueue {}) }
        assertEquals(MainLogicTickQueue.CAPACITY, MainLogicTickQueue.pendingCount())
        assertFalse(MainLogicTickQueue.enqueue {})
        MainLogicTickQueue.drain()
        assertEquals(0, MainLogicTickQueue.pendingCount())
    }

    @Test
    fun `a drain runs tasks in order and a throwing task does not stop the rest`() {
        val ran = mutableListOf<Int>()
        MainLogicTickQueue.enqueue { ran += 1 }
        MainLogicTickQueue.enqueue { error("boom") }
        MainLogicTickQueue.enqueue { ran += 3 }
        MainLogicTickQueue.drain()
        assertEquals(listOf(1, 3), ran)
    }

    @Test
    fun `one drain runs at most capacity tasks even when tasks enqueue more`() {
        var ran = 0
        lateinit var refill: Runnable
        refill = Runnable {
            ran++
            MainLogicTickQueue.enqueue(refill)
        }
        MainLogicTickQueue.enqueue(refill)
        MainLogicTickQueue.drain()
        assertEquals(MainLogicTickQueue.CAPACITY, ran)
        assertEquals(1, MainLogicTickQueue.pendingCount())
    }

    @Test
    fun `only a running task is on the game thread and a nested drain does nothing`() {
        var inside = false
        var nestedRan = false
        assertFalse(MainLogicTickQueue.isOnGameThread())
        MainLogicTickQueue.enqueue {
            inside = MainLogicTickQueue.isOnGameThread()
            MainLogicTickQueue.enqueue { nestedRan = true }
            MainLogicTickQueue.drain()
            assertFalse(nestedRan)
        }
        MainLogicTickQueue.drain()
        assertTrue(inside)
        assertTrue(nestedRan)
        assertFalse(MainLogicTickQueue.isOnGameThread())
    }

    @Test
    fun `onGameTick inside a drained task runs inline`() {
        var result = 0
        MainLogicTickQueue.enqueue { result = onGameTick { 42 } }
        MainLogicTickQueue.drain()
        assertEquals(42, result)
    }

    @Test
    fun `onGameTick from another thread completes when the game thread drains`() {
        val answer = CompletableFuture.supplyAsync { onGameTick(10_000) { "done" } }
        val deadline = System.currentTimeMillis() + 5_000
        while (!answer.isDone && System.currentTimeMillis() < deadline) {
            MainLogicTickQueue.drain()
            Thread.sleep(5)
        }
        assertEquals("done", answer.get(1, TimeUnit.SECONDS))
    }

    @Test
    fun `onGameTick without a drain times out and the request is cancelled`() {
        var ran = false
        val error = assertFailsWith<EngineState> { onGameTick(50) { ran = true } }
        assertTrue(error.message!!.startsWith("tick_timeout"), error.message)
        MainLogicTickQueue.drain()
        assertFalse(ran)
    }

    @Test
    fun `onGameTick with a full queue reports it`() {
        repeat(MainLogicTickQueue.CAPACITY) { MainLogicTickQueue.enqueue {} }
        val error = assertFailsWith<EngineState> { onGameTick(50) { 1 } }
        assertTrue(error.message!!.startsWith("tick_queue_full"), error.message)
    }

    @Test
    fun `an exception thrown by the block surfaces as itself`() {
        val thrown = IllegalArgumentException("bad")
        val answer = CompletableFuture.supplyAsync { runCatching { onGameTick(10_000) { throw thrown } }.exceptionOrNull() }
        val deadline = System.currentTimeMillis() + 5_000
        while (!answer.isDone && System.currentTimeMillis() < deadline) {
            MainLogicTickQueue.drain()
            Thread.sleep(5)
        }
        assertSame(thrown, answer.get(1, TimeUnit.SECONDS))
    }
}
