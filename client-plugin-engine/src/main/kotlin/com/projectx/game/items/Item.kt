package com.projectx.game.items

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.interfaces.IFSlot
import com.projectx.game.nxt.entity.GroundItem
import com.projectx.game.nxt.entity.location.SceneObject
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.game.nxt.inventories.ObjVarDomain
import com.projectx.game.target
import com.projectx.script.api.bank
import com.projectx.script.api.equipment
import com.projectx.script.api.interfaces
import com.projectx.script.api.inventory
import com.projectx.script.api.localPlayer
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.type.data.ObjType
import world.gregs.voidps.gameval.Gameval
import world.gregs.voidps.type.Tile

data class Item(
    val id: Int,
    var amount: Int = 1,
    val slot: IFSlot = IFSlot(-1, -1, -1),
    val varDomain: ObjVarDomain? = null,
) {
    val name: String get() = Cache.obj(id)?.name ?: "null"

    val invOps: Array<String?> get() = Cache.obj(id)?.inventoryActions ?: arrayOfNulls(INVENTORY_OPS)

    val isAugmented: Boolean get() = varDomain?.let { it.isValid && it.elementCount > 0 } == true

    fun getDef(): ObjType = Cache.obj(id) ?: ObjType.EMPTY

    fun click(option: Int): Boolean = slot.click(option)

    /** Clicks the op by name; how a name maps to an option depends on which container holds the slot. */
    fun click(option: String): Boolean = when (slot.interfaceId) {
        equipment.interfaceId -> clickWorn(option)
        inventory.interfaceId -> clickCarried(option)
        bank.interfaceId -> clickBanked(option)
        else -> clickLive(option)
    }

    fun useOn(target: Item): Boolean = slot.select() && target.slot.target()

    fun useOn(target: NPC): Boolean = slot.select() && target.target()

    fun useOn(target: SceneObject): Boolean = slot.select() && target.target()

    fun useOn(target: GroundItem): Boolean = slot.select() && target.target()

    fun useOn(tile: Tile): Boolean {
        val player = localPlayer.tile
        if (player.plane != tile.plane || !player.withinDistance(tile, TILE_REACH)) return false
        return slot.select() && tile.target()
    }

    fun useOnTile(x: Int, y: Int, plane: Int): Boolean = useOn(Tile(x, y, plane))

    fun alch(): Boolean = castFromSkillingBook(ALCHEMY_SLOT)

    fun disassemble(): Boolean = castFromSkillingBook(DISASSEMBLE_SLOT)

    /** The varbit from the item at this slot in the live inventory [invId], else the obj param of the same id. */
    fun varDomainVarBit(invId: Int, varbit: Int): Int = liveOrParam(liveVarBit(invId, varbit), varbit)

    fun varDomainVarBit(varbit: Int): Int = liveOrParam(varDomain?.getVarBit(varbit) ?: 0, varbit)

    private fun liveVarBit(invId: Int, varbit: Int): Int {
        if (slot.slotId < 0) return 0
        val manager = Bootstrap.client.inventoryManager
        if (!manager.exists(invId)) return 0
        return manager.getWithInterface(invId, -1, -1).elementAtOrNull(slot.slotId)?.varDomain?.getVarBit(varbit) ?: 0
    }

    private fun liveOrParam(live: Int, varbit: Int): Int =
        if (live != 0) live else getDef().params?.get(varbit) as? Int ?: 0

    private fun clickWorn(option: String): Boolean {
        if (option == REMOVE) return slot.click(1)
        val wornOp = getDef().getEquipOpIdForName(option)
        return if (wornOp >= 0) slot.click(wornOptionFor(wornOp)) else clickLive(option)
    }

    private fun clickCarried(option: String): Boolean {
        liveOption(option)?.let { return slot.click(it) }
        return inventoryOptionFor(getDef().getInvOpIdForName(option))?.let(slot::click) ?: false
    }

    private fun clickBanked(option: String): Boolean {
        liveOption(option)?.let { return slot.click(it) }
        return bankOptionFor(option)?.let(slot::click) ?: false
    }

    /** CS2 can relabel or reorder a slot's ops, so the live op list answers first. */
    private fun clickLive(option: String): Boolean = liveOption(option)?.let(slot::click) ?: false

    private fun liveOption(option: String): Int? = slot.optionIndexOf(option).takeIf { it > 0 }

    private fun castFromSkillingBook(abilitySlot: Int): Boolean {
        val book = skillingAbilities ?: return false
        if (!interfaces.isOpen(book.interfaceId)) return false
        return IFSlot(book.interfaceId, book.componentId, abilitySlot).select() && slot.target()
    }

    companion object {
        const val TILE_REACH = 20

        private const val INVENTORY_OPS = 5
        private const val REMOVE = "Remove"
        private const val ALCHEMY_SLOT = 47
        private const val DISASSEMBLE_SLOT = 189

        private val skillingAbilities: IFSlot? by lazy {
            Gameval.componentHash("toplevel_v2_window_ability_book_magic_skilling:abilities_layer")
                ?.let { IFSlot(it ushr 16, it and 0xFFFF) }
        }

        private val inventoryOptions = intArrayOf(1, 2, 3, 7, 8)

        private val bankOptions = mapOf(
            "Withdraw-1" to 1,
            "Withdraw-5" to 3,
            "Withdraw-10" to 4,
            "Withdraw-All" to 7,
            "Withdraw-X" to 6,
            "Withdraw-Placeholder" to 8,
        )

        internal fun inventoryOptionFor(definitionIndex: Int): Int? = inventoryOptions.getOrNull(definitionIndex)

        internal fun wornOptionFor(definitionIndex: Int): Int = definitionIndex + 2

        internal fun bankOptionFor(name: String): Int? = bankOptions[name]
    }
}
