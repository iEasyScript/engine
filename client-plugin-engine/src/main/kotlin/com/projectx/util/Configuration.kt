package com.projectx.util

import java.io.File
import java.io.IOException
import org.projectx.packetlog.upload.PacketUploader

private const val F12_WINDOWS = 0x7B
private const val F12_SDL = 0x40000045

private val defaultUiToggleKey: Int =
    if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) F12_WINDOWS else F12_SDL

data class PersistentConfig(
    val discordWebhookUrl: String = "",
    val discordEnabled: Boolean = true,
    val systemTrayEnabled: Boolean = true,
    val soundEnabled: Boolean = true,
    val discordUsername: String = "Project X",
    val discordAvatarUrl: String = "",
    val uiToggleKey: Int = defaultUiToggleKey,
    val mcpEnabled: Boolean = false,
    val favoriteScripts: Set<String> = emptySet(),
    val libraryScripts: Set<String>? = null,
    val packetLogEnabled: Boolean = true,
    val packetLogUploadEnabled: Boolean = true,
    val packetLogKeepLocalAfterUpload: Boolean = false,
    val packetLogConsentVersion: Int = 1,
    val packetLogEndpoint: String = PacketUploader.DEFAULT_ENDPOINT,
    val packetLogTextDumpEnabled: Boolean = false,
    val overlayBounds: List<Int>? = null,
)

object Configuration {
    private val lock = Any()

    @Volatile
    private var cached: PersistentConfig? = null

    private val file: File get() = File(System.getProperty("user.home"), ".projectx/config.json")

    val config: PersistentConfig
        get() = cached ?: synchronized(lock) { cached ?: readFromDisk().also { cached = it } }

    fun updateConfig(newConfig: PersistentConfig) {
        synchronized(lock) {
            cached = newConfig
            write(newConfig)
        }
    }

    fun saveFavoriteScripts(names: Set<String>) {
        synchronized(lock) { updateConfig(config.copy(favoriteScripts = names)) }
    }

    fun saveLibraryScripts(names: Set<String>) {
        synchronized(lock) { updateConfig(config.copy(libraryScripts = names)) }
    }

    fun reloadConfig() {
        synchronized(lock) { cached = readFromDisk() }
    }

    private fun readFromDisk(): PersistentConfig {
        val source = file
        if (!source.exists()) return PersistentConfig().also(::write)
        return try {
            JsonFileManager.loadJsonFile<PersistentConfig?>(source, PersistentConfig::class.java)
                ?: unreadable(source, "it holds no settings")
        } catch (e: IOException) {
            println("Failed to load configuration: ${e.message}")
            PersistentConfig()
        } catch (e: RuntimeException) {
            unreadable(source, e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName)
        }
    }

    private fun unreadable(source: File, reason: String): PersistentConfig {
        println("Configuration ${source.absolutePath} could not be read ($reason); using defaults until the next save")
        return PersistentConfig()
    }

    private fun write(config: PersistentConfig) {
        try {
            JsonFileManager.saveJsonFile(config, file)
        } catch (e: IOException) {
            println("Failed to save configuration: ${e.message}")
        }
    }
}
