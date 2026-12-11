package com.projectx.mcp.tools

import com.projectx.game.items.Item
import com.projectx.game.nxt.Client
import com.projectx.game.nxt.inventories.Inventory
import com.projectx.script.api.Equipment
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import world.gregs.voidps.gameval.Gameval

object InventoryTools {
    internal val KNOWN = listOf(
        "inv" to "backpack",
        "worn" to "equipment",
        "bank" to "bank",
        "lore_bob" to "beast_of_burden",
        "loot" to "area_loot",
        "money_pouch" to "coin_pouch",
        "worn_display" to "cosmetic_equipment",
        "woodcutting_woodbox" to "woodbox",
    )
    private const val WORN = "worn"

    fun register(server: Server): Int {
        server.tool(
            "list_inventories",
            "Which known inventories (${KNOWN.joinToString { it.second }}) are allocated, with size and free slots. Returns " +
                "count and items {inv_id, label, exists, addr, addr_rel, size, used_slots, free_slots, is_full, is_empty}.",
            schema {
                prop("include_empty", "boolean", "Include inventories that are not allocated, default true.")
                prop("verbose", "boolean", "Accepted; every row is already complete.")
            },
        ) { args -> safeJsonCall("list_inventories") { listInventories(args, it) } }
        server.tool(
            "get_inventory",
            "Every slot of one inventory by id. Returns inv_id, allocated, addr, addr_rel, interface_id, component_id, size, " +
                "used_slots, free_slots and items {slot, item_id, amount, name, has_obj_var_domain, obj_var_domain_addr}.",
            schema("id") {
                prop("id", "integer", "Inventory id, e.g. from list_inventories.")
                prop("include_empty_slots", "boolean", "Also list empty slots as item_id -1, default false.")
            },
        ) { args -> safeJsonCall("get_inventory") { getInventory(args, it) } }
        server.tool(
            "get_equipment",
            "Worn items by slot name, empty slots included. Returns addr, addr_rel, size and items {slot, slot_name, item_id, " +
                "amount, name, has_obj_var_domain, obj_var_domain_addr}.",
        ) { safeJsonCall("get_equipment") { getEquipment(it) } }
        server.tool(
            "get_obj_var",
            "Reads a per-item object var (charges and the like) by inventory, slot and var id. Returns inv_id, slot, item_id, " +
                "var_id, has_obj_var_domain and, with a domain, obj_var_domain_addr, value and as_varbit; without one, value 0 " +
                "and node_addr null.",
            schema("inv_id", "slot", "var_id") {
                prop("inv_id", "integer", "Inventory id.")
                prop("slot", "integer", "Slot index.")
                prop("var_id", "integer", "Object var id, or varbit id with as_varbit.")
                prop("as_varbit", "boolean", "Read var_id as a varbit, default false.")
            },
        ) { args -> safeJsonCall("get_obj_var") { getObjVar(args) } }
        return 4
    }

    private fun inventoryId(name: String): Int? = Gameval.id(Gameval.INV, name)

    private fun requireInventory(client: Client, id: Int): Inventory {
        val inventory = client.inventoryManager.getWithInterface(id, -1, -1)
        if (!inventory.exists && inventory.capacity <= 0) throw EngineState("inventory $id is not allocated")
        return inventory
    }

    private fun Item.occupied(): Boolean = id >= 0 && amount > 0

    private fun JsonObjectBuilder.putItem(slot: Int, item: Item?, warnings: WarningCollector) {
        put("slot", slot)
        if (item == null || !item.occupied()) {
            put("item_id", -1)
            put("amount", 0)
            return
        }
        put("item_id", item.id)
        put("amount", item.amount)
        tryPut(warnings, "slot $slot name") { put("name", item.name) }
        val domain = item.varDomain?.takeIf { it.isValid }
        put("has_obj_var_domain", domain != null)
        if (domain != null) put("obj_var_domain_addr", fmtAddr(domain.ptr.address()))
    }

    private fun JsonObjectBuilder.listInventories(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val includeEmpty = args.bool("include_empty") ?: true
        val rows = KNOWN.mapNotNull { (gameval, label) ->
            val id = inventoryId(gameval) ?: run {
                warnings.add("$label: no inv gameval named $gameval")
                return@mapNotNull null
            }
            try {
                val exists = runCatching { client.inventoryManager.exists(id) }.getOrDefault(false)
                if (!exists && !includeEmpty) return@mapNotNull null
                buildJsonObject {
                    put("inv_id", id)
                    put("label", label)
                    put("exists", exists)
                    if (exists) {
                        val inventory = client.inventoryManager.getWithInterface(id, -1, -1)
                        putAddr(inventory.ptr.address())
                        put("size", inventory.capacity)
                        put("used_slots", inventory.usedSlots)
                        put("free_slots", inventory.freeSlots)
                        put("is_full", inventory.isFull)
                        put("is_empty", inventory.isEmpty)
                    } else {
                        putAddr(0L)
                    }
                }
            } catch (e: Exception) {
                warnings.add("$label: ${e.message}")
                null
            }
        }
        put("count", rows.size)
        putRows("items", rows)
    }

    private fun JsonObjectBuilder.getInventory(args: JsonObject?, warnings: WarningCollector) {
        val client = requireLoggedIn()
        val id = args.requireInt("id")
        val includeEmpty = args.bool("include_empty_slots") ?: false
        val inventory = requireInventory(client, id)
        put("inv_id", id)
        put("allocated", inventory.exists)
        putAddr(inventory.ptr.address())
        put("interface_id", inventory.interfaceId)
        put("component_id", inventory.componentId)
        put("size", inventory.capacity)
        put("used_slots", inventory.usedSlots)
        put("free_slots", inventory.freeSlots)
        val rows = inventory.mapIndexedNotNull { slot, item ->
            try {
                if (!item.occupied() && !includeEmpty) null else buildJsonObject { putItem(slot, item, warnings) }
            } catch (e: Exception) {
                warnings.add("slot $slot: ${e.message}")
                null
            }
        }
        putRows("items", rows)
    }

    private fun JsonObjectBuilder.getEquipment(warnings: WarningCollector) {
        val client = requireLoggedIn()
        val id = inventoryId(WORN) ?: throw EngineState("no inv gameval named $WORN")
        if (!client.inventoryManager.exists(id)) throw EngineState("worn inventory $id is not allocated")
        val inventory = client.inventoryManager.getWithInterface(id, -1, -1)
        val items = inventory.toList()
        putAddr(inventory.ptr.address())
        put("size", inventory.capacity)
        putRows("items", (0 until inventory.capacity).map { slot ->
            buildJsonObject {
                put("slot", slot)
                put("slot_name", Equipment.Slot.entries.firstOrNull { it.index == slot }?.name ?: "slot_$slot")
                try {
                    val item = items.getOrNull(slot)
                    putItem(slot, item, warnings)
                } catch (e: Exception) {
                    warnings.add("slot $slot: ${e.message}")
                }
            }
        })
    }

    private fun JsonObjectBuilder.getObjVar(args: JsonObject?) {
        val client = requireLoggedIn()
        val invId = args.requireInt("inv_id")
        val slot = args.requireInt("slot")
        val varId = args.requireInt("var_id")
        val asVarbit = args.bool("as_varbit") ?: false
        if (!client.inventoryManager.exists(invId)) throw EngineState("inventory $invId is not allocated")
        val item = client.inventoryManager.getWithInterface(invId, -1, -1).elementAtOrNull(slot)?.takeIf { it.occupied() }
            ?: throw EngineState("inventory $invId slot $slot is empty")
        val domain = item.varDomain?.takeIf { it.isValid }
        put("inv_id", invId)
        put("slot", slot)
        put("item_id", item.id)
        put("var_id", varId)
        put("has_obj_var_domain", domain != null)
        if (domain == null) {
            put("value", 0)
            put("node_addr", fmtAddr(0L))
            return
        }
        put("obj_var_domain_addr", fmtAddr(domain.ptr.address()))
        put("value", if (asVarbit) domain.getVarBit(varId) else domain.getVar(varId))
        put("as_varbit", asVarbit)
    }
}
