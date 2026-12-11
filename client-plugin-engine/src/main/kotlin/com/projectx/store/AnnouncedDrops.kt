package com.projectx.store

import java.util.Locale

/** Drops already reported from a chat announcement, so the same item found later in a chest is not reported again. */
internal class AnnouncedDrops(private val holdMillis: Long = 30 * 60_000L) {
    private class Announcement(val at: Long, var remaining: Int)

    private val byName = HashMap<String, ArrayDeque<Announcement>>()

    fun announce(itemName: String, quantity: Int, now: Long) {
        forgetExpired(now)
        if (quantity <= 0) return
        byName.getOrPut(key(itemName)) { ArrayDeque() }.addLast(Announcement(now, quantity))
    }

    fun unannounced(itemName: String, quantity: Int, now: Long): Int {
        forgetExpired(now)
        if (quantity <= 0) return 0
        val name = key(itemName)
        val records = byName[name] ?: return quantity
        var left = quantity
        while (left > 0 && records.isNotEmpty()) {
            val oldest = records.first()
            val used = minOf(left, oldest.remaining)
            oldest.remaining -= used
            left -= used
            if (oldest.remaining == 0) records.removeFirst()
        }
        if (records.isEmpty()) byName.remove(name)
        return left
    }

    private fun forgetExpired(now: Long) {
        val names = byName.entries.iterator()
        while (names.hasNext()) {
            val records = names.next().value
            records.removeAll { now - it.at > holdMillis }
            if (records.isEmpty()) names.remove()
        }
    }

    private fun key(itemName: String) = itemName.lowercase(Locale.ROOT)
}
