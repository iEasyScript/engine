package com.projectx.game.interfaces

import com.projectx.game.nxt.DoActionOpcode
import com.projectx.game.nxt.interfaces.InterfaceComponent
import com.projectx.script.api.interfaces

private const val SIXPLUS_OPTION = 6

/**
 * One interface component, or one slot of a container component, that scripts click. Equality is identity:
 * `Item` equality is built on it.
 */
class IFSlot(val interfaceId: Int, val componentId: Int, val slotId: Int = -1) {
    val hash: Int = (interfaceId shl 16) + componentId

    @JvmOverloads
    fun click(option: Int = 1): Boolean {
        if (option <= 0 || !onScreen("COMPONENT")) return false
        componentOpcodeFor(option).fire(option, slotId, hash)
        return true
    }

    fun click(name: String): Boolean {
        val option = optionIndexOf(name)
        return option > 0 && click(option)
    }

    fun optionIndexOf(name: String): Int = component()?.optionIndexOf(name) ?: -1

    val ops: List<String> get() = component()?.ops.orEmpty()

    /** The live component, narrowed to the slot child when this names a container slot; that child carries the item ops. */
    fun component(): InterfaceComponent? {
        if (interfaceId < 0 || componentId < 0) return null
        val root = interfaces.getComponent(interfaceId, componentId)
            ?: interfaces.getComponentRaw(interfaceId, componentId)
            ?: return null
        if (slotId < 0) return root
        return slotChild(root.createdChildren, slotId) { it.slotId } ?: root
    }

    @JvmOverloads
    fun dialogueContinue(param2: Int = -1): Boolean {
        if (!onScreen("DIALOGUE")) return false
        DoActionOpcode.DIALOGUE.fire(0, param2, hash)
        return true
    }

    fun select(): Boolean {
        if (!onScreen("SELECT_COMPONENT")) return false
        DoActionOpcode.SELECT_COMPONENT.fire(0, slotId, hash)
        return true
    }

    fun target(): Boolean {
        if (!onScreen("SELECT_COMPONENT_ITEM")) return false
        DoActionOpcode.SELECT_COMPONENT_ITEM.fire(0, slotId, hash)
        return true
    }

    override fun toString(): String = "IFSlot($interfaceId:$componentId slot $slotId)"

    /** Some windows keep their first component hidden while shown, so a visible raw component also counts. */
    private fun onScreen(kind: String): Boolean {
        val shown = interfaceId >= 0 && componentId >= 0 &&
            (interfaces.getComponent(interfaceId, componentId) != null ||
                interfaces.getComponentRaw(interfaceId, componentId)?.visible == true)
        if (!shown) println("SKIPPED SYNTHETIC $kind $interfaceId:$componentId slot $slotId: not on screen")
        return shown
    }
}

internal fun componentOpcodeFor(option: Int): DoActionOpcode =
    if (option >= SIXPLUS_OPTION) DoActionOpcode.COMPONENT_SIXPLUS else DoActionOpcode.COMPONENT

/** The created child at index [slotId] when it holds that slot, else the first child that does. */
internal fun <C> slotChild(children: List<C>, slotId: Int, slotOf: (C) -> Int): C? =
    children.getOrNull(slotId)?.takeIf { slotOf(it) == slotId } ?: children.firstOrNull { slotOf(it) == slotId }
