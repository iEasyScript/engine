package com.projectx.mcp

import java.util.concurrent.ArrayBlockingQueue

/** Work handed to the game thread by the MCP tools; the client main-logic hook runs it once per frame. */
object MainLogicTickQueue {
    const val CAPACITY = 64

    private val queue = ArrayBlockingQueue<Runnable>(CAPACITY)
    private val draining = ThreadLocal.withInitial { false }

    fun isOnGameThread(): Boolean = draining.get()

    fun enqueue(task: Runnable): Boolean = queue.offer(task)

    fun drain() {
        if (draining.get()) return
        draining.set(true)
        try {
            repeat(CAPACITY) {
                val task = queue.poll() ?: return
                runGuarded(task)
            }
        } finally {
            draining.set(false)
        }
    }

    fun pendingCount(): Int = queue.size

    private fun runGuarded(task: Runnable) {
        try {
            task.run()
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }
}
