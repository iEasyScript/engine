package com.projectx.game.interfaces

import com.projectx.game.nxt.interfaces.InterfaceComponent
import com.projectx.script.api.bank
import com.projectx.script.api.interfaces
import com.projectx.util.FeatureIds
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.gameval.Gameval

class Bank {
    companion object {
        const val BANK_INTERFACE_ID = 517
        private const val MISSING = -1

        private val componentNames = listOf(
            "bank_inv", "inventory_click", "share_quick_click", "close_button_layer", "bank_cert_button",
            "tabs_all_button", "side_tab_presets", "side_tab_options", "bank_inv_button", "bank_worn_button",
        )

        private val components: Map<String, Int>? = FeatureIds("Bank") {
            componentNames.associateWith { Gameval.requireComponentId("bank:$it") }
        }.get()

        @JvmStatic val BANK_ITEMS_COMPONENT_ID: Int = component("bank_inv")
        @JvmStatic val BANK_INV_COMPONENT_ID: Int = component("inventory_click")
        @JvmStatic val SHARE_QUICK_COMPONENT_ID: Int = component("share_quick_click")
        @JvmStatic val CLOSE_COMPONENT_ID: Int = component("close_button_layer")
        @JvmStatic val CERT_COMPONENT_ID: Int = component("bank_cert_button")
        @JvmStatic val TABS_ALL_COMPONENT_ID: Int = component("tabs_all_button")
        @JvmStatic val PRESET_TAB_COMPONENT_ID: Int = component("side_tab_presets")
        @JvmStatic val TRANSFER_TAB_COMPONENT_ID: Int = component("side_tab_options")
        @JvmStatic val DEPOSIT_INVENTORY_COMPONENT_ID: Int = component("bank_inv_button")
        @JvmStatic val DEPOSIT_WORN_COMPONENT_ID: Int = component("bank_worn_button")

        private fun component(name: String): Int = components?.get(name) ?: MISSING

        /** The filled item children of a bank component; empty while the bank is closed. */
        @JvmStatic
        fun fetchBankArray(componentId: Int): ArrayList<InterfaceComponent> =
            interfaces.getComponent(BANK_INTERFACE_ID, componentId)?.createdChildren.orEmpty()
                .filterTo(ArrayList()) { it.itemId > 0 && it.stackSize > 0 }

        @JvmStatic
        fun fetchBankItemsArray(): ArrayList<InterfaceComponent> = fetchBankArray(BANK_ITEMS_COMPONENT_ID)

        @JvmStatic
        fun fetchBankInventoryArray(): ArrayList<InterfaceComponent> = fetchBankArray(BANK_INV_COMPONENT_ID)

        @JvmOverloads
        @JvmStatic
        fun doBankAction(componentId: Int, slotId: Int = -1, optionNum: Int = 1): Boolean =
            IFSlot(BANK_INTERFACE_ID, componentId, slotId).click(optionNum)

        internal fun doBankItemsAction(name: String, optionNum: Int): Boolean = bankItemsAction(optionNum) { objName(it) == name }

        internal fun doBankItemsAction(regex: Regex, optionNum: Int): Boolean =
            bankItemsAction(optionNum) { regex.matches(objName(it).orEmpty()) }

        internal fun doBankItemsAction(itemId: Int, optionNum: Int): Boolean = bankItemsAction(optionNum) { it == itemId }

        internal fun doBankInventoryAction(name: String, optionNum: Int): Boolean = bankInventoryAction(optionNum) { objName(it) == name }

        internal fun doBankInventoryAction(regex: Regex, optionNum: Int): Boolean =
            bankInventoryAction(optionNum) { regex.matches(objName(it).orEmpty()) }

        internal fun doBankInventoryAction(itemId: Int, optionNum: Int): Boolean = bankInventoryAction(optionNum) { it == itemId }

        private fun objName(id: Int): String? = Cache.obj(id)?.name

        /**
         * A large bank shows only part of its slots in the window; the bank container holds every slot at the
         * window's index, so a match there is clicked at that slot.
         */
        private fun bankItemsAction(optionNum: Int, matches: (Int) -> Boolean): Boolean {
            val slot = bankItemSlot(
                fetchBankItemsArray().map { it.slotId to it.itemId },
                bank.filter { it.amount > 0 }.map { it.slot.slotId to it.id },
                matches,
            ) ?: return false
            return doBankAction(BANK_ITEMS_COMPONENT_ID, slot, optionNum)
        }

        private fun bankInventoryAction(optionNum: Int, matches: (Int) -> Boolean): Boolean {
            val child = fetchBankInventoryArray().firstOrNull { matches(it.itemId) } ?: return false
            return doBankAction(BANK_INV_COMPONENT_ID, child.slotId, optionNum)
        }

        /** Pairs are (slot, obj id): the window's children first, then the bank container as the fallback. */
        internal fun bankItemSlot(window: List<Pair<Int, Int>>, container: List<Pair<Int, Int>>, matches: (Int) -> Boolean): Int? =
            (window.firstOrNull { matches(it.second) } ?: container.firstOrNull { matches(it.second) })?.first
    }
}
