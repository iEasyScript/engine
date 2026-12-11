package com.projectx.util

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonIOException
import java.io.File
import java.io.IOException
import java.io.StringWriter
import java.lang.reflect.Type
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

object JsonFileManager {
    private const val INDENT = "  "
    private const val PART_SUFFIX = ".part"

    @Volatile
    private var current: Gson = GsonBuilder().setPrettyPrinting().create()

    fun setGson(gson: Gson) {
        current = gson
    }

    fun getGson(): Gson = current

    @Throws(IOException::class)
    fun <T> loadJsonFile(file: File, type: Type): T {
        check(file.exists()) { "File ${file.absolutePath} does not exist" }
        return current.fromJson(file.readText(Charsets.UTF_8), type)
    }

    @Throws(JsonIOException::class)
    fun <T> fromJsonString(json: String, type: Type): T = current.fromJson(json, type)

    @Throws(IOException::class)
    fun saveJsonFile(data: Any, file: File) {
        file.absoluteFile.parentFile?.let { Files.createDirectories(it.toPath()) }
        writeAtomically(file.toPath(), indented(data))
    }

    fun toJson(data: Any): String = current.toJson(data)

    /** Writes beside [target] first and then moves into place, so a crash never leaves a truncated file. */
    @Throws(IOException::class)
    internal fun writeAtomically(target: Path, text: String) {
        val part = target.resolveSibling(target.fileName.toString() + PART_SUFFIX)
        Files.writeString(part, text, Charsets.UTF_8)
        try {
            Files.move(part, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(part, target, REPLACE_EXISTING)
        }
    }

    private fun indented(data: Any): String {
        val gson = current
        val out = StringWriter()
        gson.newJsonWriter(out).use { writer ->
            writer.setIndent(INDENT)
            gson.toJson(data, data.javaClass, writer)
        }
        return out.toString()
    }
}
