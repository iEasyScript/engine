package com.projectx.mcp

import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Every public JVM name and descriptor of the MCP unit as shipped in the engine API jar. */
class McpApiSurfaceTest {
    private sealed interface Member {
        val owner: String
        val name: String
        val static: Boolean
    }

    private data class FieldMember(override val owner: String, override val name: String, override val static: Boolean, val type: String) : Member

    private data class CallMember(override val owner: String, override val name: String, override val static: Boolean, val descriptor: String) : Member

    private val members: List<Member> by lazy { parse(resource("/api/engine-mcp.txt")) }

    private val toolObjects = listOf(
        "Action", "Content", "Cs2", "Entity", "Explore", "GameState", "GrandExchange", "Interface", "Inventory", "Log", "Meta",
        "PacketLog", "Player", "Projection", "Script", "Var", "World", "Memory",
    ).map { "com.projectx.mcp.tools.${it}Tools" } + listOf("com.projectx.mcp.McpServer", "com.projectx.mcp.MainLogicTickQueue")

    @Test
    fun `the surface lists every class of the unit`() {
        assertEquals(33, members.map { it.owner }.distinct().size)
    }

    @Test
    fun `every listed member exists with its exact descriptor and static-ness`() {
        val problems = members.mapNotNull(::problemWith)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `no shipped object method became static`() {
        val statics = toolObjects.flatMap { name ->
            Class.forName(name).declaredMethods
                .filter { Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers) && !it.isSynthetic }
                .map { "$name.${it.name}" }
        }
        assertTrue(statics.isEmpty(), statics.joinToString("\n"))
    }

    private fun problemWith(member: Member): String? {
        val owner = runCatching { Class.forName("com.projectx.${member.owner}", false, javaClass.classLoader) }.getOrNull()
            ?: return "${member.owner} is missing"
        return when (member) {
            is FieldMember -> fieldProblem(owner, member)
            is CallMember -> callProblem(owner, member)
        }
    }

    private fun fieldProblem(owner: Class<*>, member: FieldMember): String? {
        val field = owner.declaredFields.firstOrNull { it.name == member.name } ?: return "${member.owner}.${member.name} field is missing"
        return when {
            !Modifier.isPublic(field.modifiers) -> "${member.owner}.${member.name} is not public"
            Modifier.isStatic(field.modifiers) != member.static -> "${member.owner}.${member.name} static should be ${member.static}"
            descriptorOf(field.type) != member.type -> "${member.owner}.${member.name} is ${descriptorOf(field.type)}, expected ${member.type}"
            else -> null
        }
    }

    private fun callProblem(owner: Class<*>, member: CallMember): String? {
        val isConstructor = member.name == "<init>"
        val candidates: List<Executable> = if (isConstructor) owner.declaredConstructors.toList() else owner.declaredMethods.filter { it.name == member.name }
        val found = candidates.firstOrNull { descriptorOf(it) == member.descriptor }
            ?: return "${member.owner}.${member.name}${member.descriptor} is missing (have ${candidates.map(::descriptorOf)})"
        return when {
            !Modifier.isPublic(found.modifiers) -> "${member.owner}.${member.name}${member.descriptor} is not public"
            !isConstructor && Modifier.isStatic(found.modifiers) != member.static ->
                "${member.owner}.${member.name}${member.descriptor} static should be ${member.static}"
            else -> null
        }
    }

    private fun descriptorOf(executable: Executable): String {
        val parameters = executable.parameterTypes.joinToString("") { descriptorOf(it) }
        val returns = when (executable) {
            is Method -> descriptorOf(executable.returnType)
            is Constructor<*> -> "V"
            else -> error("unexpected $executable")
        }
        return "($parameters)$returns"
    }

    private fun descriptorOf(type: Class<*>): String = when {
        type.isArray -> "[" + descriptorOf(type.componentType)
        type == Void.TYPE -> "V"
        type == Int::class.javaPrimitiveType -> "I"
        type == Long::class.javaPrimitiveType -> "J"
        type == Boolean::class.javaPrimitiveType -> "Z"
        type == Byte::class.javaPrimitiveType -> "B"
        type == Short::class.javaPrimitiveType -> "S"
        type == Char::class.javaPrimitiveType -> "C"
        type == Float::class.javaPrimitiveType -> "F"
        type == Double::class.javaPrimitiveType -> "D"
        else -> "L" + type.name.replace('.', '/') + ";"
    }

    private fun resource(path: String): List<String> =
        (javaClass.getResourceAsStream(path) ?: fail("$path is missing")).bufferedReader().readLines()

    private fun parse(lines: List<String>): List<Member> {
        var owner = ""
        return lines.filter { it.isNotBlank() }.mapNotNull { line ->
            if (line.startsWith("[")) {
                owner = line.trim().removeSurrounding("[", "]")
                return@mapNotNull null
            }
            val words = line.trim().split(Regex("\\s+"))
            val static = words.first() == "static"
            val rest = if (static) words.drop(1) else words
            if (rest.first() == "field") FieldMember(owner, rest[1], static, rest[2]) else CallMember(owner, rest[0], static, rest[1])
        }
    }
}
