package com.projectx.script.api

import com.projectx.game.input.Key
import com.projectx.game.input.action.ActionInput
import com.projectx.game.nxt.entity.player.Player
import com.projectx.game.nxt.interfaces.ScreenRect
import com.projectx.script.Script
import com.projectx.util.gaussian
import world.gregs.voidps.gameval.Gameval
import java.util.concurrent.ThreadLocalRandom

private const val SESSION_ATTEMPTS = 3
private const val EXIT_TO_LOBBY = "escape_menu:logout_lobby_button"
private const val CONFIRM_EXIT = "escape_menu:esc_logout_yes_click"
private const val PLAY = "lobbyscreen:login_button"

/**
 * Leaves the game for the lobby through the Escape menu's Exit to Lobby, and returns once the lobby is up. True when
 * the client is in the lobby, straight away when it already was; false when the game would not let go, for example
 * shortly after combat. Java: `Wait.logout`.
 */
@JvmSynthetic
suspend fun Script.logout(): Boolean {
    repeat(SESSION_ATTEMPTS) {
        if (Player.isInLobby()) return true
        if (Player.isLoggedIn()) requestExitToLobby()
        delayUntil(gaussian(25_000L, 3_000L)) { Player.isInLobby() }
    }
    return Player.isInLobby()
}

/**
 * Enters the game from the lobby with its Play button, and returns once the player is in game. True when logged in,
 * straight away when already in game; false when the lobby never offered Play or the game did not load. Java:
 * `Wait.login`.
 */
@JvmSynthetic
suspend fun Script.login(): Boolean {
    repeat(SESSION_ATTEMPTS) {
        if (Player.isLoggedIn()) return true
        delayUntil(gaussian(15_000L, 2_000L)) { onScreen(PLAY) || Player.isLoggedIn() }
        if (pressComponent(PLAY)) delayUntil(gaussian(90_000L, 5_000L)) { Player.isLoggedIn() }
    }
    return Player.isLoggedIn()
}

private suspend fun Script.requestExitToLobby() {
    if (!onScreen(EXIT_TO_LOBBY)) {
        clickKey(Key.ESCAPE)
        delayUntil(gaussian(2500L, 400L)) { onScreen(EXIT_TO_LOBBY) }
    }
    if (!pressComponent(EXIT_TO_LOBBY)) return
    delayUntil(gaussian(4000L, 600L)) { !Player.isLoggedIn() || onScreen(CONFIRM_EXIT) }
    if (onScreen(CONFIRM_EXIT)) pressComponent(CONFIRM_EXIT)
}

private fun visibleRect(component: String): ScreenRect? {
    val hash = Gameval.requireComponentHash(component)
    val live = interfaces.getComponentRaw(hash ushr 16, hash and 0xFFFF) ?: return null
    return live.screenRect?.takeIf { live.visible && it.width > 0 && it.height > 0 }
}

private fun onScreen(component: String) = visibleRect(component) != null

/**
 * Clicks [component] with the mouse, the way a player would, so the game runs the button's own script: a fired
 * component action skips it, and the logout and lobby buttons do all their work there.
 */
private suspend fun Script.pressComponent(component: String): Boolean {
    val rect = visibleRect(component) ?: return false
    val random = ThreadLocalRandom.current()
    val x = rect.x + rect.width / 4 + random.nextInt(maxOf(1, rect.width / 2))
    val y = rect.y + rect.height / 4 + random.nextInt(maxOf(1, rect.height / 2))
    ActionInput.moveMouse(x, y)
    delay(90, 40)
    ActionInput.leftClickDown(x, y)
    delay(70, 25)
    ActionInput.leftClickUp(x, y)
    return true
}
