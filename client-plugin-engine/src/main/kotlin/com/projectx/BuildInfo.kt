package com.projectx

import java.io.File
import java.time.Instant

/** Which engine jar is loaded: its file name and modification time, so a hot-reloaded rebuild shows a new value. */
object BuildInfo {
    private const val UNKNOWN = "unknown"

    val VERSION: String by lazy { describeCodeSource() }

    private fun describeCodeSource(): String = try {
        val location = BuildInfo::class.java.protectionDomain.codeSource?.location ?: return UNKNOWN
        val source = File(location.toURI())
        "${source.name}@${Instant.ofEpochMilli(source.lastModified())}"
    } catch (_: Exception) {
        UNKNOWN
    }
}
