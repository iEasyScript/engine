package com.projectx.profiling

import jdk.jfr.Recording
import jdk.jfr.RecordingState
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.text.ParseException
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import jdk.jfr.Configuration as JfrConfiguration

object JfrManager {
    private const val PRESET = "profile"
    private val SAMPLE_PERIOD: Duration = Duration.ofMillis(10)
    private val CONTENDED_EVENTS = listOf(
        "jdk.JavaMonitorWait",
        "jdk.JavaMonitorEnter",
        "jdk.ThreadPark",
        "jdk.ObjectAllocationInNewTLAB",
        "jdk.ObjectAllocationOutsideTLAB",
    )
    private val dumpStamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    @Volatile
    private var recording: Recording? = null

    @Volatile
    private var lastDump: Path? = null

    fun isRunning(): Boolean = recording?.state == RecordingState.RUNNING

    fun getLastDumpPath(): Path? = lastDump

    @Synchronized
    fun start(): Boolean {
        if (isRunning()) return false
        recording?.close()
        recording = null
        val fresh = newRecording()
        return try {
            enableEvents(fresh)
            fresh.setToDisk(true)
            fresh.start()
            recording = fresh
            true
        } catch (_: Exception) {
            fresh.close()
            false
        }
    }

    @Synchronized
    fun stopAndDump(): Path? {
        val active = recording ?: return null
        try {
            if (active.state == RecordingState.RUNNING) active.stop()
            val target = freshDumpPath()
            active.dump(target)
            lastDump = target
            return target
        } catch (e: IOException) {
            println("[JfrManager] dump failed: ${e.message}")
            return null
        } finally {
            active.close()
            recording = null
        }
    }

    private fun newRecording(): Recording = try {
        Recording(JfrConfiguration.getConfiguration(PRESET))
    } catch (_: IOException) {
        Recording()
    } catch (_: ParseException) {
        Recording()
    }

    private fun enableEvents(recording: Recording) {
        recording.enable("jdk.ExecutionSample").withPeriod(SAMPLE_PERIOD)
        CONTENDED_EVENTS.forEach { recording.enable(it) }
        try {
            recording.enable("jdk.NativeMethodSample")
        } catch (_: Exception) {
        }
    }

    private fun freshDumpPath(): Path {
        val dir = Paths.get(System.getProperty("user.home"), ".projectx", "jfr")
        Files.createDirectories(dir)
        val base = "projectx-${LocalDateTime.now().format(dumpStamp)}"
        var candidate = dir.resolve("$base.jfr")
        var copy = 2
        while (Files.exists(candidate)) candidate = dir.resolve("$base-${copy++}.jfr")
        return candidate
    }
}
