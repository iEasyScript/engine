package com.projectx.script.api

import com.projectx.game.nxt.entity.player.Player
import com.projectx.script.Script
import com.projectx.script.Wait
import java.lang.reflect.Modifier
import java.util.function.Consumer
import kotlin.coroutines.Continuation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SessionApiTest {
    @Test
    fun `Java reads the login state as static calls on Player`() {
        for (name in listOf("isLoggedIn", "isInLobby")) {
            val method = Player::class.java.getMethod(name)
            assertTrue(Modifier.isStatic(method.modifiers), name)
            assertEquals(Boolean::class.javaPrimitiveType, method.returnType, name)
        }
    }

    @Test
    fun `Java logs in and out through Wait, with and without a result callback`() {
        for (name in listOf("logout", "login")) {
            assertTrue(Modifier.isStatic(Wait::class.java.getMethod(name).modifiers), name)
            assertTrue(Modifier.isStatic(Wait::class.java.getMethod(name, Consumer::class.java).modifiers), name)
        }
    }

    @Test
    fun `Kotlin's suspend forms are hidden from Java`() {
        val facade = Class.forName("com.projectx.script.api.SessionKt")
        for (name in listOf("logout", "login")) {
            val method = facade.getMethod(name, Script::class.java, Continuation::class.java)
            assertTrue(method.isSynthetic, name)
        }
        assertEquals(setOf("login", "logout"), facade.methods.filter { Modifier.isStatic(it.modifiers) && !it.name.startsWith("access$") }.map { it.name }.toSet())
    }
}
