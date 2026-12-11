package com.projectx.profiling

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.input.Key
import com.projectx.util.JsonFileManager
import com.projectx.util.Logger
import com.projectx.util.random
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

class PlayerProfiles {
    companion object {
        private const val MAX_FILE_NAME = 100
        private val reservedCharacters = Regex("""[<>:"/\\|?*]""")
        private val whitespace = Regex("""\s+""")

        val DEFAULTS: PlayerProfile = PlayerProfile()

        private val profiles = ConcurrentHashMap<String, PlayerProfile>()

        fun get(): PlayerProfile {
            val name = Bootstrap.client.loggedInPlayer.getPlayerName() ?: return DEFAULTS
            return getByName(name)
        }

        /** The first lookup of a name loads (or creates) its profile and saves it, so later edits to it can be persisted. */
        fun getByName(name: String): PlayerProfile = profiles.computeIfAbsent(name) { loaded(it).also { profile -> save(it, profile) } }

        internal fun fileNameFor(name: String): String =
            name.replace(reservedCharacters, "_").replace(whitespace, "_").take(MAX_FILE_NAME).lowercase()

        private fun fileFor(name: String) = File(System.getProperty("user.home"), ".projectx/profiles/${fileNameFor(name)}.json")

        private fun loaded(name: String): PlayerProfile {
            val file = fileFor(name)
            val profile = if (file.isFile && file.length() > 0) read(file) else PlayerProfile()
            return profile.apply { applyDefaults() }
        }

        private fun read(file: File): PlayerProfile = try {
            JsonFileManager.loadJsonFile<PlayerProfile?>(file, PlayerProfile::class.java) ?: PlayerProfile()
        } catch (e: Exception) {
            Logger.handle(e)
            PlayerProfile()
        }

        private fun save(name: String, profile: PlayerProfile) {
            try {
                JsonFileManager.saveJsonFile(profile, fileFor(name))
            } catch (e: Exception) {
                Logger.handle(e)
            }
        }
    }
}

class PlayerProfile {
    var afkLogoutRefreshSeconds: Int = random(210, 250)
    var afkLogoutRefreshVariance: Int = random(15, 23)
    var afkLogoutRefreshKey: Key = KEEP_ALIVE_KEYS[random(KEEP_ALIVE_KEYS.size)]
    var gaussVariance: Double = 0.4
    var walkPathClickTime: Int = random(2200, 4100)
    var futurePathStepMin: Int = random(10, 13)
    var futurePathStepMax: Int = random(futurePathStepMin + 3, 20)
    var walkPathDeviation: Int = random(1, 3)
    var minimapWalkPerc: Int = random(10, 60)
    var interactDistanceRange: Int = random(16, 20)
    var synthInputEnabled: Boolean = false
    var synthShadowDoActions: Boolean = true
    var synthModelPlayer: String = ""
    var synthVisualizerEnabled: Boolean = true
    var synthSendToServer: Boolean = true
    var synthIdlePauseMinMs: Long = random(700L, 2200L)
    var synthIdlePauseMaxMs: Long = minOf(synthIdlePauseMinMs + random(1800L, 6000L), MAX_IDLE_PAUSE_MS)

    /** Gson writes an explicit JSON null straight into a field; give such fields the defaults' value. */
    fun applyDefaults() {
        for (field in PlayerProfile::class.java.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            if (field.get(this) == null) field.set(this, field.get(PlayerProfiles.DEFAULTS))
        }
    }

    /** The keep-alive window, clamped on read so profiles saved with intervals past the idle logout still beat it. */
    val afkLogoutMinMillis: Long get() = (refreshSeconds() - refreshVariance()) * 1000L

    val afkLogoutMaxMillis: Long get() = (refreshSeconds() + refreshVariance()) * 1000L

    private fun refreshSeconds() = afkLogoutRefreshSeconds.coerceIn(MIN_REFRESH_SECONDS, MAX_REFRESH_SECONDS)

    private fun refreshVariance() = afkLogoutRefreshVariance.coerceIn(0, MAX_REFRESH_VARIANCE_SECONDS)

    private companion object {
        const val IDLE_LOGOUT_SECONDS = 300
        const val MAX_REFRESH_VARIANCE_SECONDS = 25
        const val MAX_REFRESH_SECONDS = IDLE_LOGOUT_SECONDS - MAX_REFRESH_VARIANCE_SECONDS - 25
        const val MIN_REFRESH_SECONDS = 120
        private const val MAX_IDLE_PAUSE_MS = 12_000L
        private val KEEP_ALIVE_KEYS = listOf(Key.LALT, Key.LCTRL, Key.PAGEDOWN, Key.PAGEUP)
    }
}
