package com.projectx.misc

import com.projectx.diag.CrashForensics
import com.projectx.game.chat.MessageType
import com.projectx.profiling.JfrManager
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Every public JVM name and descriptor the misc unit ships, as compiled scripts and Java callers link against them. */
class MiscApiSurfaceTest {
    private sealed interface Member {
        val owner: String
        val name: String
        val static: Boolean
    }

    private data class FieldMember(override val owner: String, override val name: String, override val static: Boolean, val type: String) : Member

    private data class CallMember(override val owner: String, override val name: String, override val static: Boolean, val descriptor: String) : Member

    private val members: List<Member> by lazy { parse(resource("/api/engine-misc.txt")) }

    @Test
    fun `the surface lists every class of the unit`() {
        assertEquals(65, members.map { it.owner }.distinct().size)
    }

    @Test
    fun `every listed member exists with its exact descriptor and static-ness`() {
        val problems = members.mapNotNull(::problemWith)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `crash forensics declares the private static native the bootstrap registers`() {
        val native = CrashForensics::class.java.getDeclaredMethod("breadcrumbNative", String::class.java, Long::class.javaPrimitiveType)
        assertEquals(Void.TYPE, native.returnType)
        val modifiers = native.modifiers
        assertTrue(Modifier.isPrivate(modifiers) && Modifier.isStatic(modifiers) && Modifier.isNative(modifiers))
    }

    @Test
    fun `the profiler's start and dump carry the synchronized flag`() {
        for (name in listOf("start", "stopAndDump")) {
            assertTrue(Modifier.isSynchronized(JfrManager::class.java.getDeclaredMethod(name).modifiers), name)
        }
    }

    @Test
    fun `message types keep their 123 public constants`() {
        val constants = MessageType::class.java.declaredFields.filter { it.isEnumConstant && Modifier.isPublic(it.modifiers) }
        assertEquals(123, constants.size)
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
        val isConstructor = member.name == member.owner.substringAfterLast('.')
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
