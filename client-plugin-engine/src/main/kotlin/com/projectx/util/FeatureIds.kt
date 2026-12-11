package com.projectx.util

import world.gregs.voidps.gameval.Gameval

/** Gameval ids a feature needs, resolved once; a missing name switches the feature off instead of failing class load. */
class FeatureIds<T : Any>(private val feature: String, resolve: () -> T) {
    private val value: T?
    private val failure: Throwable?

    @Volatile
    private var reported = false

    init {
        var resolved: T? = null
        var caught: Throwable? = null
        try {
            resolved = resolve()
        } catch (t: Throwable) {
            caught = t
        }
        value = resolved
        failure = caught
    }

    val disabled: Boolean get() = failure != null

    fun get(): T? {
        value?.let { return it }
        if (!reported) {
            reported = true
            report()
        }
        return null
    }

    private fun report() {
        val reason = failure?.let { it.message ?: it.toString() } ?: "nothing resolved"
        println("[$feature] DISABLED: $reason")
        println("[$feature]   gameval names came from ${Gameval.sourceDescription}")
        println("[$feature]   the feature stays off for this session; re-dump the gamevals and restart")
    }
}
