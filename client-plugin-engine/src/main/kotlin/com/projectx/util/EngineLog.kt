package com.projectx.util

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList

object EngineLog {
    const val MAX_LINES = 100

    private val fileStamp = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss-SSS")
    private val lineStamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    private val stdout: PrintStream by lazy { PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8) }
    private val stderr: PrintStream by lazy { PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8) }

    val lines: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()

    var file: File? = null
        private set

    private var capture: StampingStream? = null

    fun install() {
        try {
            close()
            val dir = File(System.getProperty("user.home"), ".projectx/logs").apply { mkdirs() }
            val pid = ProcessHandle.current().pid()
            val now = LocalDateTime.now()
            val target = File(dir, "projectx-${now.format(fileStamp)}-$pid.log")
            file = target
            lines += "Logging Initialized at ${now.format(lineStamp)}"
            val stream = StampingStream(FileOutputStream(target, false))
            capture = stream
            System.setOut(stream)
            System.setErr(stream)
            println("[Engine] ${EngineBuild.describe()} pid $pid")
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun close() {
        val active = capture ?: return
        System.setOut(stdout)
        System.setErr(stderr)
        active.close()
        capture = null
    }

    private fun remember(line: String) {
        lines += line
        while (lines.size > MAX_LINES) lines.removeAt(0)
    }

    /** Stamps each println, writes it to the log file, echoes it to the real stdout and keeps it in [lines]. */
    class StampingStream(out: OutputStream) : PrintStream(out, true, Charsets.UTF_8) {
        override fun println(x: String?) = stamp(x.toString())

        override fun println(x: Any?) = stamp(x.toString())

        override fun println() = stamp("")

        private fun stamp(text: String) {
            val line = "[${LocalDateTime.now().format(lineStamp)}] $text"
            synchronized(this) {
                super.println(line)
                stdout.println(line)
                remember(line)
            }
        }
    }
}
