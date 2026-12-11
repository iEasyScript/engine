package com.projectx.game.nxt.entity.player

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.nxt.MainState
import com.projectx.game.nxt.entity.PathingEntity
import java.lang.foreign.MemorySegment

class Player(ptr: MemorySegment) : PathingEntity(ptr) {
    companion object {
        /** True while the player is in game, not loading, at the login screen or in the lobby. */
        @JvmStatic
        fun isLoggedIn(): Boolean = Bootstrap.client.mainState == MainState.LOGGED_IN

        /** True while the client sits in the lobby, where `login()` can enter the game. */
        @JvmStatic
        fun isInLobby(): Boolean = Bootstrap.client.mainState == MainState.LOBBY_SCREEN
    }
}
